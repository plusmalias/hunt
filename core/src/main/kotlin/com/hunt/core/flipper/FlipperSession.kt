package com.hunt.core.flipper

import com.hunt.core.marauder.MarauderPort

/**
 * Drives the Flipper Zero serial CLI over a [MarauderPort] (USB CDC-ACM on Android; a fake in tests). Pure and
 * coroutine-free so it unit-tests on the JVM — the platform runs it on its own thread.
 *
 * Request/response: the CLI echoes the command, prints output, then a `>: ` prompt. We submit one command at a
 * time terminated by a single CR, accumulate bytes until the prompt returns (or a timeout), then strip the echo
 * and prompt via [FlipperCli].
 *
 * TERMINATOR: carriage return only (`\r`). The Flipper CLI submits on CR; sending `\r\n` makes the firmware see a
 * second (empty) Enter and emit an extra prompt, which throws every subsequent response off by one.
 */
class FlipperSession(
    private val port: MarauderPort,
    private val nowMs: () -> Long = { System.currentTimeMillis() },
) {
    companion object { const val CR = "\r" }

    /** Read whatever is buffered right now, draining for up to [idleMs] of silence. */
    private fun drain(idleMs: Long): String {
        val sb = StringBuilder()
        var lastData = nowMs()
        while (nowMs() - lastData < idleMs) {
            val chunk = port.read(4096)
            if (chunk.isNotEmpty()) { sb.append(String(chunk, Charsets.UTF_8)); lastData = nowMs() }
        }
        return sb.toString()
    }

    /**
     * Consume the connect banner up to the first prompt (a nudge CR is sent to provoke it). Returns true if the
     * prompt was seen — i.e. the CLI is ready.
     */
    fun handshake(timeoutMs: Long = 2500): Boolean {
        port.write(CR.toByteArray())
        val sb = StringBuilder()
        val deadline = nowMs() + timeoutMs
        while (nowMs() < deadline) {
            val chunk = port.read(4096)
            if (chunk.isNotEmpty()) {
                sb.append(String(chunk, Charsets.UTF_8))
                if (FlipperCli.isComplete(sb.toString())) return true
            }
        }
        return FlipperCli.isComplete(sb.toString())
    }

    /** Send [cmd], accumulate output until the prompt returns (or [timeoutMs]), and return the cleaned response. */
    fun command(cmd: String, timeoutMs: Long = 3000): String {
        drain(20)                                   // discard any stray bytes before issuing
        port.write((cmd + CR).toByteArray())
        val sb = StringBuilder()
        val deadline = nowMs() + timeoutMs
        while (nowMs() < deadline) {
            val chunk = port.read(4096)
            if (chunk.isNotEmpty()) {
                sb.append(String(chunk, Charsets.UTF_8))
                if (FlipperCli.isComplete(sb.toString())) break
            }
        }
        return FlipperCli.cleanResponse(cmd, sb.toString())
    }

    /** `device_info` parsed into a key/value map (model, firmware, radio stack, …). */
    fun deviceInfo(timeoutMs: Long = 3000): Map<String, String> =
        FlipperCli.parseInfo(command("device_info", timeoutMs))

    /**
     * Run a STREAMING command (`subghz rx <freq> <dev>`, `rfid read` …) that emits lines until stopped. Sends
     * [cmd], then delivers each complete line (ANSI-stripped) to [onLine] until [shouldStop] returns true or
     * [maxMs] elapses, then sends Ctrl-C to leave the receiver/subshell. The echoed command line is skipped.
     *
     * This is the model the sub-GHz / RFID / NFC-subshell detectors need — unlike [command] these never return to
     * a prompt on their own. Pure/coroutine-free; the platform calls this on its own thread.
     */
    fun stream(cmd: String, maxMs: Long = 30_000, shouldStop: () -> Boolean = { false }, onLine: (String) -> Unit) {
        drain(20)
        port.write((cmd + CR).toByteArray())
        val sb = StringBuilder()
        var sawEcho = false
        val deadline = nowMs() + maxMs
        while (nowMs() < deadline && !shouldStop()) {
            val chunk = port.read(4096)
            if (chunk.isEmpty()) continue
            sb.append(FlipperCli.stripAnsi(String(chunk, Charsets.UTF_8).replace("\r", "")))
            var nl = sb.indexOf("\n")
            while (nl >= 0) {
                val line = sb.substring(0, nl); sb.delete(0, nl + 1)
                if (!sawEcho && line.trim() == cmd.trim()) sawEcho = true   // drop the echoed command once
                else if (line.isNotEmpty()) onLine(line)
                nl = sb.indexOf("\n")
            }
        }
        port.write(byteArrayOf(0x03))                 // Ctrl-C: stop the receiver / leave the subshell
    }
}
