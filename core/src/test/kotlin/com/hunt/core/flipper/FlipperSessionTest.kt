package com.hunt.core.flipper

import com.hunt.core.marauder.MarauderPort
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * A scripted [MarauderPort]: returns nothing until a command is written, then emits that command's canned
 * response chunk-by-chunk — modelling how the real device only replies after it receives a command, and how a
 * response (and its `>: ` prompt) can arrive split across several USB reads.
 */
private class FakeFlipperPort(
    private val script: Map<String, List<String>>,
    private val banner: List<String> = emptyList(),
) : MarauderPort {
    val written = StringBuilder()
    private val pending = ArrayDeque<ByteArray>()
    override val isOpen = true
    override fun write(bytes: ByteArray) {
        val s = String(bytes); written.append(s)
        val cmd = s.trim()
        val resp = if (cmd.isEmpty()) banner else script[cmd] ?: listOf("$cmd: command not found\r\n>: ")
        resp.forEach { pending.addLast(it.toByteArray()) }
    }
    override fun read(max: Int): ByteArray = if (pending.isEmpty()) ByteArray(0) else pending.removeFirst()
    override fun close() {}
}

class FlipperSessionTest {
    @Test fun handshakeConsumesBannerAndSeesPrompt() {
        val port = FakeFlipperPort(emptyMap(), banner = listOf("\r\nWelcome to Flipper Zero Command Line\r\n", "Firmware: Unleashed\r\n>: "))
        val s = FlipperSession(port)
        assertTrue(s.handshake())
        assertTrue(port.written.contains("\r"))   // a nudge CR was sent to provoke the prompt
    }

    @Test fun commandSendsCrTerminatorNotCrLf() {
        val port = FakeFlipperPort(mapOf("ps" to listOf("ps\r\n", "0x200abc svc\r\n>: ")))
        FlipperSession(port).command("ps")
        assertTrue(port.written.endsWith("ps\r"))
        assertFalse(port.written.contains("ps\r\n"))   // never CR+LF: that would double-trigger the prompt
    }

    @Test fun commandStripsEchoAndPromptAcrossSplitReads() {
        // device_info echo + fields + prompt, deliberately fragmented across reads incl. a split prompt.
        val port = FakeFlipperPort(mapOf("device_info" to listOf(
            "device_info\r\n",
            "hardware_model      : Flipper Zero\r\n",
            "firmware_origin     : Unleashed\r\nfirmware_version    : 1.3.4\r\n>",
            ": ",
        )))
        val out = FlipperSession(port).command("device_info")
        assertFalse(out.contains(">:"))
        assertTrue(out.startsWith("hardware_model"))
    }

    @Test fun deviceInfoParsesFieldsFromForkFirmware() {
        val port = FakeFlipperPort(mapOf("device_info" to listOf(
            "device_info\r\nhardware_model : Flipper Zero\r\nfirmware_origin : RogueMaster\r\nfirmware_version : 1.0.1\r\n>: ",
        )))
        val info = FlipperSession(port).deviceInfo()
        assertEquals("Flipper Zero", info["hardware_model"])
        assertEquals("RogueMaster", info["firmware_origin"])
    }

    @Test fun streamDeliversLinesSkipsEchoAndSendsCtrlCToStop() {
        // subghz rx-style streaming: echo, framing, then ongoing lines; stop after we've seen enough.
        val port = FakeFlipperPort(mapOf("subghz rx 433920000 0" to listOf(
            "subghz rx 433920000 0\r\n",
            "Listening at frequency: 433919830 device: 0. Press CTRL+C to stop\r\n",
            "\u001B[0;32mProtocol Princeton\u001B[0m\r\n", "Key: 00000012AB\r\n",
        )))
        val lines = ArrayList<String>()
        FlipperSession(port).stream("subghz rx 433920000 0", maxMs = 2000, shouldStop = { lines.size >= 3 }) { lines += it }
        assertFalse(lines.any { it.trim() == "subghz rx 433920000 0" })   // echo skipped
        assertTrue(lines.any { it.startsWith("Listening at frequency:") })
        assertTrue(lines.any { it == "Protocol Princeton" })              // ANSI stripped
        assertTrue(port.written.endsWith("\u0003"))                       // Ctrl-C sent to stop
    }

    @Test fun unknownCommandStillReturnsCleanlyWithinTimeout() {
        val port = FakeFlipperPort(emptyMap())   // falls back to "<cmd>: command not found\r\n>: "
        val out = FlipperSession(port).command("bogus", timeoutMs = 1000)
        assertTrue(out.contains("not found"))
    }
}
