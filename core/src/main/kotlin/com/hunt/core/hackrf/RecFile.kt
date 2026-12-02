package com.hunt.core.hackrf

import com.hunt.core.detect.Baseline
import java.io.BufferedReader
import java.io.DataInputStream
import java.io.InputStream
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * Readers for recordings Hunt can import or test against:
 *  - Sentinel / hackrf_sweep .rec text: '#<mode> date, time, hz_low, hz_high, bin_hz, n, dB, dB, ...'
 *  - PortaPack "Sentinel Rec" .SRF binary (see SentinelPortaPack sentinel_rec).
 *  - Sentinel baseline JSON ({"mode", "sweeps", "p50": {hz: dB}, "p95": {hz: dB}}).
 */
object RecFile {
    private val dtf = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")

    /** Sweeps from a .rec text stream, assembled per mode like sentinel.sweep.replay(). */
    fun sweeps(input: InputStream, zone: ZoneId = ZoneId.systemDefault()): Sequence<Sweep> = sequence {
        val asms = HashMap<String, SweepAssembler>()
        var lastMode: String? = null
        val reader: BufferedReader = input.bufferedReader()
        for (raw in reader.lineSequence()) {
            if (!raw.startsWith("#")) continue
            val sp = raw.indexOf(' ')
            if (sp < 0) continue
            val mode = raw.substring(1, sp)
            val parts = raw.substring(sp + 1).split(',')
            if (parts.size < 7) continue
            if (mode != lastMode && lastMode != null) asms[lastMode]?.flush()?.let { yield(it) }
            lastMode = mode
            val whole = parts[1].trim().substringBefore('.')
            val frac = parts[1].trim().substringAfter('.', "0")
            val t = try {
                LocalDateTime.parse(parts[0].trim() + " " + whole, dtf).atZone(zone).toEpochSecond() + ("0.$frac").toDouble()
            } catch (e: Exception) { continue }
            val lo = parts[2].trim().toDouble().toLong()
            val bin = parts[4].trim().toDouble()
            val db = DoubleArray(parts.size - 6) { parts[6 + it].trim().toDoubleOrNull() ?: -120.0 }
            asms.getOrPut(mode) { SweepAssembler() }.feed(Slice(t, lo, bin, db, mode))?.let { yield(it) }
        }
        for (a in asms.values) a.flush()?.let { yield(it) }
    }

    /** Minimal parser for Sentinel's baseline JSON (flat number maps only). */
    fun baseline(json: String): Baseline {
        val mode = Regex("\"mode\"\\s*:\\s*\"([^\"]*)\"").find(json)?.groupValues?.get(1) ?: ""
        val b = Baseline(mode)
        fun section(name: String): Map<Long, Double> {
            val start = json.indexOf("\"$name\"")
            if (start < 0) return emptyMap()
            val open = json.indexOf('{', start)
            val close = json.indexOf('}', open)
            return Regex("\"(-?\\d+)\"\\s*:\\s*(-?[0-9.eE+-]+)").findAll(json.substring(open, close))
                .associate { it.groupValues[1].toLong() to it.groupValues[2].toDouble() }
        }
        b.p50.putAll(section("p50"))
        b.p95.putAll(section("p95"))
        return b
    }

    /** PortaPack Sentinel Rec .SRF -> slices (time from the RTC clock records + tick counter). */
    fun srfSlices(input: InputStream): List<Slice> {
        val d = DataInputStream(input.buffered())
        val magic = ByteArray(8); d.readFully(magic)
        require(String(magic) == "SNTLREC1") { "not a Sentinel Rec file" }
        fun u16() = d.readUnsignedByte() or (d.readUnsignedByte() shl 8)
        fun u32() = (d.readUnsignedByte().toLong()) or (d.readUnsignedByte().toLong() shl 8) or
            (d.readUnsignedByte().toLong() shl 16) or (d.readUnsignedByte().toLong() shl 24)
        u16(); u16()
        val binHz = u32().toDouble()
        val tps = u32().toDouble()
        val out = ArrayList<Slice>()
        var anchorTicks = 0L
        var anchorEpoch = 0.0
        try {
            while (true) {
                when (d.readUnsignedByte()) {
                    1 -> {
                        val mode = d.readUnsignedByte(); val n = u16(); val ticks = u32(); val fKhz = u32()
                        val raw = ByteArray(n); d.readFully(raw)
                        val db = DoubleArray(n) { -100.0 + (raw[it].toInt() and 0xFF) * 120.0 / 255.0 }
                        out += Slice(anchorEpoch + (ticks - anchorTicks) / tps, fKhz * 1000, binHz, db, if (mode == 1) "cell" else "drone")
                    }
                    2 -> {
                        d.readUnsignedByte(); val year = u16(); val ticks = u32()
                        val mo = d.readUnsignedByte(); val day = d.readUnsignedByte(); val h = d.readUnsignedByte(); val mi = d.readUnsignedByte(); val s = d.readUnsignedByte()
                        runCatching { LocalDateTime.of(year, mo, day, h, mi, s).atZone(ZoneId.systemDefault()).toEpochSecond().toDouble() }
                            .onSuccess { anchorEpoch = it; anchorTicks = ticks }
                    }
                    3 -> { d.readUnsignedByte(); u16(); u32() }
                    else -> return out
                }
            }
        } catch (e: java.io.EOFException) {
            return out
        }
    }
}
