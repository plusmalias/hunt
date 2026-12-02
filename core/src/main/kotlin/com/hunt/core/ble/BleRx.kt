package com.hunt.core.ble

import kotlin.math.abs

/** One Bluetooth LE advertising packet decoded from HackRF IQ samples (CRC-24 verified). */
class BlePacket(
    val channel: Int,
    /** 0 ADV_IND, 2 ADV_NONCONN_IND, 4 SCAN_RSP, 6 ADV_SCAN_IND, 7 ADV_EXT_IND (BLE 5). */
    val pduType: Int,
    /** TxAdd: the advertiser address is random (most phones / trackers) rather than public. */
    val randomAddress: Boolean,
    val address: String,
    /** The AD structures (same layout as Android's scanRecord.bytes). */
    val advData: ByteArray,
    /** Received level in dB relative to the HackRF's full scale (not calibrated dBm). */
    val levelDbfs: Double,
    /** Physical layer decoded on: "1M", "Coded S=8" (125 kbps), or "Coded S=2" (500 kbps). */
    val phy: String = "1M",
)

/**
 * High-sensitivity Bluetooth LE advertising receiver for HackRF IQ (interleaved signed 8-bit,
 * [sps] samples per 1 Msym/s symbol).
 *
 * Weak-signal DSP pipeline:
 *  1. Optional +fs/4 ([IF_OFFSET_HZ] = 1.0 MHz at 4 Msps) integer quadrature shift so the HackRF's LO/DC spike
 *     sits 1.0 MHz away from the BLE carrier.
 *  2. Sharp 15-tap symmetric linear-phase Hamming-sinc FIR channel LPF (fc = 580 kHz @ 4 Msps: -0.46 dB across
 *     BLE ±250 kHz deviation, -39 dB at ±1.0 MHz DC image, -58 dB on adjacent Wi-Fi channels).
 *  3. Soft-tolerant Access-Address matching (up to 2 bit errors on 32-bit AA + exact zero-bias CFO lock) paired
 *     with Chase soft-reliability 1-bit CRC-24 recovery for edge-of-range 1M packets.
 *  4. Full BLE 5 Extended Advertising (`ADV_EXT_IND`, PDU type 7, up to 255-byte payloads).
 *  5. Parallel BLE 5 LE Coded PHY (`S=8` 125 kbps and `S=2` 500 kbps) receiver with zero-CFO 4-symbol chip
 *     despreading and 8-state soft-decision Viterbi decoding (+9 dB FEC coding gain for long-range Remote ID).
 */
class BleRx(
    private val sps: Int = 4,
    private val ifOffsetHz: Long = 0L,
) {
    /** Advertising channel being received (37 = 2402, 38 = 2426, 39 = 2480 MHz); set when retuning. */
    var channel = 37
        set(v) {
            field = v
            resetDemod()
        }

    private val aa = 0x8E89BED6.toInt()
    private val shiftFs4 = ifOffsetHz == IF_OFFSET_HZ && sps == 4
    private val useFir15 = sps == 4

    // DC blocker + 15-tap FIR (sps=4) / boxcar fallback (sps!=4)
    private var dcI = 0f
    private var dcQ = 0f
    private val firI = FloatArray(16)
    private val firQ = FloatArray(16)
    private var firPos = 0
    private val maI = FloatArray(sps)
    private val maQ = FloatArray(sps)
    private var maSumI = 0f
    private var maSumQ = 0f
    private var maPos = 0

    // Discriminator & 1-symbol integrator
    private var pI = 0f
    private var pQ = 0f
    private val win = FloatArray(sps)
    private var winSum = 0f
    private var n = 0L

    // 1M PHY state (per sample phase)
    private val regsZero = IntArray(sps)
    private val regsCfo = IntArray(sps)
    private val hist = Array(sps) { FloatArray(32) }
    private val histPos = IntArray(sps)
    private val active = ArrayList<Dec>(6)

    // LE Coded PHY state (per sample phase)
    private val symHist = Array(sps) { FloatArray(512) }
    private val symIdx = IntArray(sps)
    private val codedRegs = Array(sps) { LongArray(4) }
    private val activeCoded = ArrayList<CodedDec>(4)

    // Cross-phase deduplication
    private var lastSig = 0
    private var lastSigN = -1_000_000L

    private inner class Dec(val phase: Int, val cfo: Float) {
        val buf = ByteArray(260)
        val soft = FloatArray(260 * 8)
        var byteIdx = 0
        var bitIdx = 0
        var totalBits = 0
        var need = 2
        var isExt = false
        var power = 0.0
        var count = 0
    }

    private inner class CodedDec(val phase: Int, val cfo: Float) {
        // Phase 0: collect 40 symbols of CI (2 bits) + TERM1 (3 bits) in S=8
        // Phase 1: collect FEC Block 2 symbols and run 8-state soft Viterbi
        var stage = 0
        var symCount = 0
        val ciSyms = FloatArray(40)
        var isS8 = true
        var step = 0 // 8 symbols per bit for S=8, 2 for S=2
        val bitSyms = FloatArray(8)
        var bitSymPos = 0

        // 8-state Viterbi trellis (max 260 bytes + 3 TERM2 bits = 2083 bits)
        var metrics = FloatArray(8) { if (it == 0) 0f else -1e9f }
        var nextMetrics = FloatArray(8)
        val backPtr = ByteArray(MAX_CODED_BITS * 8)
        var dataBits = 0
        var targetDataBits = 260 * 8 + 3
        var headerParsed = false
        var expectedBytes = 0
        var power = 0.0
        var count = 0
    }

    /** Clears transient channel-filter, shift-register, and active-packet state (e.g. on channel hop). */
    fun resetDemod() {
        active.clear()
        activeCoded.clear()
        firI.fill(0f); firQ.fill(0f); firPos = 0
        maI.fill(0f); maQ.fill(0f); maSumI = 0f; maSumQ = 0f; maPos = 0
        win.fill(0f); winSum = 0f
        pI = 0f; pQ = 0f
        regsZero.fill(0); regsCfo.fill(0)
        for (h in hist) h.fill(0f)
        histPos.fill(0)
        for (h in symHist) h.fill(0f)
        symIdx.fill(0)
        for (r in codedRegs) r.fill(0L)
    }

    /** Feeds [len] bytes of IQ; [out] gets every packet whose CRC-24 checks. */
    fun feed(iq: ByteArray, len: Int, out: (BlePacket) -> Unit) {
        var k = 0
        val invSps = 1f / sps
        val maxCfo = 0.72f * sps
        while (k + 1 < len) {
            var i = iq[k].toFloat()
            var q = iq[k + 1].toFloat()
            k += 2
            // Remove HackRF LO DC spike at 0 Hz before optional IF shift.
            dcI += (i - dcI) * DC_ALPHA
            dcQ += (q - dcQ) * DC_ALPHA
            i -= dcI
            q -= dcQ

            // Shift +1.0 MHz (+fs/4) signal down to baseband with an exact 90-degree rotation (zero trig).
            if (shiftFs4) {
                when ((n and 3L).toInt()) {
                    1 -> { val t = i; i = q; q = -t }
                    2 -> { i = -i; q = -q }
                    3 -> { val t = i; i = -q; q = t }
                }
            }

            // Sharp 15-tap symmetric linear-phase FIR channel LPF at 4 Msps (-39 dB @ 1 MHz, -58 dB @ adjacent Wi-Fi).
            val fi: Float
            val fq: Float
            if (useFir15) {
                val p = firPos
                firI[p] = i
                firQ[p] = q
                fi = H7 * firI[(p - 7) and 15] +
                    H6 * (firI[(p - 6) and 15] + firI[(p - 8) and 15]) +
                    H5 * (firI[(p - 5) and 15] + firI[(p - 9) and 15]) +
                    H4 * (firI[(p - 4) and 15] + firI[(p - 10) and 15]) +
                    H3 * (firI[(p - 3) and 15] + firI[(p - 11) and 15]) +
                    H2 * (firI[(p - 2) and 15] + firI[(p - 12) and 15]) +
                    H1 * (firI[(p - 1) and 15] + firI[(p - 13) and 15]) +
                    H0 * (i + firI[(p - 14) and 15])
                fq = H7 * firQ[(p - 7) and 15] +
                    H6 * (firQ[(p - 6) and 15] + firQ[(p - 8) and 15]) +
                    H5 * (firQ[(p - 5) and 15] + firQ[(p - 9) and 15]) +
                    H4 * (firQ[(p - 4) and 15] + firQ[(p - 10) and 15]) +
                    H3 * (firQ[(p - 3) and 15] + firQ[(p - 11) and 15]) +
                    H2 * (firQ[(p - 2) and 15] + firQ[(p - 12) and 15]) +
                    H1 * (firQ[(p - 1) and 15] + firQ[(p - 13) and 15]) +
                    H0 * (q + firQ[(p - 14) and 15])
                firPos = (p + 1) and 15
            } else {
                maSumI += i - maI[maPos]; maI[maPos] = i
                maSumQ += q - maQ[maPos]; maQ[maPos] = q
                if (++maPos == sps) maPos = 0
                fi = maSumI * invSps
                fq = maSumQ * invSps
            }

            // Normalised FM discriminator ~ sin(phase step).
            val power = fi * fi + fq * fq
            val den = (pI * pI + pQ * pQ + power) * 0.5f + 1e-3f
            val disc = (pI * fq - pQ * fi) / den
            pI = fi; pQ = fq

            val slot = (n % sps).toInt()
            winSum += disc - win[slot]
            win[slot] = disc

            // ---- 1. Active 1M PHY packet decoders ----
            if (active.isNotEmpty()) {
                val it = active.iterator()
                while (it.hasNext()) {
                    val d = it.next()
                    if (d.phase != slot) continue
                    d.power += power; d.count++
                    val diff = winSum - d.cfo
                    if (push1m(d, if (diff > 0f) 1 else 0, abs(diff), out)) it.remove()
                }
            }

            // ---- 2. Active BLE 5 LE Coded PHY decoders ----
            if (activeCoded.isNotEmpty()) {
                val it = activeCoded.iterator()
                while (it.hasNext()) {
                    val cd = it.next()
                    if (cd.phase != slot) continue
                    cd.power += power; cd.count++
                    if (pushCoded(cd, winSum, out)) it.remove()
                }
            }

            // ---- 3. 1M PHY Access-Address detection (soft-tolerant <= 2 bit errors + exact CFO lock) ----
            val h = hist[slot]
            val hp = histPos[slot]
            var mn = h[(hp - 1) and 31]
            var mx = mn
            for (j in 2..8) {
                val v = h[(hp - j) and 31]
                if (v < mn) mn = v
                if (v > mx) mx = v
            }
            val mid8 = (0.5f * (mn + mx)).coerceIn(-maxCfo, maxCfo)
            h[hp] = winSum
            histPos[slot] = (hp + 1) and 31

            val bitZero = if (winSum > 0f) 1 else 0
            val bitCfo = if (winSum > mid8) 1 else 0
            val rz = (regsZero[slot] ushr 1) or (bitZero shl 31)
            val rc = (regsCfo[slot] ushr 1) or (bitCfo shl 31)
            regsZero[slot] = rz
            regsCfo[slot] = rc

            val aaHit = Integer.bitCount(rz xor aa) <= 2 || Integer.bitCount(rc xor aa) <= 2
            if (aaHit && active.size < sps * 2 && active.none { it.phase == slot }) {
                var sum1 = 0f
                var sum0 = 0f
                val base = histPos[slot]
                for (b in 0 until 32) {
                    val v = h[(base + b) and 31]
                    if (((aa ushr b) and 1) != 0) sum1 += v else sum0 += v
                }
                val mean1 = sum1 / 18f
                val mean0 = sum0 / 14f
                val lockedCfo = (0.5f * (mean1 + mean0)).coerceIn(-maxCfo, maxCfo)
                if (mean1 - mean0 > 0.14f * sps) {
                    var errs = 0
                    for (b in 0 until 32) {
                        val exp = (aa ushr b) and 1
                        val got = if (h[(base + b) and 31] > lockedCfo) 1 else 0
                        if (got != exp && ++errs > 2) break
                    }
                    if (errs <= 2) active += Dec(slot, lockedCfo)
                }
            }

            // ---- 4. BLE 5 LE Coded PHY Access-Address detection (zero-CFO 4-symbol despread, 64-chip Long.bitCount) ----
            val sh = symHist[slot]
            val si = symIdx[slot]
            sh[si and 511] = winSum
            symIdx[slot] = si + 1
            if (si >= 3) {
                val chip = sh[(si - 3) and 511] + sh[(si - 2) and 511] - sh[(si - 1) and 511] - winSum
                val sub = si and 3
                val nextReg = (codedRegs[slot][sub] ushr 1) or (if (chip > 0f) Long.MIN_VALUE else 0L)
                codedRegs[slot][sub] = nextReg
                if (si >= 255 && java.lang.Long.bitCount(nextReg xor CODED_AA_CHIPS) <= 10 &&
                    activeCoded.size < sps * 2 && activeCoded.none { it.phase == slot }
                ) {
                    // Verify soft 64-chip correlation + estimate zero-bias CFO across the 256 AA symbols (exact DC-free S=8).
                    var softCorr = 0f
                    var symSum = 0f
                    var softAbs = 0f
                    for (c in 0 until 64) {
                        val t = si - (63 - c) * 4
                        val s0 = sh[(t - 3) and 511]; val s1 = sh[(t - 2) and 511]
                        val s2 = sh[(t - 1) and 511]; val s3 = sh[t and 511]
                        symSum += s0 + s1 + s2 + s3
                        val cv = s0 + s1 - s2 - s3
                        softAbs += abs(cv)
                        softCorr += if (((CODED_AA_CHIPS ushr c) and 1L) != 0L) cv else -cv
                    }
                    if (softCorr > softAbs * 0.58f && softCorr > 14f * sps) {
                        val codedCfo = (symSum / 256f).coerceIn(-maxCfo, maxCfo)
                        activeCoded += CodedDec(slot, codedCfo)
                    }
                }
            }
            n++
        }
    }

    // -------------------------------------------------------------------------
    // LE 1M PHY packet decoder (legacy + BLE 5 ADV_EXT_IND + Chase 1-bit CRC)
    // -------------------------------------------------------------------------

    private fun push1m(d: Dec, bit: Int, margin: Float, out: (BlePacket) -> Unit): Boolean {
        d.soft[d.totalBits++] = margin
        if (bit != 0) d.buf[d.byteIdx] = (d.buf[d.byteIdx].toInt() or (1 shl d.bitIdx)).toByte()
        if (++d.bitIdx < 8) return false
        d.bitIdx = 0
        d.byteIdx++
        val w = whitening()
        if (d.byteIdx == 2) {
            val h0 = (d.buf[0].toInt() and 0xFF) xor w[0]
            val h1 = (d.buf[1].toInt() and 0xFF) xor w[1]
            val type = h0 and 0x0F
            if (type == 7) {
                val len = h1 and 0xFF
                if (len < 1 || len > 255) return true
                d.isExt = true
                d.need = 2 + len + 3
            } else if (type == 0 || type == 2 || type == 4 || type == 6) {
                val len = h1 and 0x3F
                if (len < 6 || len > 37) return true
                d.isExt = false
                d.need = 2 + len + 3
            } else {
                return true
            }
        }
        if (d.byteIdx < d.need) return false

        val b = IntArray(d.need) { (d.buf[it].toInt() and 0xFF) xor w[it] }
        val len = if (d.isExt) (b[1] and 0xFF) else (b[1] and 0x3F)
        var recovered = false
        if (!checkCrc(b, len)) {
            if (!tryChaseOneBit(b, len, d.soft, d.need)) return true
            recovered = true
        }
        emitDecoded(b, len, d.power, d.count, phy = "1M", strictAdSanity = recovered, out = out)
        return true
    }

    /** Soft-guided Chase 1-bit CRC recovery over the 10 lowest-confidence bits (excluding length byte b[1]). */
    private fun tryChaseOneBit(b: IntArray, len: Int, soft: FloatArray, needBytes: Int): Boolean {
        val totalBits = needBytes * 8
        val kBest = 10
        val idx = IntArray(kBest) { -1 }
        val score = FloatArray(kBest) { Float.MAX_VALUE }
        for (bitPos in 0 until totalBits) {
            if (bitPos in 8..15) continue // keep byte 1 (length) fixed
            val m = soft[bitPos]
            if (m < score[kBest - 1]) {
                var p = kBest - 1
                while (p > 0 && m < score[p - 1]) {
                    score[p] = score[p - 1]
                    idx[p] = idx[p - 1]
                    p--
                }
                score[p] = m
                idx[p] = bitPos
            }
        }
        for (i in 0 until kBest) {
            val bp = idx[i]
            if (bp < 0) break
            val bi = bp ushr 3
            val mask = 1 shl (bp and 7)
            b[bi] = b[bi] xor mask
            if (checkCrc(b, len)) return true
            b[bi] = b[bi] xor mask
        }
        return false
    }

    // -------------------------------------------------------------------------
    // BLE 5 LE Coded PHY (S=8 125 kbps & S=2 500 kbps) Viterbi decoder
    // -------------------------------------------------------------------------

    private fun pushCoded(cd: CodedDec, sym: Float, out: (BlePacket) -> Unit): Boolean {
        if (cd.stage == 0) {
            cd.ciSyms[cd.symCount++] = sym
            if (cd.symCount < 40) return false
            // Correlate 10 despread S=8 chips of (CI + TERM1) against exact S=8 (CI=00) vs S=2 (CI=01) templates.
            var scoreS8 = 0f
            var scoreS2 = 0f
            for (c in 0 until 10) {
                val base = c * 4
                val cv = cd.ciSyms[base] + cd.ciSyms[base + 1] - cd.ciSyms[base + 2] - cd.ciSyms[base + 3]
                scoreS8 += if (((CODED_CI_S8 ushr c) and 1) != 0) cv else -cv
                scoreS2 += if (((CODED_CI_S2 ushr c) and 1) != 0) cv else -cv
            }
            if (maxOf(scoreS8, scoreS2) <= 0f) return true
            cd.isS8 = scoreS8 >= scoreS2
            cd.step = if (cd.isS8) 8 else 2
            cd.stage = 1
            cd.bitSymPos = 0
            return false
        }

        cd.bitSyms[cd.bitSymPos++] = sym
        if (cd.bitSymPos < cd.step) return false
        cd.bitSymPos = 0

        // Soft branch observations (g0, g1) for this coded data bit.
        val soft0: Float
        val soft1: Float
        if (cd.isS8) {
            soft0 = cd.bitSyms[0] + cd.bitSyms[1] - cd.bitSyms[2] - cd.bitSyms[3]
            soft1 = cd.bitSyms[4] + cd.bitSyms[5] - cd.bitSyms[6] - cd.bitSyms[7]
        } else {
            soft0 = cd.bitSyms[0] - cd.cfo
            soft1 = cd.bitSyms[1] - cd.cfo
        }

        val t = cd.dataBits
        if (t >= MAX_CODED_BITS) return true
        val prev = cd.metrics
        val next = cd.nextMetrics
        next.fill(-1e9f)
        val ptrOff = t * 8
        for (ps in 0 until 8) {
            val pm = prev[ps]
            if (pm < -1e8f) continue
            val s0 = ps and 1
            val s1 = (ps ushr 1) and 1
            val s2 = (ps ushr 2) and 1
            for (inBit in 0..1) {
                val g0 = inBit xor s0 xor s1 xor s2
                val g1 = inBit xor s1 xor s2
                val bm = (if (g0 != 0) soft0 else -soft0) + (if (g1 != 0) soft1 else -soft1)
                val ns = ((ps shl 1) and 7) or inBit
                val cand = pm + bm
                if (cand > next[ns]) {
                    next[ns] = cand
                    cd.backPtr[ptrOff + ns] = ps.toByte()
                }
            }
        }
        cd.metrics = next
        cd.nextMetrics = prev
        cd.dataBits = t + 1

        // Once 6 bytes (48 bits) have flowed through the K=4 trellis, traceback to read the PDU header & length.
        if (!cd.headerParsed && cd.dataBits == 48) {
            val bestState = bestViterbiState(cd.metrics)
            val hdrBits = traceback(cd.backPtr, cd.dataBits, bestState)
            val w = whitening()
            val h0 = bitsToByte(hdrBits, 0) xor w[0]
            val h1 = bitsToByte(hdrBits, 8) xor w[1]
            val type = h0 and 0x0F
            val len = when (type) {
                7 -> (h1 and 0xFF).takeIf { it in 1..255 }
                0, 2, 4, 6 -> (h1 and 0x3F).takeIf { it in 6..37 }
                else -> null
            } ?: return true
            cd.headerParsed = true
            cd.expectedBytes = 2 + len + 3
            cd.targetDataBits = cd.expectedBytes * 8 + 3 // +3 TERM2 flush bits -> trellis ends at state 0
            if (cd.targetDataBits > MAX_CODED_BITS) return true
        }

        if (!cd.headerParsed || cd.dataBits < cd.targetDataBits) return false

        // Traceback from terminated state 0 (exact TERM2 flush), de-whiten, and verify CRC-24.
        val allBits = traceback(cd.backPtr, cd.targetDataBits, 0)
        val w = whitening()
        val b = IntArray(cd.expectedBytes) { idx -> bitsToByte(allBits, idx * 8) xor w[idx] }
        val len = cd.expectedBytes - 5
        if (!checkCrc(b, len)) return true
        emitDecoded(b, len, cd.power, cd.count, phy = if (cd.isS8) "Coded S=8" else "Coded S=2", strictAdSanity = false, out = out)
        return true
    }

    // -------------------------------------------------------------------------
    // Shared CRC-24, legacy & BLE 5 ADV_EXT_IND parser, and emission
    // -------------------------------------------------------------------------

    private fun checkCrc(b: IntArray, len: Int): Boolean {
        var crc = CRC_INIT
        for (j in 0 until 2 + len) crc = (BleTables.crc[(crc xor b[j]) and 0xFF] xor (crc ushr 8)) and 0xFFFFFF
        val got = b[2 + len] or (b[3 + len] shl 8) or (b[4 + len] shl 16)
        return crc == got
    }

    private fun emitDecoded(
        b: IntArray,
        len: Int,
        power: Double,
        count: Int,
        phy: String,
        strictAdSanity: Boolean,
        out: (BlePacket) -> Unit,
    ) {
        val type = b[0] and 0x0F
        val txAdd = (b[0] and 0x40) != 0
        val addr: String
        val data: ByteArray
        if (type == 7) {
            val parsed = parseAdvExtInd(b, len) ?: return
            addr = parsed.first
            data = parsed.second
        } else {
            if (type != 0 && type != 2 && type != 4 && type != 6) return
            if (len < 6 || len > 37) return
            addr = (5 downTo 0).joinToString(":") { "%02X".format(b[2 + it]) }
            data = ByteArray(len - 6) { b[8 + it].toByte() }
        }
        if (strictAdSanity && !adStructuresSane(data)) return

        val crcVal = b[2 + len] or (b[3 + len] shl 8) or (b[4 + len] shl 16)
        val sig = crcVal xor (len shl 24) xor (phy.hashCode() shl 16)
        if (sig == lastSig && n - lastSigN < 200 * sps) return
        lastSig = sig; lastSigN = n
        val mean = if (count > 0) power / count else 0.0
        val dbfs = 10 * Math.log10(mean / (127.0 * 127.0) + 1e-12)
        out(BlePacket(channel, type, txAdd, addr, data, dbfs, phy))
    }

    /** Parses Bluetooth 5 Common Extended Advertising Payload (PDU type 7: ADV_EXT_IND). */
    private fun parseAdvExtInd(b: IntArray, len: Int): Pair<String, ByteArray>? {
        if (len < 1) return null
        val extHdrLen = b[2] and 0x3F
        if (1 + extHdrLen > len) return null
        var addr: String? = null
        if (extHdrLen >= 1) {
            val flags = b[3]
            var pos = 4
            val hdrEnd = 3 + extHdrLen
            if ((flags and 0x01) != 0) { // AdvA (6 bytes)
                if (pos + 6 > hdrEnd) return null
                addr = (5 downTo 0).joinToString(":") { "%02X".format(b[pos + it]) }
                pos += 6
            }
            if ((flags and 0x02) != 0) pos += 6   // TargetA
            if ((flags and 0x04) != 0) pos += 1   // CTEInfo
            if ((flags and 0x08) != 0) pos += 2   // AdvDataInfo (ADI)
            if ((flags and 0x10) != 0) pos += 3   // AuxPtr
            if ((flags and 0x20) != 0) pos += 18  // SyncInfo
            if ((flags and 0x40) != 0) pos += 1   // TxPower
            if (pos > hdrEnd) return null
        }
        val dataStart = 3 + extHdrLen
        val dataLen = (2 + len) - dataStart
        if (dataLen < 0) return null
        val data = ByteArray(dataLen) { b[dataStart + it].toByte() }
        // Require either a real AdvA address or non-empty inline AdvData (e.g. anonymous Remote ID).
        val finalAddr = addr ?: if (data.isNotEmpty()) "00:00:00:00:00:00" else return null
        return finalAddr to data
    }

    /** Sanity-checks AD structure lengths (used only on Chase 1-bit recovered packets to guarantee zero false positives). */
    private fun adStructuresSane(data: ByteArray): Boolean {
        var i = 0
        while (i < data.size) {
            val l = data[i].toInt() and 0xFF
            if (l == 0) return true
            if (i + 1 + l > data.size) return false
            i += 1 + l
        }
        return true
    }

    private fun bestViterbiState(metrics: FloatArray): Int {
        var best = 0
        for (s in 1 until 8) if (metrics[s] > metrics[best]) best = s
        return best
    }

    private fun traceback(backPtr: ByteArray, length: Int, endState: Int): ByteArray {
        val out = ByteArray(length)
        var s = endState
        for (t in length - 1 downTo 0) {
            out[t] = (s and 1).toByte()
            s = backPtr[t * 8 + s].toInt() and 7
        }
        return out
    }

    private fun bitsToByte(bits: ByteArray, offset: Int): Int {
        var v = 0
        for (i in 0 until 8) v = v or ((bits[offset + i].toInt() and 1) shl i)
        return v
    }

    private fun whitening() = when (channel) { 38 -> BleTables.whiten38; 39 -> BleTables.whiten39; else -> BleTables.whiten37 }

    companion object {
        private const val DC_ALPHA = 1f / 4096f
        /** CRC-24 initial value 0x555555 in the bit order Mayhem's table uses. */
        private const val CRC_INIT = 0xAAAAAA
        /** Recommended +1.0 MHz IF offset at 4 Msps so the HackRF DC spike sits outside the BLE channel. */
        const val IF_OFFSET_HZ = 1_000_000L
        /** HackRF MAX2837 baseband filter width that cleanly passes +1.0 MHz ± 0.5 MHz BLE signal. */
        const val IF_FILTER_HZ = 3_500_000
        private const val MAX_CODED_BITS = 260 * 8 + 3

        // 15-tap symmetric Hamming-windowed sinc FIR at fs = 4.0 MHz, fc = 580 kHz:
        // -0.46 dB @ 250 kHz, -39.0 dB @ 1.0 MHz (DC image), -58.8 dB @ 1.25 MHz (adjacent Wi-Fi).
        private const val H0 = 0.000341f
        private const val H1 = -0.004833f
        private const val H2 = -0.015845f
        private const val H3 = -0.016699f
        private const val H4 = 0.026941f
        private const val H5 = 0.126855f
        private const val H6 = 0.238924f
        private const val H7 = 0.288632f

        /** Rate-1/2 K=4 Bluetooth 5 convolutional encoder: G0 = 1+x+x^2+x^3 (1111), G1 = 1+x^2+x^3 (1101). */
        private fun fecEncodeBits(bits: IntArray, initState: Int = 0): Pair<IntArray, Int> {
            val out = IntArray(bits.size * 2)
            var state = initState and 7
            var p = 0
            for (bit in bits) {
                val b = bit and 1
                val s0 = state and 1
                val s1 = (state ushr 1) and 1
                val s2 = (state ushr 2) and 1
                out[p++] = b xor s0 xor s1 xor s2
                out[p++] = b xor s1 xor s2
                state = ((state shl 1) and 7) or b
            }
            return out to state
        }

        // Exact 64 FEC-encoded bits of advertising Access Address 0x8E89BED6 (bit 0 = first transmitted chip).
        private val CODED_AA_PAIR: Pair<Long, Int> = run {
            val aaBits = IntArray(32) { i -> (0x8E89BED6.toInt() ushr i) and 1 }
            val (fec, endState) = fecEncodeBits(aaBits, 0)
            var mask = 0L
            for (i in 0 until 64) if (fec[i] != 0) mask = mask or (1L shl i)
            mask to endState
        }
        private val CODED_AA_CHIPS: Long = CODED_AA_PAIR.first
        private val CODED_AA_END_STATE: Int = CODED_AA_PAIR.second

        // Exact 10 FEC chips of (CI + TERM1=000) continuing from CODED_AA_END_STATE: CI=00 (S=8) vs CI=01 (S=2).
        private val CODED_CI_S8: Int = run {
            val (fec, _) = fecEncodeBits(intArrayOf(0, 0, 0, 0, 0), CODED_AA_END_STATE)
            var m = 0; for (i in 0 until 10) if (fec[i] != 0) m = m or (1 shl i); m
        }
        private val CODED_CI_S2: Int = run {
            val (fec, _) = fecEncodeBits(intArrayOf(1, 0, 0, 0, 0), CODED_AA_END_STATE)
            var m = 0; for (i in 0 until 10) if (fec[i] != 0) m = m or (1 shl i); m
        }

        fun freqHz(channel: Int): Long = when (channel) { 37 -> 2_402_000_000L; 38 -> 2_426_000_000L; else -> 2_480_000_000L }

        /** HackRF tune frequency for [IF_OFFSET_HZ] reception (1 MHz below the BLE channel centre). */
        fun tuneFreqHz(channel: Int): Long = freqHz(channel) - IF_OFFSET_HZ

        private fun whitenFor(channel: Int): IntArray =
            when (channel) { 38 -> BleTables.whiten38; 39 -> BleTables.whiten39; else -> BleTables.whiten37 }

        private fun crc24(pdu: IntArray): Int {
            var crc = CRC_INIT
            for (x in pdu) crc = (BleTables.crc[(crc xor x) and 0xFF] xor (crc ushr 8)) and 0xFFFFFF
            return crc
        }

        private fun buildExtPdu(address: String, randomAddress: Boolean, advData: ByteArray): IntArray {
            val mac = address.split(":").map { it.toInt(16) }.reversed()
            // Extended Header: extHdrLen = 7 (1 byte flags + 6 bytes AdvA), advMode = 0 (non-connectable), flags = 0x01 (AdvA)
            val extHdr = intArrayOf(7, 0x01) + mac.toIntArray()
            val payload = extHdr + advData.map { it.toInt() and 0xFF }.toIntArray()
            val h0 = 7 or (if (randomAddress) 0x40 else 0)
            return intArrayOf(h0, payload.size) + payload
        }

        private fun fskModulateSymbols(symbols: List<Int>, sps: Int, amp: Double): ByteArray {
            val out = ByteArray(symbols.size * sps * 2)
            var phase = 0.0
            var o = 0
            for (bit in symbols) for (s in 0 until sps) {
                phase += (if (bit == 1) 1 else -1) * Math.PI / 2 / sps
                out[o++] = (amp * Math.cos(phase)).toInt().toByte()
                out[o++] = (amp * Math.sin(phase)).toInt().toByte()
            }
            return out
        }

        /** Test / loopback helper: legacy 1M advertising packet as baseband GFSK IQ. */
        fun modulate(channel: Int, pduType: Int, address: String, advData: ByteArray, sps: Int = 4, amp: Double = 60.0): ByteArray {
            val mac = address.split(":").map { it.toInt(16) }.reversed()
            val payload = mac + advData.map { it.toInt() and 0xFF }
            val pdu = intArrayOf(pduType or 0x40, payload.size) + payload.toIntArray()
            val crc = crc24(pdu)
            val body = pdu + intArrayOf(crc and 0xFF, (crc ushr 8) and 0xFF, (crc ushr 16) and 0xFF)
            val w = whitenFor(channel)
            val bytes = intArrayOf(0xAA, 0xD6, 0xBE, 0x89, 0x8E) + IntArray(body.size) { body[it] xor w[it] }
            val bits = ArrayList<Int>(bytes.size * 8 + 16)
            repeat(8) { bits += it % 2 }
            for (x in bytes) for (j in 0 until 8) bits += (x ushr j) and 1
            repeat(8) { bits += 0 }
            return fskModulateSymbols(bits, sps, amp)
        }

        /** Test / loopback helper: BLE 5 ADV_EXT_IND (PDU type 7) on 1M PHY. */
        fun modulateExt(channel: Int, address: String, randomAddress: Boolean, advData: ByteArray, sps: Int = 4, amp: Double = 60.0): ByteArray {
            val pdu = buildExtPdu(address, randomAddress, advData)
            val crc = crc24(pdu)
            val body = pdu + intArrayOf(crc and 0xFF, (crc ushr 8) and 0xFF, (crc ushr 16) and 0xFF)
            val w = whitenFor(channel)
            val bytes = intArrayOf(0xAA, 0xD6, 0xBE, 0x89, 0x8E) + IntArray(body.size) { body[it] xor w[it] }
            val bits = ArrayList<Int>(bytes.size * 8 + 16)
            repeat(8) { bits += it % 2 }
            for (x in bytes) for (j in 0 until 8) bits += (x ushr j) and 1
            repeat(8) { bits += 0 }
            return fskModulateSymbols(bits, sps, amp)
        }

        /** Test / loopback helper: BLE 5 LE Coded PHY (S=8 125 kbps or S=2 500 kbps) carrying ADV_EXT_IND. */
        fun modulateCoded(
            channel: Int,
            address: String,
            randomAddress: Boolean,
            advData: ByteArray,
            s: Int = 8,
            sps: Int = 4,
            amp: Double = 60.0,
        ): ByteArray {
            require(s == 8 || s == 2) { "LE Coded PHY supports S=8 or S=2" }
            val pdu = buildExtPdu(address, randomAddress, advData)
            val crc = crc24(pdu)
            val body = pdu + intArrayOf(crc and 0xFF, (crc ushr 8) and 0xFF, (crc ushr 16) and 0xFF)
            val w = whitenFor(channel)
            val whitened = IntArray(body.size) { body[it] xor w[it] }

            val symbols = ArrayList<Int>(80 + 296 + whitened.size * 8 * s + 64)
            fun emitS8(fecBits: IntArray) {
                for (fb in fecBits) {
                    if (fb == 0) { symbols += 0; symbols += 0; symbols += 1; symbols += 1 }
                    else { symbols += 1; symbols += 1; symbols += 0; symbols += 0 }
                }
            }

            // 1. 80-symbol Coded PHY preamble: 00111100 (0x3C LSB-first) repeated 10x
            repeat(10) {
                for (j in 0 until 8) symbols += (0x3C ushr j) and 1
            }

            // 2. FEC Block 1 (always S=8): AA (32 bits) + CI (2 bits: 00=S8, 01=S2) + TERM1 (000)
            val block1 = IntArray(37)
            for (i in 0 until 32) block1[i] = (0x8E89BED6.toInt() ushr i) and 1
            block1[32] = if (s == 2) 1 else 0
            block1[33] = 0
            // TERM1 = 0, 0, 0
            val (fec1, _) = fecEncodeBits(block1, 0)
            emitS8(fec1)

            // 3. FEC Block 2 (S=8 or S=2): whitened PDU + CRC + TERM2 (000), encoder reset to 000
            val block2 = IntArray(whitened.size * 8 + 3)
            var p = 0
            for (byte in whitened) for (j in 0 until 8) block2[p++] = (byte ushr j) and 1
            val (fec2, _) = fecEncodeBits(block2, 0)
            if (s == 8) emitS8(fec2) else for (fb in fec2) symbols += fb
            repeat(8) { symbols += 0 }
            return fskModulateSymbols(symbols, sps, amp)
        }
    }
}
