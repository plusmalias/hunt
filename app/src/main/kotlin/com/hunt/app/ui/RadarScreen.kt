package com.hunt.app.ui

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.FilterList
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.hunt.app.BleDev
import com.hunt.app.Hub
import com.hunt.app.HubState
import com.hunt.app.WifiNet
import com.hunt.core.detect.Category
import com.hunt.core.engine.RadarTracker
import com.hunt.core.map.MapAgg
import com.hunt.core.map.PlaceKind
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.sin

private val RingsM = listOf(1.0, 4.0, 15.0, 50.0, 120.0)
private val RangesM = listOf(10.0, 25.0, 50.0, 100.0, 250.0)
private const val MIN_M = 0.3
/** Below this RSSI distance a GPS place-fix never overrides it — a close/strong signal is more reliable than GPS wander. */
private const val GPS_OVERRIDE_MIN_M = 20.0

/** Radius 0..1 for a distance within the chosen range (log scale, so 1 m and 100 m both stay legible). */
private fun radiusOf(m: Double, maxM: Double): Float =
    (ln(m.coerceIn(MIN_M, maxM) / MIN_M) / ln(maxM / MIN_M)).toFloat()

private enum class DistQuality(val badge: String) {
    EXACT("GPS"),
    CALIBRATED("CAL"),
    ESTIMATE("EST"),
}

private enum class BearingSource {
    EXACT_GPS,
    TRILATERATED,
    COMPASS_SHADOW,
    SECTOR,
}

/** One live RF target (BLE or Wi-Fi) rendered on the tactical radar scope & proximity list. */
private data class RadarTarget(
    val id: String,
    val label: String,
    val category: Category,
    val rssi: Int,
    val distM: Double,
    val distQuality: DistQuality,
    val bearingDeg: Double?,
    val bearingSource: BearingSource?,
    val spreadDb: Int?,
    val phy: String,
    val vendor: String?,
    val detail: String,
    val isWifi: Boolean,
    val ble: BleDev? = null,
    val wifi: WifiNet? = null,
) {
    val color: Color get() = categoryColor(category)
    val threat: Boolean get() = category.threat
}

/**
 * Clean tactical passive radar HUD aligned with all 40 updated-database categories:
 *  - High-contrast dark scope with phosphor sweep cone, pulsing threat diamonds, and auto-labelled top threats.
 *  - On compass phones: true Heading-Up / North-Up bearings with live 30°-arc turn-coverage ring on the bezel.
 *  - On no-compass phones: clean 8-sector scope matching the updated database (8 dedicated Threat sectors in
 *    Threats mode: Police / Fire / Ambo / Mil·Hub / Drones / Trackers / Cameras / Hacking; 8 balanced Tactical +
 *    Everyday sectors in Named/All mode) with anti-collision angular spreading so every target stays tappable.
 *  - Full updated-DB Category Picker sheet + one-tap Advert / Drone Telemetry / GATT Inspector directly from Radar.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun RadarScreen(hub: HubState, sectorMode: Boolean = false) {
    var filter by rememberSaveable(sectorMode) { mutableIntStateOf(if (sectorMode) 2 else 1) } // 0 Threats, 1 Named, 2 All
    var catFilterName by rememberSaveable(sectorMode) { mutableStateOf<String?>(null) }
    val catFilter = catFilterName?.let { n -> Category.entries.firstOrNull { it.name == n } }
    var includeWifi by rememberSaveable { mutableStateOf(true) }
    var northUp by rememberSaveable { mutableStateOf(false) }
    var selected by remember { mutableStateOf<String?>(null) }
    var inspectedBle by remember { mutableStateOf<BleDev?>(null) }
    var inspectedWifi by remember { mutableStateOf<WifiNet?>(null) }
    var chartOpen by rememberSaveable { mutableStateOf(false) }
    var pickerOpen by rememberSaveable { mutableStateOf(false) }
    var zoom by rememberSaveable { mutableStateOf<Double?>(null) } // null = Auto
    val openCats = remember { mutableStateMapOf<String, Boolean>() }

    val heading = hub.sensors.headingDeg
    val you = hub.sensors.location
    val now = System.currentTimeMillis()
    val liveInspected = inspectedBle?.let { cur -> hub.sensors.ble.firstOrNull { it.addr == cur.addr } ?: cur }
    val liveInspectedWifi = inspectedWifi?.let { cur -> hub.sensors.wifi.firstOrNull { it.bssid == cur.bssid } ?: cur }

    // 1. Build unified live targets across BLE (+ optional Wi-Fi), tagged with exact updated-DB Category.
    val allTargets = remember(hub.sensors.ble, hub.sensors.wifi, hub.mine, includeWifi, you) {
        buildList {
            for (d in hub.sensors.ble) {
                if (now - d.lastSeen >= 15_000 || d.addr in hub.mine) continue
                val cat = bleCategoryOf(d)
                // Distance from a SMOOTHED level (upper-median over a few seconds), not the raw instantaneous
                // RSSI, so it stops jumping as the radio hops channels and reflects off the room.
                val lvl = Hub.radar.level(d.addr, now) ?: d.rssi
                var distM = RadarTracker.distanceM(lvl, d.txPower1m ?: -59)
                var distQ = if (d.txPower1m != null) DistQuality.CALIBRATED else DistQuality.ESTIMATE
                var bearingDeg: Double? = null
                var bearingSrc: BearingSource? = null
                var spreadDb: Int? = null

                // Priority 1: Exact Remote ID broadcast coordinates (true distance & true compass bearing!)
                val ridLat = d.rid?.lat; val ridLon = d.rid?.lon
                if (you != null && ridLat != null && ridLon != null) {
                    val (dm, brg) = MapAgg.distanceBearing(you.lat, you.lon, ridLat, ridLon)
                    distM = dm.coerceIn(MIN_M, 500.0)
                    distQ = DistQuality.EXACT
                    bearingDeg = brg
                    bearingSrc = BearingSource.EXACT_GPS
                }
                // Priority 2: Compass body-shadow bearing from RadarTracker
                if (bearingDeg == null) {
                    Hub.radar.bearing(d.addr, now)?.let { b ->
                        bearingDeg = b.deg
                        bearingSrc = BearingSource.COMPASS_SHADOW
                        spreadDb = b.spreadDb
                    }
                }
                // Priority 3: GPS-trilaterated position from LocateTracker (when walk has locked direction)
                if (bearingDeg == null && you != null) {
                    Hub.locate.view(d.addr)?.place?.takeIf { it.kind != PlaceKind.NEAR }?.let { pl ->
                        val (dm, brg) = MapAgg.distanceBearing(you.lat, you.lon, pl.lat, pl.lon)
                        if (dm <= 250.0) {
                            bearingDeg = brg
                            bearingSrc = BearingSource.TRILATERATED
                            // Use the GPS fix for DISTANCE only when it is genuinely better than RSSI: the
                            // device already reads far on RSSI AND the fix radius is tighter than that estimate.
                            // A close/strong signal keeps its RSSI distance — GPS wander (10–20 m) must never
                            // push a 2 m device out to tens of metres (that caused the −68 dBm → 53 m inversion).
                            if (distQ == DistQuality.ESTIMATE && distM >= GPS_OVERRIDE_MIN_M && pl.radiusM <= distM) {
                                distM = dm.coerceIn(MIN_M, 250.0)
                            }
                        }
                    }
                }

                add(
                    RadarTarget(
                        id = d.addr, label = d.label, category = cat, rssi = d.rssi,
                        distM = distM, distQuality = distQ, bearingDeg = bearingDeg,
                        bearingSource = bearingSrc, spreadDb = spreadDb,
                        phy = d.phy, vendor = d.vendor, detail = d.detail,
                        isWifi = false, ble = d,
                    ),
                )
            }
            if (includeWifi) {
                for (w in hub.sensors.wifi) {
                    if (w.bssid.isEmpty() || w.bssid in hub.mine || now - w.seenMs >= 30_000) continue
                    val cat = wifiCategoryOf(w)
                    val title = w.rid?.title ?: w.label ?: w.ssid.ifEmpty { "(hidden network)" }
                    var distM = RadarTracker.distanceM(w.rssi, ref1m = -44)
                    var distQ = DistQuality.ESTIMATE
                    var bearingDeg: Double? = null
                    var bearingSrc: BearingSource? = null
                    val ridLat = w.rid?.lat; val ridLon = w.rid?.lon
                    if (you != null && ridLat != null && ridLon != null) {
                        val (dm, brg) = MapAgg.distanceBearing(you.lat, you.lon, ridLat, ridLon)
                        distM = dm.coerceIn(MIN_M, 500.0)
                        distQ = DistQuality.EXACT
                        bearingDeg = brg
                        bearingSrc = BearingSource.EXACT_GPS
                    }
                    add(
                        RadarTarget(
                            id = w.bssid, label = title, category = cat, rssi = w.rssi,
                            distM = distM, distQuality = distQ, bearingDeg = bearingDeg,
                            bearingSource = bearingSrc, spreadDb = null,
                            phy = "Wi-Fi ${w.centreMHz.toInt()}", vendor = w.vendor,
                            detail = w.rid?.detail?.ifEmpty { null } ?: w.ident.orEmpty(),
                            isWifi = true, wifi = w,
                        ),
                    )
                }
            }
        }
    }

    val countsByCat = remember(allTargets) { allTargets.groupingBy { it.category }.eachCount() }
    val totalThreats = remember(allTargets) { allTargets.count { it.threat } }
    val threatsMode = filter == 0 && catFilter == null

    val visible = remember(allTargets, filter, catFilter) {
        allTargets.filter { t ->
            when {
                catFilter != null -> t.category == catFilter
                filter == 0 -> t.threat
                filter == 1 -> t.category != Category.UNNAMED && t.category != Category.HIDDEN_NETS
                else -> true
            }
        }.sortedWith(compareByDescending<RadarTarget> { it.threat }.thenBy { it.distM })
    }

    // 2. Compute display angles (Compass mode: real bearing; Sector mode: anti-collision 8-sector layout).
    val useCompassScope = heading != null && !sectorMode
    val sectorAngles = remember(visible, useCompassScope, threatsMode) {
        if (useCompassScope) emptyMap()
        else {
            val out = HashMap<String, Double>(visible.size)
            val bySector = visible.groupBy { RadarTracker.sectorCenterDeg(it.category, threatsOnly = threatsMode) }
            for ((center, group) in bySector) {
                out.putAll(RadarTracker.spreadSectorAngles(center, group.map { it.id }))
            }
            out
        }
    }

    fun screenAngleDeg(t: RadarTarget): Double? = when {
        useCompassScope -> t.bearingDeg?.let { brg -> if (northUp) brg else brg - heading!! }
        else -> sectorAngles[t.id]
    }

    val placed = remember(visible, heading, northUp, sectorAngles) {
        visible.mapNotNull { t -> screenAngleDeg(t)?.let { a -> t to a } }
    }
    val pendingCompass = remember(visible, heading, placed) {
        if (!useCompassScope) emptyList()
        else {
            val placedIds = placed.mapTo(HashSet()) { it.first.id }
            visible.filter { it.id !in placedIds }
        }
    }
    val autoRange = remember(placed) {
        RangesM.firstOrNull { r -> placed.all { (t, _) -> t.distM <= r } } ?: RangesM.last()
    }
    val rangeM = zoom ?: autoRange
    val coverageMask = remember(hub.sensors.headingDeg, now) {
        if (useCompassScope) Hub.radar.turnCoverageMask(now) else 0
    }
    val coveredBins = Integer.bitCount(coverageMask)

    // Smooth radar sweep & threat pulse animations
    val anim = rememberInfiniteTransition(label = "radar")
    val sweep by anim.animateFloat(
        initialValue = 0f, targetValue = 360f,
        animationSpec = infiniteRepeatable(tween(4200, easing = LinearEasing), RepeatMode.Restart),
        label = "sweep",
    )
    val pulse by anim.animateFloat(
        initialValue = 0f, targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(1400, easing = LinearEasing), RepeatMode.Restart),
        label = "pulse",
    )

    LazyColumn(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        // 1. Clean 3-way filter bar (Threats / Named / All)
        item(key = "seg") {
            val threatTab = if (totalThreats > 0) "Threats ($totalThreats)" else "Threats"
            Seg(listOf(threatTab, "Named", "All"), filter, Modifier.padding(top = 4.dp)) {
                filter = it
                catFilterName = null
                selected = null
            }
        }

        // 2. Updated-DB Category Picker pill + Wi-Fi source toggle + Compass mode chip
        item(key = "controls") {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                val catCol = catFilter?.let { categoryColor(it) } ?: C.cyan
                Row(
                    Modifier.weight(1f).defaultMinSize(minHeight = 36.dp)
                        .background(if (catFilter != null) catCol.copy(alpha = 0.16f) else C.panel, RoundedCornerShape(10.dp))
                        .border(1.dp, if (catFilter != null) catCol else C.line, RoundedCornerShape(10.dp))
                        .clickable { pickerOpen = true }
                        .padding(horizontal = 10.dp, vertical = 5.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (catFilter != null) {
                        Text(categoryIcon(catFilter), fontSize = 13.sp)
                        Spacer(Modifier.width(5.dp))
                        Text(
                            "${catFilter.short} (${countsByCat[catFilter] ?: 0})",
                            color = C.text, fontSize = 12.sp, fontWeight = FontWeight.SemiBold,
                            maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f),
                        )
                        Icon(
                            Icons.Filled.Close, "Clear category", tint = catCol,
                            modifier = Modifier.size(16.dp).clickable { catFilterName = null; selected = null },
                        )
                    } else {
                        Icon(Icons.Filled.FilterList, "Category filter", tint = C.cyan, modifier = Modifier.size(15.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(
                            "Category (${AllDeviceCategories.size})",
                            color = C.text, fontSize = 12.sp, fontWeight = FontWeight.Medium,
                            maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f),
                        )
                        Text("▾", color = C.cyan, fontSize = 12.sp)
                    }
                }

                // Include Wi-Fi toggle
                Row(
                    Modifier.defaultMinSize(minHeight = 36.dp)
                        .background(if (includeWifi) C.cyan.copy(alpha = 0.14f) else C.panel, RoundedCornerShape(10.dp))
                        .border(1.dp, if (includeWifi) C.cyan else C.line, RoundedCornerShape(10.dp))
                        .clickable { includeWifi = !includeWifi }
                        .padding(horizontal = 9.dp, vertical = 5.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        if (includeWifi) "BLE+Wi-Fi" else "BLE only",
                        color = if (includeWifi) C.cyan else C.muted,
                        fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold,
                    )
                }

                // Heading-Up vs North-Up toggle when compass exists
                if (useCompassScope) {
                    Row(
                        Modifier.defaultMinSize(minHeight = 36.dp)
                            .background(C.panel, RoundedCornerShape(10.dp))
                            .border(1.dp, C.line, RoundedCornerShape(10.dp))
                            .clickable { northUp = !northUp }
                            .padding(horizontal = 8.dp, vertical = 5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            if (northUp) "N-UP" else "HDG",
                            color = C.green, fontSize = 11.sp, fontFamily = Mono, fontWeight = FontWeight.Bold,
                        )
                    }
                }
            }
        }

        // 3. Clean Tactical Radar Scope
        item(key = "scope") {
            val scopeShape = RoundedCornerShape(16.dp)
            val threatInView = visible.count { it.threat }
            val sectorDefs = if (threatsMode) RadarTracker.THREAT_SECTORS else RadarTracker.ALL_SECTORS
            val hotSectors = remember(visible, threatsMode) {
                visible.filter { it.threat }.mapTo(HashSet()) { RadarTracker.sectorCenterDeg(it.category, threatsOnly = threatsMode) }
            }
            // Top 2 closest threats get automatic crisp tags on the scope so detections jump out immediately!
            val autoTaggedIds = remember(placed, selected) {
                placed.filter { (t, _) -> t.threat && t.id != selected }
                    .sortedBy { (t, _) -> t.distM }
                    .take(2)
                    .mapTo(HashSet()) { it.first.id }
            }

            Box(
                Modifier
                    .fillMaxWidth()
                    .aspectRatio(1f)
                    .background(Color(0xFF050B0F), scopeShape)
                    .border(1.dp, if (threatInView > 0) C.red.copy(alpha = 0.45f) else Color(0xFF16323C), scopeShape),
            ) {
                Canvas(
                    Modifier
                        .fillMaxSize()
                        .pointerInput(placed, rangeM) {
                            detectTapGestures { tap ->
                                val c = Offset(size.width / 2f, size.height / 2f)
                                val r = minOf(size.width, size.height) / 2f * 0.84f
                                val hit = placed.minByOrNull { (t, deg) ->
                                    val a = Math.toRadians(deg - 90.0)
                                    val rr = r * radiusOf(t.distM, rangeM)
                                    hypot(c.x + rr * cos(a).toFloat() - tap.x, c.y + rr * sin(a).toFloat() - tap.y)
                                }
                                selected = hit?.let { (t, deg) ->
                                    val a = Math.toRadians(deg - 90.0)
                                    val rr = r * radiusOf(t.distM, rangeM)
                                    if (hypot(c.x + rr * cos(a).toFloat() - tap.x, c.y + rr * sin(a).toFloat() - tap.y) < 30.dp.toPx()) t.id else null
                                }
                            }
                        },
                ) {
                    val c = Offset(size.width / 2f, size.height / 2f)
                    val r = minOf(size.width, size.height) / 2f * 0.84f

                    // Dark radial phosphor glow backdrop
                    drawCircle(
                        brush = Brush.radialGradient(
                            colors = listOf(Color(0xFF0A2026), Color(0xFF061217), Color(0xFF040A0E)),
                            center = c,
                            radius = r * 1.06f,
                        ),
                        radius = r,
                        center = c,
                    )

                    // Trailing phosphor sweep cone (42° wedge fading behind leading edge). It's decorative, so
                    // on compass phones it's dimmed to stay out of the way of the real facing cone below.
                    val sweepDim = if (useCompassScope) 0.4f else 1f
                    val sweepArcStart = sweep - 90f - 42f
                    val sweepSteps = 7
                    for (k in 0 until sweepSteps) {
                        val frac = (k + 1).toFloat() / sweepSteps
                        val segSweep = 42f / sweepSteps
                        drawArc(
                            color = C.green.copy(alpha = (0.015f + 0.09f * frac * frac) * sweepDim),
                            startAngle = sweepArcStart + k * segSweep,
                            sweepAngle = segSweep + 0.4f,
                            useCenter = true,
                            topLeft = Offset(c.x - r, c.y - r),
                            size = Size(r * 2f, r * 2f),
                        )
                    }
                    val leadRad = Math.toRadians(sweep - 90.0)
                    drawLine(
                        color = C.green.copy(alpha = 0.48f * sweepDim),
                        start = c,
                        end = Offset(c.x + r * cos(leadRad).toFloat(), c.y + r * sin(leadRad).toFloat()),
                        strokeWidth = 2.2f,
                        cap = StrokeCap.Round,
                    )

                    // Concentric range rings + crisp grid
                    val gridCol = Color(0xFF173840)
                    val ringPaint = android.graphics.Paint().apply {
                        color = Color(0xFF5D8591).toArgb()
                        textSize = 9.5.sp.toPx()
                        isAntiAlias = true
                        typeface = android.graphics.Typeface.MONOSPACE
                    }
                    for (m in RingsM.filter { it < rangeM }) {
                        val rr = r * radiusOf(m, rangeM)
                        drawCircle(gridCol, rr, c, style = Stroke(1.2f))
                        val ang = Math.toRadians(210.0 - 90.0)
                        drawContext.canvas.nativeCanvas.drawText(
                            "${m.toInt()}m",
                            c.x + rr * cos(ang).toFloat() + 3f,
                            c.y + rr * sin(ang).toFloat() + 3f,
                            ringPaint,
                        )
                    }
                    drawCircle(Color(0xFF214E59), r, c, style = Stroke(1.8f))

                    // Bezel spokes & labels: Compass bezel vs 8-Sector Updated-DB bezel
                    if (useCompassScope) {
                        val refRot = if (northUp) 0.0 else -heading!!
                        // Live 30° scan-coverage arcs along the outer bezel
                        for (bin in 0 until 12) {
                            if ((coverageMask and (1 shl bin)) != 0) {
                                val startDeg = (bin * 30.0 + refRot - 90.0).toFloat()
                                drawArc(
                                    color = C.cyan.copy(alpha = 0.65f),
                                    startAngle = startDeg,
                                    sweepAngle = 28f,
                                    useCenter = false,
                                    topLeft = Offset(c.x - r - 4f, c.y - r - 4f),
                                    size = Size((r + 4f) * 2f, (r + 4f) * 2f),
                                    style = Stroke(3.5f, cap = StrokeCap.Round),
                                )
                            }
                        }
                        // 30° ticks & cardinal crosshairs
                        for (deg in 0 until 360 step 30) {
                            val rad = Math.toRadians(deg + refRot - 90.0)
                            val major = deg % 90 == 0
                            val inner = if (major) 0f else r * 0.94f
                            drawLine(
                                if (major) gridCol else Color(0xFF1E444D),
                                Offset(c.x + inner * cos(rad).toFloat(), c.y + inner * sin(rad).toFloat()),
                                Offset(c.x + r * cos(rad).toFloat(), c.y + r * sin(rad).toFloat()),
                                if (major) 1.2f else 1.5f,
                            )
                        }
                        // Cardinal N / E / S / W labels
                        val cardPaint = android.graphics.Paint().apply {
                            textSize = 10.sp.toPx(); isAntiAlias = true; isFakeBoldText = true
                            textAlign = android.graphics.Paint.Align.CENTER
                        }
                        for ((deg, lbl) in listOf(0.0 to "N", 90.0 to "E", 180.0 to "S", 270.0 to "W")) {
                            val rad = Math.toRadians(deg + refRot - 90.0)
                            val pt = Offset(c.x + (r + 13.dp.toPx()) * cos(rad).toFloat(), c.y + (r + 13.dp.toPx()) * sin(rad).toFloat())
                            if (lbl == "N") {
                                drawCircle(C.red, 9.dp.toPx(), pt)
                                cardPaint.color = android.graphics.Color.WHITE
                            } else {
                                cardPaint.color = Color(0xFF7CA5B2).toArgb()
                            }
                            drawContext.canvas.nativeCanvas.drawText(lbl, pt.x, pt.y + 3.5.dp.toPx(), cardPaint)
                        }
                    } else {
                        // 8-sector dividers at ±22.5° boundaries so every 45° updated-DB wedge is crisp
                        for (i in 0 until 8) {
                            val divRad = Math.toRadians(i * 45.0 + 22.5 - 90.0)
                            drawLine(
                                Color(0xFF143139),
                                c,
                                Offset(c.x + r * cos(divRad).toFloat(), c.y + r * sin(divRad).toFloat()),
                                1.2f,
                            )
                        }
                        // Highlight any sector containing a live threat with a subtle outer warning arc
                        for (hotCenter in hotSectors) {
                            drawArc(
                                color = C.red.copy(alpha = 0.55f),
                                startAngle = (hotCenter - 22.5 - 90.0).toFloat(),
                                sweepAngle = 45f,
                                useCenter = false,
                                topLeft = Offset(c.x - r - 2f, c.y - r - 2f),
                                size = Size((r + 2f) * 2f, (r + 2f) * 2f),
                                style = Stroke(3f),
                            )
                        }
                        // Crisp updated-DB outer sector labels
                        val secPaint = android.graphics.Paint().apply {
                            textSize = 9.sp.toPx(); isAntiAlias = true; isFakeBoldText = true
                            textAlign = android.graphics.Paint.Align.CENTER
                        }
                        for ((deg, text) in sectorDefs) {
                            val isHot = deg in hotSectors
                            secPaint.color = if (isHot) C.red.toArgb() else Color(0xFF7CA5B2).toArgb()
                            val rad = Math.toRadians(deg - 90.0)
                            val labelR = r + 13.dp.toPx()
                            val lx = (c.x + labelR * cos(rad).toFloat()).coerceIn(34.dp.toPx(), size.width - 34.dp.toPx())
                            val ly = (c.y + labelR * sin(rad).toFloat() + 3.dp.toPx()).coerceIn(14.dp.toPx(), size.height - 6.dp.toPx())
                            drawContext.canvas.nativeCanvas.drawText(text, lx, ly, secPaint)
                        }
                    }

                    // Facing cone — which way the PHONE is pointing. Distinct from the rotating green
                    // phosphor sweep (which means nothing): a steady cyan/white wedge so orientation is obvious.
                    // HDG mode: fixed pointing up (up = where you face). N-UP mode: rotated to your heading.
                    if (useCompassScope) {
                        val facingScreenDeg = if (northUp) heading!! else 0.0
                        val facingCanvasDeg = facingScreenDeg - 90.0
                        val facingRad = Math.toRadians(facingCanvasDeg)
                        val halfDeg = 30.0
                        drawArc(
                            brush = Brush.radialGradient(
                                colors = listOf(C.cyan.copy(alpha = 0.26f), C.cyan.copy(alpha = 0.06f), Color.Transparent),
                                center = c,
                                radius = r,
                            ),
                            startAngle = (facingCanvasDeg - halfDeg).toFloat(),
                            sweepAngle = (halfDeg * 2).toFloat(),
                            useCenter = true,
                            topLeft = Offset(c.x - r, c.y - r),
                            size = Size(r * 2f, r * 2f),
                        )
                        for (edge in listOf(-halfDeg, halfDeg)) {
                            val a = Math.toRadians(facingCanvasDeg + edge)
                            drawLine(
                                C.cyan.copy(alpha = 0.45f), c,
                                Offset(c.x + r * cos(a).toFloat(), c.y + r * sin(a).toFloat()), 1.3f,
                            )
                        }
                        // Centre facing line + a crisp white arrowhead at the rim pointing where you face.
                        val tipR = r * 0.9f
                        val tip = Offset(c.x + tipR * cos(facingRad).toFloat(), c.y + tipR * sin(facingRad).toFloat())
                        drawLine(Color.White.copy(alpha = 0.75f), c, tip, 2.2f)
                        val ah = 11.dp.toPx(); val aw = 6.5.dp.toPx()
                        val baseR = tipR - ah
                        val baseC = Offset(c.x + baseR * cos(facingRad).toFloat(), c.y + baseR * sin(facingRad).toFloat())
                        val perp = facingRad + Math.PI / 2.0
                        val arrow = Path().apply {
                            moveTo(tip.x, tip.y)
                            lineTo(baseC.x + aw * cos(perp).toFloat(), baseC.y + aw * sin(perp).toFloat())
                            lineTo(baseC.x - aw * cos(perp).toFloat(), baseC.y - aw * sin(perp).toFloat())
                            close()
                        }
                        drawPath(arrow, Color.White.copy(alpha = 0.92f))
                    }

                    // Center user marker
                    drawCircle(C.cyan.copy(alpha = 0.25f), 11f, c)
                    drawCircle(Color.White, 5.5f, c)

                    // Bearing line from center to selected target
                    placed.firstOrNull { (t, _) -> t.id == selected }?.let { (t, deg) ->
                        val rad = Math.toRadians(deg - 90.0)
                        val rr = r * radiusOf(t.distM, rangeM)
                        val pt = Offset(c.x + rr * cos(rad).toFloat(), c.y + rr * sin(rad).toFloat())
                        drawLine(t.color.copy(alpha = 0.55f), c, pt, 1.8f)
                    }

                    // Draw non-threat blips first (softly dimmed when threats are present so threats pop immediately)
                    val dimEveryday = threatInView > 0 && selected == null
                    for ((t, deg) in placed) {
                        if (t.threat) continue
                        val rad = Math.toRadians(deg - 90.0)
                        val rr = r * radiusOf(t.distM, rangeM)
                        val pt = Offset(c.x + rr * cos(rad).toFloat(), c.y + rr * sin(rad).toFloat())
                        val sel = t.id == selected
                        val alpha = if (sel) 1f else if (dimEveryday) 0.45f else 0.90f
                        drawCircle(t.color.copy(alpha = 0.20f * alpha), if (sel) 18f else 11f, pt)
                        drawCircle(t.color.copy(alpha = alpha), if (sel) 8.5f else 5.5f, pt)
                        if (sel) drawTargetReticle(pt, t.color)
                    }

                    // Draw Threat blips ON TOP as crisp pulsing diamonds!
                    for ((t, deg) in placed) {
                        if (!t.threat) continue
                        val rad = Math.toRadians(deg - 90.0)
                        val rr = r * radiusOf(t.distM, rangeM)
                        val pt = Offset(c.x + rr * cos(rad).toFloat(), c.y + rr * sin(rad).toFloat())
                        val sel = t.id == selected
                        // Animated pulsing warning halo
                        val ringR = (10f + pulse * 18f)
                        drawCircle(t.color.copy(alpha = (1f - pulse) * 0.55f), ringR, pt, style = Stroke(2f))
                        // Crisp diamond marker with white border
                        val sz = if (sel) 11f else 8.5f
                        val diamond = Path().apply {
                            moveTo(pt.x, pt.y - sz)
                            lineTo(pt.x + sz, pt.y)
                            lineTo(pt.x, pt.y + sz)
                            lineTo(pt.x - sz, pt.y)
                            close()
                        }
                        drawPath(diamond, t.color)
                        drawPath(diamond, Color.White.copy(alpha = 0.92f), style = Stroke(1.8f))
                        if (sel) drawTargetReticle(pt, Color.White)
                    }

                    // Auto-labels for top 2 closest threats (when not selected)
                    for ((t, deg) in placed) {
                        if (t.id !in autoTaggedIds) continue
                        val rad = Math.toRadians(deg - 90.0)
                        val rr = r * radiusOf(t.distM, rangeM)
                        val pt = Offset(c.x + rr * cos(rad).toFloat(), c.y + rr * sin(rad).toFloat())
                        drawFloatingTag(pt, "${t.label.take(18)} · ${fmtM(t.distM)}", t.color, compact = true)
                    }

                    // Selected target tag (always on top)
                    placed.firstOrNull { (t, _) -> t.id == selected }?.let { (t, deg) ->
                        val rad = Math.toRadians(deg - 90.0)
                        val rr = r * radiusOf(t.distM, rangeM)
                        val pt = Offset(c.x + rr * cos(rad).toFloat(), c.y + rr * sin(rad).toFloat())
                        val text = "${if (t.label.length > 22) t.label.take(21) + "…" else t.label} · ${fmtM(t.distM)}"
                        drawFloatingTag(pt, text, t.color, compact = false)
                    }
                }

                // Minimalist corner HUD telemetry inside square corners (zero extra height!)
                Text(
                    when {
                        useCompassScope -> "${if (northUp) "N-UP" else "HDG"} %03d° %s".format(heading!!.toInt(), compassOf(heading))
                        threatsMode -> "THREAT SECTORS"
                        else -> "8-SECTOR SCOPE"
                    },
                    color = Color(0xFF7CA5B2), fontSize = 9.5.sp, fontFamily = Mono, fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.align(Alignment.TopStart).padding(8.dp),
                )
                Text(
                    when {
                        threatInView > 0 -> "⚠ $threatInView THREAT${if (threatInView == 1) "" else "S"}"
                        useCompassScope -> "${placed.size} BRG · ${visible.size} LIVE"
                        else -> "${visible.size} LIVE"
                    },
                    color = if (threatInView > 0) C.red else C.cyan, fontSize = 9.5.sp, fontFamily = Mono, fontWeight = FontWeight.Bold,
                    modifier = Modifier.align(Alignment.TopEnd).padding(8.dp),
                )
                Text(
                    "RNG ${rangeM.toInt()}m",
                    color = Color(0xFF6B8E9B), fontSize = 9.5.sp, fontFamily = Mono,
                    modifier = Modifier.align(Alignment.BottomStart).padding(8.dp),
                )
                Text(
                    if (useCompassScope) "ARC $coveredBins/12" else "${placed.size} PLOTTED",
                    color = if (useCompassScope && coveredBins >= 8) C.green else Color(0xFF6B8E9B),
                    fontSize = 9.5.sp, fontFamily = Mono,
                    modifier = Modifier.align(Alignment.BottomEnd).padding(8.dp),
                )
            }
        }

        // Explain detections with unresolved bearings even after some targets have locked.
        if (useCompassScope && pendingCompass.isNotEmpty()) {
            item(key = "turn-hint") {
                Text(
                    "Keep scanning normally; RSSI readings build over up to 2 minutes and confirmed directions stay locked while a device is active. Brief movement through different headings can help.",
                    color = C.cyan, fontSize = 11.5.sp, modifier = Modifier.padding(horizontal = 2.dp),
                )
            }
        }

        // 4. Clean Range Selector Row directly under scope
        item(key = "ranges") {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                RangeChip(if (zoom == null) "Auto ${rangeM.toInt()}m" else "Auto", zoom == null, Modifier.weight(1.45f)) { zoom = null }
                for (r in RangesM) RangeChip("${r.toInt()}m", zoom == r, Modifier.weight(1f)) { zoom = r }
            }
        }

        // 5. Focused Selected Target Card (with Inspect Advert / Drone Telemetry / Track / Chart / Mine)
        val selTarget = visible.firstOrNull { it.id == selected }
        if (selTarget != null) {
            item(key = "selected-card") {
                Card(accent = selTarget.color) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(categoryIcon(selTarget.category), fontSize = 20.sp)
                        Spacer(Modifier.width(8.dp))
                        Column(Modifier.weight(1f)) {
                            Text(selTarget.label, color = C.text, fontSize = 14.5.sp, fontWeight = FontWeight.Bold, maxLines = 2)
                            Text(
                                listOfNotNull(selTarget.category.title, selTarget.vendor, selTarget.phy.ifEmpty { null }).joinToString(" · "),
                                color = C.muted, fontSize = 11.5.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                            )
                        }
                        Column(horizontalAlignment = Alignment.End) {
                            Text("${selTarget.rssi} dBm", color = selTarget.color, fontFamily = Mono, fontSize = 12.5.sp, fontWeight = FontWeight.Bold)
                            Text(
                                "${fmtBar(selTarget.distM)} ${selTarget.distQuality.badge}",
                                color = if (selTarget.distQuality == DistQuality.EXACT) C.green else C.muted,
                                fontFamily = Mono, fontSize = 10.5.sp,
                            )
                        }
                    }

                    // Bearing & steering cue or live Drone Remote ID summary
                    val bearingLine = selTarget.bearingDeg?.let { brg ->
                        val cue = heading?.let { " · ${RadarTracker.turnCue(brg, it)}" } ?: ""
                        val src = when (selTarget.bearingSource) {
                            BearingSource.EXACT_GPS -> "Exact GPS"
                            BearingSource.TRILATERATED -> "Map fix"
                            BearingSource.COMPASS_SHADOW -> "Shadow ±${selTarget.spreadDb ?: 0} dB"
                            else -> ""
                        }
                        "Bearing %03d° %s%s (%s)".format(brg.toInt(), compassOf(brg), cue, src)
                    }
                    if (bearingLine != null) {
                        Text(bearingLine, color = C.cyan, fontSize = 11.5.sp, fontFamily = Mono, modifier = Modifier.padding(top = 4.dp))
                    }
                    if (selTarget.detail.isNotBlank()) {
                        Text(selTarget.detail, color = C.muted, fontSize = 11.5.sp, maxLines = 2, modifier = Modifier.padding(top = 3.dp))
                    }

                    val chart = remember(hub.sensors.ble, selTarget.id) {
                        if (!selTarget.isWifi) Hub.locate.view(selTarget.id) else null
                    }
                    chart?.recent?.takeIf { it.size >= 2 }?.let { Sparkline(it, selTarget.color) }

                    FlowRow(
                        Modifier.padding(top = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        PillButton("⌖ Track", C.cyan) { Hub.trackRadio(selTarget.id, selTarget.label) }
                        selTarget.ble?.let { bDev ->
                            PillButton("🔍 Inspect", C.cyan) { inspectedBle = bDev }
                        }
                        selTarget.wifi?.let { wNet ->
                            PillButton("🔍 Inspect", C.cyan) { inspectedWifi = wNet }
                        }
                        if (Hub.map?.findByDeviceId(selTarget.id) != null) {
                            PillButton("🗺 Map", C.blue) { Hub.showDeviceOnMap(selTarget.id, selTarget.label) }
                        }
                        if (!selTarget.isWifi) {
                            PillButton(if (chartOpen) "Hide chart" else "Signal chart", C.muted) { chartOpen = !chartOpen }
                        }
                        val mine = selTarget.id in hub.mine
                        PillButton(if (mine) "★ Mine" else "☆ Mine", if (mine) C.green else C.muted) { Hub.toggleMine(selTarget.id) }
                    }
                    if (chartOpen && !selTarget.isWifi) LocateChart(chart, hub.sensors.location)
                }
            }
        }

        // 6. Compact Proximity Strip + Category-Grouped Target List (threats first, closest-first within each category)
        val listTargets = if (useCompassScope && pendingCompass.isNotEmpty()) pendingCompass else visible
        if (listTargets.isNotEmpty()) {
            val groupedTargets = RadarTracker.groupByCategory(listTargets, { it.category }, { it.distM }, { it.rssi })
            item(key = "prox-hdr") {
                val hdr = if (useCompassScope && pendingCompass.isNotEmpty()) {
                    "Awaiting bearing (${pendingCompass.size} · ${groupedTargets.size} cat)"
                } else {
                    "By category (${listTargets.size} · ${groupedTargets.size} cat)"
                }
                SectionTitle(hdr, Modifier.padding(top = 4.dp))
            }
            item(key = "swarm") {
                DistanceSwarm(listTargets, selected) { selected = it }
            }
            for ((cat, targets) in groupedTargets) {
                val isOpen = openCats[cat.name] ?: (catFilter == cat || cat !in RadarClosedByDefault)
                val catCol = categoryColor(cat)
                item(key = "rcat-hdr-${cat.name}") {
                    Row(
                        Modifier.fillMaxWidth()
                            .defaultMinSize(minHeight = 38.dp)
                            .background(if (cat.threat) catCol.copy(alpha = 0.08f) else Color.Transparent, RoundedCornerShape(8.dp))
                            .clickable { openCats[cat.name] = !isOpen }
                            .padding(horizontal = 4.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(if (isOpen) "▾" else "▸", color = C.muted, fontSize = 13.sp, modifier = Modifier.width(16.dp))
                        Box(Modifier.size(8.dp).background(catCol, CircleShape))
                        Spacer(Modifier.width(7.dp))
                        Text(categoryIcon(cat), fontSize = 13.sp)
                        Spacer(Modifier.width(6.dp))
                        Text(
                            cat.title.uppercase(),
                            color = if (cat.threat) catCol else C.text,
                            fontSize = 11.5.sp,
                            fontWeight = FontWeight.SemiBold,
                            letterSpacing = 1.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        Text(
                            fmtBar(targets.first().distM),
                            color = C.muted,
                            fontSize = 10.5.sp,
                            fontFamily = Mono,
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(
                            "${targets.size}",
                            color = if (cat.threat) catCol else C.cyan,
                            fontSize = 11.5.sp,
                            fontFamily = Mono,
                            fontWeight = FontWeight.Bold,
                        )
                    }
                }
                if (isOpen) {
                    items(targets, key = { "bar-" + it.id }) { t ->
                        TargetProximityRow(t, t.id == selected) { selected = t.id }
                    }
                }
            }
        } else {
            item(key = "empty") {
                Text(
                    when {
                        catFilter != null -> "No ${catFilter.title.lowercase()} heard right now."
                        filter == 0 -> "No active threat transmitters detected."
                        else -> "Scanning nearby Bluetooth & Wi-Fi radios…"
                    },
                    color = C.muted, fontSize = 12.sp, modifier = Modifier.padding(top = 6.dp),
                )
            }
        }

        item { Spacer(Modifier.height(12.dp)) }
    }

    if (pickerOpen) {
        CategoryPickerSheet(
            counts = countsByCat,
            selected = catFilter,
            threatsOnly = filter == 0 && catFilter == null,
            totalAll = allTargets.size,
            totalThreats = totalThreats,
            onSelectAll = {
                catFilterName = null
                filter = 2
                selected = null
                pickerOpen = false
            },
            onSelectThreats = {
                catFilterName = null
                filter = 0
                selected = null
                pickerOpen = false
            },
            onSelectCategory = { cat ->
                catFilterName = cat.name
                selected = null
                pickerOpen = false
            },
            onDismiss = { pickerOpen = false },
        )
    }

    liveInspected?.let { dev ->
        BleInspectorSheet(dev = dev, mine = dev.addr in hub.mine, onDismiss = { inspectedBle = null })
    }
    liveInspectedWifi?.let { net ->
        WifiInspectorSheet(net = net, allWifi = hub.sensors.wifi, mine = net.bssid in hub.mine, onDismiss = { inspectedWifi = null })
    }
}

private fun DrawScope.drawTargetReticle(pt: Offset, col: Color) {
    val rr = 15f
    drawCircle(col, rr, pt, style = Stroke(2f))
    drawLine(col, Offset(pt.x - rr - 5f, pt.y), Offset(pt.x - rr + 3f, pt.y), 2f)
    drawLine(col, Offset(pt.x + rr - 3f, pt.y), Offset(pt.x + rr + 5f, pt.y), 2f)
    drawLine(col, Offset(pt.x, pt.y - rr - 5f), Offset(pt.x, pt.y - rr + 3f), 2f)
    drawLine(col, Offset(pt.x, pt.y + rr - 3f), Offset(pt.x, pt.y + rr + 5f), 2f)
}

private fun DrawScope.drawFloatingTag(pt: Offset, text: String, accent: Color, compact: Boolean) {
    val tp = android.graphics.Paint().apply {
        color = android.graphics.Color.WHITE
        textSize = (if (compact) 10.sp else 11.5.sp).toPx()
        isAntiAlias = true
        isFakeBoldText = true
    }
    val pad = (if (compact) 5.dp else 7.dp).toPx()
    val h = (if (compact) 19.dp else 23.dp).toPx()
    val w = tp.measureText(text) + pad * 2f
    val x = (pt.x - w / 2f).coerceIn(4f, maxOf(4f, size.width - w - 4f))
    val offsetY = (if (compact) 14.dp else 18.dp).toPx()
    val y = (pt.y - h - offsetY).let { if (it < 22.dp.toPx()) pt.y + offsetY else it }
    val corner = CornerRadius(6.dp.toPx())
    drawRoundRect(Color(0xEB071016), Offset(x, y), Size(w, h), corner)
    drawRoundRect(accent.copy(alpha = if (compact) 0.78f else 1f), Offset(x, y), Size(w, h), corner, style = Stroke(if (compact) 1.4f else 1.8f))
    drawContext.canvas.nativeCanvas.drawText(text, x + pad, y + h / 2f - (tp.ascent() + tp.descent()) / 2f, tp)
}

private val RadarClosedByDefault = setOf(Category.UNNAMED, Category.HIDDEN_NETS)
private const val SWARM_MIN_M = 0.5
private const val SWARM_MAX_M = 100.0

private fun swarmX(m: Double): Float =
    (log10(m.coerceIn(SWARM_MIN_M, SWARM_MAX_M) / SWARM_MIN_M) / log10(SWARM_MAX_M / SWARM_MIN_M)).toFloat()

private fun fmtBar(m: Double): String = if (m < 10) "~%.1f m".format(m) else "~${m.toInt()} m"

@Composable
private fun RangeChip(text: String, on: Boolean, modifier: Modifier, onClick: () -> Unit) {
    val shape = RoundedCornerShape(9.dp)
    Box(
        modifier.height(34.dp)
            .background(if (on) C.cyan.copy(alpha = 0.16f) else C.panel, shape)
            .border(1.dp, if (on) C.cyan else C.line, shape)
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text, color = if (on) C.cyan else C.muted,
            fontSize = 11.sp, fontWeight = if (on) FontWeight.SemiBold else FontWeight.Normal,
            maxLines = 1, softWrap = false,
        )
    }
}

/** Dark-glass log-scale proximity strip: threats rendered as diamonds on top, tap any dot to lock on scope. */
@Composable
private fun DistanceSwarm(items: List<RadarTarget>, selected: String?, onSelect: (String) -> Unit) {
    val dotPx = with(androidx.compose.ui.platform.LocalDensity.current) { 9.dp.toPx() }
    val spots = remember { arrayOf<List<Pair<RadarTarget, Offset>>>(emptyList()) }
    Box(
        Modifier.fillMaxWidth()
            .background(Color(0xFF061015), RoundedCornerShape(12.dp))
            .border(1.dp, Color(0xFF15303A), RoundedCornerShape(12.dp))
            .padding(horizontal = 6.dp, vertical = 4.dp),
    ) {
        Canvas(
            Modifier.fillMaxWidth().height(84.dp).pointerInput(items) {
                detectTapGestures { t ->
                    spots[0].minByOrNull { (_, o) -> hypot(o.x - t.x, o.y - t.y) }
                        ?.takeIf { (_, o) -> hypot(o.x - t.x, o.y - t.y) < dotPx * 2.8f }
                        ?.let { onSelect(it.first.id) }
                }
            },
        ) {
            val axisY = size.height - 17.sp.toPx()
            val left = 8f; val usable = size.width - 16f
            val grid = Color(0xFF173840)
            drawLine(grid, Offset(left, axisY), Offset(left + usable, axisY), 1.4f)
            val paint = android.graphics.Paint().apply {
                isAntiAlias = true; textSize = 9.5.sp.toPx(); color = Color(0xFF6B8E9B).toArgb()
                textAlign = android.graphics.Paint.Align.CENTER
                typeface = android.graphics.Typeface.MONOSPACE
            }
            for (m in listOf(1.0, 3.0, 10.0, 30.0, 100.0)) {
                val x = left + swarmX(m) * usable
                drawLine(grid, Offset(x, 6f), Offset(x, axisY + 4f), 0.9f)
                paint.textAlign = if (m == 100.0) android.graphics.Paint.Align.RIGHT else android.graphics.Paint.Align.CENTER
                drawContext.canvas.nativeCanvas.drawText("${m.toInt()}m", x, size.height - 2f, paint)
            }
            val columns = HashMap<Int, Int>()
            // Draw non-threats lower and threats cleanly on top
            val sortedForStack = items.sortedBy { it.threat }
            val raw = sortedForStack.map { d ->
                val col = ((left + swarmX(d.distM) * usable) / dotPx).toInt()
                val stack = columns[col] ?: 0; columns[col] = stack + 1
                Triple(d, col, stack)
            }
            val step = minOf(dotPx, (axisY - 6f) / (columns.values.maxOrNull() ?: 1).coerceAtLeast(1))
            val placed = raw.map { (d, col, stack) ->
                d to Offset(col * dotPx + dotPx / 2f, axisY - 6f - step / 2f - stack * step)
            }
            spots[0] = placed
            for ((d, o) in placed) {
                if (d.threat) {
                    val sz = step * 0.56f
                    val dia = Path().apply {
                        moveTo(o.x, o.y - sz); lineTo(o.x + sz, o.y); lineTo(o.x, o.y + sz); lineTo(o.x - sz, o.y); close()
                    }
                    drawPath(dia, d.color)
                    drawPath(dia, Color.White.copy(alpha = 0.85f), style = Stroke(1.3f))
                } else {
                    drawCircle(d.color, step * 0.42f, o)
                }
                if (d.id == selected) drawCircle(Color.White, step * 0.78f, o, style = Stroke(2.2f))
            }
        }
    }
}

/** Clean proximity row with category accent bar, icon, PHY/cal tag, proximity fill, RSSI, and distance. */
@Composable
private fun TargetProximityRow(t: RadarTarget, selected: Boolean, onClick: () -> Unit) {
    val bg = when {
        selected -> t.color.copy(alpha = 0.16f)
        t.threat -> t.color.copy(alpha = 0.08f)
        else -> C.panel
    }
    Row(
        Modifier.fillMaxWidth()
            .background(bg, RoundedCornerShape(10.dp))
            .border(1.dp, if (selected) t.color else if (t.threat) t.color.copy(alpha = 0.45f) else Color.Transparent, RoundedCornerShape(10.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Box(Modifier.width(3.dp).height(26.dp).background(t.color, RoundedCornerShape(2.dp)))
        Text(categoryIcon(t.category), fontSize = 14.sp)
        Column(Modifier.weight(1f)) {
            Text(
                t.label,
                color = if (selected) C.cyan else C.text,
                fontSize = 12.sp,
                fontWeight = if (t.threat || selected) FontWeight.SemiBold else FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Canvas(Modifier.weight(1f).height(5.dp)) {
                    drawRoundRect(Color(0xFF102832), cornerRadius = CornerRadius(3f))
                    val w = size.width * (1f - swarmX(t.distM)).coerceIn(0.06f, 1f)
                    drawRoundRect(t.color, size = size.copy(width = w), cornerRadius = CornerRadius(3f))
                }
                if (t.phy.isNotEmpty() && t.phy != "LE 1M") {
                    Text(t.phy, color = C.muted, fontSize = 9.5.sp, fontFamily = Mono, maxLines = 1)
                }
            }
        }
        Column(horizontalAlignment = Alignment.End) {
            Text(fmtBar(t.distM), color = if (t.threat) t.color else C.text, fontSize = 11.5.sp, fontFamily = Mono, fontWeight = FontWeight.SemiBold)
            Text("${t.rssi} dBm", color = C.muted, fontSize = 10.sp, fontFamily = Mono)
        }
    }
}

private fun fmtM(m: Double): String = if (m < 1) "<1 m" else if (m < 10) "%.1f m".format(m) else "${(m / 5).toInt() * 5} m"
private val Compass = arrayOf("N", "NE", "E", "SE", "S", "SW", "W", "NW")
private fun compassOf(d: Double): String = Compass[(((d % 360) + 360) % 360 / 45 + 0.5).toInt() % 8]

/** Recent signal levels as a small line (newest on the right). */
@Composable
private fun Sparkline(levels: List<Int>, color: Color) {
    Canvas(Modifier.fillMaxWidth().height(26.dp).padding(top = 4.dp)) {
        val lo = levels.min() - 2; val hi = maxOf(levels.max() + 2, lo + 10)
        val path = Path()
        levels.forEachIndexed { i, v ->
            val x = size.width * i / (levels.size - 1)
            val y = size.height * (1f - (v - lo).toFloat() / (hi - lo))
            if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
        }
        drawPath(path, color, style = Stroke(2.2f))
    }
}

/**
 * Signal chart (as in RFWatch): every spot this device was heard from, coloured by strength, where you are now, and the
 * most likely position with how far off it may be. Walk around and the estimate tightens.
 */
@Composable
private fun LocateChart(v: com.hunt.core.engine.LocateTracker.View?, you: com.hunt.core.engine.Location?) {
    val place = v?.place
    val summary = when {
        v == null || v.spots.isEmpty() -> "No GPS-tagged hearings yet: keep Location on and keep moving."
        place == null || place.kind == PlaceKind.NEAR ->
            "Heard from about one area so far (${place?.spreadM?.toInt() ?: 0} m of movement), so the direction is unknown. " +
                "Walk 20 to 30 m in a few directions: red dots mark where it is strongest."
        you != null -> {
            val kx = 111_320.0 * cos(Math.toRadians(you.lat))
            val e = (place.lon - you.lon) * kx; val n = (place.lat - you.lat) * 111_320.0
            "Most likely about ${hypot(e, n).toInt()} m ${compassOf(Math.toDegrees(kotlin.math.atan2(e, n)))} of you (within ${place.radiusM.toInt()} m), " +
                "from ${v.spots.size} spots over ${place.spreadM.toInt()} m of movement."
        }
        else -> "Position estimated from ${v.spots.size} spots (within ${place.radiusM.toInt()} m)."
    }
    Text(summary, color = C.text, fontSize = 11.5.sp, modifier = Modifier.padding(top = 6.dp))
    if (v == null || v.spots.isEmpty()) return
    Canvas(Modifier.fillMaxWidth().height(240.dp).padding(top = 6.dp)) { drawLocate(v, you) }
    v.spots.maxByOrNull { it.rssi }?.let { best ->
        Text(
            "Strongest ${best.rssi} dBm · heard ${v.hearings}× from ${v.spots.size} spot${if (v.spots.size == 1) "" else "s"} · blue = weak, red = strong",
            color = C.muted, fontSize = 10.5.sp, modifier = Modifier.padding(top = 4.dp),
        )
    }
}

private fun DrawScope.drawLocate(v: com.hunt.core.engine.LocateTracker.View, you: com.hunt.core.engine.Location?) {
    val place = v.place
    val cLat = place?.lat ?: v.spots[0].lat; val cLon = place?.lon ?: v.spots[0].lon
    val kx = 111_320.0 * cos(Math.toRadians(cLat))
    fun e(lon: Double) = (lon - cLon) * kx
    fun n(lat: Double) = (lat - cLat) * 111_320.0
    var extent = maxOf(10.0, place?.radiusM ?: 0.0)
    for (s in v.spots) extent = maxOf(extent, kotlin.math.abs(e(s.lon)), kotlin.math.abs(n(s.lat)))
    you?.let { extent = maxOf(extent, kotlin.math.abs(e(it.lon)), kotlin.math.abs(n(it.lat))) }
    extent *= 1.15
    val cx = size.width / 2f; val cy = size.height / 2f
    val scale = (minOf(cx, cy) / extent).toFloat()
    fun at(east: Double, north: Double) = Offset(cx + east.toFloat() * scale, cy - north.toFloat() * scale)
    drawRect(Color(0xFF061015))
    val grid = Color(0xFF173840)
    drawLine(grid, Offset(cx, 0f), Offset(cx, size.height), 1f)
    drawLine(grid, Offset(0f, cy), Offset(size.width, cy), 1f)
    val paint = android.graphics.Paint().apply { isAntiAlias = true; textSize = 10.5.sp.toPx(); color = C.muted.toArgb() }
    drawContext.canvas.nativeCanvas.drawText("N \u2191   \u00B1${extent.toInt()} m", 10f, 14.sp.toPx(), paint)
    val lo = v.spots.minOf { it.rssi }; val span = (v.spots.maxOf { it.rssi } - lo).coerceAtLeast(1)
    for (s in v.spots.sortedBy { it.rssi }) {
        val t = (s.rssi - lo).toFloat() / span
        val col = Color(red = 0.25f + 0.75f * t, green = 0.55f * (1 - t) + 0.2f, blue = 1f - 0.85f * t)
        drawCircle(col.copy(alpha = 0.9f), 5f + 6f * t + (ln(s.count.toFloat()) * 2.2f).coerceAtMost(8f), at(e(s.lon), n(s.lat)))
    }
    place?.let { p ->
        val c = at(0.0, 0.0); val r = p.radiusM.toFloat() * scale
        drawCircle(Color.White.copy(alpha = 0.10f), r, c)
        drawCircle(Color.White.copy(alpha = 0.7f), r, c, style = Stroke(2f))
        drawLine(Color.White, Offset(c.x - 10f, c.y - 10f), Offset(c.x + 10f, c.y + 10f), 3.5f)
        drawLine(Color.White, Offset(c.x - 10f, c.y + 10f), Offset(c.x + 10f, c.y - 10f), 3.5f)
    }
    you?.let {
        val p = at(e(it.lon), n(it.lat))
        drawCircle(C.cyan, 7f, p); drawCircle(C.cyan, 14f, p, style = Stroke(2.2f))
        drawContext.canvas.nativeCanvas.drawText("YOU", p.x + 18f, p.y + 7f, paint)
    }
}
