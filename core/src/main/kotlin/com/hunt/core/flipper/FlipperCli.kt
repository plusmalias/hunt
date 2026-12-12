package com.hunt.core.flipper

/**
 * Pure parsing of the Flipper Zero USB serial CLI — no Android, no transport, fully unit-testable.
 *
 * The Flipper CLI echoes the command, prints human-readable output, then a `>: ` prompt. Over USB it
 * exposes the full CLI (device_info, subghz, nfc, rfid, gpio, storage, loader …); over BLE only protobuf
 * RPC is available (handled elsewhere). This object only turns CLI *text* into structured data.
 *
 * FIRMWARE-AGNOSTIC: the `>: ` prompt, the CR terminator and the base commands (device_info, storage, loader,
 * subghz, nfc, rfid) are part of the OFFICIAL firmware CLI that every big fork inherits — Unleashed (ARF is
 * built on it), RogueMaster, Momentum/Xtreme. Forks add commands and fields but don't remove the base ones, and
 * [parseInfo] tolerates any field set, so this works across all of them without per-firmware branches.
 */
object FlipperCli {
    const val PROMPT = ">: "

    // The Flipper CLI prints ">: " as its prompt, but match it tolerantly (optional trailing whitespace)
    // so reads are robust to line-ending and trailing-space variance across firmware/transports.
    private val PROMPT_RE = Regex(">:[ \\t]*$", RegexOption.MULTILINE)
    // The CLI colourises output with ANSI SGR escapes (e.g. help, errors) — strip them before parsing/display.
    private val ANSI_RE = Regex("\u001B\\[[0-9;]*m")

    /** Remove ANSI colour escapes (seen on real hardware in `help`, error lines, etc.). */
    fun stripAnsi(s: String): String = s.replace(ANSI_RE, "")

    /** True once a full CLI response has arrived (the prompt is back), so a reader knows to stop. */
    fun isComplete(buffer: String): Boolean = PROMPT_RE.containsMatchIn(stripAnsi(buffer.replace("\r", "")))

    /** Strip ANSI colour, the echoed command line, and the trailing `>: ` prompt from a raw CLI response. */
    fun cleanResponse(cmd: String, raw: String): String {
        var s = stripAnsi(raw.replace("\r", ""))
        val firstNl = s.indexOf('\n')
        if (firstNl >= 0 && s.substring(0, firstNl).trim() == cmd.trim()) s = s.substring(firstNl + 1)
        s = s.replace(PROMPT_RE, "")
        return s.trim('\n', ' ', '\t')
    }

    /**
     * Parse `device_info` / `power_info` style output into an ordered map. Lines are `key : value` or
     * `key: value`; blank lines, the echoed command and the prompt are ignored.
     */
    fun parseInfo(text: String): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        for (raw in stripAnsi(text).lineSequence()) {
            val line = raw.replace("\r", "").trim()
            if (line.isEmpty() || line == PROMPT.trim() || line.startsWith(">:")) continue
            val i = line.indexOf(':')
            if (i <= 0) continue
            val k = line.substring(0, i).trim()
            val v = line.substring(i + 1).trim()
            if (k.isNotEmpty()) out[k] = v
        }
        return out
    }

    /** One entry from `storage list <path>`: a dir or a file with a byte size. */
    data class StorageEntry(val name: String, val isDir: Boolean, val sizeBytes: Long?)

    /**
     * Parse `storage list /ext` output. Real format (tab-indented): `[D] name` for a directory, `[F] name 1234b`
     * for a file (size suffixed with `b`). Lines without a `[D]`/`[F]` marker are ignored.
     */
    fun parseStorageList(text: String): List<StorageEntry> {
        val out = ArrayList<StorageEntry>()
        for (raw in stripAnsi(text).lineSequence()) {
            val line = raw.trim()
            val dir = line.startsWith("[D]")
            val file = line.startsWith("[F]")
            if (!dir && !file) continue
            val rest = line.substring(3).trim()
            if (dir) { out += StorageEntry(rest, true, null); continue }
            // file: "name maybe with spaces 1234b" — size is the last token ending in 'b'
            val lastSpace = rest.lastIndexOf(' ')
            if (lastSpace > 0 && rest.substring(lastSpace + 1).endsWith("b")) {
                val size = rest.substring(lastSpace + 1).removeSuffix("b").toLongOrNull()
                out += StorageEntry(rest.substring(0, lastSpace).trim(), false, size)
            } else out += StorageEntry(rest, false, null)
        }
        return out
    }

    /**
     * Parse `loader list` output into section → app names. Real format: section header lines ending in `:`
     * (`Apps:`, `Int Settings:`, `Ext Settings:`) followed by tab-indented app names.
     */
    fun parseLoaderList(text: String): Map<String, List<String>> {
        val out = LinkedHashMap<String, MutableList<String>>()
        var section = "Apps"
        for (raw in stripAnsi(text).lineSequence()) {
            if (raw.isBlank()) continue
            val trimmed = raw.trim()
            val indented = raw != trimmed            // app names are tab/space indented under a header
            if (!indented && trimmed.endsWith(":")) { section = trimmed.removeSuffix(":").trim(); out.getOrPut(section) { ArrayList() }; continue }
            if (trimmed == PROMPT.trim() || trimmed.startsWith(">:")) continue
            out.getOrPut(section) { ArrayList() }.add(trimmed)
        }
        return out.filterValues { it.isNotEmpty() }
    }

    /** A short, human summary from parsed device_info for the tab header. */
    fun summary(info: Map<String, String>): String {
        val model = info["hardware_model"] ?: info["hardware_name"] ?: "Flipper"
        val fw = info["firmware_version"] ?: info["firmware_commit"] ?: info["protobuf_version"]
        val name = info["device_name"] ?: info["hardware_name"]
        return buildString {
            append(model)
            if (name != null) append(" “$name”")
            if (fw != null) append(" · fw $fw")
        }
    }
}
