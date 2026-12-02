package com.hunt.core.detect

import com.hunt.core.hackrf.Sweep
import kotlin.math.abs

/**
 * Close two-way radio transmissions in Australia's harmonised government band (403–430 MHz).
 * Police, ambulance and fire/SES mostly use P25 trunked radio there — but so do councils, rail,
 * utilities, corrections and defence, so this can only say "government two-way radio close by".
 * (Which agency needs decoding the P25 header — a later Verify feature.)
 *
 * Distant repeater towers are constant and get learned into the baseline; a handheld or car radio
 * keying up within a few hundred metres stands far above both the baseline and the noise floor.
 * 433 MHz (car keys, weather stations) is deliberately outside the window.
 */
class GovRadioDetector(
    private val loHz: Double = LO_HZ,
    private val hiHz: Double = HI_HZ,
    private val key: String = "gov-radio",
    private val kind: String = "gov_radio",
    private val what: String = "Government two-way radio",
    private val band: String = "harmonised government band 403–430 MHz",
    /** Extra sentence for the detail (who uses this band). */
    private val note: String = "",
) {
    companion object {
        const val LO_HZ = 403.0e6
        const val HI_HZ = 430.0e6
        const val EXCESS_DB = 18.0        // above this spot's learned p95 for that bin
        const val ABOVE_FLOOR_DB = 26.0   // and well above the band's noise floor (close, not a far tower)
        const val MAX_WIDTH_BINS = 6      // a 12.5 kHz radio is 1–3 bins (78 kHz) incl. leakage
        const val MAX_SIMULTANEOUS = 4    // more lit channels in one sweep = overload / intermod, not radios
        const val EPISODE_GAP_S = 20.0    // PTT bursts within this gap are one episode
        const val SHOW_S = 6.0            // keep reporting this long after the last burst

        /** UHF CB (Australia, 80 channels 476.425–477.4125 MHz): road crews, traffic control, trucks, 4WD, farms. */
        fun uhfCb() = GovRadioDetector(476.40e6, 477.43e6, "uhf-cb", "uhf_cb", "UHF CB radio", "UHF CB 476–477 MHz",
            "UHF CB is used by road-work crews, traffic controllers, trucks, 4WDs and farm workers: someone is talking on it nearby (not who).")

        /**
         * VHF land mobile 148–174 MHz: rural fire brigades, SES, councils, farms, rail — but also pagers and marine VHF.
         * Too mixed to say who is talking, so it is shown, never alerted (HuntEngine.NO_ALERT_KINDS).
         * Field case 2026-11-10: a fire truck across the road keyed up here (~149 MHz), not in the 400 MHz band.
         */
        fun vhf() = GovRadioDetector(148.0e6, 174.0e6, "vhf-radio", "vhf_radio", "VHF two-way radio", "VHF land mobile 148–174 MHz",
            "VHF is used by rural fire brigades, SES, councils, farms and rail, and also by pagers and boats: a transmitter is close (not who).")

        fun proximity(aboveFloorDb: Double) = when {
            aboveFloorDb >= 50 -> "very close (roughly within 50 m)"
            aboveFloorDb >= 40 -> "close (roughly 50–200 m)"
            else -> "nearby (roughly a few hundred metres)"
        }

        /**
         * ACMA RALI MS22 Harmonised Government Spectrum (403–430 MHz, used by QLD GWN P25 Phase II):
         *  - Lower HGS Mobile TX (vehicle/handheld uplink, +9.45 MHz to Base TX):
         *    403.000–403.9875, 405.0125–406.000, 408.6375–410.550 MHz
         *  - Upper HGS Mobile TX (vehicle/handheld uplink, -5.20 MHz to Base TX):
         *    425.200–430.000 MHz
         * Fixed hilltop repeaters transmit on Base TX only; seeing narrowband mobile TX strongly
         * indicates a nearby patrol car or officer handheld rather than a distant tower.
         */
        fun raliMs22Role(mhz: Double): String? = when {
            mhz in 403.000..403.9875 || mhz in 405.0125..406.000 || mhz in 408.6375..410.550 || mhz in 425.200..430.000 -> "mobile_uplink"
            mhz in 412.450..413.450 || mhz in 414.450..415.460 || mhz in 418.080..424.800 -> "base_downlink"
            else -> null
        }

        /** Paired Base TX (repeater downlink) frequency in Hz for an ACMA RALI MS22 mobile uplink, or null. */
        fun pairedDownlinkHz(uplinkHz: Double): Double? {
            val mhz = uplinkHz / 1e6
            return when {
                mhz in 403.000..403.9875 || mhz in 405.0125..406.000 || mhz in 408.6375..410.550 -> uplinkHz + 9.45e6
                mhz in 425.200..430.000 -> uplinkHz - 5.20e6
                else -> null
            }
        }
    }

    private var epFirst = -1e9
    private var epLast = -1e9
    private var epBursts = 0
    private var epHits = 0
    private var curBurstHits = 0
    private var curBurstCounted = false
    private var epPeakAbove = 0.0
    private var epPeakExcess = 0.0
    private var epMobileUplink = false
    private var epPairedDownlinkMHz: Double? = null
    private var lastFreq = 0.0
    private var lastAbove = 0.0
    private val channels = HashSet<Long>()
    var overloadSweeps = 0; private set

    fun reset() {
        epFirst = -1e9; epLast = -1e9; epBursts = 0; epHits = 0
        curBurstHits = 0; curBurstCounted = false
        epPeakAbove = 0.0; epPeakExcess = 0.0
        epMobileUplink = false; epPairedDownlinkMHz = null
        lastFreq = 0.0; lastAbove = 0.0
        channels.clear()
        overloadSweeps = 0
    }

    /** True if a 420–425 MHz hit is a HackRF I/Q mirror image of a strong 433 MHz ISM burst across LO = 427.5 MHz. */
    private fun is433IsmImage(s: Sweep, hitFreqHz: Double, hitPeakDb: Double): Boolean {
        if (kind != "gov_radio" || hitFreqHz !in 420.0e6..425.0e6) return false
        val mirrorHz = 2.0 * 427.5e6 - hitFreqHz
        if (mirrorHz !in 430.0e6..435.5e6) return false
        val (_, mp) = s.band(mirrorHz - 250_000.0, mirrorHz + 250_000.0)
        return mp.isNotEmpty() && mp.max() >= hitPeakDb + 12.0
    }

    /** Check whether the paired ACMA RALI MS22 repeater downlink is simultaneously active in this sweep. */
    private fun pairedDownlinkActiveMHz(s: Sweep, uplinkHz: Double, floor: Double): Double? {
        if (kind != "gov_radio") return null
        val dlHz = pairedDownlinkHz(uplinkHz) ?: return null
        val tol = maxOf(100_000.0, 1.5 * s.binHz)
        val (_, dp) = s.band(dlHz - tol, dlHz + tol)
        return if (dp.isNotEmpty() && dp.max() - floor >= 14.0) dlHz / 1e6 else null
    }

    fun update(s: Sweep, base: Baseline): List<Finding> {
        val (f, p) = s.band(loHz, hiHz)
        if (f.size < 8) return emptyList()
        val curFloor = percentile(p, 0.2)
        val baseFloor = base.floor(loHz, hiHz) ?: curFloor
        val floor = maxOf(curFloor, baseFloor)
        val now = s.t
        val maxWidthHz = maxOf(450_000.0, MAX_WIDTH_BINS * s.binHz)
        val chanStepHz = maxOf(25_000.0, 2.0 * s.binHz)

        // Lit runs: bins well above both the learned p95 and the floor.
        // Bidirectional baseline-excess width scan prevents a close mobile next to a baseline repeater from merging into it.
        data class Hit(val freq: Double, val peak: Double, val excess: Double, val widthHz: Double, val mobileUplink: Boolean, val pairedDlMHz: Double?)
        val hits = ArrayList<Hit>()
        var i = 0
        while (i < f.size) {
            val ex = p[i] - base.ref(f[i], floor + 6)
            if (ex >= EXCESS_DB && p[i] - floor >= ABOVE_FLOOR_DB) {
                var l = i
                while (l > 0 && p[l - 1] - base.ref(f[l - 1], floor + 6) >= EXCESS_DB - 10.0 && p[l - 1] - floor >= ABOVE_FLOOR_DB - 10.0) l--
                var j = i; var best = i; var bestEx = ex
                while (j + 1 < f.size && p[j + 1] - base.ref(f[j + 1], floor + 6) >= EXCESS_DB - 10.0 && p[j + 1] - floor >= ABOVE_FLOOR_DB - 10.0) {
                    j++
                    if (p[j] > p[best]) {
                        best = j
                        bestEx = p[j] - base.ref(f[j], floor + 6)
                    }
                }
                val widthHz = (f[j] - f[l]) + s.binHz
                val hitFreq = f[best]
                val hitPeak = p[best]
                if (widthHz <= maxWidthHz && !is433IsmImage(s, hitFreq, hitPeak)) {
                    val isMobile = kind == "gov_radio" && raliMs22Role(hitFreq / 1e6) == "mobile_uplink"
                    val pairedDl = if (isMobile) pairedDownlinkActiveMHz(s, hitFreq, floor) else null
                    hits += Hit(hitFreq, hitPeak, bestEx, widthHz, isMobile, pairedDl)
                }
                i = j + 1
            } else i++
        }
        if (hits.size > MAX_SIMULTANEOUS) { overloadSweeps++; return emptyList() }

        if (hits.isNotEmpty()) {
            // Prefer ACMA RALI MS22 mobile uplink hits (vehicle/handheld TX) over base downlink hits when both fire.
            val h = hits.filter { it.mobileUplink }.maxByOrNull { it.peak } ?: hits.maxBy { it.peak }
            val above = h.peak - floor
            if (now - epLast > EPISODE_GAP_S) {
                epFirst = now; epBursts = 0; epHits = 0; curBurstHits = 0; curBurstCounted = false
                epPeakAbove = 0.0; epPeakExcess = 0.0; epMobileUplink = false; epPairedDownlinkMHz = null
                channels.clear()
            } else if (now - epLast > 1.0) {
                curBurstHits = 0; curBurstCounted = false
            }
            curBurstHits++
            if (curBurstHits >= 2 && !curBurstCounted) {
                epBursts++
                curBurstCounted = true
            }
            epHits++
            epLast = now
            epPeakAbove = maxOf(epPeakAbove, above)
            epPeakExcess = maxOf(epPeakExcess, h.excess)
            if (h.mobileUplink) epMobileUplink = true
            if (h.pairedDlMHz != null) epPairedDownlinkMHz = h.pairedDlMHz
            channels += Math.round(h.freq / chanStepHz)
            lastFreq = h.freq; lastAbove = above
        }
        if (now - epLast > SHOW_S || epFirst < 0) return emptyList()
        // One stray sweep is never a radio; alert on sustained key-up (>= 0.5 s with >= 2 hits), repeated confirmed bursts,
        // a very close 2+ sweep mobile P25/AVL burst, OR a 2+ sweep ACMA RALI MS22 mobile uplink burst (vehicle/handheld TX).
        val mobileMinAbove = if (epPairedDownlinkMHz != null) 28.0 else 32.0
        val mobileBurst = epMobileUplink && epHits >= 2 && epPeakAbove >= mobileMinAbove && epPeakExcess >= EXCESS_DB
        val strongBriefClose = epHits >= 2 && epPeakAbove >= 38.0 && epPeakExcess >= 22.0
        if (epBursts < 2 && !(epHits >= 2 && epLast - epFirst >= 0.5) && !strongBriefClose && !mobileBurst) return emptyList()

        val loudThresh = when {
            epMobileUplink && epPairedDownlinkMHz != null -> 36.0
            epMobileUplink -> 40.0
            else -> 45.0
        }
        val tier = if (epPeakAbove >= loudThresh) Tier.LOUD else Tier.NOTIFY
        val mhz = lastFreq / 1e6
        val uplinkNote = when {
            epMobileUplink && epPairedDownlinkMHz != null ->
                " Mobile/handheld uplink sub-band (ACMA RALI MS22) paired with active repeater downlink at ${"%.3f".format(epPairedDownlinkMHz)} MHz — strongly indicates a nearby vehicle or handheld radio."
            epMobileUplink ->
                " Mobile/handheld uplink sub-band (ACMA RALI MS22) — vehicle or officer handheld transmitting, not a fixed tower."
            else -> ""
        }
        val f0 = Finding(
            key = key, kind = kind,
            title = (if (epMobileUplink) "Nearby mobile/handheld gov radio" else "$what transmitting ${proximity(epPeakAbove).substringBefore(" (")}"),
            detail = (if (note.isNotEmpty()) "$note " else "") + "Transmissions at ${"%.3f".format(mhz)} MHz ($band), " +
                "${"%.0f".format(lastAbove)} dB above the noise floor — ${proximity(lastAbove)}. " +
                "${maxOf(1, epBursts)} key-up(s) on ${channels.size} channel(s) since ${"%.0f".format(now - epFirst)} s ago.$uplinkNote" +
                (if (channels.size >= 2) " Changing channels between calls is typical of trunked (P25) radio." else ""),
            tier = tier, confidence = if (tier == Tier.LOUD) 0.85 else 0.65, freqMHz = mhz, strengthDb = lastAbove, t = now,
            fingerprintId = kind,
            protocol = when {
                epMobileUplink && epPairedDownlinkMHz != null -> "QLD GWN / P25 Mobile Uplink (paired duplex)"
                epMobileUplink -> "P25 / LMR Mobile Uplink (RALI MS22)"
                channels.size >= 2 && kind == "gov_radio" -> "Trunked two-way radio (likely P25)"
                else -> "Two-way radio"
            },
            threatFactors = mutableListOf(
                "+${"%.0f".format(epPeakAbove)} dB above the noise floor (close)",
                "+Not present when this spot was learned",
            ).apply {
                if (epMobileUplink) add("+ACMA RALI MS22 mobile uplink sub-band (vehicle/handheld TX, not fixed tower)")
                if (epPairedDownlinkMHz != null) add("+Paired GWN repeater downlink active at ${"%.3f".format(epPairedDownlinkMHz)} MHz")
                if (epBursts >= 2) add("+Push-to-talk pattern ($epBursts key-ups)")
                if (channels.size >= 2) add("+Hops channels between calls (trunked)")
            },
        )
        return listOf(f0)
    }
}

/** Police / public-safety equipment recognised from Bluetooth or Wi-Fi identity (phone radios). */
object PublicSafetyIds {
    /** Bluetooth SIG company identifiers. */
    const val CID_AXON = 0x034D          // "TASER International" = Axon (body cameras, Tasers)
    const val CID_MOTOROLA_SOLUTIONS = 0x04EC

    val axonOuis = setOf("00:25:DF")
    val motorolaSolutionsOuis = setOf("00:04:7D", "00:18:85", "00:1F:92", "4C:CC:34", "10:74:6F", "9C:86:2B", "B8:E2:8C")

    /** "police" (Axon gear is used by Australian police) or "public_safety" (Motorola Solutions: police/fire/ambulance radios) or null. */
    fun classify(mac: String?, companyIds: Collection<Int>, name: String?): String? {
        val oui = mac?.uppercase()?.take(8)
        val n = name?.lowercase().orEmpty()
        if (oui in axonOuis || CID_AXON in companyIds || n.startsWith("axon") || "taser" in n) return "police"
        if (oui in motorolaSolutionsOuis || CID_MOTOROLA_SOLUTIONS in companyIds || n.startsWith("apx") || n.startsWith("moto si")) return "public_safety"
        return null
    }

    fun label(kind: String) = when (kind) {
        "police" -> "Police equipment (Axon body camera / Taser)"
        else -> "Public-safety radio or body camera (Motorola Solutions)"
    }
}

internal fun approx(a: Double, b: Double, tol: Double) = abs(a - b) <= tol
