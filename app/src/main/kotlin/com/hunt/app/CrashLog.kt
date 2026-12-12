package com.hunt.app

import android.content.Context
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Keeps the stack trace of a crash on the phone (files/crash/<time>.txt) so a field crash can be diagnosed
 * afterwards. Nothing is sent anywhere; Settings shows the last one and can share it as text.
 */
object CrashLog {
    @Volatile private var installed = false

    fun dir(ctx: Context) = File(ctx.getExternalFilesDir(null), "crash")

    fun install(ctx: Context) {
        if (installed) return
        installed = true
        val app = ctx.applicationContext
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            runCatching {
                val d = dir(app).apply { mkdirs() }
                val name = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
                File(d, "$name.txt").writeText("Hunt crash $name\nthread: ${t.name}\n\n" + android.util.Log.getStackTraceString(e))
                // Keep the newest 10.
                d.listFiles()?.sortedByDescending { it.name }?.drop(10)?.forEach { it.delete() }
            }
            prev?.uncaughtException(t, e)
        }
    }

    /** Newest crash file, or null. */
    fun last(ctx: Context): File? = dir(ctx).listFiles()?.filter { it.name.endsWith(".txt") }?.maxByOrNull { it.name }
}

/** Session storage on the phone: how much is used / free, and manual clean-up of old walks. */
object Sessions {
    fun root(ctx: Context) = File(ctx.getExternalFilesDir(null), "sessions")

    data class Usage(val walks: Int, val usedBytes: Long, val freeBytes: Long)

    fun usage(ctx: Context): Usage {
        val dirs = root(ctx).listFiles()?.filter { it.isDirectory }.orEmpty()
        val used = dirs.sumOf { d -> d.listFiles()?.sumOf { it.length() } ?: 0L }
        return Usage(dirs.size, used, root(ctx).let { if (it.exists()) it.usableSpace else ctx.getExternalFilesDir(null)?.usableSpace ?: 0L })
    }

    /** Walk folders (named yyyyMMdd-HHmmss) older than [days], never [keep] (the walk being recorded). */
    fun olderThan(ctx: Context, days: Int, keep: String?): List<File> {
        val cut = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date(System.currentTimeMillis() - days * 86_400_000L))
        return root(ctx).listFiles()?.filter { it.isDirectory && it.name != keep && it.name.matches(Regex("\\d{8}-\\d{6}")) && it.name < cut }.orEmpty()
    }

    fun delete(dirs: List<File>): Int = dirs.count { it.deleteRecursively() }

    /** Newest walk folder (the one being recorded, when recording). */
    fun newest(ctx: Context): File? = root(ctx).listFiles()?.filter { it.isDirectory }?.maxByOrNull { it.name }

    /**
     * Zip one walk (events, track, radios, sweeps, IQ captures) into the phone's Downloads folder as
     * Hunt-<walk>.zip. Stays on the phone: nothing is uploaded. Returns the file name, or throws.
     */
    fun exportZip(ctx: Context, walk: File): String {
        val name = "Hunt-${walk.name}.zip"
        val values = android.content.ContentValues().apply {
            put(android.provider.MediaStore.Downloads.DISPLAY_NAME, name)
            put(android.provider.MediaStore.Downloads.MIME_TYPE, "application/zip")
            put(android.provider.MediaStore.Downloads.IS_PENDING, 1)
        }
        val cr = ctx.contentResolver
        val uri = cr.insert(android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: error("Downloads is not available")
        try {
            cr.openOutputStream(uri)!!.use { out ->
                java.util.zip.ZipOutputStream(out.buffered(1 shl 16)).use { zip ->
                    for (f in walk.listFiles().orEmpty().filter { it.isFile }.sortedBy { it.name }) {
                        zip.putNextEntry(java.util.zip.ZipEntry("${walk.name}/${f.name}"))
                        f.inputStream().use { it.copyTo(zip, 1 shl 16) }
                        zip.closeEntry()
                    }
                }
            }
            cr.update(uri, android.content.ContentValues().apply { put(android.provider.MediaStore.Downloads.IS_PENDING, 0) }, null, null)
        } catch (e: Exception) { runCatching { cr.delete(uri, null, null) }; throw e }
        return name
    }

    /** Save an exported UTF-8 text document (WiGLE CSV, GeoJSON, KML, RSI-1 JSON) into the phone's Downloads folder. */
    fun exportTextToDownloads(ctx: Context, fileName: String, mimeType: String, content: String): String {
        val values = android.content.ContentValues().apply {
            put(android.provider.MediaStore.Downloads.DISPLAY_NAME, fileName)
            put(android.provider.MediaStore.Downloads.MIME_TYPE, mimeType)
            put(android.provider.MediaStore.Downloads.IS_PENDING, 1)
        }
        val cr = ctx.contentResolver
        val uri = cr.insert(android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: error("Downloads is not available")
        try {
            cr.openOutputStream(uri)!!.use { out -> out.write(content.toByteArray(Charsets.UTF_8)) }
            cr.update(uri, android.content.ContentValues().apply { put(android.provider.MediaStore.Downloads.IS_PENDING, 0) }, null, null)
        } catch (e: Exception) { runCatching { cr.delete(uri, null, null) }; throw e }
        return fileName
    }
}

/** Persistent user-imported RSI-1 signature rules overlaid dynamically onto FingerprintDb.bundled. */
object UserSignatures {
    private fun storeFile(ctx: Context) = File(ctx.filesDir, "user_signatures.tsv")

    fun loadIntoDb(ctx: Context): Int {
        val f = storeFile(ctx)
        if (!f.exists()) {
            com.hunt.core.detect.FingerprintDb.clearUserRules()
            Hub.userSigCount.value = 0
            return 0
        }
        val rows = runCatching { com.hunt.core.detect.FingerprintDb.parse(f.readText()).allRows }.getOrDefault(emptyList())
        com.hunt.core.detect.FingerprintDb.setUserRules(rows)
        Hub.userSigCount.value = rows.size
        return rows.size
    }

    /** Import rules from an RSI-1 JSON string, merge with any existing custom rules, and save locally. */
    fun importRsi(ctx: Context, json: String): Pair<Int, Int> {
        val parsed = com.hunt.core.detect.RsiCodec.parseRsi(json)
        if (parsed.isEmpty()) throw IllegalArgumentException("No valid RSI-1 rules found in file")
        val existing = com.hunt.core.detect.FingerprintDb.userRules()
        val seen = HashSet<String>(existing.size + parsed.size)
        val merged = ArrayList<com.hunt.core.detect.FingerprintDb.Fp>(existing.size + parsed.size)
        for (r in existing) {
            if (seen.add("${r.type}|${r.value}|${r.category}|${r.label}")) merged += r
        }
        var added = 0
        for (r in parsed) {
            if (seen.add("${r.type}|${r.value}|${r.category}|${r.label}")) { merged += r; added++ }
        }
        val clean = { s: String -> s.replace('\t', ' ').replace('\r', ' ').replace('\n', ' ') }
        storeFile(ctx).writeText(merged.joinToString("\n") {
            listOf(it.type, it.value, it.category, it.label, it.grade.name, it.source, it.note).joinToString("\t", transform = clean)
        } + "\n")
        com.hunt.core.detect.FingerprintDb.setUserRules(merged)
        Hub.userSigCount.value = merged.size
        return added to merged.size
    }

    /** Append hand-built rules (e.g. from a field capture) to the custom set; returns (added, total). */
    fun addRules(ctx: Context, rules: List<com.hunt.core.detect.FingerprintDb.Fp>): Pair<Int, Int> {
        if (rules.isEmpty()) return 0 to com.hunt.core.detect.FingerprintDb.userRules().size
        val existing = com.hunt.core.detect.FingerprintDb.userRules()
        val seen = HashSet<String>(existing.size + rules.size)
        val merged = ArrayList<com.hunt.core.detect.FingerprintDb.Fp>(existing.size + rules.size)
        for (r in existing) if (seen.add("${r.type}|${r.value}|${r.category}|${r.label}")) merged += r
        var added = 0
        for (r in rules) if (seen.add("${r.type}|${r.value}|${r.category}|${r.label}")) { merged += r; added++ }
        val clean = { s: String -> s.replace('\t', ' ').replace('\r', ' ').replace('\n', ' ') }
        storeFile(ctx).writeText(merged.joinToString("\n") {
            listOf(it.type, it.value, it.category, it.label, it.grade.name, it.source, it.note).joinToString("\t", transform = clean)
        } + "\n")
        com.hunt.core.detect.FingerprintDb.setUserRules(merged)
        Hub.userSigCount.value = merged.size
        return added to merged.size
    }

    fun clear(ctx: Context) {
        runCatching { storeFile(ctx).delete() }
        com.hunt.core.detect.FingerprintDb.clearUserRules()
        Hub.userSigCount.value = 0
    }
}
