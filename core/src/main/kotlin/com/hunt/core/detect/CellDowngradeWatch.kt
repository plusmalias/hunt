package com.hunt.core.detect

import com.hunt.core.map.MapAgg
import kotlin.math.cos
import kotlin.math.hypot

/**
 * Phone-only serving-cell RAT downgrade & modern 4G/5G cell-site simulator (IMSI/SUCI catcher) watcher
 * (no HackRF or root required; inspired by EFF Rayhunter indicators, 3GPP TS 36.101, and post-2024 AU shutdowns).
 *
 * Flags:
 *  1. Any serving connection on 2G GSM (LOUD — 2G shut down in Australia 2016-2018).
 *  2. Any serving connection on 3G WCDMA/UMTS on an Australian PLMN (505xx, non-roaming) (LOUD — all AU 3G
 *     networks permanently shut down in Oct/Nov 2024). Overseas/roaming strong 4G/5G -> 3G remains NOTIFY.
 *  3. Australian 4G LTE serving cell broadcasting on an unallocated foreign EARFCN outside ACMA bands (LOUD).
 *  4. 4G/5G Neighbor-Cell Starvation (SIB4/SIB5 omission): healthy >= 3 neighbors dropping to 0 neighbors for
 *     2 consecutive polls on a brand-new strong cell while stationary (NOTIFY; LOUD if paired with TA collapse/TAC jump).
 *  5. LTE Timing Advance vs RSRP physics contradiction: stationary sudden TA collapse from >= 625 m (TA >= 8) to
 *     < 160 m (TA <= 2) on a new strong cell, OR impossible high TA (>= 1.95 km) with screaming RSRP (>= -58 dBm).
 *  6. Stationary rapid TAC thrashing (>= 3 distinct valid TACs within 120 s while still -> LOUD).
 *  7. PCI reuse by a *different eNodeB* on the same EARFCN+PCI: corroborating factor only, never its own alert —
 *     PCI (0..503) is heavily reused in real networks and same-site sectors/carriers legitimately share it.
 *  8. Stationary single TAC/LAC change, or a sudden strong (+15 dB to >= -75 dBm) jump to a different eNodeB (NOTIFY).
 *
 * All cross-snapshot heuristics (4-8) compare physical SITES (eNodeB id = ECI >> 8), not raw Cell IDs, so a phone
 * ping-ponging between the sectors and B7/B28 carriers of its own serving tower never trips them. A snapshot whose
 * band and EARFCN disagree is marked untrusted upstream and dropped entirely.
 */
class CellDowngradeWatch(
    private val strongPreviousDbm: Int = -95,
    private val stationaryMaxMoveM: Double = 30.0,
    private val cooldownS: Double = 90.0,
) {
    data class ServingCell(
        val rat: String,      // "5G NR", "4G LTE", "3G", "2G GSM"
        val mccMnc: String,
        val cellId: String,
        val tacLac: String,
        val dbm: Int,
        val pci: Int? = null,
        val earfcn: Int? = null,
        val timingAdvance: Int? = null,     // LTE TA (0..1282, 1 unit ~78.12 m)
        val neighborCount: Int? = null,     // non-serving neighbor cells in same modem snapshot
        val roaming: Boolean = false,
        val trusted: Boolean = true,        // false when the snapshot's own fields are internally inconsistent
                                            // (e.g. EARFCN's band disagrees with the modem-reported band) — such a
                                            // garbled frame must not feed any cross-snapshot heuristic or the baseline.
    )

    private var prev: ServingCell? = null
    private var prevT = -1e9
    private var prevLat: Double? = null
    private var prevLon: Double? = null
    private val lastAlert = HashMap<String, Double>()
    private val recentNeighbors = ArrayDeque<Int>(8)
    private val seenCells = HashSet<String>()
    private val recentTacs = ArrayDeque<Triple<Double, String, Pair<Double, Double>>>(16)
    // (EARFCN,PCI) -> (eNodeB id, time, location) of the last site seen reusing that PCI. Keyed on eNodeB id (not
    // raw Cell ID) so sectors/carriers of the SAME physical site never look like a collision.
    private val seenPciEarfcn = HashMap<Pair<Int, Int>, Triple<Long, Double, Pair<Double, Double>>>()

    private var zeroNeighborCellId: String? = null
    private var zeroNeighborStreak = 0
    private var zeroNeighborHadRichEnv = false
    private var zeroNeighborTaCollapsed = false
    private var zeroNeighborTacChanged = false

    private fun rank(rat: String): Int = when {
        rat.startsWith("5G") -> 5
        rat.startsWith("4G") -> 4
        rat.startsWith("3G") -> 3
        rat.startsWith("2G") -> 2
        else -> 0
    }

    private fun distM(aLat: Double, aLon: Double, bLat: Double, bLon: Double) =
        hypot((aLat - bLat) * 111320.0, (aLon - bLon) * 111320.0 * maxOf(0.2, cos(Math.toRadians(aLat))))

    private fun validDbm(dbm: Int): Boolean = dbm in -150..-20
    private fun validTa(ta: Int?): Boolean = ta != null && ta in 0..1282
    private fun validCid(cid: String): Boolean = MapAgg.validCellId(cid)
    private fun validTac(tac: String): Boolean =
        tac.isNotBlank() && tac != "?" && tac != "0" && tac != "65535" && tac != "2147483647" && tac != "65534"

    @Synchronized
    fun observe(cell: ServingCell, nowS: Double, lat: Double?, lon: Double?): List<Finding> {
        val out = ArrayList<Finding>(3)
        // A snapshot whose own fields contradict each other (e.g. band vs EARFCN) is unreliable for every heuristic
        // below and must not become the baseline the next scan is compared against. Drop it entirely. (Only LTE
        // band/EARFCN mismatches are ever marked untrusted, so this never suppresses a 2G/3G downgrade.)
        if (!cell.trusted) return out
        val p = prev
        val rNow = rank(cell.rat)
        val rPrev = p?.let { rank(it.rat) } ?: 0
        val dbmOk = validDbm(cell.dbm)
        val prevDbmOk = p != null && validDbm(p.dbm)
        val isAuHome = !cell.roaming && cell.mccMnc.startsWith("505")
        val cidValid = validCid(cell.cellId)
        // eNodeB-level change: a different physical SITE, not just a different sector/carrier of the same mast. The
        // suspicion heuristics key off this, because a stationary phone legitimately ping-pongs between the sectors
        // and the B7/B28 carriers of its own serving site (equal eNodeB id = same tower, not a rogue cell).
        val enbNow = if (rNow == 4) MapAgg.lteENodeBId(cell.cellId) else null
        val enbPrev = if (p != null && rPrev == 4) MapAgg.lteENodeBId(p.cellId) else null
        val switchedEnb = enbNow != null && enbPrev != null && enbNow != enbPrev
        val movedM = if (p != null && nowS - prevT <= 60.0 && lat != null && lon != null && prevLat != null && prevLon != null) {
            distM(prevLat!!, prevLon!!, lat, lon)
        } else null
        val isStationary = movedM != null && movedM <= stationaryMaxMoveM
        val tacChanged = p != null && validTac(cell.tacLac) && validTac(p.tacLac) && cell.tacLac != p.tacLac && cell.mccMnc == p.mccMnc
        val hadRichNeighbors = recentNeighbors.size >= 2 && (recentNeighbors.maxOrNull() ?: 0) >= 3

        // 1. Serving cell on 2G GSM (always LOUD — classic IMSI-catcher downgrade)
        if (rNow == 2 && canAlert("cell-2g-${cell.cellId}", nowS)) {
            val from = if (p != null && rPrev >= 3) "dropped from ${p.rat} (${p.dbm} dBm) to " else "connected on "
            out += Finding(
                key = "cell-downgrade-2g-${cell.cellId}",
                kind = "cell_downgrade",
                title = "Cell downgraded to 2G GSM",
                detail = "Phone ${from}2G GSM (PLMN ${cell.mccMnc}, LAC ${cell.tacLac}, CID ${cell.cellId}, ${if (dbmOk) "${cell.dbm} dBm" else "? dBm"}). 2G is shut off in Australia — strong IMSI-catcher indicator.",
                tier = Tier.LOUD,
                confidence = 0.92,
                freqMHz = 900.0,
                strengthDb = if (dbmOk) cell.dbm.toDouble() else -90.0,
                t = nowS, lat = lat, lon = lon,
                fingerprintId = "cell:2g:${cell.mccMnc}:${cell.cellId}",
                protocol = "2G GSM serving cell",
                deviceId = "${cell.mccMnc}/${cell.tacLac}/${cell.cellId}",
                threatFactors = mutableListOf(
                    "+Serving RAT is 2G GSM (2G networks are decommissioned in AU)",
                    if (p != null && rPrev >= 4) "+Downgraded from ${p.rat} (${p.dbm} dBm)" else "+Active 2G registration",
                ),
            )
        } else if (rNow == 3 && isAuHome && canAlert("cell-3g-au-${cell.cellId}", nowS)) {
            // 2a. Post-2024 Australia 3G shutdown: ANY serving 3G WCDMA on AU PLMN 505xx is a LOUD fake-cell alert!
            val from = if (p != null && rPrev >= 4) "dropped from ${p.rat} (${p.dbm} dBm) to " else "connected on "
            out += Finding(
                key = "cell-downgrade-3g-au-${cell.cellId}",
                kind = "cell_downgrade",
                title = "Decommissioned AU 3G serving cell",
                detail = "Phone ${from}3G WCDMA on Australian network ${cell.mccMnc} (LAC ${cell.tacLac}, CID ${cell.cellId}, ${if (dbmOk) "${cell.dbm} dBm" else "? dBm"}). All Australian 3G networks permanently shut down in 2024 — high-confidence IMSI-catcher downgrade.",
                tier = Tier.LOUD,
                confidence = 0.90,
                freqMHz = 850.0,
                strengthDb = if (dbmOk) cell.dbm.toDouble() else -90.0,
                t = nowS, lat = lat, lon = lon,
                fingerprintId = "cell:3g:au:${cell.mccMnc}:${cell.cellId}",
                protocol = "3G WCDMA serving cell (AU decommissioned)",
                deviceId = "${cell.mccMnc}/${cell.tacLac}/${cell.cellId}",
                threatFactors = mutableListOf(
                    "+Serving RAT is 3G on Australian PLMN ${cell.mccMnc} (all AU 3G networks shut down Oct 2024)",
                    if (p != null && rPrev >= 4) "+Downgraded from ${p.rat} (${p.dbm} dBm)" else "+Active 3G registration on decommissioned network",
                ),
            )
        } else if (p != null && !isAuHome && rPrev >= 4 && rNow == 3 && nowS - prevT <= 60.0 && prevDbmOk && p.dbm >= strongPreviousDbm && canAlert("cell-3g-${cell.cellId}", nowS)) {
            // 2b. Foreign/roaming unexplained 5G/4G -> 3G downgrade despite strong prior LTE/5G signal
            out += Finding(
                key = "cell-downgrade-3g-${cell.cellId}",
                kind = "cell_downgrade",
                title = "Unexpected cell downgrade (${p.rat} → 3G)",
                detail = "Phone dropped from strong ${p.rat} (${p.dbm} dBm) to 3G (${if (dbmOk) "${cell.dbm} dBm" else "? dBm"}, LAC ${cell.tacLac}, CID ${cell.cellId}) without weak-signal fade.",
                tier = Tier.NOTIFY,
                confidence = 0.72,
                freqMHz = 850.0,
                strengthDb = if (dbmOk) cell.dbm.toDouble() else -90.0,
                t = nowS, lat = lat, lon = lon,
                fingerprintId = "cell:3g:${cell.mccMnc}:${cell.cellId}",
                protocol = "3G downgrade",
                deviceId = "${cell.mccMnc}/${cell.tacLac}/${cell.cellId}",
                threatFactors = mutableListOf(
                    "+RAT dropped ${p.rat} -> 3G in ${(nowS - prevT).toInt()}s",
                    "+Prior ${p.rat} signal was strong (${p.dbm} dBm)",
                ),
            )
        }

        // 3. Unallocated Australian ACMA LTE EARFCN (rogue eNodeB spoofing 505xx on a non-AU band)
        if (rNow == 4 && isAuHome && cell.earfcn != null && cell.earfcn in 1..65535 &&
            !MapAgg.isAustralianLteEarfcn(cell.earfcn) && canAlert("cell-earfcn-${cell.earfcn}-${cell.cellId}", nowS)
        ) {
            val band = MapAgg.lteBandLabel(cell.earfcn)?.let { " [$it]" } ?: ""
            out += Finding(
                key = "cell-bad-earfcn-${cell.earfcn}-${cell.cellId}",
                kind = "cell_downgrade",
                title = "Rogue LTE frequency on AU network",
                detail = "Australian network ${cell.mccMnc} is serving on unallocated EARFCN ${cell.earfcn}$band (CID ${cell.cellId}, TAC ${cell.tacLac}, ${if (dbmOk) "${cell.dbm} dBm" else "? dBm"}). ACMA does not allocate this LTE band in Australia — strong rogue eNodeB indicator.",
                tier = Tier.LOUD,
                confidence = 0.90,
                freqMHz = 1800.0,
                strengthDb = if (dbmOk) cell.dbm.toDouble() else -85.0,
                t = nowS, lat = lat, lon = lon,
                fingerprintId = "cell:earfcn:${cell.mccMnc}:${cell.earfcn}",
                protocol = "Unallocated LTE EARFCN ${cell.earfcn}",
                deviceId = "${cell.mccMnc}/${cell.tacLac}/${cell.cellId}",
                threatFactors = mutableListOf(
                    "+Serving EARFCN ${cell.earfcn}$band is outside ACMA Australian commercial LTE bands",
                    "+Broadcasting Australian PLMN ${cell.mccMnc} while not roaming",
                ),
            )
        }

        // 4. LTE Timing Advance vs RSRP physics anomaly (portable close-range eNodeB capture or impossible TA/RSRP)
        var taCollapsed = false
        if (rNow == 4 && validTa(cell.timingAdvance)) {
            val taNow = cell.timingAdvance!!
            val distNowM = (taNow * 78.12).toInt()
            if (isStationary && switchedEnb && validTa(p?.timingAdvance) && p!!.timingAdvance!! >= 8 &&
                taNow <= 2 && dbmOk && cell.dbm >= -80
            ) {
                taCollapsed = true
                val prevTa = p.timingAdvance!!
                val prevDistM = (prevTa * 78.12).toInt()
                val corroborated = (cell.neighborCount == 0 && hadRichNeighbors) || tacChanged
                if (canAlert("cell-ta-collapse-${cell.cellId}", nowS)) {
                    val factors = mutableListOf(
                        "+Timing Advance collapsed from TA $prevTa (~$prevDistM m) to TA $taNow (~$distNowM m) while stationary",
                        "+Switched to new CID ${cell.cellId} at strong ${cell.dbm} dBm",
                    )
                    if (cell.neighborCount == 0 && hadRichNeighbors) factors += "+Neighbor list dropped to 0 cells (SIB4/SIB5 starvation)"
                    if (tacChanged) factors += "+TAC jumped ${p.tacLac} -> ${cell.tacLac} simultaneously"
                    out += Finding(
                        key = "cell-ta-collapse-${cell.cellId}",
                        kind = "cell_downgrade",
                        title = if (corroborated) "Close-range rogue LTE cell suspected" else "Sudden close-range LTE cell capture",
                        detail = "While stationary (moved ${movedM!!.toInt()} m), serving LTE Timing Advance collapsed from ~$prevDistM m (TA $prevTa) to ~$distNowM m (TA $taNow) on new CID ${cell.cellId} at ${cell.dbm} dBm" +
                            (if (cell.neighborCount == 0 && hadRichNeighbors) " with 0 neighbor cells" else "") +
                            ". Consistent with a portable vehicle/backpack eNodeB.",
                        tier = if (corroborated) Tier.LOUD else Tier.NOTIFY,
                        confidence = if (corroborated) 0.88 else 0.72,
                        freqMHz = 1800.0,
                        strengthDb = cell.dbm.toDouble(),
                        t = nowS, lat = lat, lon = lon,
                        fingerprintId = "cell:ta:${cell.mccMnc}:${cell.cellId}",
                        protocol = "LTE Timing Advance collapse",
                        deviceId = "${cell.mccMnc}/${cell.tacLac}/${cell.cellId}",
                        threatFactors = factors,
                    )
                }
            } else if (taNow >= 25 && dbmOk && cell.dbm >= -58 && canAlert("cell-ta-rsrp-${cell.cellId}", nowS)) {
                out += Finding(
                    key = "cell-ta-rsrp-${cell.cellId}",
                    kind = "cell_downgrade",
                    title = "LTE Timing Advance vs signal contradiction",
                    detail = "Serving LTE cell ${cell.cellId} reports Timing Advance $taNow (~$distNowM m away) while arriving at screaming ${cell.dbm} dBm RSRP. A real mast ~${distNowM / 1000.0} km away cannot reach ${cell.dbm} dBm — consistent with an uncalibrated/spoofed SDR eNodeB.",
                    tier = Tier.NOTIFY,
                    confidence = 0.74,
                    freqMHz = 1800.0,
                    strengthDb = cell.dbm.toDouble(),
                    t = nowS, lat = lat, lon = lon,
                    fingerprintId = "cell:tarsrp:${cell.mccMnc}:${cell.cellId}",
                    protocol = "LTE TA/RSRP physics contradiction",
                    deviceId = "${cell.mccMnc}/${cell.tacLac}/${cell.cellId}",
                    threatFactors = mutableListOf(
                        "+Timing Advance $taNow implies ~$distNowM m distance",
                        "+Simultaneous ${cell.dbm} dBm RSRP contradicts macro distance",
                    ),
                )
            }
        }

        // 5. Neighbor-cell starvation (Rayhunter SIB4/SIB5 omission: >=3 neighbors -> 0 neighbors for 2 polls on new strong cell)
        if (cell.neighborCount != null) {
            if (cell.neighborCount == 0 && dbmOk && cell.dbm >= -85 && cidValid) {
                if (switchedEnb && isStationary && cell.cellId !in seenCells && hadRichNeighbors) {
                    zeroNeighborCellId = cell.cellId
                    zeroNeighborStreak = 1
                    zeroNeighborHadRichEnv = true
                    zeroNeighborTaCollapsed = taCollapsed
                    zeroNeighborTacChanged = tacChanged
                } else if (zeroNeighborCellId == cell.cellId && zeroNeighborHadRichEnv) {
                    zeroNeighborStreak++
                    if (zeroNeighborStreak == 2 && canAlert("cell-starve-${cell.cellId}", nowS)) {
                        val escalated = zeroNeighborTaCollapsed || zeroNeighborTacChanged
                        val factors = mutableListOf(
                            "+Neighbor list collapsed from >= 3 real towers to 0 cells for 2 consecutive polls",
                            "+Camped on unseen strong cell CID ${cell.cellId} (${cell.dbm} dBm) while stationary",
                        )
                        if (zeroNeighborTaCollapsed) factors += "+Paired with LTE Timing Advance collapse (< 160 m)"
                        if (zeroNeighborTacChanged) factors += "+Paired with stationary TAC change"
                        out += Finding(
                            key = "cell-neighbor-starve-${cell.cellId}",
                            kind = "cell_downgrade",
                            title = if (escalated) "Rogue 4G/5G cell isolating phone (0 neighbors)" else "Serving cell neighbor-list starvation",
                            detail = "Serving ${cell.rat} cell CID ${cell.cellId} (${cell.dbm} dBm) reports 0 neighbor cells across 2 polls immediately after a multi-tower area (>= 3 neighbors) while stationary. Rogue eNodeBs omit SIB4/SIB5 neighbor lists to trap phones.",
                            tier = if (escalated) Tier.LOUD else Tier.NOTIFY,
                            confidence = if (escalated) 0.88 else 0.72,
                            freqMHz = 1800.0,
                            strengthDb = cell.dbm.toDouble(),
                            t = nowS, lat = lat, lon = lon,
                            fingerprintId = "cell:starve:${cell.mccMnc}:${cell.cellId}",
                            protocol = "${cell.rat} neighbor starvation (SIB omission)",
                            deviceId = "${cell.mccMnc}/${cell.tacLac}/${cell.cellId}",
                            threatFactors = factors,
                        )
                    }
                }
            } else {
                zeroNeighborCellId = null
                zeroNeighborStreak = 0
                zeroNeighborHadRichEnv = false
                zeroNeighborTaCollapsed = false
                zeroNeighborTacChanged = false
                recentNeighbors.addLast(cell.neighborCount)
                while (recentNeighbors.size > 6) recentNeighbors.removeFirst()
            }
        }

        // 6. Stationary rapid TAC thrashing (>= 3 distinct valid TACs in 120 s within 50 m -> LOUD LAU/TAU probe)
        var tacThrashFired = false
        if (validTac(cell.tacLac) && lat != null && lon != null) {
            recentTacs.addLast(Triple(nowS, cell.tacLac, lat to lon))
            while (recentTacs.isNotEmpty() && nowS - recentTacs.first().first > 120.0) recentTacs.removeFirst()
            val localTacs = recentTacs.filter { (_, _, pos) -> distM(pos.first, pos.second, lat, lon) <= 50.0 }
                .map { it.second }.distinct()
            if (localTacs.size >= 3 && canAlert("cell-tac-thrash-${cell.mccMnc}", nowS)) {
                tacThrashFired = true
                out += Finding(
                    key = "cell-tac-thrash-${cell.mccMnc}",
                    kind = "cell_downgrade",
                    title = "Stationary rapid TAC thrashing (${localTacs.size} TACs)",
                    detail = "While stationary (< 50 m), phone cycled across ${localTacs.size} distinct Tracking Area Codes (TACs: ${localTacs.joinToString(" → ")}) within 2 minutes on ${cell.rat}. Forced TAU/LAU thrashing is used by cell-site simulators to elicit identity responses.",
                    tier = Tier.LOUD,
                    confidence = 0.86,
                    freqMHz = 1800.0,
                    strengthDb = if (dbmOk) cell.dbm.toDouble() else -80.0,
                    t = nowS, lat = lat, lon = lon,
                    fingerprintId = "cell:thrash:${cell.mccMnc}",
                    protocol = "${cell.rat} TAC thrashing",
                    deviceId = "${cell.mccMnc}/${cell.tacLac}/${cell.cellId}",
                    threatFactors = mutableListOf(
                        "+${localTacs.size} distinct TACs (${localTacs.joinToString(", ")}) in <= 120 s while stationary",
                        "+Repeated forced Tracking Area Updates are a core IMSI/SUCI-catcher signature",
                    ),
                )
            }
        }

        // 7. Stationary PCI reuse by a DIFFERENT eNodeB on the same EARFCN+PCI.
        // PCI is only a 0..503 value that must be unique per EARFCN per sector; operators reuse it across the
        // network constantly, and the sectors/carriers of one site share it legitimately. So this is NOT raised as
        // its own alert (doing so produced a flood of false positives from the user's own serving tower). It is only
        // kept as a *corroborating factor* that can strengthen another finding firing in the same scan.
        var pciConfusionFactor: String? = null
        if (rNow == 4 && cell.earfcn != null && cell.earfcn > 0 && cell.pci != null && cell.pci in 0..503 &&
            enbNow != null && lat != null && lon != null
        ) {
            val key = cell.earfcn to cell.pci
            val prevPci = seenPciEarfcn[key]
            if (prevPci != null && prevPci.first != enbNow && nowS - prevPci.second <= 120.0 &&
                distM(prevPci.third.first, prevPci.third.second, lat, lon) <= 50.0
            ) {
                pciConfusionFactor =
                    "+Same EARFCN ${cell.earfcn} / PCI ${cell.pci} advertised by two different eNodeBs " +
                    "(${prevPci.first} and $enbNow) within ${(nowS - prevPci.second).toInt()} s while stationary"
            }
            seenPciEarfcn[key] = Triple(enbNow, nowS, lat to lon)
            if (seenPciEarfcn.size > 64) seenPciEarfcn.entries.removeAll { nowS - it.value.second > 300.0 }
        }

        // 8. Stationary single TAC/LAC change or strong sudden cell jump (valid dBm & TAC only; avoids Int.MAX_VALUE overflow)
        if (p != null && isStationary && !tacThrashFired && !taCollapsed) {
            val strongJump = switchedEnb && dbmOk && prevDbmOk && cell.dbm >= -75 && (cell.dbm - p.dbm) >= 15
            if ((tacChanged || strongJump) && canAlert("cell-jump-${cell.tacLac}-${cell.cellId}", nowS)) {
                val why = if (tacChanged) "TAC/LAC changed ${p.tacLac} → ${cell.tacLac}" else "jumped +${cell.dbm - p.dbm} dB to ${cell.dbm} dBm (CID ${cell.cellId})"
                out += Finding(
                    key = "cell-jump-${cell.tacLac}-${cell.cellId}",
                    kind = "cell_downgrade",
                    title = "Stationary serving-cell jump",
                    detail = "While stationary (moved ${movedM!!.toInt()} m), serving cell $why on ${cell.rat}. Could be carrier re-homing or a nearby portable base station.",
                    tier = Tier.NOTIFY,
                    confidence = 0.60,
                    freqMHz = 1800.0,
                    strengthDb = if (dbmOk) cell.dbm.toDouble() else -75.0,
                    t = nowS, lat = lat, lon = lon,
                    fingerprintId = "cell:jump:${cell.tacLac}:${cell.cellId}",
                    protocol = "${cell.rat} cell transition",
                    deviceId = "${cell.mccMnc}/${cell.tacLac}/${cell.cellId}",
                    threatFactors = mutableListOf(
                        "+$why while phone moved only ${movedM.toInt()} m",
                        "-Carrier load-balancing between adjacent sectors can also cause cell handovers",
                    ),
                )
            }
        }

        // PCI reuse by a second eNodeB only matters when another heuristic already flagged this scan — then it is
        // genuine extra evidence that the strong "new" cell may be impersonating a local sector's PCI.
        val pciFactor = pciConfusionFactor
        if (pciFactor != null && out.isNotEmpty()) {
            out.forEach { it.threatFactors.add(pciFactor) }
        }

        if (cidValid) {
            seenCells += cell.cellId
            if (seenCells.size > 256) seenCells.clear()
        }
        prev = cell
        prevT = nowS
        if (lat != null && lon != null) { prevLat = lat; prevLon = lon }
        if (lastAlert.size > 64) lastAlert.values.removeAll { nowS - it > cooldownS * 4 }
        return out
    }

    private fun canAlert(key: String, nowS: Double): Boolean {
        val last = lastAlert[key] ?: -1e9
        if (nowS - last < cooldownS) return false
        lastAlert[key] = nowS
        return true
    }

    @Synchronized
    fun reset() {
        prev = null
        prevT = -1e9
        prevLat = null
        prevLon = null
        lastAlert.clear()
        recentNeighbors.clear()
        seenCells.clear()
        recentTacs.clear()
        seenPciEarfcn.clear()
        zeroNeighborCellId = null
        zeroNeighborStreak = 0
        zeroNeighborHadRichEnv = false
        zeroNeighborTaCollapsed = false
        zeroNeighborTacChanged = false
    }
}
