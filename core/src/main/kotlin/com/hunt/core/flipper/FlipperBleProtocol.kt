package com.hunt.core.flipper

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicInteger

/**
 * Pure-Kotlin BLE Serial + Protobuf RPC transport protocol for the Flipper Zero.
 *
 * Adapted from the ARF Android companion's FlipperBleClient + FlipperRpcClient
 * (D4C1-Labs, GPL-3.0; Hunt is GPL-3.0).
 *
 * Key difference vs USB CDC:
 * - Over BLE, the Flipper Zero Serial Service (0xFE60) is ALREADY an active protobuf RPC session.
 * - Never send `start_rpc_session\r` (which is CLI ASCII) and never send `stop_session` (field 19)
 *   when stopping screen mirror — send only `gui_start_screen_stream` (20) and `gui_stop_screen_stream` (21).
 */
object FlipperBleProtocol {
    /** Flipper Zero Serial GATT Service (0xFE60). */
    const val SERIAL_SERVICE_UUID = "8fe5b3d5-2e7f-4a98-2a48-7acc60fe0000"

    /** Flipper -> phone RPC responses & unsolicited screen frames (GATT INDICATE). */
    const val RPC_INDICATE_UUID = "19ed82ae-ed21-4c9d-4145-228e61fe0000"   // fe61

    /** Phone -> Flipper RPC requests (GATT WRITE / WRITE_NO_RESPONSE). */
    const val RPC_WRITE_UUID = "19ed82ae-ed21-4c9d-4145-228e62fe0000"      // fe62

    /** Flipper -> phone RX flow-control remaining buffer in bytes, 4-byte Big-Endian (GATT READ + NOTIFY). */
    const val RPC_OVERFLOW_UUID = "19ed82ae-ed21-4c9d-4145-228e63fe0000"   // fe63

    /** Standard Client Characteristic Configuration Descriptor. */
    const val CCCD_UUID = "00002902-0000-1000-8000-00805f9b34fb"

    /** Flipper Devices Inc. Bluetooth SIG Company Identifier. */
    const val FLIPPER_COMPANY_ID = 0x0E29

    /** Requested BLE ATT MTU (max ATT attribute value is 512 -> 509 payload bytes). */
    const val REQUESTED_MTU = 512

    /**
     * 16-bit Flipper advertisement UUIDs (0x3080 Black, 0x3081 White, 0x3082 Transparent, 0x3083 Custom)
     * plus the 128-bit Serial Service UUID. Matching these finds Unleashed/ARF/Momentum Flippers even when
     * configured with a custom BLE name without the "Flipper " prefix.
     */
    val ADVERT_SERVICE_UUIDS: Set<String> = setOf(
        "00003080-0000-1000-8000-00805f9b34fb",
        "00003081-0000-1000-8000-00805f9b34fb",
        "00003082-0000-1000-8000-00805f9b34fb",
        "00003083-0000-1000-8000-00805f9b34fb",
        SERIAL_SERVICE_UUID,
    )

    fun isFlipperCandidate(
        name: String?,
        serviceUuids: Collection<String> = emptyList(),
        companyIds: Collection<Int> = emptyList(),
        knownFlipperFromScan: Boolean = false,
    ): Boolean {
        if (knownFlipperFromScan) return true
        if (FLIPPER_COMPANY_ID in companyIds) return true
        if (serviceUuids.any { it.lowercase() in ADVERT_SERVICE_UUIDS }) return true
        val trimmed = name?.trim() ?: ""
        if (trimmed.startsWith("flipper", ignoreCase = true)) return true
        return false
    }

    /** Usable GATT write payload for a negotiated ATT MTU (ATT header = 3 bytes; max ATT value = 512 -> 509). */
    fun maxPayloadForMtu(mtu: Int): Int = (mtu - 3).coerceIn(20, 509)

    /** Split an outbound varint-framed RPC packet into ATT MTU-sized write chunks. */
    fun chunkForMtu(data: ByteArray, mtu: Int): List<ByteArray> {
        if (data.isEmpty()) return emptyList()
        val max = maxPayloadForMtu(mtu)
        if (data.size <= max) return listOf(data)
        val out = ArrayList<ByteArray>((data.size + max - 1) / max)
        var offset = 0
        while (offset < data.size) {
            val end = (offset + max).coerceAtMost(data.size)
            out.add(data.copyOfRange(offset, end))
            offset = end
        }
        return out
    }

    /** Decode Flipper's 4-byte Big-Endian remaining RX buffer count from fe63. */
    fun parseOverflowRemaining(bytes: ByteArray): Int? {
        if (bytes.size < 4) return null
        return ByteBuffer.wrap(bytes, 0, 4).int.coerceAtLeast(0)
    }
}

/**
 * Transport-independent BLE RPC state machine:
 * - Reassembles inbound fe61 GATT indications into complete Main messages via [RpcAccumulator]
 * - Decodes unsolicited screen frames (field 22) via [FlipperScreenDecode]
 * - Reassembles streaming `storage_read_response` chunks (field 10) for read-only settings/file reads
 * - Queues outbound RPC messages against fe63 RX flow-control and splits writes to the negotiated MTU
 */
class FlipperBleRpcEngine(
    private val sendChunk: (ByteArray) -> Boolean,
    private val onScreenFrame: ((BooleanArray) -> Unit)? = null,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) {
    private data class QueuedMsg(val bytes: ByteArray, val enqueuedAtMs: Long)
    private data class PendingRead(val buf: ByteArrayOutputStream, val onComplete: (Result<ByteArray>) -> Unit)
    private data class PendingList(val items: ArrayList<FlipperCli.StorageEntry>, val onComplete: (Result<List<FlipperCli.StorageEntry>>) -> Unit)

    private val lock = Any()
    private val cmdId = AtomicInteger(1)
    private val accumulator = RpcAccumulator()
    private val outbound = ArrayDeque<QueuedMsg>()
    private val pendingReads = HashMap<Int, PendingRead>()
    private val pendingLists = HashMap<Int, PendingList>()

    @Volatile var mtu: Int = 23
        private set
    @Volatile var bufferRemaining: Int = DEFAULT_BUFFER_BYTES
        private set
    @Volatile private var flowControlActive: Boolean = false
    @Volatile var framesReceived: Long = 0L
        private set

    fun nextCommandId(): Int = cmdId.getAndUpdate { if (it >= 0x3FFFFFFF) 1 else it + 1 }

    fun onMtuChanged(newMtu: Int) {
        if (newMtu >= 23) mtu = newMtu
    }

    /** Update Flipper's free RX buffer from a fe63 read or notification and flush any waiting messages. */
    fun onOverflowBytes(bytes: ByteArray) {
        val rem = FlipperBleProtocol.parseOverflowRemaining(bytes) ?: return
        val toSend: List<ByteArray>
        synchronized(lock) {
            flowControlActive = true
            bufferRemaining = rem
            toSend = drainOutboundLocked()
        }
        for (chunk in toSend) sendChunk(chunk)
    }

    /** Start streaming 128×64 screen frames over BLE RPC (field 20; NO CLI `start_rpc_session`). */
    fun startScreenStream() {
        enqueueMessage(FlipperRpc.buildStartScreenStream(nextCommandId()))
    }

    /** Stop streaming screen frames over BLE RPC (field 21; keeps the BLE RPC session alive). */
    fun stopScreenStream() {
        enqueueMessage(FlipperRpc.buildStopScreenStream(nextCommandId()))
    }

    /** Send a D-pad / OK / Back press triplet (PRESS -> SHORT/LONG -> RELEASE) matching Flipper GUI expectations. */
    fun sendKey(key: Int, middleType: Int = FlipperRpc.TYPE_SHORT) {
        val m1 = FlipperRpc.buildSendInput(nextCommandId(), key, FlipperRpc.TYPE_PRESS)
        val m2 = FlipperRpc.buildSendInput(nextCommandId(), key, middleType)
        val m3 = FlipperRpc.buildSendInput(nextCommandId(), key, FlipperRpc.TYPE_RELEASE)
        val toSend: List<ByteArray>
        val now = clockMs()
        synchronized(lock) {
            outbound.addLast(QueuedMsg(m1, now))
            outbound.addLast(QueuedMsg(m2, now))
            outbound.addLast(QueuedMsg(m3, now))
            toSend = drainOutboundLocked()
        }
        for (chunk in toSend) sendChunk(chunk)
    }

    /** List a directory over BLE RPC (`storage_list_request` field 7 -> streaming `storage_list_response` field 8). */
    fun listDirectory(path: String, onComplete: (Result<List<FlipperCli.StorageEntry>>) -> Unit): Int {
        val id = nextCommandId()
        val req = FlipperRpc.buildListRequest(id, path)
        val toSend: List<ByteArray>
        synchronized(lock) {
            pendingLists[id] = PendingList(ArrayList(), onComplete)
            outbound.addLast(QueuedMsg(req, clockMs()))
            toSend = drainOutboundLocked()
        }
        for (chunk in toSend) sendChunk(chunk)
        return id
    }

    /** Read a file over BLE RPC (`storage_read_request` field 9 -> streaming `storage_read_response` field 10). */
    fun readFile(path: String, onComplete: (Result<ByteArray>) -> Unit): Int {
        val id = nextCommandId()
        val req = FlipperRpc.buildReadRequest(id, path)
        val toSend: List<ByteArray>
        synchronized(lock) {
            pendingReads[id] = PendingRead(ByteArrayOutputStream(), onComplete)
            outbound.addLast(QueuedMsg(req, clockMs()))
            toSend = drainOutboundLocked()
        }
        for (chunk in toSend) sendChunk(chunk)
        return id
    }

    /** Feed raw bytes from a fe61 GATT indication callback. */
    fun onIndicationBytes(bytes: ByteArray) {
        if (bytes.isEmpty()) return
        val decodedFrames = ArrayList<BooleanArray>(2)
        val finishedReads = ArrayList<Pair<(Result<ByteArray>) -> Unit, Result<ByteArray>>>(1)
        val finishedLists = ArrayList<Pair<(Result<List<FlipperCli.StorageEntry>>) -> Unit, Result<List<FlipperCli.StorageEntry>>>>(1)
        val extraChunks: List<ByteArray>
        synchronized(lock) {
            accumulator.append(bytes)
            var msg = accumulator.tryReadMessage()
            while (msg != null) {
                val resp = FlipperRpc.parseMainResponse(msg)
                if (resp.contentField == 22) {
                    val sf = FlipperRpc.parseScreenFrame(resp.content)
                    FlipperScreenDecode.decode(sf.data, sf.orientation)?.let { grid ->
                        framesReceived++
                        decodedFrames.add(grid)
                    }
                } else if (resp.commandId != 0) {
                    val pr = pendingReads[resp.commandId]
                    val pl = pendingLists[resp.commandId]
                    if (pr != null) {
                        if (!resp.isOk) {
                            pendingReads.remove(resp.commandId)
                            val err = IllegalStateException(
                                "Flipper RPC ${FlipperRpc.statusName(resp.commandStatus)} (${resp.commandStatus})"
                            )
                            finishedReads.add(pr.onComplete to Result.failure(err))
                        } else {
                            if (resp.contentField == 10) {
                                val chunk = FlipperRpc.parseReadResponse(resp.content)
                                if (chunk.isNotEmpty()) pr.buf.write(chunk)
                            }
                            if (!resp.hasNext) {
                                pendingReads.remove(resp.commandId)
                                finishedReads.add(pr.onComplete to Result.success(pr.buf.toByteArray()))
                            }
                        }
                    } else if (pl != null) {
                        if (!resp.isOk) {
                            pendingLists.remove(resp.commandId)
                            val err = IllegalStateException(
                                "Flipper RPC ${FlipperRpc.statusName(resp.commandStatus)} (${resp.commandStatus})"
                            )
                            finishedLists.add(pl.onComplete to Result.failure(err))
                        } else {
                            if (resp.contentField == 8) {
                                pl.items.addAll(FlipperRpc.parseListResponse(resp.content))
                            }
                            if (!resp.hasNext) {
                                pendingLists.remove(resp.commandId)
                                val sorted = pl.items.sortedWith(
                                    compareByDescending<FlipperCli.StorageEntry> { it.isDir }
                                        .thenBy { it.name.lowercase() }
                                )
                                finishedLists.add(pl.onComplete to Result.success(sorted))
                            }
                        }
                    }
                }
                msg = accumulator.tryReadMessage()
            }
            // Also check whether any stalled outbound message passed the stall timeout.
            extraChunks = drainOutboundLocked()
        }
        for (chunk in extraChunks) sendChunk(chunk)
        for (grid in decodedFrames) onScreenFrame?.invoke(grid)
        for ((cb, res) in finishedReads) cb(res)
        for ((cb, res) in finishedLists) cb(res)
    }

    fun reset() {
        val abandonedReads: List<PendingRead>
        val abandonedLists: List<PendingList>
        synchronized(lock) {
            accumulator.clear()
            outbound.clear()
            abandonedReads = pendingReads.values.toList()
            pendingReads.clear()
            abandonedLists = pendingLists.values.toList()
            pendingLists.clear()
            flowControlActive = false
            bufferRemaining = DEFAULT_BUFFER_BYTES
            framesReceived = 0L
        }
        val ex = IllegalStateException("BLE disconnected")
        val readErr = Result.failure<ByteArray>(ex)
        val listErr = Result.failure<List<FlipperCli.StorageEntry>>(ex)
        for (pr in abandonedReads) pr.onComplete(readErr)
        for (pl in abandonedLists) pl.onComplete(listErr)
    }

    private fun enqueueMessage(bytes: ByteArray) {
        val toSend: List<ByteArray>
        synchronized(lock) {
            outbound.addLast(QueuedMsg(bytes, clockMs()))
            toSend = drainOutboundLocked()
        }
        for (chunk in toSend) sendChunk(chunk)
    }

    private fun drainOutboundLocked(): List<ByteArray> {
        if (outbound.isEmpty()) return emptyList()
        val chunks = ArrayList<ByteArray>()
        val now = clockMs()
        while (outbound.isNotEmpty()) {
            val head = outbound.first()
            val canSend = !flowControlActive ||
                bufferRemaining >= head.bytes.size ||
                (now - head.enqueuedAtMs >= FLOW_STALL_TIMEOUT_MS)
            if (!canSend) break
            outbound.removeFirst()
            if (flowControlActive) {
                bufferRemaining = (bufferRemaining - head.bytes.size).coerceAtLeast(0)
            }
            chunks.addAll(FlipperBleProtocol.chunkForMtu(head.bytes, mtu))
        }
        return chunks
    }

    private companion object {
        const val DEFAULT_BUFFER_BYTES = 1024
        const val FLOW_STALL_TIMEOUT_MS = 2_000L
    }
}
