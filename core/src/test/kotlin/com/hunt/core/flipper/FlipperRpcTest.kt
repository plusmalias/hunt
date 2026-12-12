package com.hunt.core.flipper

import java.io.ByteArrayOutputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FlipperRpcTest {
    @Test fun inputEventRoundTripsThroughMainMessage() {
        val msg = FlipperRpc.buildSendInput(7, FlipperRpc.KEY_OK, FlipperRpc.TYPE_SHORT)
        // Strip the varint length prefix via the accumulator, then parse.
        val acc = RpcAccumulator(); acc.append(msg)
        val body = acc.tryReadMessage()!!
        val resp = FlipperRpc.parseMainResponse(body)
        assertEquals(7, resp.commandId)
        assertEquals(23, resp.contentField)   // gui_send_input_event_request
    }

    @Test fun startAndStopStreamHaveCorrectContentFields() {
        fun field(msg: ByteArray): Int {
            val acc = RpcAccumulator(); acc.append(msg)
            return FlipperRpc.parseMainResponse(acc.tryReadMessage()!!).contentField
        }
        assertEquals(20, field(FlipperRpc.buildStartScreenStream(1)))
        assertEquals(21, field(FlipperRpc.buildStopScreenStream(2)))
        assertEquals(19, field(FlipperRpc.buildStopSession(3)))
    }

    @Test fun accumulatorReassemblesSplitFrameAndSplitsTwoFramesInOneChunk() {
        val m1 = FlipperRpc.buildStartScreenStream(1)
        val m2 = FlipperRpc.buildStopScreenStream(2)
        val acc = RpcAccumulator()
        // frame split across two appends
        acc.append(m1.copyOfRange(0, 1)); assertNull(acc.tryReadMessage())
        acc.append(m1.copyOfRange(1, m1.size))
        assertEquals(20, FlipperRpc.parseMainResponse(acc.tryReadMessage()!!).contentField)
        // two frames in one append
        acc.append(m1 + m2)
        assertEquals(20, FlipperRpc.parseMainResponse(acc.tryReadMessage()!!).contentField)
        assertEquals(21, FlipperRpc.parseMainResponse(acc.tryReadMessage()!!).contentField)
        assertNull(acc.tryReadMessage())
    }

    @Test fun accumulatorResyncsOnImplausibleLength() {
        val acc = RpcAccumulator()
        acc.append(byteArrayOf(0xC0.toByte(), 0x84.toByte(), 0x3D, 0x00))   // varint 1,000,000 — way over any real frame
        assertNull(acc.tryReadMessage())                                     // implausible → buffer reset (resync)
        acc.append(FlipperRpc.buildStartScreenStream(5))                     // a real frame still parses afterward
        assertEquals(20, FlipperRpc.parseMainResponse(acc.tryReadMessage()!!).contentField)
    }

    @Test fun parsesScreenFrameDataAndOrientation() {
        val frame = ByteArray(FlipperScreenDecode.DATA_SIZE)
        frame[133] = (1 shl 1).toByte()                 // pixel (x=5, y=9): byteIndex=(9/8)*128+5=133, bit=1
        val content = ByteArrayOutputStream()
        content.write(0x0A); content.write(FlipperRpc.encodeVarint(frame.size)); content.write(frame)  // field1 data (wire 2)
        content.write(0x10); content.write(3)           // field2 orientation=3 (wire 0)
        val sf = FlipperRpc.parseScreenFrame(content.toByteArray())
        assertEquals(3, sf.orientation)
        assertEquals(FlipperScreenDecode.DATA_SIZE, sf.data.size)
    }

    @Test fun screenDecodeLightsExpectedPixels() {
        val data = ByteArray(FlipperScreenDecode.DATA_SIZE)
        data[0] = 0x01                                  // byte 0 bit 0 → pixel (0,0)
        data[133] = (1 shl 1).toByte()                  // pixel (5,9)
        val grid = FlipperScreenDecode.decode(data, 0)!!
        assertTrue(grid[0 * FlipperScreenDecode.WIDTH + 0])
        assertTrue(grid[9 * FlipperScreenDecode.WIDTH + 5])
        assertTrue(!grid[1 * FlipperScreenDecode.WIDTH + 0])   // an untouched pixel is OFF
    }

    @Test fun screenDecodeRejectsShortFrame() {
        assertNull(FlipperScreenDecode.decode(ByteArray(10), 0))
    }
}
