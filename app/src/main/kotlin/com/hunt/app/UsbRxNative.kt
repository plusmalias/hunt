package com.hunt.app

/** JNI bridge to app/src/main/cpp/usbrx.c: queued (gap-free) bulk-IN receive on a usbfs fd. See the C file for the threading contract. */
object UsbRxNative {
    val available: Boolean by lazy { runCatching { System.loadLibrary("huntvideo"); true }.getOrDefault(false) }

    @JvmStatic external fun nStart(fd: Int, ep: Int, n: Int, bufBytes: Int): Long
    @JvmStatic external fun nRead(h: Long, out: ByteArray): Int
    @JvmStatic external fun nCancel(h: Long)
    @JvmStatic external fun nFree(h: Long)
}
