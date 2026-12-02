package com.hunt.desktop

import java.io.File
import java.util.concurrent.ConcurrentHashMap

/** Analyst investigation tag + free-form note attached to a captured device, aircraft, or fingerprint. */
data class DeviceNote(
    val id: String,
    val tag: String,      // "INVESTIGATING" | "THREAT" | "BENIGN" | "MINE"
    val note: String,
    val updatedT: Double,
)

/** Saved Listen frequency bookmark. */
data class ListenBookmark(
    val freqMHz: Double,
    val label: String,
    val am: Boolean = false,
)

/**
 * Local persistent store (`~/.hunt-desktop/annotations.json`) for:
 * - **My Devices (`mine`)**: MACs / BSSIDs / fingerprints marked as yours (suppressed from alerts & threats)
 * - **Investigation Notes & Tags (`notes`)**: analyst evidence tags & notes included in exported reports
 * - **Listen Bookmarks (`bookmarks`)**: saved NFM/AM radio monitor channels
 */
class UserAnnotations(private val dataDir: File) {
    private val lock = Any()
    private val mineFile = File(dataDir, "mine.txt")
    private val notesFile = File(dataDir, "notes.jsonl")
    private val bookmarksFile = File(dataDir, "bookmarks.jsonl")

    private val mineSet = ConcurrentHashMap.newKeySet<String>()
    private val notesMap = ConcurrentHashMap<String, DeviceNote>()
    private val bookmarksList = ArrayList<ListenBookmark>()

    init {
        dataDir.mkdirs()
        load()
    }

    private fun load() = synchronized(lock) {
        if (mineFile.isFile) {
            runCatching {
                mineFile.readLines().map { it.trim() }.filter { it.isNotEmpty() }.forEach { mineSet += it }
            }
        }
        if (notesFile.isFile) {
            runCatching {
                notesFile.readLines().forEach { line ->
                    if (line.isBlank()) return@forEach
                    val id = JsonUtil.getString(line, "id") ?: return@forEach
                    val tag = JsonUtil.getString(line, "tag") ?: "INVESTIGATING"
                    val note = JsonUtil.getString(line, "note") ?: ""
                    val t = JsonUtil.getDouble(line, "updated_t") ?: 0.0
                    notesMap[id] = DeviceNote(id, tag, note, t)
                }
            }
        }
        bookmarksList.clear()
        if (bookmarksFile.isFile) {
            runCatching {
                bookmarksFile.readLines().forEach { line ->
                    if (line.isBlank()) return@forEach
                    val f = JsonUtil.getDouble(line, "freq_mhz") ?: return@forEach
                    val lbl = JsonUtil.getString(line, "label") ?: "%.4f MHz".format(f)
                    val am = JsonUtil.getBool(line, "am") ?: false
                    bookmarksList += ListenBookmark(f, lbl, am)
                }
            }
        }
        if (bookmarksList.isEmpty()) {
            bookmarksList += defaultBookmarks()
        }
    }

    private fun defaultBookmarks() = listOf(
        ListenBookmark(477.4000, "AU UHF CB Ch 40 (Road / Trucks)", am = false),
        ListenBookmark(476.5250, "AU UHF CB Ch 5 (Emergency)", am = false),
        ListenBookmark(477.1250, "AU UHF CB Ch 29 (Highway)", am = false),
        ListenBookmark(156.8000, "Marine VHF Ch 16 (Distress)", am = false),
        ListenBookmark(121.5000, "Aviation Guard (AM)", am = true),
        ListenBookmark(126.7000, "Airband CTAF / Traffic (AM)", am = true),
        ListenBookmark(415.2500, "AU 400 MHz Gov Band Check", am = false),
    )

    fun mine(): Set<String> = mineSet.toSet()

    fun isMine(id: String): Boolean = id in mineSet

    fun setMine(id: String, mine: Boolean): Set<String> = synchronized(lock) {
        val clean = id.trim()
        if (clean.isNotEmpty()) {
            if (mine) mineSet += clean else mineSet -= clean
            runCatching { mineFile.writeText(mineSet.sorted().joinToString("\n") + if (mineSet.isEmpty()) "" else "\n") }
        }
        mineSet.toSet()
    }

    fun notes(): Map<String, DeviceNote> = notesMap.toMap()

    fun noteFor(id: String): DeviceNote? = notesMap[id]

    fun setNote(id: String, tag: String, note: String): DeviceNote? = synchronized(lock) {
        val clean = id.trim()
        if (clean.isEmpty()) return null
        val t = System.currentTimeMillis() / 1000.0
        val cleanTag = tag.trim().uppercase().ifEmpty { "INVESTIGATING" }
        val cleanNote = note.trim()
        val result = if (cleanNote.isEmpty() && cleanTag == "CLEAR") {
            notesMap.remove(clean)
            null
        } else {
            val dn = DeviceNote(clean, cleanTag, cleanNote, t)
            notesMap[clean] = dn
            if (cleanTag == "MINE") setMine(clean, true)
            dn
        }
        saveNotesLocked()
        result
    }

    private fun saveNotesLocked() {
        runCatching {
            val txt = notesMap.values.sortedByDescending { it.updatedT }.joinToString("\n") { n ->
                JsonUtil.obj("id" to n.id, "tag" to n.tag, "note" to n.note, "updated_t" to n.updatedT)
            }
            notesFile.writeText(if (txt.isEmpty()) "" else txt + "\n")
        }
    }

    fun bookmarks(): List<ListenBookmark> = synchronized(lock) { bookmarksList.toList() }

    fun toggleBookmark(freqMHz: Double, label: String, am: Boolean): List<ListenBookmark> = synchronized(lock) {
        val existing = bookmarksList.indexOfFirst { kotlin.math.abs(it.freqMHz - freqMHz) < 0.001 && it.am == am }
        if (existing >= 0) {
            bookmarksList.removeAt(existing)
        } else {
            bookmarksList.add(0, ListenBookmark(freqMHz, label.ifBlank { "%.4f MHz".format(freqMHz) }, am))
            if (bookmarksList.size > 32) bookmarksList.removeAt(bookmarksList.lastIndex)
        }
        runCatching {
            val txt = bookmarksList.joinToString("\n") { b ->
                JsonUtil.obj("freq_mhz" to b.freqMHz, "label" to b.label, "am" to b.am)
            }
            bookmarksFile.writeText(if (txt.isEmpty()) "" else txt + "\n")
        }
        bookmarksList.toList()
    }

    fun toJson(): String = JsonUtil.obj(
        "mine" to mine().sorted(),
        "notes" to notes().values.sortedByDescending { it.updatedT }.map { n ->
            JsonUtil.Raw(JsonUtil.obj("id" to n.id, "tag" to n.tag, "note" to n.note, "updated_t" to n.updatedT))
        },
        "bookmarks" to bookmarks().map { b ->
            JsonUtil.Raw(JsonUtil.obj("freq_mhz" to b.freqMHz, "label" to b.label, "am" to b.am))
        },
    )
}
