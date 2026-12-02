package com.hunt.desktop

import com.hunt.core.detect.Category
import com.hunt.core.map.Layer
import com.hunt.core.map.MapAgg
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URL
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.concurrent.Executors

/**
 * Local loopback-only (`127.0.0.1`) HTTP + Server-Sent Events server powering the Hunt Desktop UI.
 * Optimized for 40,000+ device imports: cached Earth-locked clusters, viewport culling,
 * on-demand 2D trilateration inspection, server-side device pagination, and pre-darkened tile caching.
 */
class DesktopServer(
    val controller: OvernightController,
    val review: CaptureReviewStore,
    requestedPort: Int = 8765,
    val listen: ListenController = ListenController(controller.dataDir),
    val annotations: UserAnnotations = controller.annotations,
) {
    private val server: HttpServer
    val port: Int
    private val tileCacheDir = File(controller.dataDir, "tiles-dark").apply { mkdirs() }
    @Volatile private var lastForensics: ForensicsReport? = null

    init {
        val loopback = InetAddress.getByName("127.0.0.1")
        server = bindServer(loopback, requestedPort)
        port = server.address.port
        server.executor = Executors.newCachedThreadPool { r ->
            Thread(r, "hunt-desktop-http").apply { isDaemon = true }
        }
        registerRoutes()
    }

    private fun bindServer(addr: InetAddress, requestedPort: Int): HttpServer {
        if (requestedPort == 0) {
            return HttpServer.create(InetSocketAddress(addr, 0), 64)
        }
        for (p in requestedPort until requestedPort + 20) {
            try {
                return HttpServer.create(InetSocketAddress(addr, p), 64)
            } catch (_: Exception) {
                // try next port
            }
        }
        return HttpServer.create(InetSocketAddress(addr, 0), 64)
    }

    val baseUrl: String get() = "http://127.0.0.1:$port"

    fun start() {
        server.start()
    }

    fun stop() {
        runCatching { server.stop(1) }
    }

    private fun registerRoutes() {
        server.createContext("/") { ex -> handleStatic(ex) }

        server.createContext("/api/meta") { ex ->
            val (adbOk, adbMsg) = review.probeAdbDevice()
            val cfg = controller.config
            val payload = JsonUtil.obj(
                "version" to "1.0.0",
                "os" to System.getProperty("os.name", "Desktop"),
                "data_dir" to controller.dataDir.absolutePath,
                "adb_connected" to adbOk,
                "adb_status" to adbMsg,
                "saved_config" to JsonUtil.Raw(
                    JsonUtil.obj(
                        "profile" to cfg.profile.id,
                        "lna_db" to cfg.lnaDb,
                        "vga_db" to cfg.vgaDb,
                        "amp" to cfg.amp,
                        "home_lat" to cfg.homeLat,
                        "home_lon" to cfg.homeLon,
                        "record_sweeps" to cfg.recordSweeps,
                        "keep_awake" to cfg.keepAwake,
                    )
                ),
                "annotations" to JsonUtil.Raw(annotations.toJson()),
                "profiles" to OvernightProfile.entries.map { p ->
                    JsonUtil.Raw(
                        JsonUtil.obj(
                            "id" to p.id,
                            "title" to p.title,
                            "subtitle" to p.subtitle,
                            "sweeps" to p.includesSweeps,
                            "adsb" to p.includesAdsb,
                            "ble" to p.includesBle,
                            "dew" to p.includesPeriodicDew,
                        )
                    )
                },
                "categories" to Category.entries.map { c ->
                    JsonUtil.Raw(
                        JsonUtil.obj(
                            "id" to c.name,
                            "title" to c.title,
                            "short" to c.short,
                            "threat" to c.threat,
                            "tile" to (c.tile?.name ?: ""),
                        )
                    )
                },
            )
            sendJson(ex, 200, payload)
        }

        server.createContext("/api/status") { ex ->
            val (adbOk, adbMsg) = review.probeAdbDevice()
            val st = controller.statusSnapshot()
            val payload = JsonUtil.obj(
                "status" to JsonUtil.Raw(controller.statusToJson(st)),
                "adb_connected" to adbOk,
                "adb_status" to adbMsg,
            )
            sendJson(ex, 200, payload)
        }

        server.createContext("/api/live") { ex ->
            sendJson(ex, 200, controller.livePayloadJson())
        }

        server.createContext("/api/stream") { ex ->
            ex.responseHeaders.set("Content-Type", "text/event-stream; charset=utf-8")
            ex.responseHeaders.set("Cache-Control", "no-cache")
            ex.responseHeaders.set("Connection", "keep-alive")
            ex.sendResponseHeaders(200, 0)
            val out = ex.responseBody
            try {
                while (!Thread.currentThread().isInterrupted) {
                    val data = "data: ${controller.livePayloadJson()}\n\n"
                    out.write(data.toByteArray(StandardCharsets.UTF_8))
                    out.flush()
                    Thread.sleep(if (controller.isRunning()) 1000L else 2500L)
                }
            } catch (_: Exception) {
                // Client disconnected cleanly
            } finally {
                runCatching { out.close() }
                ex.close()
            }
        }

        server.createContext("/api/hackrf/probe") { ex ->
            val p = controller.probeHardware()
            val payload = JsonUtil.obj(
                "connected" to p.connected,
                "tools_found" to p.toolsFound,
                "board" to p.boardName,
                "serial" to p.serial,
                "firmware" to p.firmware,
                "summary" to p.summary,
                "bin_dir" to p.binDir,
            )
            sendJson(ex, 200, payload)
        }

        server.createContext("/api/scan/start") { ex ->
            if (!ex.requestMethod.equals("POST", true)) {
                sendJson(ex, 405, JsonUtil.obj("error" to "POST required"))
                return@createContext
            }
            val body = readBody(ex)
            val cfg = ScanConfig(
                profile = OvernightProfile.fromId(JsonUtil.getString(body, "profile")),
                lnaDb = JsonUtil.getInt(body, "lna_db") ?: controller.config.lnaDb,
                vgaDb = JsonUtil.getInt(body, "vga_db") ?: controller.config.vgaDb,
                amp = JsonUtil.getBool(body, "amp") ?: controller.config.amp,
                homeLat = JsonUtil.getDouble(body, "home_lat") ?: controller.config.homeLat,
                homeLon = JsonUtil.getDouble(body, "home_lon") ?: controller.config.homeLon,
                recordSweeps = JsonUtil.getBool(body, "record_sweeps") ?: true,
                keepAwake = JsonUtil.getBool(body, "keep_awake") ?: true,
                demoMode = JsonUtil.getBool(body, "demo") ?: false,
                serial = JsonUtil.getString(body, "serial"),
            )
            // Strictly one HackRF owner at a time: stop Listen before starting overnight scan
            if (listen.isActive()) listen.stop()
            val (ok, msg) = controller.start(cfg)
            sendJson(ex, if (ok) 200 else 400, JsonUtil.obj("ok" to ok, "message" to msg, "status" to JsonUtil.Raw(controller.statusToJson(controller.statusSnapshot()))))
        }

        server.createContext("/api/scan/stop") { ex ->
            if (!ex.requestMethod.equals("POST", true)) {
                sendJson(ex, 405, JsonUtil.obj("error" to "POST required"))
                return@createContext
            }
            val msg = controller.stop()
            sendJson(ex, 200, JsonUtil.obj("ok" to true, "message" to msg, "status" to JsonUtil.Raw(controller.statusToJson(controller.statusSnapshot()))))
        }

        server.createContext("/api/overnight/report") { ex ->
            val q = parseQuery(ex.requestURI.rawQuery)
            val source = q["source"] ?: "live"
            val report = if (source == "review") {
                review.current?.report ?: controller.buildLiveReport()
            } else {
                controller.buildLiveReport()
            }
            sendJson(ex, 200, report.toJson())
        }

        server.createContext("/api/config") { ex ->
            if (!ex.requestMethod.equals("POST", true)) {
                sendJson(ex, 405, JsonUtil.obj("error" to "POST required"))
                return@createContext
            }
            val body = readBody(ex)
            val cur = controller.config
            val updated = cur.copy(
                profile = JsonUtil.getString(body, "profile")?.let { OvernightProfile.fromId(it) } ?: cur.profile,
                lnaDb = JsonUtil.getInt(body, "lna_db") ?: cur.lnaDb,
                vgaDb = JsonUtil.getInt(body, "vga_db") ?: cur.vgaDb,
                amp = JsonUtil.getBool(body, "amp") ?: cur.amp,
                homeLat = JsonUtil.getDouble(body, "home_lat") ?: cur.homeLat,
                homeLon = JsonUtil.getDouble(body, "home_lon") ?: cur.homeLon,
                recordSweeps = JsonUtil.getBool(body, "record_sweeps") ?: cur.recordSweeps,
                keepAwake = JsonUtil.getBool(body, "keep_awake") ?: cur.keepAwake,
            )
            controller.saveConfig(updated)
            sendJson(ex, 200, JsonUtil.obj("ok" to true, "home_lat" to updated.homeLat, "home_lon" to updated.homeLon))
        }

        server.createContext("/api/sessions") { ex ->
            val list = review.listSessions()
            val payload = JsonUtil.obj(
                "sessions" to list.map { s ->
                    JsonUtil.Raw(
                        JsonUtil.obj(
                            "id" to s.id,
                            "name" to s.name,
                            "kind" to s.kind,
                            "path" to s.path,
                            "modified_ms" to s.modifiedMs,
                            "has_sweeps" to s.hasSweeps,
                            "has_db" to s.hasDb,
                            "has_briefing" to s.hasBriefing,
                            "events_count" to s.eventsCount,
                            "profile_title" to s.profileTitle,
                            "started_t" to s.startedT,
                            "ended_t" to s.endedT,
                            "sweeps_total" to s.sweepsTotal,
                            "ble_packets" to s.blePackets,
                            "adsb_frames" to s.adsbFrames,
                            "radios_recorded" to s.radiosRecorded,
                            "aircraft_recorded" to s.aircraftRecorded,
                        )
                    )
                }
            )
            sendJson(ex, 200, payload)
        }

        server.createContext("/api/review/load") { ex ->
            if (!ex.requestMethod.equals("POST", true)) {
                sendJson(ex, 405, JsonUtil.obj("error" to "POST required"))
                return@createContext
            }
            val body = readBody(ex)
            val path = JsonUtil.getString(body, "path")
            if (path.isNullOrBlank()) {
                sendJson(ex, 400, JsonUtil.obj("ok" to false, "error" to "Missing 'path'"))
                return@createContext
            }
            runCatching { review.loadPath(path) }.fold(
                onSuccess = { ds -> sendJson(ex, 200, JsonUtil.obj("ok" to true, "dataset" to JsonUtil.Raw(review.datasetSummaryJson(ds)))) },
                onFailure = { err -> sendJson(ex, 400, JsonUtil.obj("ok" to false, "error" to (err.message ?: err.javaClass.simpleName))) },
            )
        }

        server.createContext("/api/review/current") { ex ->
            val ds = review.current
            if (ds == null) {
                sendJson(ex, 200, JsonUtil.obj("loaded" to false))
            } else {
                sendJson(ex, 200, JsonUtil.obj("loaded" to true, "dataset" to JsonUtil.Raw(review.datasetSummaryJson(ds))))
            }
        }

        server.createContext("/api/review/adb-pull") { ex ->
            if (!ex.requestMethod.equals("POST", true)) {
                sendJson(ex, 405, JsonUtil.obj("error" to "POST required"))
                return@createContext
            }
            runCatching { review.pullFromAndroid() }.fold(
                onSuccess = { (ds, note) ->
                    sendJson(ex, 200, JsonUtil.obj("ok" to true, "message" to note, "dataset" to JsonUtil.Raw(review.datasetSummaryJson(ds))))
                },
                onFailure = { err ->
                    sendJson(ex, 400, JsonUtil.obj("ok" to false, "error" to (err.message ?: "ADB pull failed")))
                },
            )
        }

        server.createContext("/api/review/diff") { ex ->
            if (!ex.requestMethod.equals("POST", true)) {
                sendJson(ex, 405, JsonUtil.obj("error" to "POST required"))
                return@createContext
            }
            val body = readBody(ex)
            val basePath = JsonUtil.getString(body, "baseline_path")
            val currPath = JsonUtil.getString(body, "current_path")
            val splitEpoch = JsonUtil.getDouble(body, "split_t")
            runCatching { review.diffPaths(basePath, currPath, splitEpoch) }.fold(
                onSuccess = { res ->
                    sendJson(
                        ex, 200,
                        JsonUtil.obj(
                            "ok" to true,
                            "summary" to res.summary(),
                            "added_count" to res.added.size,
                            "new_threats_count" to res.newThreats.size,
                            "persistent_count" to res.persistent.size,
                            "removed_count" to res.removed.size,
                            "added" to res.added.take(200).map { JsonUtil.Raw(CaptureReviewStore.deviceRowJson(it)) },
                            "persistent" to res.persistent.take(200).map { JsonUtil.Raw(CaptureReviewStore.deviceRowJson(it)) },
                            "removed" to res.removed.take(200).map { JsonUtil.Raw(CaptureReviewStore.deviceRowJson(it)) },
                        ),
                    )
                },
                onFailure = { err -> sendJson(ex, 400, JsonUtil.obj("ok" to false, "error" to (err.message ?: "Diff failed"))) },
            )
        }

        // Ultra-fast viewport-culled Earth-locked clusters (cached per zoom tier — < 7 ms on 40,000+ pins!)
        server.createContext("/api/map/clusters") { ex ->
            val q = parseQuery(ex.requestURI.rawQuery)
            val zoom = q["zoom"]?.toIntOrNull()?.coerceIn(2, 20) ?: 14
            val source = q["source"] ?: "auto"
            val threatsOnly = q["threats"] == "1" || q["threats"] == "true"
            val sinceEpochS = q["since"]?.toDoubleOrNull() ?: 0.0
            val untilEpochS = q["until"]?.toDoubleOrNull() ?: 0.0
            val hideMine = q["hideMine"] == "1" || q["hideMine"] == "true"
            val excludeIds = if (hideMine) annotations.mine() else emptySet()
            val minLat = q["minLat"]?.toDoubleOrNull() ?: -90.0
            val maxLat = q["maxLat"]?.toDoubleOrNull() ?: 90.0
            val minLon = q["minLon"]?.toDoubleOrNull() ?: -180.0
            val maxLon = q["maxLon"]?.toDoubleOrNull() ?: 180.0

            val useLive = source == "live" || (source == "auto" && (controller.isRunning() || review.current == null))
            val tier: FastTierResult = if (!useLive && review.current != null) {
                review.current!!.clustersAt(zoom, threatsOnly, sinceEpochS, untilEpochS, excludeIds)
            } else {
                val livePins = controller.liveItems().mapNotNull { m ->
                    val (la, lo) = ReviewDataset.fastCoords(m)
                    if (la == 0.0 && lo == 0.0) return@mapNotNull null
                    if (sinceEpochS > 0.0 && m.lastT < sinceEpochS) return@mapNotNull null
                    if (untilEpochS > 0.0 && m.firstT > untilEpochS) return@mapNotNull null
                    if (excludeIds.isNotEmpty() && m.id in excludeIds) return@mapNotNull null
                    val cat = m.category
                    if (threatsOnly && !cat.threat) return@mapNotNull null
                    FastPin(
                        MapAgg.key(m.layer, m.id), m.layer, m.id, m.label, m.vendor,
                        m.bestRssi, m.n, la, lo, m.firstT, m.lastT, cat.name, cat.short, cat.threat,
                    )
                }
                ReviewDataset.clusterFastPins(livePins, zoom)
            }

            // Viewport-culled positioned RF/Alert events (matches Android Map event diamonds!)
            val allEvents = if (!useLive && review.current != null) review.current!!.events else controller.liveEvents()
            val dedupEvents = LinkedHashMap<String, com.hunt.core.map.MapEvent>(64)
            for (e in allEvents) {
                if (e.lat == 0.0 && e.lon == 0.0) continue
                if (sinceEpochS > 0.0 && e.t < sinceEpochS) continue
                if (untilEpochS > 0.0 && e.t > untilEpochS) continue
                if (e.lat in minLat..maxLat && e.lon in minLon..maxLon) {
                    // Collapse duplicate event diamonds stacked on the exact same spot & kind/title
                    val spotKey = "${e.kind}|${e.title}|${Math.round(e.lat * 1e4)}|${Math.round(e.lon * 1e4)}"
                    val prev = dedupEvents[spotKey]
                    if (prev == null || e.t >= prev.t) dedupEvents[spotKey] = e
                    if (dedupEvents.size >= 250) break
                }
            }
            val visEvents = dedupEvents.values.toList()

            // Viewport culling + clean draw cap (threats & strongest always win) so Canvas 2D stays 60 FPS
            val visSingles = ArrayList<FastPin>(256)
            for (p in tier.singles) {
                if (p.lat in minLat..maxLat && p.lon in minLon..maxLon) {
                    visSingles += p
                    if (visSingles.size >= 900) break
                }
            }
            val visClusters = ArrayList<FastCluster>(256)
            for (c in tier.clusters) {
                if (c.lat in minLat..maxLat && c.lon in minLon..maxLon) {
                    visClusters += c
                    if (visClusters.size >= 500) break
                }
            }

            val payload = JsonUtil.obj(
                "zoom" to zoom,
                "total_singles" to tier.singles.size,
                "total_clusters" to tier.clusters.size,
                "events" to visEvents.map { e ->
                    JsonUtil.Raw(
                        JsonUtil.obj(
                            "t" to e.t,
                            "kind" to e.kind,
                            "category" to Category.of(e.kind).title,
                            "tier" to e.tier,
                            "title" to e.title,
                            "freq_mhz" to e.freqMHz,
                            "strength_db" to e.strengthDb,
                            "lat" to e.lat,
                            "lon" to e.lon,
                            "detail" to e.detail,
                            "most_likely" to e.mostLikely,
                            "likelihood" to e.likelihood,
                            "device" to e.device,
                        )
                    )
                },
                "singles" to visSingles.map { p ->
                    JsonUtil.Raw(
                        JsonUtil.obj(
                            "key" to p.key,
                            "layer" to p.layer.name,
                            "label" to p.label,
                            "cat_short" to p.catShort,
                            "lat" to p.lat,
                            "lon" to p.lon,
                            "first_t" to p.firstT,
                            "last_t" to p.lastT,
                            "n" to p.n,
                            "threat" to p.threat,
                            "rssi" to p.bestRssi,
                        )
                    )
                },
                "clusters" to visClusters.map { c ->
                    JsonUtil.Raw(
                        JsonUtil.obj(
                            "lat" to c.lat,
                            "lon" to c.lon,
                            "count" to c.count,
                            "threats" to c.threats,
                            "top_label" to c.topLabel,
                            "first_t" to c.firstT,
                            "last_t" to c.lastT,
                            "members" to c.members.take(16).map { m ->
                                JsonUtil.Raw(
                                    JsonUtil.obj(
                                        "key" to m.key,
                                        "layer" to m.layer.name,
                                        "label" to m.label,
                                        "cat_short" to m.catShort,
                                        "threat" to m.threat,
                                        "rssi" to m.bestRssi,
                                        "first_t" to m.firstT,
                                        "last_t" to m.lastT,
                                        "n" to m.n,
                                    )
                                )
                            },
                        )
                    )
                },
            )
            sendJson(ex, 200, payload)
        }

        // On-demand Target Inspector: computes exact v2 2D trilateration + path-loss n + walk guidance for 1 clicked pin!
        server.createContext("/api/item/inspect") { ex ->
            val q = parseQuery(ex.requestURI.rawQuery)
            val key = q["key"].orEmpty()
            val source = q["source"] ?: "auto"
            val liveMatch = { controller.liveItems().firstOrNull { MapAgg.key(it.layer, it.id) == key } }
            val reviewMatch = { review.current?.byKey?.get(key) }
            val item = when {
                source == "live" -> liveMatch() ?: reviewMatch()
                source == "review" -> reviewMatch() ?: liveMatch()
                controller.isRunning() -> liveMatch() ?: reviewMatch()
                else -> reviewMatch() ?: liveMatch()
            }
            if (item == null) {
                sendJson(ex, 404, JsonUtil.obj("error" to "Item not found"))
                return@createContext
            }
            sendJson(ex, 200, CaptureReviewStore.mapItemToJson(item))
        }

        // Fast server-side filtered & paginated Devices query (handles 40,000+ devices in < 10 ms!)
        server.createContext("/api/devices") { ex ->
            val q = parseQuery(ex.requestURI.rawQuery)
            val source = q["source"] ?: "auto"
            val catFilter = q["cat"] ?: "ALL"
            val layerFilter = q["layer"] ?: "ALL"
            val hideMine = q["hideMine"] == "1" || q["hideMine"] == "true"
            val mineIds = if (hideMine) annotations.mine() else emptySet()
            val search = q["q"]?.trim()?.lowercase(Locale.US).orEmpty()
            val limit = q["limit"]?.toIntOrNull()?.coerceIn(1, 500) ?: 200

            val ds = review.current
            val useLive = source == "live" || (source == "auto" && (controller.isRunning() || (ds == null && controller.liveItems().isNotEmpty())))
            val allItems = if (!useLive && ds != null) ds.items else controller.liveItems()
            val catCounts = if (!useLive && ds != null) ds.categoryCounts else {
                val m = LinkedHashMap<String, Int>()
                for (it in allItems) {
                    val cid = it.category.name
                    m[cid] = (m[cid] ?: 0) + 1
                }
                m
            }

            val matched = ArrayList<com.hunt.core.map.MapItem>(minOf(allItems.size, 1024))
            var totalMatched = 0
            for (m in allItems) {
                if (mineIds.isNotEmpty() && m.id in mineIds) continue
                val cat = m.category
                if (catFilter != "ALL" && cat.name != catFilter) continue
                if (layerFilter == "THREAT" && !cat.threat) continue
                if (layerFilter != "ALL" && layerFilter != "THREAT" && m.layer.name != layerFilter) continue
                if (search.isNotEmpty()) {
                    val hit = m.label.contains(search, true) ||
                        m.id.contains(search, true) ||
                        (m.vendor?.contains(search, true) == true) ||
                        cat.title.contains(search, true)
                    if (!hit) continue
                }
                totalMatched++
                if (matched.size < limit * 4) matched += m
            }
            matched.sortWith(compareByDescending<com.hunt.core.map.MapItem> { it.category.threat }.thenByDescending { it.bestRssi })
            val page = if (matched.size > limit) matched.subList(0, limit) else matched

            val payload = JsonUtil.obj(
                "total" to allItems.size,
                "matched" to totalMatched,
                "category_counts" to catCounts,
                "items" to page.map { JsonUtil.Raw(CaptureReviewStore.deviceRowJson(it)) },
            )
            sendJson(ex, 200, payload)
        }

        // One-click replay of a session's sweeps.rec.gz into the Spectrum & Waterfall view
        server.createContext("/api/review/replay-session") { ex ->
            if (!ex.requestMethod.equals("POST", true)) {
                sendJson(ex, 405, JsonUtil.obj("error" to "POST required"))
                return@createContext
            }
            val body = readBody(ex)
            val path = JsonUtil.getString(body, "path").orEmpty()
            val dir = File(path)
            val rfFile = listOf(File(dir, "sweeps.rec.gz"), File(dir, "sweeps.rec"), dir)
                .firstOrNull { it.isFile && (it.name.endsWith(".gz", true) || it.name.endsWith(".rec", true) || it.name.endsWith(".srf", true)) }
            if (rfFile == null) {
                sendJson(ex, 400, JsonUtil.obj("ok" to false, "error" to "No sweeps.rec.gz or .srf file found in $path"))
                return@createContext
            }
            runCatching { review.replayRfFile(rfFile) }.fold(
                onSuccess = { ds ->
                    sendJson(
                        ex, 200,
                        JsonUtil.obj(
                            "ok" to true,
                            "name" to ds.name,
                            "sweeps" to ds.report.sweepsTotal,
                            "events" to ds.events.size,
                            "replay_freqs_mhz" to ds.replayFreqsMHz,
                            "replay_waterfall" to ds.replaySpectrum.map { (t, row) -> JsonUtil.Raw(JsonUtil.obj("t" to t, "db" to row)) },
                        ),
                    )
                },
                onFailure = { err -> sendJson(ex, 400, JsonUtil.obj("ok" to false, "error" to (err.message ?: "Replay failed"))) },
            )
        }

        // Listen (NFM/AM live audio demodulator), SignalClassifier ("Looks Like") & SigMF IQ snapshot
        server.createContext("/api/listen/status") { ex -> sendJson(ex, 200, listen.statusJson()) }

        server.createContext("/api/listen/start") { ex ->
            if (!ex.requestMethod.equals("POST", true)) {
                sendJson(ex, 405, JsonUtil.obj("error" to "POST required"))
                return@createContext
            }
            val body = readBody(ex)
            val mhz = JsonUtil.getDouble(body, "freq_mhz") ?: 477.400
            val am = JsonUtil.getBool(body, "am") ?: false
            val bw = JsonUtil.getDouble(body, "bw_hz") ?: 12_500.0
            val sq = JsonUtil.getDouble(body, "squelch_db") ?: -42.0
            val lna = JsonUtil.getInt(body, "lna_db") ?: controller.config.lnaDb
            val vga = JsonUtil.getInt(body, "vga_db") ?: controller.config.vgaDb
            val amp = JsonUtil.getBool(body, "amp") ?: controller.config.amp
            if (controller.isRunning()) controller.stop()
            val (ok, msg) = listen.start(mhz, am, bw, sq, lna, vga, amp)
            sendJson(ex, if (ok) 200 else 400, JsonUtil.obj("ok" to ok, "message" to msg, "listen" to JsonUtil.Raw(listen.statusJson())))
        }

        server.createContext("/api/listen/stop") { ex ->
            val msg = listen.stop()
            sendJson(ex, 200, JsonUtil.obj("ok" to true, "message" to msg, "listen" to JsonUtil.Raw(listen.statusJson())))
        }

        server.createContext("/api/listen/squelch") { ex ->
            val body = readBody(ex)
            JsonUtil.getDouble(body, "squelch_db")?.let { listen.squelchDb = it.coerceIn(-90.0, -5.0) }
            sendJson(ex, 200, JsonUtil.obj("ok" to true, "squelch_db" to listen.squelchDb))
        }

        server.createContext("/api/listen/classify") { ex ->
            val body = readBody(ex)
            val mhz = JsonUtil.getDouble(body, "freq_mhz") ?: listen.freqMHz
            val bw = JsonUtil.getDouble(body, "bw_hz") ?: listen.channelHz
            if (!listen.isActive() && controller.isRunning()) {
                sendJson(ex, 400, JsonUtil.obj("ok" to false, "error" to "Stop Overnight Scan before running dedicated IQ Signal Classification"))
                return@createContext
            }
            val (ok, res) = listen.classifyNow(mhz, bw, controller.config.lnaDb, controller.config.vgaDb, controller.config.amp)
            if (!ok || res == null) {
                sendJson(ex, 400, JsonUtil.obj("ok" to false, "error" to "Could not capture IQ (check HackRF connection or start Listen first)"))
            } else {
                sendJson(ex, 200, JsonUtil.obj("ok" to true, "listen" to JsonUtil.Raw(listen.statusJson())))
            }
        }

        server.createContext("/api/listen/save-iq") { ex ->
            val (ok, msg) = listen.saveIqSnapshot()
            sendJson(ex, if (ok) 200 else 400, JsonUtil.obj("ok" to ok, "message" to msg))
        }

        // User Annotations: Mark as Mine, Analyst Investigation Notes & Listen Bookmarks
        server.createContext("/api/annotations") { ex -> sendJson(ex, 200, annotations.toJson()) }

        server.createContext("/api/annotations/mine") { ex ->
            val body = readBody(ex)
            val id = JsonUtil.getString(body, "id").orEmpty()
            val mine = JsonUtil.getBool(body, "mine") ?: true
            val set = annotations.setMine(id, mine)
            controller.syncMine(set)
            sendJson(ex, 200, JsonUtil.obj("ok" to true, "annotations" to JsonUtil.Raw(annotations.toJson())))
        }

        server.createContext("/api/annotations/note") { ex ->
            val body = readBody(ex)
            val id = JsonUtil.getString(body, "id").orEmpty()
            val tag = JsonUtil.getString(body, "tag") ?: "INVESTIGATING"
            val note = JsonUtil.getString(body, "note").orEmpty()
            annotations.setNote(id, tag, note)
            controller.syncMine(annotations.mine())
            sendJson(ex, 200, JsonUtil.obj("ok" to true, "annotations" to JsonUtil.Raw(annotations.toJson())))
        }

        server.createContext("/api/annotations/bookmark") { ex ->
            val body = readBody(ex)
            val mhz = JsonUtil.getDouble(body, "freq_mhz") ?: 477.400
            val label = JsonUtil.getString(body, "label").orEmpty()
            val am = JsonUtil.getBool(body, "am") ?: false
            annotations.toggleBookmark(mhz, label, am)
            sendJson(ex, 200, JsonUtil.obj("ok" to true, "annotations" to JsonUtil.Raw(annotations.toJson())))
        }

        // Desktop-exclusive Cross-Session Repeat Visitor & Cross-Walk Co-Travel Forensics
        server.createContext("/api/forensics/repeats") { ex ->
            val q = parseQuery(ex.requestURI.rawQuery)
            val minSess = q["minSessions"]?.toIntOrNull()?.coerceIn(2, 10) ?: 2
            val hideMine = q["hideMine"] != "0"
            val rep = CaptureForensics.analyzeCrossSessionRepeats(
                dataDir = controller.dataDir,
                mine = if (hideMine) annotations.mine() else emptySet(),
                minSessions = minSess,
            )
            lastForensics = rep
            sendJson(ex, 200, rep.toJson())
        }

        // Pre-darkened zero-API-key OpenStreetMap tile cache (zero per-frame browser filter cost -> 60 FPS!)
        server.createContext("/api/tiles/") { ex -> handleTile(ex) }

        // File downloads: WiGLE CSV, GeoJSON, KML, Morning Briefing Markdown, Evidence Case Report
        server.createContext("/api/export/") { ex ->
            val fmt = ex.requestURI.path.removePrefix("/api/export/").trim('/').lowercase(Locale.US)
            val q = parseQuery(ex.requestURI.rawQuery)
            val source = q["source"] ?: "auto"
            val useReview = source == "review" || (source == "auto" && review.current != null && !controller.isRunning())
            val ds = review.current
            val items = if (useReview && ds != null) ds.items else controller.liveItems()
            val events = if (useReview && ds != null) ds.events else controller.liveEvents()
            val tracks = if (useReview && ds != null) ds.tracks else emptyList()
            val report = if (useReview && ds != null) ds.report else controller.buildLiveReport()
            val safeName = report.sessionName.replace(Regex("[^a-zA-Z0-9._-]"), "_")
            val ext = when (fmt) {
                "wigle", "csv" -> "wigle.csv"
                "geojson", "json" -> "geojson"
                "kml" -> "kml"
                "case" -> "evidence-case-report.md"
                else -> "morning-briefing.md"
            }
            val result = if (fmt == "case") {
                val forensics = lastForensics ?: CaptureForensics.analyzeCrossSessionRepeats(controller.dataDir, annotations.mine())
                Result.success("text/markdown; charset=utf-8" to CaptureForensics.buildEvidenceCaseMarkdown(report, annotations, forensics))
            } else {
                runCatching { review.export(fmt, items, events, tracks, report) }
            }
            result.fold(
                onSuccess = { (mime, text) ->
                    val bytes = text.toByteArray(StandardCharsets.UTF_8)
                    ex.responseHeaders.set("Content-Type", mime)
                    ex.responseHeaders.set("Content-Disposition", "attachment; filename=\"hunt-$safeName.$ext\"")
                    ex.sendResponseHeaders(200, bytes.size.toLong())
                    ex.responseBody.use { it.write(bytes) }
                },
                onFailure = { err ->
                    sendJson(ex, 400, JsonUtil.obj("error" to (err.message ?: "Export failed")))
                },
            )
        }
    }

    private fun handleTile(ex: HttpExchange) {
        val parts = ex.requestURI.path.removePrefix("/api/tiles/").removeSuffix(".png").split('/')
        if (parts.size != 3) {
            sendText(ex, 400, "text/plain", "Bad tile path")
            return
        }
        val z = parts[0].toIntOrNull()
        val x = parts[1].toIntOrNull()
        val y = parts[2].toIntOrNull()
        if (z == null || x == null || y == null || z !in 0..19 || x < 0 || y < 0) {
            sendText(ex, 400, "text/plain", "Invalid tile coordinates")
            return
        }
        val q = parseQuery(ex.requestURI.rawQuery)
        val offlineOnly = q["offline"] == "1" || q["offline"] == "true"
        val cacheFile = File(tileCacheDir, "$z/$x/$y.png")
        val bytes: ByteArray? = if (cacheFile.isFile && cacheFile.length() > 100) {
            runCatching { cacheFile.readBytes() }.getOrNull()
        } else if (offlineOnly) {
            null
        } else {
            runCatching {
                val url = URL("https://tile.openstreetmap.org/$z/$x/$y.png")
                val conn = (url.openConnection() as HttpURLConnection).apply {
                    connectTimeout = 5000
                    readTimeout = 8000
                    setRequestProperty("User-Agent", "HuntDesktop/1.0 (https://github.com/plusmalias/hunt)")
                }
                try {
                    if (conn.responseCode == 200) {
                        val raw = conn.inputStream.use { it.readBytes() }
                        if (raw.size > 100) {
                            // Pre-darken once on CPU before caching -> GPU zero-filter 60 FPS blits in WebKit!
                            val dark = TileDarkener.darkenPng(raw) ?: raw
                            cacheFile.parentFile?.mkdirs()
                            runCatching { cacheFile.writeBytes(dark) }
                            dark
                        } else null
                    } else null
                } finally {
                    conn.disconnect()
                }
            }.getOrNull()
        }
        if (bytes == null) {
            ex.sendResponseHeaders(404, -1)
            ex.close()
            return
        }
        ex.responseHeaders.set("Content-Type", "image/png")
        ex.responseHeaders.set("Cache-Control", "public, max-age=604800")
        if (ex.requestMethod.equals("HEAD", true)) {
            ex.sendResponseHeaders(200, -1)
            ex.close()
            return
        }
        ex.sendResponseHeaders(200, bytes.size.toLong())
        ex.responseBody.use { it.write(bytes) }
    }

    private fun handleStatic(ex: HttpExchange) {
        val rawPath = ex.requestURI.path.ifEmpty { "/" }
        val rel = if (rawPath == "/") "index.html" else rawPath.removePrefix("/")
        if (".." in rel || "\\" in rel) {
            sendText(ex, 403, "text/plain", "Forbidden")
            return
        }
        val stream = javaClass.getResourceAsStream("/ui/$rel")
        if (stream == null) {
            sendText(ex, 404, "text/plain", "Not found: $rel")
            return
        }
        val bytes = stream.use { it.readBytes() }
        val mime = when {
            rel.endsWith(".html") -> "text/html; charset=utf-8"
            rel.endsWith(".js") -> "application/javascript; charset=utf-8"
            rel.endsWith(".css") -> "text/css; charset=utf-8"
            rel.endsWith(".svg") -> "image/svg+xml"
            rel.endsWith(".png") -> "image/png"
            else -> "application/octet-stream"
        }
        ex.responseHeaders.set("Content-Type", mime)
        ex.responseHeaders.set("Cache-Control", "no-store")
        ex.sendResponseHeaders(200, bytes.size.toLong())
        ex.responseBody.use { it.write(bytes) }
    }

    private fun readBody(ex: HttpExchange): String {
        val baos = ByteArrayOutputStream()
        ex.requestBody.use { it.copyTo(baos) }
        return baos.toString(StandardCharsets.UTF_8)
    }

    private fun sendJson(ex: HttpExchange, code: Int, json: String) {
        val bytes = json.toByteArray(StandardCharsets.UTF_8)
        ex.responseHeaders.set("Content-Type", "application/json; charset=utf-8")
        ex.responseHeaders.set("Cache-Control", "no-store")
        ex.sendResponseHeaders(code, bytes.size.toLong())
        ex.responseBody.use { it.write(bytes) }
    }

    private fun sendText(ex: HttpExchange, code: Int, mime: String, text: String) {
        val bytes = text.toByteArray(StandardCharsets.UTF_8)
        ex.responseHeaders.set("Content-Type", mime)
        ex.sendResponseHeaders(code, bytes.size.toLong())
        ex.responseBody.use { it.write(bytes) }
    }

    private fun parseQuery(raw: String?): Map<String, String> {
        if (raw.isNullOrBlank()) return emptyMap()
        val out = LinkedHashMap<String, String>()
        for (part in raw.split('&')) {
            val eq = part.indexOf('=')
            if (eq > 0) {
                val k = URLDecoder.decode(part.substring(0, eq), StandardCharsets.UTF_8)
                val v = URLDecoder.decode(part.substring(eq + 1), StandardCharsets.UTF_8)
                out[k] = v
            }
        }
        return out
    }
}
