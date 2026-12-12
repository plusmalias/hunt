package com.hunt.core.flipper

import java.io.ByteArrayOutputStream

/**
 * Minimal hand-written protobuf for the Flipper Zero RPC protocol — enough for screen mirroring + input
 * injection (and storage list/read for a later file manager). No protobuf dependency (matches Hunt's
 * hand-rolled-codec style). Reached over USB after `start_rpc_session`, or over BLE later.
 *
 * Adapted from the ARF Android companion's ProtobufCodec (D4C1-Labs, GPL-3.0; Hunt is GPL-3.0).
 * Wire format: https://protobuf.dev/programming-guides/encoding/
 *
 * Main message fields: 1=command_id, 2=command_status, 3=has_next. oneof content by field number:
 *   9/10 storage read req/resp, 7/8 storage list req/resp, 19 stop_session,
 *   20 gui_start_screen_stream, 21 gui_stop_screen_stream, 22 gui_screen_frame(data=1,orientation=2),
 *   23 gui_send_input(key=1,type=2).
 */
object FlipperRpc {
    // InputKey enum
    const val KEY_UP = 0; const val KEY_DOWN = 1; const val KEY_RIGHT = 2
    const val KEY_LEFT = 3; const val KEY_OK = 4; const val KEY_BACK = 5
    // InputType enum
    const val TYPE_PRESS = 0; const val TYPE_RELEASE = 1; const val TYPE_SHORT = 2
    const val TYPE_LONG = 3; const val TYPE_REPEAT = 4

    // --- varint ---
    fun encodeVarint(value: Int): ByteArray {
        val out = ByteArrayOutputStream(5); var v = value
        while (v and 0x7F.inv() != 0) { out.write((v and 0x7F) or 0x80); v = v ushr 7 }
        out.write(v and 0x7F); return out.toByteArray()
    }

    private fun writeVarintField(out: ByteArrayOutputStream, field: Int, value: Int) {
        if (value == 0) return
        out.write(encodeVarint((field shl 3) or 0)); out.write(encodeVarint(value))
    }
    private fun writeBoolField(out: ByteArrayOutputStream, field: Int, value: Boolean) {
        if (!value) return
        out.write(encodeVarint((field shl 3) or 0)); out.write(1)
    }
    private fun writeLenField(out: ByteArrayOutputStream, field: Int, data: ByteArray) {
        if (data.isEmpty()) return
        out.write(encodeVarint((field shl 3) or 2)); out.write(encodeVarint(data.size)); out.write(data)
    }
    private fun writeStringField(out: ByteArrayOutputStream, field: Int, value: String) =
        writeLenField(out, field, value.toByteArray(Charsets.UTF_8))

    /** Varint-length-prefixed Main message; the oneof content field is always emitted (even if empty). */
    fun buildMainMessage(commandId: Int, hasNext: Boolean = false, contentField: Int, content: ByteArray): ByteArray {
        val body = ByteArrayOutputStream(content.size + 20)
        writeVarintField(body, 1, commandId)
        writeBoolField(body, 3, hasNext)
        body.write(encodeVarint((contentField shl 3) or 2))
        body.write(encodeVarint(content.size)); body.write(content)
        val b = body.toByteArray()
        val out = ByteArrayOutputStream(b.size + 5)
        out.write(encodeVarint(b.size)); out.write(b)
        return out.toByteArray()
    }

    // --- GUI requests ---
    fun buildStartScreenStream(commandId: Int) = buildMainMessage(commandId, contentField = 20, content = ByteArray(0))
    fun buildStopScreenStream(commandId: Int) = buildMainMessage(commandId, contentField = 21, content = ByteArray(0))
    fun buildStopSession(commandId: Int) = buildMainMessage(commandId, contentField = 19, content = ByteArray(0))
    fun buildSendInput(commandId: Int, key: Int, type: Int): ByteArray {
        val inner = ByteArrayOutputStream(8)
        writeVarintField(inner, 1, key); writeVarintField(inner, 2, type)
        return buildMainMessage(commandId, contentField = 23, content = inner.toByteArray())
    }

    // --- storage (for a later file manager) ---
    fun buildListRequest(commandId: Int, path: String): ByteArray {
        val inner = ByteArrayOutputStream(path.length + 20)
        writeStringField(inner, 1, path); writeVarintField(inner, 3, 10 * 1024 * 1024)
        return buildMainMessage(commandId, contentField = 7, content = inner.toByteArray())
    }
    fun buildReadRequest(commandId: Int, path: String): ByteArray {
        val inner = ByteArrayOutputStream(path.length + 10); writeStringField(inner, 1, path)
        return buildMainMessage(commandId, contentField = 9, content = inner.toByteArray())
    }

    // --- parsing ---
    fun statusName(code: Int): String = when (code) {
        0 -> "OK"
        1 -> "ERROR"
        2 -> "ERROR_DECODE"
        3 -> "ERROR_NOT_IMPLEMENTED"
        4 -> "ERROR_BUSY"
        5 -> "ERROR_STORAGE_NOT_READY"
        6 -> "ERROR_STORAGE_EXIST"
        7 -> "ERROR_STORAGE_NOT_EXIST"
        8 -> "ERROR_STORAGE_INVALID_PARAMETER"
        9 -> "ERROR_STORAGE_DENIED"
        10 -> "ERROR_STORAGE_INVALID_NAME"
        11 -> "ERROR_STORAGE_INTERNAL"
        12 -> "ERROR_STORAGE_NOT_IMPLEMENTED"
        13 -> "ERROR_STORAGE_ALREADY_OPEN"
        14 -> "ERROR_CONTINUOUS_COMMAND_INTERRUPTED"
        15 -> "ERROR_INVALID_PARAMETERS"
        16 -> "ERROR_APP_CANT_START"
        17 -> "ERROR_APP_SYSTEM_LOCKED"
        18 -> "ERROR_STORAGE_DIR_NOT_EMPTY"
        19 -> "ERROR_VIRTUAL_DISPLAY_ALREADY_STARTED"
        20 -> "ERROR_VIRTUAL_DISPLAY_NOT_STARTED"
        21 -> "ERROR_APP_NOT_RUNNING"
        22 -> "ERROR_APP_CMD_ERROR"
        else -> "UNKNOWN($code)"
    }

    data class MainResponse(
        val commandId: Int = 0, val commandStatus: Int = 0, val hasNext: Boolean = false,
        val contentField: Int = 0, val content: ByteArray = ByteArray(0),
    ) { val isOk get() = commandStatus == 0 }

    fun parseMainResponse(data: ByteArray): MainResponse {
        var id = 0; var status = 0; var hasNext = false; var cField = 0; var cBytes = ByteArray(0)
        var pos = 0
        while (pos < data.size) {
            val (tag, p1) = readVarint(data, pos); pos = p1
            val field = tag ushr 3; val wire = tag and 0x07
            when (wire) {
                0 -> { val (v, p2) = readVarint(data, pos); pos = p2
                    when (field) { 1 -> id = v; 2 -> status = v; 3 -> hasNext = v != 0 } }
                2 -> { val (len, p2) = readVarint(data, pos); pos = p2
                    val fd = data.copyOfRange(pos, (pos + len).coerceAtMost(data.size)); pos += len
                    if (field >= 4) { cField = field; cBytes = fd } }
                1 -> pos += 8
                5 -> pos += 4
                else -> break
            }
        }
        return MainResponse(id, status, hasNext, cField, cBytes)
    }

    /** Screen frame content (field 22): data (field 1, 1024 bytes) + orientation (field 2). */
    data class ScreenFrame(val data: ByteArray = ByteArray(0), val orientation: Int = 0)

    fun parseScreenFrame(data: ByteArray): ScreenFrame {
        var frame = ByteArray(0); var orient = 0; var pos = 0
        while (pos < data.size) {
            val (tag, p1) = readVarint(data, pos); pos = p1
            val field = tag ushr 3; val wire = tag and 0x07
            when {
                wire == 2 && field == 1 -> { val (len, p2) = readVarint(data, pos); pos = p2
                    frame = data.copyOfRange(pos, (pos + len).coerceAtMost(data.size)); pos += len }
                wire == 0 && field == 2 -> { val (v, p2) = readVarint(data, pos); orient = v; pos = p2 }
                else -> pos = skipField(data, pos, wire)
            }
        }
        return ScreenFrame(frame, orient)
    }

    /** Storage ListResponse content (field 8): repeated field 1 = File(type=1 [0=FILE,1=DIR], name=2, size=3). */
    fun parseListResponse(data: ByteArray): List<FlipperCli.StorageEntry> {
        val out = ArrayList<FlipperCli.StorageEntry>()
        var pos = 0
        while (pos < data.size) {
            val (tag, p1) = readVarint(data, pos); pos = p1
            val field = tag ushr 3; val wire = tag and 0x07
            if (wire == 2 && field == 1) {
                val (len, p2) = readVarint(data, pos)
                val end = (p2 + len).coerceAtMost(data.size)
                parseFileEntry(data.copyOfRange(p2, end))?.let { out.add(it) }
                pos = end
            } else {
                pos = skipField(data, pos, wire)
            }
        }
        return out
    }

    private fun parseFileEntry(data: ByteArray): FlipperCli.StorageEntry? {
        var type = 0
        var name = ""
        var size = 0L
        var pos = 0
        while (pos < data.size) {
            val (tag, p1) = readVarint(data, pos); pos = p1
            val field = tag ushr 3; val wire = tag and 0x07
            when {
                wire == 0 && field == 1 -> { val (v, p2) = readVarint(data, pos); type = v; pos = p2 }
                wire == 2 && field == 2 -> {
                    val (len, p2) = readVarint(data, pos)
                    val end = (p2 + len).coerceAtMost(data.size)
                    name = String(data, p2, end - p2, Charsets.UTF_8)
                    pos = end
                }
                wire == 0 && field == 3 -> { val (v, p2) = readVarintLong(data, pos); size = v; pos = p2 }
                else -> pos = skipField(data, pos, wire)
            }
        }
        if (name.isEmpty()) return null
        val isDir = type == 1
        return FlipperCli.StorageEntry(name = name, isDir = isDir, sizeBytes = if (isDir) null else size)
    }

    private fun readVarintLong(data: ByteArray, start: Int): Pair<Long, Int> {
        var result = 0L; var shift = 0; var pos = start
        while (pos < data.size) {
            val b = data[pos].toLong() and 0xFFL; result = result or ((b and 0x7FL) shl shift); pos++
            if (b and 0x80L == 0L) return result to pos
            shift += 7; if (shift > 63) break
        }
        return result to pos
    }

    /** Storage ReadResponse content (field 10): field 1 = File message, whose field 4 = raw data bytes. */
    fun parseReadResponse(data: ByteArray): ByteArray {
        var pos = 0
        while (pos < data.size) {
            val (tag, p1) = readVarint(data, pos); pos = p1
            val field = tag ushr 3; val wire = tag and 0x07
            if (wire == 2 && field == 1) {
                val (len, p2) = readVarint(data, pos)
                val fileBytes = data.copyOfRange(p2, (p2 + len).coerceAtMost(data.size))
                return extractFileData(fileBytes)
            }
            pos = skipField(data, pos, wire)
        }
        return ByteArray(0)
    }

    private fun extractFileData(data: ByteArray): ByteArray {
        var pos = 0
        while (pos < data.size) {
            val (tag, p1) = readVarint(data, pos); pos = p1
            val field = tag ushr 3; val wire = tag and 0x07
            if (wire == 2 && field == 4) {
                val (len, p2) = readVarint(data, pos)
                return data.copyOfRange(p2, (p2 + len).coerceAtMost(data.size))
            }
            pos = skipField(data, pos, wire)
        }
        return ByteArray(0)
    }

    private fun readVarint(data: ByteArray, start: Int): Pair<Int, Int> {
        var result = 0; var shift = 0; var pos = start
        while (pos < data.size) {
            val b = data[pos].toInt() and 0xFF; result = result or ((b and 0x7F) shl shift); pos++
            if (b and 0x80 == 0) return result to pos
            shift += 7; if (shift > 35) break
        }
        return result to pos
    }
    private fun skipField(data: ByteArray, pos: Int, wire: Int): Int = when (wire) {
        0 -> { var p = pos; while (p < data.size && data[p].toInt() and 0x80 != 0) p++; p + 1 }
        1 -> pos + 8
        2 -> { val (len, p) = readVarint(data, pos); p + len }
        5 -> pos + 4
        else -> data.size
    }
}
