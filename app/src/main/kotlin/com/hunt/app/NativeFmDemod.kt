package com.hunt.app

import android.util.Log
import com.hunt.core.video.FmVideoDemod
import com.hunt.core.video.VideoDemod
import com.hunt.core.video.VideoStandard
import com.hunt.core.video.VideoTestSignal

/**
 * JNI twin of core [FmVideoDemod] (app/src/main/cpp/fmdemod.c): identical algorithm and taps, several times
 * faster on the phone. [create] returns the Kotlin reference when the native library is unavailable.
 */
class NativeFmDemod private constructor(fs: Int) : VideoDemod {
    private val decim = FmVideoDemod.decimFor(fs)
    override val videoFs: Int = fs / decim
    private var h: Long = nCreate(decim, FmVideoDemod.tapsFor(fs))

    override val powerDb: Float get() = if (h != 0L) nPower(h) else -99f
    override fun maxOut(iqBytes: Int): Int = iqBytes / 2 / decim + 2
    override fun feed(iq: ByteArray, n: Int, out: FloatArray): Int = if (h != 0L) nFeed(h, iq, n, out) else 0
    override fun reset() { if (h != 0L) nReset(h) }

    protected fun finalize() { val x = h; h = 0; if (x != 0L) nDestroy(x) }

    companion object {
        private const val TAG = "HuntVideo"
        @Volatile private var checked: Boolean? = null

        private val loaded: Boolean by lazy {
            runCatching { System.loadLibrary("huntvideo"); true }.getOrElse { Log.w(TAG, "native demod unavailable: ${it.message}"); false }
        }

        /** Native demodulator when the library loads and matches the Kotlin reference; otherwise the Kotlin one. */
        fun create(fs: Int): VideoDemod {
            if (!loaded) return FmVideoDemod(fs)
            if (checked == null) checked = selfCheck()
            return if (checked == true) NativeFmDemod(fs) else FmVideoDemod(fs)
        }

        /** Runs both on the same synthetic block once and compares output (logged as HuntVideo). */
        private fun selfCheck(): Boolean = runCatching {
            val fs = 20_000_000
            val iq = VideoTestSignal(VideoStandard.PAL, fs, snrDb = 25.0).generate(0.004)
            val k = FmVideoDemod(fs); val nat = NativeFmDemod(fs)
            val a = FloatArray(k.maxOut(iq.size)); val b = FloatArray(nat.maxOut(iq.size))
            val na = k.feed(iq, iq.size, a); val nb = nat.feed(iq, iq.size, b)
            var maxDiff = 0f; var maxAbs = 1e-9f
            for (i in 0 until minOf(na, nb)) { maxDiff = maxOf(maxDiff, kotlin.math.abs(a[i] - b[i])); maxAbs = maxOf(maxAbs, kotlin.math.abs(a[i])) }
            val ok = na == nb && maxDiff <= 1e-3f * maxAbs + 1e-4f
            Log.i(TAG, "native demod self-check: n=$na/$nb maxDiff=$maxDiff (peak $maxAbs) -> ${if (ok) "native" else "KOTLIN fallback"}")
            ok
        }.getOrElse { Log.w(TAG, "native demod self-check failed", it); false }

        @JvmStatic private external fun nCreate(decim: Int, taps: FloatArray): Long
        @JvmStatic private external fun nDestroy(h: Long)
        @JvmStatic private external fun nReset(h: Long)
        @JvmStatic private external fun nPower(h: Long): Float
        @JvmStatic private external fun nFeed(h: Long, iq: ByteArray, n: Int, out: FloatArray): Int
    }
}
