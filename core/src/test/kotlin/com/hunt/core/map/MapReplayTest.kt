package com.hunt.core.map

import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Imports a real phone session folder (track.csv, radios.csv, events.jsonl) the way the app's capture map does and
 * prints what would be placed. Skipped unless HUNT_MAP_REPLAY points at a session folder:
 *
 *   HUNT_MAP_REPLAY=/path/sessions/20261109-115925 gradle --offline :core:test --tests '*MapReplayTest*' -i
 */
class MapReplayTest {
    @Test fun replay() {
        val dir = File(System.getenv("HUNT_MAP_REPLAY") ?: return)
        val track = File(dir, "track.csv").useLines { MapAgg.parseTrack(it) }
        val radios = File(dir, "radios.csv").useLines { MapAgg.parseRadios(it) }
        val events = File(dir, "events.jsonl").takeIf { it.exists() }?.useLines { l -> l.mapNotNull { MapAgg.parseEvent(it) }.toList() }.orEmpty()
        val items = HashMap<String, MapItem>()
        val placed = MapAgg.importSession(items, track, radios)
        println("MAP_REPLAY track=${track.size} radios=${radios.size} placed=$placed items=${items.size} events=${events.size}")
        for ((layer, xs) in items.values.groupBy { it.layer })
            println("MAP_REPLAY $layer ${xs.size}: " + xs.groupingBy { it.kind }.eachCount().entries.sortedByDescending { it.value }.joinToString { "${it.key}=${it.value}" })
        println("MAP_REPLAY events: " + events.groupingBy { it.kind }.eachCount())
        assertTrue(placed > 0 || radios.isEmpty())
    }
}
