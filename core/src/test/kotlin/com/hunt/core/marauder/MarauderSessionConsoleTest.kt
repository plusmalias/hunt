package com.hunt.core.marauder

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Sniffs that emit raw (unparsed) lines — sigmon, packetcount, sniffraw, pmkid, sae, skimmer and status text —
 * must still reach the console, or the ESP tab looks like "nothing happens". This locks that passthrough.
 */
class MarauderSessionConsoleTest {

    private class OneShotPort(line: String) : MarauderPort {
        private var data: ByteArray? = line.toByteArray(Charsets.US_ASCII)
        override val isOpen = true
        override fun write(bytes: ByteArray) {}
        override fun read(max: Int): ByteArray { val d = data; data = null; return d ?: ByteArray(0) }
        override fun close() {}
    }

    private fun feed(raw: String): List<String> {
        val console = mutableListOf<String>()
        val s = MarauderSession(OneShotPort(raw), onRaw = { console.add(it) })
        s.start(); s.pump()
        return console
    }

    @Test fun rawSniffLineReachesConsole() {
        val console = feed("Ch 6: 142 pkts/s\n")
        assertTrue("raw line should be shown: $console", console.any { it == "Ch 6: 142 pkts/s" })
    }

    @Test fun blankLinesAreNotPushed() {
        val console = feed("real line\n\n   \n")
        assertTrue(console.any { it == "real line" })
        assertFalse("blank/whitespace lines should be dropped", console.any { it.isBlank() })
    }

    @Test fun structuredDeauthIsSummarised() {
        // A parsed deauth line is shown as a tidy summary, not the raw frame.
        val console = feed("-40 Ch: 6 BSSID: AA:BB:CC:DD:EE:FF -> 11:22:33:44:55:66\n")
        assertTrue("deauth summary expected: $console", console.any { it.startsWith("DEAUTH") })
    }
}
