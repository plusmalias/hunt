package com.hunt.core.video

import com.hunt.core.detect.Bands

/** How likely a channel is to carry analog FPV video, from a short IQ burst. */
data class ChannelScore(val name: String, val mhz: Double, val powerDb: Float, val syncFrac: Float) {
    /**
     * Channels with video come first, ranked by power: FM video is ~18 MHz wide, so channels 5 MHz either side
     * of a transmitter (F4/A4/R5 …) lock almost as well and only power tells the real one. No-video channels rank by lock, then power.
     */
    val score: Float get() = if (hasVideo) 1000f + powerDb else syncFrac * 100f + (powerDb + 60f).coerceIn(0f, 59f) / 60f
    val hasVideo: Boolean get() = syncFrac >= 0.3f
}

object VideoScan {
    /** The 5.8 GHz analog FPV channel plan (bands R/F/A/E × 1–8), de-duplicated by frequency, in band order. */
    val channels: List<Pair<String, Double>> = Bands.fpvNamedChannels.distinctBy { it.second }

    fun nameFor(mhz: Double): String? = Bands.fpvNamedChannels.filter { kotlin.math.abs(it.second - mhz) < 0.6 }.joinToString("/") { it.first }.ifEmpty { null }

    /** Scores [n] bytes of IQ at [fs] recorded on [mhz]: fraction of line syncs a fresh decoder locked to. */
    fun score(iq: ByteArray, n: Int, fs: Int, name: String, mhz: Double, demod: VideoDemod = FmVideoDemod(fs)): ChannelScore {
        val rx = FpvVideoRx(fs, demod)
        var off = 0
        val chunk = ByteArray(minOf(n, 262_144))
        while (off < n) {                       // USB-sized pieces: lets acquisition re-pick polarity per block
            val len = minOf(chunk.size, n - off)
            System.arraycopy(iq, off, chunk, 0, len)
            rx.feed(chunk, len); off += len
        }
        val lines = (n / 2).toDouble() / fs * 15_700.0
        val frac = if (lines > 0) (rx.decoder.hitsTotal / lines).toFloat().coerceIn(0f, 1f) else 0f
        return ChannelScore(name, mhz, rx.demod.powerDb, frac)
    }
}
