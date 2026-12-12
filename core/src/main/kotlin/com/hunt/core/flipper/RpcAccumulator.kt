package com.hunt.core.flipper

import java.io.ByteArrayOutputStream

/**
 * Reassembles varint-length-delimited protobuf Main messages from arbitrary USB/BLE read chunks — a frame
 * can arrive split across reads, or several frames can share one read. Not thread-safe by itself; the RPC
 * pump owns it on a single thread.
 *
 * Adapted from the ARF Android companion's ByteAccumulator (D4C1-Labs, GPL-3.0; Hunt is GPL-3.0).
 */
class RpcAccumulator {
    private val buffer = ByteArrayOutputStream(4096)

    fun append(data: ByteArray) { buffer.write(data) }

    /** Pull one complete message (varint prefix stripped), or null if not enough bytes buffered yet. */
    fun tryReadMessage(): ByteArray? {
        val bytes = buffer.toByteArray()
        if (bytes.isEmpty()) return null
        var len = 0; var shift = 0; var pos = 0
        while (pos < bytes.size) {
            val b = bytes[pos].toInt() and 0xFF; len = len or ((b and 0x7F) shl shift); pos++
            if (b and 0x80 == 0) {
                if (len > MAX_FRAME) { buffer.reset(); return null }   // implausible length (stray echo byte) — resync
                if (pos + len > bytes.size) return null            // message body not fully arrived
                val msg = bytes.copyOfRange(pos, pos + len)
                buffer.reset()
                if (pos + len < bytes.size) buffer.write(bytes, pos + len, bytes.size - (pos + len))
                return msg
            }
            shift += 7
            if (shift > 35) { buffer.reset(); return null }        // corrupt varint — resync by dropping
        }
        return null                                                // prefix itself incomplete
    }

    fun clear() { buffer.reset() }
    val size: Int get() = buffer.size()

    private companion object { const val MAX_FRAME = 16384 }         // screen frame is ~1 KB; 16 KB is a safe ceiling
}
