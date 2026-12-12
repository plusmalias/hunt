package com.hunt.core.flipper

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FlipperBleProtocolTest {

    @Test fun identifiesFlipperByServiceUuidsCompanyIdNameOrScanMatch() {
        // 1. Standard Flipper BLE name
        assertTrue(FlipperBleProtocol.isFlipperCandidate(
            name = "Flipper Alpha",
            serviceUuids = emptyList(),
        ))
        // 2. Custom Unleashed/ARF BLE name (no "Flipper" prefix) advertising 0x3081 White Flipper UUID
        assertTrue(FlipperBleProtocol.isFlipperCandidate(
            name = "CustomUnit",
            serviceUuids = listOf("00003081-0000-1000-8000-00805f9b34fb"),
        ))
        // 3. Advertising 0xFE60 Serial Service UUID directly
        assertTrue(FlipperBleProtocol.isFlipperCandidate(
            name = null,
            serviceUuids = listOf(FlipperBleProtocol.SERIAL_SERVICE_UUID.uppercase()),
        ))
        // 4. Flipper Devices Inc. Bluetooth SIG Company ID (0x0E29)
        assertTrue(FlipperBleProtocol.isFlipperCandidate(
            name = null,
            serviceUuids = emptyList(),
            companyIds = listOf(0x0E29),
        ))
        // 5. Already fingerprinted as Flipper Zero by Hunt's passive BLE scanner
        assertTrue(FlipperBleProtocol.isFlipperCandidate(
            name = "Unit7",
            serviceUuids = emptyList(),
            knownFlipperFromScan = true,
        ))
        // 6. Unrelated everyday BLE devices must NOT match
        assertFalse(FlipperBleProtocol.isFlipperCandidate(
            name = "Galaxy Watch6",
            serviceUuids = listOf("0000180f-0000-1000-8000-00805f9b34fb"),
            companyIds = listOf(0x0075),
        ))
        assertFalse(FlipperBleProtocol.isFlipperCandidate(
            name = null,
            serviceUuids = emptyList(),
            companyIds = listOf(0x004C),
        ))
    }

    @Test fun chunksOutboundMessagesToNegotiatedMtuPayload() {
        assertEquals(20, FlipperBleProtocol.maxPayloadForMtu(23))
        assertEquals(244, FlipperBleProtocol.maxPayloadForMtu(247))
        assertEquals(509, FlipperBleProtocol.maxPayloadForMtu(512))
        assertEquals(509, FlipperBleProtocol.maxPayloadForMtu(517)) // ATT max attr len = 512 -> 509

        val payload = ByteArray(600) { (it and 0xFF).toByte() }
        val chunks = FlipperBleProtocol.chunkForMtu(payload, mtu = 247)
        assertEquals(listOf(244, 244, 112), chunks.map { it.size })
        val joined = ByteArrayOutputStream().apply { chunks.forEach { write(it) } }.toByteArray()
        assertContentEquals(payload, joined)
    }

    @Test fun parsesBigEndianOverflowBufferAndThrottlesOutboundUntilRefilled() {
        val be1024 = ByteBuffer.allocate(4).putInt(1024).array()
        assertEquals(1024, FlipperBleProtocol.parseOverflowRemaining(be1024))
        assertNull(FlipperBleProtocol.parseOverflowRemaining(byteArrayOf(0x01, 0x02)))

        val sentChunks = mutableListOf<ByteArray>()
        val engine = FlipperBleRpcEngine(sendChunk = { chunk -> sentChunks.add(chunk); true })
        engine.onMtuChanged(512)
        // Start with only 10 bytes of Flipper RX buffer free.
        engine.onOverflowBytes(ByteBuffer.allocate(4).putInt(10).array())

        // Queue a 3-event key press (~21-24 bytes total across 3 messages).
        // First message (~7-8 bytes) fits in 10 bytes; remaining two must wait for fe63 refill.
        engine.sendKey(FlipperRpc.KEY_OK, FlipperRpc.TYPE_SHORT)
        assertEquals(1, sentChunks.size, "Only the first RPC message fits in 10-byte window")
        assertTrue(engine.bufferRemaining in 0..4)

        // Flipper drains RX buffer and notifies fe63 with 1024 bytes free -> remaining 2 messages flush!
        engine.onOverflowBytes(be1024)
        assertEquals(3, sentChunks.size, "Remaining PRESS/SHORT/RELEASE messages must flush on fe63 refill")

        // Verify the 3 messages are field 23 (gui_send_input) with PRESS, SHORT, RELEASE in order.
        val acc = RpcAccumulator()
        sentChunks.forEach { acc.append(it) }
        val m1 = FlipperRpc.parseMainResponse(acc.tryReadMessage()!!)
        val m2 = FlipperRpc.parseMainResponse(acc.tryReadMessage()!!)
        val m3 = FlipperRpc.parseMainResponse(acc.tryReadMessage()!!)
        assertEquals(23, m1.contentField)
        assertEquals(23, m2.contentField)
        assertEquals(23, m3.contentField)
    }

    @Test fun bleScreenMirrorNeverSendsCliTextOrStopSessionAndDecodesSplitBleIndications() {
        val wireOut = ByteArrayOutputStream()
        val frames = mutableListOf<BooleanArray>()
        val engine = FlipperBleRpcEngine(
            sendChunk = { chunk -> wireOut.write(chunk); true },
            onScreenFrame = { grid -> frames.add(grid) },
        )
        engine.onMtuChanged(247) // 244-byte BLE indication/write payload
        engine.onOverflowBytes(ByteBuffer.allocate(4).putInt(1024).array())

        // 1. Start stream: must ONLY emit protobuf field 20 (NO "start_rpc_session\r")
        engine.startScreenStream()
        val startBytes = wireOut.toByteArray()
        assertFalse(startBytes.decodeToString().contains("start_rpc_session"))
        val outAcc = RpcAccumulator().apply { append(startBytes) }
        val startMsg = FlipperRpc.parseMainResponse(outAcc.tryReadMessage()!!)
        assertEquals(20, startMsg.contentField)
        assertNull(outAcc.tryReadMessage())

        // 2. Simulate Flipper sending a 1024-byte screen frame (field 22, commandId=0) split into 244-byte fe61 indications
        val rawScreen = ByteArray(FlipperScreenDecode.DATA_SIZE)
        rawScreen[0] = 0x01                       // pixel (0, 0) ON
        rawScreen[128 + 7] = (1 shl 2).toByte()   // pixel (7, 10) ON
        val frameContent = ByteArrayOutputStream().apply {
            write(0x0A); write(FlipperRpc.encodeVarint(rawScreen.size)); write(rawScreen) // field 1: data
            write(0x10); write(0)                                                         // field 2: orientation 0
        }.toByteArray()
        val frameWire = FlipperRpc.buildMainMessage(commandId = 0, contentField = 22, content = frameContent)
        for (chunk in FlipperBleProtocol.chunkForMtu(frameWire, mtu = 247)) {
            engine.onIndicationBytes(chunk)
        }
        assertEquals(1, frames.size)
        assertEquals(1L, engine.framesReceived)
        assertTrue(frames[0][0])
        assertTrue(frames[0][10 * FlipperScreenDecode.WIDTH + 7])

        // 3. Stop stream: must ONLY emit field 21 (stop_screen_stream), NEVER field 19 (stop_session)
        wireOut.reset()
        engine.stopScreenStream()
        val stopAcc = RpcAccumulator().apply { append(wireOut.toByteArray()) }
        val stopMsg = FlipperRpc.parseMainResponse(stopAcc.tryReadMessage()!!)
        assertEquals(21, stopMsg.contentField)
        assertNull(stopAcc.tryReadMessage(), "BLE must not send stop_session (field 19) so RPC stays alive")
    }

    @Test fun storageReadOverBleRpcReassemblesStreamingChunksAndHandlesErrors() {
        val sent = mutableListOf<ByteArray>()
        val engine = FlipperBleRpcEngine(sendChunk = { sent.add(it); true })
        engine.onMtuChanged(512)
        engine.onOverflowBytes(ByteBuffer.allocate(4).putInt(2048).array())

        var loadedBytes: ByteArray? = null
        var errorMsg: String? = null
        val cmdId = engine.readFile("/ext/subghz/assets/setting_user") { res ->
            res.onSuccess { loadedBytes = it }.onFailure { errorMsg = it.message }
        }

        // Verify outbound request is field 9 (storage_read_request) with matching commandId
        val reqAcc = RpcAccumulator().apply { sent.forEach { append(it) } }
        val req = FlipperRpc.parseMainResponse(reqAcc.tryReadMessage()!!)
        assertEquals(cmdId, req.commandId)
        assertEquals(9, req.contentField)

        // Feed two streaming storage_read_response chunks (field 10): first hasNext=true, second hasNext=false
        val part1 = "Filetype: Flipper SubGhz Setting File\nVersion: 1\n".toByteArray()
        val part2 = "Add_standard_frequencies: true\nDefault_frequency: 433920000\n".toByteArray()

        fun buildReadResp(id: Int, chunk: ByteArray, hasNext: Boolean): ByteArray {
            val fileMsg = ByteArrayOutputStream().apply {
                write(FlipperRpc.encodeVarint((4 shl 3) or 2))
                write(FlipperRpc.encodeVarint(chunk.size))
                write(chunk)
            }.toByteArray()
            val readResp = ByteArrayOutputStream().apply {
                write(FlipperRpc.encodeVarint((1 shl 3) or 2))
                write(FlipperRpc.encodeVarint(fileMsg.size))
                write(fileMsg)
            }.toByteArray()
            return FlipperRpc.buildMainMessage(commandId = id, hasNext = hasNext, contentField = 10, content = readResp)
        }

        engine.onIndicationBytes(buildReadResp(cmdId, part1, hasNext = true))
        assertNull(loadedBytes, "Must wait until final chunk (hasNext=false)")
        engine.onIndicationBytes(buildReadResp(cmdId, part2, hasNext = false))

        assertNull(errorMsg)
        val parsed = SubGhzSettingsParser.parse(assertNotNull(loadedBytes).decodeToString())
        assertEquals(433_920_000L, parsed.defaultFrequency)
        assertTrue(parsed.addStandardFrequencies)

        // Verify non-OK command_status (e.g. 7 = ERROR_STORAGE_NOT_EXIST) surfaces clean failure
        var err2: Throwable? = null
        val cmdId2 = engine.readFile("/ext/missing") { res -> err2 = res.exceptionOrNull() }
        val errBody = ByteArrayOutputStream().apply {
            write(FlipperRpc.encodeVarint((1 shl 3) or 0)); write(FlipperRpc.encodeVarint(cmdId2))
            write(FlipperRpc.encodeVarint((2 shl 3) or 0)); write(FlipperRpc.encodeVarint(7)) // ERROR_STORAGE_NOT_EXIST
        }.toByteArray()
        val errWire = ByteArrayOutputStream().apply {
            write(FlipperRpc.encodeVarint(errBody.size)); write(errBody)
        }.toByteArray()
        engine.onIndicationBytes(errWire)
        assertNotNull(err2)
        assertTrue(err2!!.message!!.contains("ERROR_STORAGE_NOT_EXIST"))
    }

    @Test fun storageListOverBleRpcReassemblesDirectoriesAndFilesSorted() {
        val sent = mutableListOf<ByteArray>()
        val engine = FlipperBleRpcEngine(sendChunk = { chunk -> sent.add(chunk); true })
        engine.onMtuChanged(512)
        engine.onOverflowBytes(ByteBuffer.allocate(4).putInt(2048).array())

        var entries: List<FlipperCli.StorageEntry>? = null
        val cmdId = engine.listDirectory("/ext") { res -> entries = res.getOrNull() }

        val reqAcc = RpcAccumulator().apply { sent.forEach { append(it) } }
        val req = FlipperRpc.parseMainResponse(reqAcc.tryReadMessage()!!)
        assertEquals(cmdId, req.commandId)
        assertEquals(7, req.contentField) // storage_list_request

        fun encodeFileEntry(isDir: Boolean, name: String, size: Int): ByteArray {
            val nameBytes = name.toByteArray(Charsets.UTF_8)
            val file = ByteArrayOutputStream().apply {
                if (isDir) { write(FlipperRpc.encodeVarint((1 shl 3) or 0)); write(1) }
                if (nameBytes.isNotEmpty()) {
                    write(FlipperRpc.encodeVarint((2 shl 3) or 2))
                    write(FlipperRpc.encodeVarint(nameBytes.size))
                    write(nameBytes)
                }
                if (size > 0) {
                    write(FlipperRpc.encodeVarint((3 shl 3) or 0))
                    write(FlipperRpc.encodeVarint(size))
                }
            }.toByteArray()
            return ByteArrayOutputStream().apply {
                write(FlipperRpc.encodeVarint((1 shl 3) or 2))
                write(FlipperRpc.encodeVarint(file.size))
                write(file)
            }.toByteArray()
        }

        val chunk1 = encodeFileEntry(isDir = false, name = "Manifest", size = 29995) +
            encodeFileEntry(isDir = true, name = "subghz", size = 0)
        val chunk2 = encodeFileEntry(isDir = true, name = "apps", size = 0) +
            encodeFileEntry(isDir = false, name = "favorites.txt", size = 42)

        engine.onIndicationBytes(FlipperRpc.buildMainMessage(cmdId, hasNext = true, contentField = 8, content = chunk1))
        assertNull(entries)
        engine.onIndicationBytes(FlipperRpc.buildMainMessage(cmdId, hasNext = false, contentField = 8, content = chunk2))

        val list = assertNotNull(entries)
        assertEquals(listOf("apps", "subghz", "favorites.txt", "Manifest"), list.map { it.name })
        assertTrue(list[0].isDir && list[1].isDir)
        assertFalse(list[2].isDir)
        assertEquals(29995L, list[3].sizeBytes)
    }
}
