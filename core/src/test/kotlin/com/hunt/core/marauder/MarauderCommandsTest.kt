package com.hunt.core.marauder

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The command catalog is what Hunt's ESP tab sends to a real Marauder board, so the exact CLI strings matter.
 * These lock down the evil-portal launch sequence (which must give the AP an ESSID or it won't broadcast) and
 * the commands added from the v1.10.2 firmware usage.
 */
class MarauderCommandsTest {

    @Test fun evilPortalStart_inlineHtml_pushedOverSerialThenStart() {
        // No SD card: the page is pushed with sethtmlstr, then the portal starts (no -w).
        assertEquals(
            listOf("ssid -a -n Free WiFi", "evilportal -c sethtmlstr <html>hi</html>", "evilportal -c start"),
            MarauderCommands.evilPortalStart("Free WiFi", htmlInline = "<html>hi</html>"),
        )
    }

    @Test fun evilPortalStart_sdFile_usesMinusW() {
        assertEquals(
            listOf("ssid -a -n Free Airport WiFi", "evilportal -c start -w coffee-shop.html"),
            MarauderCommands.evilPortalStart("Free Airport WiFi", htmlFile = "coffee-shop.html"),
        )
    }

    @Test fun evilPortalStart_nameOnly_startsWithoutHtmlFlag() {
        assertEquals(
            listOf("ssid -a -n MyPortal", "evilportal -c start"),
            MarauderCommands.evilPortalStart("  MyPortal  "),
        )
    }

    @Test fun evilPortalStart_noName_hasNoSsidLine() {
        // Without a name the SSID list isn't seeded (the user may rely on /ap.config.txt instead).
        assertEquals(
            listOf("evilportal -c start -w p.html"),
            MarauderCommands.evilPortalStart("", htmlFile = "p.html"),
        )
    }

    @Test fun portalTemplatesAreSingleLineForms() {
        assertTrue(PortalTemplates.all.isNotEmpty())
        for (t in PortalTemplates.all) {
            assertFalse(t.html.contains("\n"), "template ${t.id} must be one line for sethtmlstr")
            // Must POST a captured field to /get. Not every lure uses a password (some harvest email/room/phone),
            // but every one carries the `email` field Marauder logs, so capture always works.
            assertTrue(t.html.contains("<form") && t.html.contains("action=\"/get\"") && t.html.contains("name=\"email\""),
                "template ${t.id} needs a /get form with an email field")
        }
    }

    @Test fun evilPortalCatalogLineMatchesStartSequence() {
        val cmd = MarauderCommands.byId.getValue("evilportal")
        assertEquals("evilportal -c start -w coffee-shop.html", cmd.line(mapOf("-w" to "coffee-shop.html")))
        assertTrue(cmd.tx)
    }

    @Test fun sethtml_isNotTransmit_andBuildsLine() {
        val cmd = MarauderCommands.byId.getValue("evilportal_sethtml")
        assertFalse(cmd.tx)   // setting the page doesn't put anything on the air
        assertEquals("evilportal -c sethtml login.html", cmd.line(mapOf("" to "login.html")))
    }

    @Test fun addedFirmwareCommandsExist() {
        for (id in listOf("clonestamac", "save_ssid", "load_ssid", "wardrive_sta", "wardrive_flock", "info_ap")) {
            assertNotNull(MarauderCommands.byId[id], "missing command $id")
        }
        assertEquals("clonestamac -s", MarauderCommands.byId.getValue("clonestamac").line())
        assertEquals("clonestamac -s 3", MarauderCommands.byId.getValue("clonestamac").line(mapOf("" to "3")))
        assertEquals("wardrive -s", MarauderCommands.byId.getValue("wardrive_sta").line())
        assertEquals("info -a 2", MarauderCommands.byId.getValue("info_ap").line(mapOf("" to "2")))
    }

    @Test fun spoofAndKarmaBuildIndexedLines() {
        // Spoof is driven by the selected AP's board index; karma by a captured probe index.
        assertEquals("spoofat -t 4", MarauderCommands.byId.getValue("spoofat").line(mapOf("" to "4")))
        assertEquals("karma -p 2", MarauderCommands.byId.getValue("karma").line(mapOf("-p" to "2")))
        assertTrue(MarauderCommands.byId.getValue("spoofat").tx)
        assertTrue(MarauderCommands.byId.getValue("karma").tx)
    }

    @Test fun wardriveVariantsFeedEngine() {
        assertTrue(MarauderCommands.byId.getValue("wardrive_sta").feedsEngine)
        assertTrue(MarauderCommands.byId.getValue("wardrive_flock").feedsEngine)
    }
}
