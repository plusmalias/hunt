package com.hunt.core.map

/**
 * Walk-to-walk comparison ("what is new here since my earlier baseline walk?"),
 * inspired by Fieldwatch SitDiff. Pure Kotlin, JVM-tested.
 */
object WalkDiff {

    data class Result(
        /** Devices seen in the current walk that were NOT in the baseline (threats first, then strongest). */
        val added: List<MapItem>,
        /** Devices present in both baseline and current walks (recurring / fixed infrastructure). */
        val persistent: List<MapItem>,
        /** Devices seen in the baseline that did not reappear in the current walk. */
        val removed: List<MapItem>,
    ) {
        val newThreats: List<MapItem> get() = added.filter { it.category.threat }
        val persistentThreats: List<MapItem> get() = persistent.filter { it.category.threat }
        fun summary(): String = "${added.size} new (${newThreats.size} threats) · ${persistent.size} persistent · ${removed.size} gone"
    }

    /** Compare two capture lists by unique (layer, id) key. */
    fun compare(baseline: List<MapItem>, current: List<MapItem>): Result {
        val baseKeys = baseline.associateBy { MapAgg.key(it.layer, it.id) }
        val currKeys = current.associateBy { MapAgg.key(it.layer, it.id) }
        val order = compareByDescending<MapItem> { it.category.threat }.thenByDescending { it.bestRssi }
        val added = currKeys.filterKeys { it !in baseKeys }.values.sortedWith(order)
        val persistent = currKeys.filterKeys { it in baseKeys }.values.sortedWith(order)
        val removed = baseKeys.filterKeys { it !in currKeys }.values.sortedWith(order)
        return Result(added, persistent, removed)
    }

    /**
     * Split a single persistent map store around [splitEpochS] (e.g. start of today's walk):
     * - baseline = items first seen before [splitEpochS]
     * - current = items last seen at or after [splitEpochS]
     * Items seen both before and after [splitEpochS] land in [Result.persistent]; items whose
     * first sighting is at or after [splitEpochS] land in [Result.added].
     */
    fun since(allItems: List<MapItem>, splitEpochS: Double): Result {
        val baseline = allItems.filter { it.firstT < splitEpochS }
        val current = allItems.filter { it.lastT >= splitEpochS }
        return compare(baseline, current)
    }
}
