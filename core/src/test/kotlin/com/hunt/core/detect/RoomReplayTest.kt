package com.hunt.core.detect

import com.hunt.core.hackrf.RecFile
import java.io.File
import java.util.zip.GZIPInputStream
import kotlin.test.Test

/**
 * Replays a real Room Sweep recording (sweeps.rec.gz from a phone session) through [CameraDetector] and prints what
 * it would report, by kind and tier. Skipped unless HUNT_ROOM_REPLAY points at a recording:
 *
 *   HUNT_ROOM_REPLAY=/path/sweeps.rec.gz [HUNT_AIRPLANE=1] gradle --offline :core:test --tests '*RoomReplayTest*' -i
 */
class RoomReplayTest {
    @Test fun replay() {
        val path = System.getenv("HUNT_ROOM_REPLAY") ?: return
        val det = CameraDetector().apply { ownPhoneTransmitting = System.getenv("HUNT_AIRPLANE") != "1" }
        val last = LinkedHashMap<String, Finding>()
        var n = 0
        try {
            GZIPInputStream(File(path).inputStream()).use { input ->
                for (s in RecFile.sweeps(input)) {
                    if (s.mode != "room") continue
                    n++
                    for (f in det.update(s)) last[f.key] = f
                }
            }
        } catch (e: java.io.EOFException) {
            println("(recording truncated — the app was killed before closing it; replayed up to the cut)")
        }
        println("ROOM REPLAY: $n room sweeps, ${last.size} distinct findings")
        val counted = last.values.filter { it.tier != Tier.QUIET }
        println("  counted as candidates (NOTIFY/LOUD): ${counted.size}")
        for (f in last.values.sortedWith(compareBy({ it.kind }, { it.freqMHz })))
            println("  ${f.tier.name.padEnd(6)} ${f.kind.padEnd(14)} ${"%.1f".format(f.freqMHz).padStart(7)} MHz  ${f.title}")
    }
}
