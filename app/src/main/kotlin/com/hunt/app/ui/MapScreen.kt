package com.hunt.app.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Paint
import android.graphics.drawable.GradientDrawable
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Layers
import androidx.compose.material.icons.filled.MyLocation
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material.icons.filled.ZoomOutMap
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.hunt.app.Hub
import com.hunt.app.HubState
import com.hunt.core.adsb.Aircraft
import com.hunt.core.adsb.AircraftRole
import com.hunt.core.adsb.EmergencyStatus
import com.hunt.core.adsb.EmitterCategory
import com.hunt.core.detect.Category
import com.hunt.core.detect.Tier
import com.hunt.core.ident.Vendors
import com.hunt.core.map.Layer
import com.hunt.core.map.MapAgg
import com.hunt.core.map.MapCluster
import com.hunt.core.map.MapEvent
import com.hunt.core.map.MapItem
import com.hunt.core.map.Place
import com.hunt.core.map.PlaceKind
import com.hunt.core.map.PlaceMethod
import com.hunt.core.map.Reading
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.osmdroid.config.Configuration
import org.osmdroid.tileprovider.tilesource.TileSourceFactory
import org.osmdroid.util.BoundingBox
import org.osmdroid.util.GeoPoint
import org.osmdroid.views.MapView
import org.osmdroid.views.overlay.Marker
import org.osmdroid.views.overlay.Overlay
import org.osmdroid.views.overlay.Polygon
import org.osmdroid.views.overlay.Polyline

private val FollowerDashEffect = android.graphics.DashPathEffect(floatArrayOf(18f, 12f), 0f)
private val GlassBg = Color(0xEB0B1219)
private val SheetBg = Color(0xF70B1219)

@Suppress("UNUSED_PARAMETER")
private fun kindColour(kind: String, tier: Tier): Color = categoryColor(Category.of(kind))
private fun tierOf(s: String) = runCatching { Tier.valueOf(s) }.getOrDefault(Tier.QUIET)

private class DotIconCache(private val ctx: Context) {
    private val cache = HashMap<Long, android.graphics.drawable.Drawable>()
    fun get(c: Color, sizeDp: Int): android.graphics.drawable.Drawable {
        val argb = c.toArgb()
        val key = (argb.toLong() shl 32) or (sizeDp.toLong() and 0xFFFFFFFFL)
        return cache.getOrPut(key) {
            GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(argb)
                setStroke((2 * ctx.resources.displayMetrics.density).toInt(), android.graphics.Color.BLACK)
                val px = (sizeDp * ctx.resources.displayMetrics.density).toInt()
                setSize(px, px)
            }
        }
    }
}

/** Rich selection model for the floating inspector card and map highlight overlays. */
private data class Sel(
    val title: String,
    val accent: Color,
    val lines: List<String>,
    val lat: Double = 0.0,
    val lon: Double = 0.0,
    val radiusM: Double = 0.0,
    val placeBadge: String? = null,
    val placeBadgeColor: Color = C.cyan,
    val trackId: String? = null,
    val trackLabel: String? = null,
    val readings: List<Reading> = emptyList(),
    val copyText: String = "",
    val itemKey: String? = null,
    val itemCategory: Category? = null,
)

private val timeFmt = java.text.SimpleDateFormat("d MMM HH:mm", java.util.Locale.getDefault())
private fun ts(t: Double) = timeFmt.format(java.util.Date((t * 1000).toLong()))

/** Maker name, from the saved name or the Bluetooth maker id in the advert. */
private fun makerOf(m: MapItem): String? = m.vendor ?: m.adv.substringAfter("c:", "").substringBefore(',').substringBefore(' ')
    .toIntOrNull(16)?.let { Vendors.company(it) }

private fun placeBadgeOf(p: Place): Pair<String, Color> = when (p.method) {
    PlaceMethod.EXACT_GPS -> "EXACT GPS" to C.green
    PlaceMethod.TRILATERATED -> "TRILATERATED ±${p.radiusM.toInt()}m" to if (p.radiusM <= 14.0) C.green else C.cyan
    PlaceMethod.ALONG_WALK -> "ALONG WALK ±${p.radiusM.toInt()}m" to C.cyan
    PlaceMethod.SINGLE_AREA -> "NEAR ±${p.radiusM.toInt()}m" to C.amber
}

private fun placeLine(p: Place): String = when (p.method) {
    PlaceMethod.EXACT_GPS -> "Exact GPS coordinates broadcast by the device"
    PlaceMethod.TRILATERATED -> buildString {
        append("2D trilaterated from ${p.spotCount} spatial spots across ${p.spreadM.toInt()} m")
        if (p.pathLossN > 0.0) append(" (n=${"%.1f".format(p.pathLossN)} · fit ±${"%.1f".format(p.fitErrorDb)} dB)")
        else append(" (fit ±${"%.1f".format(p.fitErrorDb)} dB)")
    }
    PlaceMethod.ALONG_WALK -> "Closest approach along a ${p.spreadM.toInt()} m walk (${p.spotCount} spots)"
    PlaceMethod.SINGLE_AREA -> "Only heard near one spot (${p.spotCount.coerceAtLeast(1)} fix)"
}

private fun itemSel(m: MapItem, addresses: Int = 1): Sel {
    val p = m.place
    val (badge, badgeCol) = placeBadgeOf(p)
    val groupedRotating = m.detail.contains("rotating BLE addresses grouped here")
    val many = if (addresses > 1) "$addresses addresses (phones rotate MACs)" else null
    val canTrack = addresses == 1 && !groupedRotating && m.layer != Layer.CELL
    val coords = if (p.lat != 0.0 || p.lon != 0.0) "%.6f, %.6f".format(java.util.Locale.US, p.lat, p.lon) else ""
    val copy = listOfNotNull(m.label, m.id.ifEmpty { null }, makerOf(m), coords.ifEmpty { null }, "${m.bestRssi} dBm").joinToString(" | ")
    val mKey = MapAgg.key(m.layer, m.id)
    return when (m.layer) {
        Layer.WIFI -> Sel(
            title = m.label,
            accent = categoryColor(m.category),
            lines = listOfNotNull(
                placeLine(p),
                p.guidance.takeIf { it.isNotEmpty() }?.let { "Tip: $it" },
                m.detail.ifEmpty { null },
                makerOf(m)?.let { "Maker: $it" },
                "Strongest ${m.bestRssi} dBm · seen ${m.n}× · ${ts(m.firstT)} – ${ts(m.lastT)}",
            ),
            lat = p.lat, lon = p.lon, radiusM = p.radiusM,
            placeBadge = badge, placeBadgeColor = badgeCol,
            trackId = if (canTrack) m.id else null, trackLabel = m.label,
            readings = m.readings, copyText = copy,
            itemKey = mKey, itemCategory = m.category,
        )
        Layer.BLE -> Sel(
            title = m.label,
            accent = categoryColor(m.category),
            lines = listOfNotNull(
                placeLine(p),
                p.guidance.takeIf { it.isNotEmpty() }?.let { "Tip: $it" },
                many,
                listOfNotNull(makerOf(m)?.let { "Maker: $it" }, m.detail.ifEmpty { null }).joinToString(" · ").ifEmpty { null },
                (if (addresses > 1) "" else "${m.id} · ") + "strongest ${m.bestRssi} dBm · seen ${m.n}×",
                "First ${ts(m.firstT)} · last ${ts(m.lastT)}",
            ),
            lat = p.lat, lon = p.lon, radiusM = p.radiusM,
            placeBadge = badge, placeBadgeColor = badgeCol,
            trackId = if (canTrack) m.id else null, trackLabel = m.label,
            readings = m.readings, copyText = copy,
            itemKey = mKey, itemCategory = m.category,
        )
        Layer.CELL -> Sel(
            title = m.label,
            accent = if (m.flag != null) C.red else categoryColor(m.category),
            lines = listOfNotNull(
                m.flag?.let { "⚠ $it" },
                if (p.method == PlaceMethod.TRILATERATED) placeLine(p) else "Signal-weighted tower centre",
                p.guidance.takeIf { it.isNotEmpty() }?.let { "Tip: $it" },
                m.detail.ifEmpty { null },
                "Strongest ${m.bestRssi} dBm · heard ${m.n}× · ${ts(m.firstT)} – ${ts(m.lastT)}",
            ),
            lat = p.lat, lon = p.lon, radiusM = if (p.method == PlaceMethod.TRILATERATED) p.radiusM else 0.0,
            placeBadge = if (m.flag != null) "FLAGGED" else if (p.method == PlaceMethod.TRILATERATED) badge else "TOWER",
            placeBadgeColor = if (m.flag != null) C.red else if (p.method == PlaceMethod.TRILATERATED) badgeCol else C.muted,
            readings = if (p.method == PlaceMethod.TRILATERATED) m.readings else emptyList(),
            copyText = copy,
            itemKey = mKey, itemCategory = m.category,
        )
        Layer.AIRCRAFT -> Sel(
            title = "✈ ${m.label}",
            accent = if (m.flag != null) C.red else categoryColor(m.category),
            lines = listOfNotNull(
                m.flag?.let { "⚠ $it" },
                "ADS-B 1090 MHz · ICAO ${m.id}",
                m.detail.ifEmpty { null },
                "Peak ${m.bestRssi} dBFS · seen ${m.n}× · ${ts(m.firstT)} – ${ts(m.lastT)}",
            ),
            lat = p.lat, lon = p.lon, radiusM = 0.0,
            placeBadge = if (m.flag != null) "AIR WATCH" else "ADS-B GPS",
            placeBadgeColor = if (m.flag != null) C.red else C.green,
            copyText = copy,
            itemKey = mKey, itemCategory = m.category,
        )
    }
}

internal fun aircraftColor(ac: Aircraft): Color = when {
    ac.emergency != EmergencyStatus.NONE || ac.circling -> C.red
    ac.role == AircraftRole.POLICE -> Color(0xFF3D7BFF)
    ac.role == AircraftRole.MILITARY -> Color(0xFFFF9100)
    ac.role == AircraftRole.EMERGENCY -> Color(0xFFFF4081)
    ac.role == AircraftRole.ROTORCRAFT || ac.category == EmitterCategory.ROTORCRAFT -> C.violet
    else -> Color(0xFF38BDF8)
}

internal fun aircraftIcon(ac: Aircraft): String = when {
    ac.role == AircraftRole.ROTORCRAFT || ac.category == EmitterCategory.ROTORCRAFT -> "🚁"
    ac.role == AircraftRole.UAV || ac.category == EmitterCategory.UAV -> "🛸"
    else -> "✈"
}

private fun formatAltShort(altFt: Int?, onGround: Boolean): String = when {
    onGround -> "GND"
    altFt == null -> ""
    altFt >= 10_000 -> "${"%.1f".format(altFt / 1000.0)}k ft"
    else -> "${altFt.toString().reversed().chunked(3).joinToString(",").reversed()} ft"
}

private fun aircraftSel(ac: Aircraft): Sel {
    val col = aircraftColor(ac)
    val icon = aircraftIcon(ac)
    val title = if (ac.callsign.isNotEmpty()) "$icon ${ac.callsign} (${ac.icao})" else "$icon Aircraft ${ac.icao}"
    val badge = when {
        ac.emergency != EmergencyStatus.NONE -> ac.emergency.squawkHint.ifEmpty { "EMERGENCY" }
        ac.circling -> "CIRCLING"
        ac.role == AircraftRole.POLICE -> "POLICE AIR"
        ac.role == AircraftRole.MILITARY -> "MILITARY"
        ac.onGround -> "ON GROUND"
        else -> "ADS-B LIVE"
    }
    val badgeCol = when {
        ac.emergency != EmergencyStatus.NONE || ac.circling -> C.red
        ac.role == AircraftRole.POLICE -> Color(0xFF3D7BFF)
        ac.role == AircraftRole.MILITARY -> C.amber
        else -> C.green
    }
    val altLine = ac.altitudeFt?.let { ft ->
        val m = (ft * 0.3048).toInt()
        val vr = ac.verticalRateFpm?.takeIf { kotlin.math.abs(it) >= 128 }?.let { if (it > 0) " · ↑+$it fpm" else " · ↓$it fpm" } ?: ""
        "Altitude: ${formatAltShort(ft, false)} ($m m)$vr"
    } ?: if (ac.onGround) "Status: On ground (surface ADS-B)" else null
    val kinLine = listOfNotNull(
        ac.speedKt?.let { kt -> "Speed: $kt kt (${(kt * 1.852).toInt()} km/h)" },
        ac.headingDeg?.let { h -> "Heading: ${h.toInt()}°" },
    ).joinToString(" · ").ifEmpty { null }
    val idLine = listOfNotNull(
        ac.role.label,
        ac.country.ifEmpty { null },
        ac.category.takeIf { it != EmitterCategory.UNKNOWN }?.label,
    ).joinToString(" · ")
    val ageS = ((System.currentTimeMillis() / 1000.0) - ac.lastSeen).toInt().coerceAtLeast(0)
    val coords = if (ac.lat != null && ac.lon != null) "%.5f, %.5f".format(java.util.Locale.US, ac.lat, ac.lon) else ""
    val copy = listOfNotNull(
        ac.callsign.ifEmpty { null },
        "ICAO ${ac.icao}",
        ac.role.label,
        ac.country.ifEmpty { null },
        coords.ifEmpty { null },
        ac.telemetryLine().ifEmpty { null },
    ).joinToString(" | ")
    return Sel(
        title = title,
        accent = col,
        lines = listOfNotNull(
            if (ac.emergency != EmergencyStatus.NONE) "⚠ Transponder emergency: ${ac.emergency.label}" else null,
            if (ac.circling) "⚠ Orbiting / circling flight path detected (≥ 270° turn)" else null,
            idLine.ifEmpty { null },
            altLine,
            kinLine,
            ac.squawk?.let { "Squawk: $it" },
            "Signal ${"%.1f".format(ac.levelDbfs)} dBFS · ${ac.messages} ADS-B frames · ${ageS}s ago",
        ),
        lat = ac.lat ?: 0.0,
        lon = ac.lon ?: 0.0,
        radiusM = 0.0,
        placeBadge = badge,
        placeBadgeColor = badgeCol,
        copyText = copy,
    )
}

private fun eventSel(e: MapEvent, spot: AlertSpot?): Sel {
    val coords = if (e.lat != 0.0 || e.lon != 0.0) "%.6f, %.6f".format(java.util.Locale.US, e.lat, e.lon) else ""
    val canTrack = e.device.isNotEmpty() && (":" in e.device)
    return Sel(
        title = e.title,
        accent = kindColour(e.kind, tierOf(e.tier)),
        lines = listOfNotNull(
            if (e.mostLikely.isNotEmpty()) "Most likely: ${e.mostLikely} (${e.likelihood})" else null,
            spot?.takeIf { it.n > 1 }?.let { "Logged ${it.n}× around here · first ${ts(it.firstT)}" },
            ts(e.t) + (if (e.freqMHz > 0) " · ${"%.1f".format(e.freqMHz)} MHz" else "") + " · ${"%.0f".format(e.strengthDb)} dB",
            e.detail.ifEmpty { null },
        ),
        lat = e.lat, lon = e.lon,
        placeBadge = e.tier,
        placeBadgeColor = C.tier(tierOf(e.tier)),
        trackId = if (canTrack) e.device else null,
        trackLabel = e.title,
        copyText = listOfNotNull(e.title, e.device.ifEmpty { null }, coords.ifEmpty { null }).joinToString(" | "),
    )
}

/** Marker that stays visually on top (e.g. your GPS dot) without ever stealing taps from captures underneath. */
private class PassiveMarker(mapView: MapView) : Marker(mapView) {
    override fun onSingleTapUp(e: android.view.MotionEvent, mapView: MapView): Boolean = false
    override fun onSingleTapConfirmed(e: android.view.MotionEvent, mapView: MapView): Boolean = false
    override fun onDoubleTap(e: android.view.MotionEvent, mapView: MapView): Boolean = false
}

/** Marker that responds immediately on finger-up (zero 300 ms delay) and blocks accidental double-tap zoom. */
private class TapMarker(mapView: MapView, private val onTap: () -> Unit) : Marker(mapView) {
    private var handledDownTime = -1L
    override fun onSingleTapUp(e: android.view.MotionEvent, mapView: MapView): Boolean {
        if (hitTest(e, mapView)) {
            handledDownTime = e.downTime
            onTap()
            return true
        }
        return false
    }
    override fun onSingleTapConfirmed(e: android.view.MotionEvent, mapView: MapView): Boolean =
        e.downTime == handledDownTime
    override fun onDoubleTap(e: android.view.MotionEvent, mapView: MapView): Boolean = hitTest(e, mapView)
}

/**
 * Earth-locked tactical clustering overlay:
 * - Everyday devices are clustered in fixed geographic coordinates (via [MapCluster]) per discrete integer zoom tier
 *   with hysteresis, so panning produces zero movement and pinch-zooming glides smoothly without scattering.
 * - Threats ALWAYS render individually on top with high-contrast halos so nothing critical is ever buried.
 * - Tapping any cluster or overlapping captures lists them immediately without zooming or moving the map focus.
 */
private fun cameraPoiSel(c: com.hunt.app.CameraPoi): Sel {
    val (badge, col) = when (c.kind) {
        "speed_camera" -> "SPEED CAMERA" to C.red
        "alpr" -> "ANPR / ALPR" to C.amber
        "cctv" -> "FIXED CCTV" to C.blue
        else -> "KNOWN CAMERA" to C.blue
    }
    val coords = "%.6f, %.6f".format(java.util.Locale.US, c.lat, c.lon)
    return Sel(
        title = "📷 ${c.label}",
        accent = col,
        lines = listOf(
            "Imported fixed camera overlay ($badge)",
            "Coordinates: $coords",
            "Toggle visibility in Map Layers or manage dataset in Settings.",
        ),
        lat = c.lat,
        lon = c.lon,
        placeBadge = badge,
        placeBadgeColor = col,
        copyText = "${c.label} | $badge | $coords",
    )
}

/** Known fixed cameras imported from a dataset — drawn as diamonds (context, below live captures), tappable to inspect. */
private class CameraPoiOverlay(
    private val pois: List<com.hunt.app.CameraPoi>,
    private val density: Float,
    private val onTapCamera: (com.hunt.app.CameraPoi) -> Unit,
) : Overlay() {
    private val fill = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
    private val stroke = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
        style = android.graphics.Paint.Style.STROKE; color = 0xDD060A0E.toInt()
    }
    private val hitRadiusPx = 24f * density
    @Volatile private var drawn: List<Triple<Float, Float, com.hunt.app.CameraPoi>> = emptyList()
    private var handledTapDownTime = -1L

    override fun draw(canvas: android.graphics.Canvas, mapView: MapView, shadow: Boolean) {
        if (shadow || pois.isEmpty()) return
        val pj = mapView.projection
        val bb = mapView.boundingBox
        val pad = 0.01
        val p = android.graphics.Point(); val tmp = GeoPoint(0.0, 0.0)
        val r = 5.5f * density
        stroke.strokeWidth = 1.6f * density
        val path = android.graphics.Path()
        val pts = ArrayList<Triple<Float, Float, com.hunt.app.CameraPoi>>()
        for (c in pois) {
            if (c.lat < bb.latSouth - pad || c.lat > bb.latNorth + pad || c.lon < bb.lonWest - pad || c.lon > bb.lonEast + pad) continue
            tmp.latitude = c.lat; tmp.longitude = c.lon; pj.toPixels(tmp, p)
            val x = p.x.toFloat(); val y = p.y.toFloat()
            pts += Triple(x, y, c)
            fill.color = when (c.kind) {
                "speed_camera" -> 0xFFFF6577.toInt()   // red
                "alpr" -> 0xFFFFC66D.toInt()           // amber
                else -> 0xFF72BDFF.toInt()             // blue (cctv/other)
            }
            path.reset()
            path.moveTo(x, y - r); path.lineTo(x + r, y); path.lineTo(x, y + r); path.lineTo(x - r, y); path.close()
            canvas.drawPath(path, fill); canvas.drawPath(path, stroke)
        }
        drawn = pts
    }

    private fun hitAt(x: Float, y: Float): com.hunt.app.CameraPoi? {
        var best = hitRadiusPx
        var hit: com.hunt.app.CameraPoi? = null
        for ((fx, fy, c) in drawn) {
            val d = kotlin.math.hypot(x - fx, y - fy)
            if (d < best) { best = d; hit = c }
        }
        return hit
    }

    override fun onSingleTapUp(e: android.view.MotionEvent, mapView: MapView): Boolean {
        val hit = hitAt(e.x, e.y) ?: return false
        handledTapDownTime = e.downTime
        onTapCamera(hit)
        return true
    }

    override fun onSingleTapConfirmed(e: android.view.MotionEvent, mapView: MapView): Boolean =
        e.downTime == handledTapDownTime

    override fun onDoubleTap(e: android.view.MotionEvent, mapView: MapView): Boolean =
        hitAt(e.x, e.y) != null
}

private class TacticalClusterOverlay(
    private val items: List<MapItem>,
    private val density: Float,
    private val onTapItem: (MapItem) -> Unit,
    private val onTapCluster: (List<MapItem>) -> Unit,
    private val onMiss: () -> Unit,
) : Overlay() {
    private val threats = items.filter { it.category.threat }
    private val everyday = items.filter { !it.category.threat }

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = android.graphics.Color.WHITE
        textAlign = Paint.Align.CENTER
        typeface = android.graphics.Typeface.DEFAULT_BOLD
        textSize = 11.5f * density
    }
    private val clusterBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xEA0B1219.toInt()
        style = Paint.Style.FILL
    }
    private val reachPx = 26f * density

    private class CachedCluster(val lat: Double, val lon: Double, val ringCol: Int, val members: List<MapItem>)
    private class CachedTier(val singles: List<MapItem>, val clusters: List<CachedCluster>)
    private val tierCache = HashMap<Int, CachedTier>()
    private var activeTier: Int? = null

    private fun clusterRadiusPx(n: Int): Float = when {
        n >= 100 -> 14.5f * density
        n >= 20 -> 13.0f * density
        else -> 11.5f * density
    }

    private fun tierFor(zoom: Double): CachedTier {
        val tier = MapCluster.resolveZoomTier(zoom, activeTier)
        activeTier = tier
        return tierCache.getOrPut(tier) {
            val res = MapCluster.clusterAtTier(everyday, tier, density.toDouble())
            val cachedClusters = res.clusters.map { cl ->
                val dominant = cl.members.groupingBy { it.category }.eachCount().maxByOrNull { it.value }?.key
                CachedCluster(cl.lat, cl.lon, categoryColor(dominant ?: Category.ROUTERS).toArgb(), cl.members)
            }
            CachedTier(res.singles, cachedClusters)
        }
    }

    @Volatile private var hasDrawn = false
    @Volatile private var lastClusters: List<MapCluster.ScreenCluster> = emptyList()
    @Volatile private var lastSingles: List<MapCluster.ScreenPoint> = emptyList()
    @Volatile private var lastThreats: List<MapCluster.ScreenPoint> = emptyList()
    private var handledTapDownTime = -1L

    override fun draw(canvas: android.graphics.Canvas, mapView: MapView, shadow: Boolean) {
        if (shadow) return
        val pj = mapView.projection
        val bb = mapView.boundingBox
        val pad = 0.005
        val p = android.graphics.Point()
        val tmp = GeoPoint(0.0, 0.0)

        // 1. Lookup Earth-locked clusters for the current zoom tier (cached: zero jitter on pan or smooth pinch-zoom)
        val tier = tierFor(mapView.zoomLevelDouble)
        val drawnSingles = ArrayList<MapCluster.ScreenPoint>(tier.singles.size)
        for (m in tier.singles) {
            val lat = m.drawLat; val lon = m.drawLon
            if (lat < bb.latSouth - pad || lat > bb.latNorth + pad || lon < bb.lonWest - pad || lon > bb.lonEast + pad) continue
            tmp.latitude = lat; tmp.longitude = lon
            pj.toPixels(tmp, p)
            val fx = p.x.toFloat(); val fy = p.y.toFloat()
            drawnSingles += MapCluster.ScreenPoint(fx, fy, m)
            val col = categoryColor(m.category).toArgb()
            val sure = m.place.kind != PlaceKind.NEAR
            val r = (if (sure) 5.8f else 4.5f) * density
            fillPaint.color = col
            fillPaint.alpha = if (sure) 235 else 165
            canvas.drawCircle(fx, fy, r, fillPaint)
            strokePaint.color = 0xDD060A0E.toInt()
            strokePaint.strokeWidth = 1.6f * density
            canvas.drawCircle(fx, fy, r, strokePaint)
        }

        // Draw Earth-locked everyday cluster badges (dark glass circle with dominant category ring + count)
        val textOffset = (textPaint.descent() + textPaint.ascent()) * 0.5f
        val drawnClusters = ArrayList<MapCluster.ScreenCluster>(tier.clusters.size)
        for (cl in tier.clusters) {
            if (cl.lat < bb.latSouth - pad || cl.lat > bb.latNorth + pad || cl.lon < bb.lonWest - pad || cl.lon > bb.lonEast + pad) continue
            tmp.latitude = cl.lat; tmp.longitude = cl.lon
            pj.toPixels(tmp, p)
            val cx = p.x.toFloat(); val cy = p.y.toFloat()
            val n = cl.members.size
            val r = clusterRadiusPx(n)
            drawnClusters += MapCluster.ScreenCluster(cx, cy, r, cl.members)
            canvas.drawCircle(cx, cy, r, clusterBgPaint)
            strokePaint.color = cl.ringCol
            strokePaint.strokeWidth = 2.0f * density
            canvas.drawCircle(cx, cy, r, strokePaint)
            canvas.drawText(if (n > 999) "999+" else n.toString(), cx, cy - textOffset, textPaint)
        }

        // Draw threats ALWAYS unclustered on top with high-contrast halo so nothing critical is ever buried
        val drawnThreats = ArrayList<MapCluster.ScreenPoint>(threats.size)
        for (m in threats) {
            val lat = m.drawLat; val lon = m.drawLon
            if (lat < bb.latSouth - pad || lat > bb.latNorth + pad || lon < bb.lonWest - pad || lon > bb.lonEast + pad) continue
            tmp.latitude = lat; tmp.longitude = lon
            pj.toPixels(tmp, p)
            val fx = p.x.toFloat(); val fy = p.y.toFloat()
            drawnThreats += MapCluster.ScreenPoint(fx, fy, m)
            val col = categoryColor(m.category).toArgb()
            val r = 7.8f * density
            fillPaint.color = col
            fillPaint.alpha = 58
            canvas.drawCircle(fx, fy, r * 1.75f, fillPaint)
            fillPaint.alpha = 255
            canvas.drawCircle(fx, fy, r, fillPaint)
            strokePaint.color = android.graphics.Color.WHITE
            strokePaint.strokeWidth = 1.8f * density
            canvas.drawCircle(fx, fy, r, strokePaint)
        }

        lastClusters = drawnClusters
        lastSingles = drawnSingles
        lastThreats = drawnThreats
        hasDrawn = true
    }

    private fun hitItemsAt(tx: Float, ty: Float, mapView: MapView): List<MapItem> {
        if (!hasDrawn) {
            val pj = mapView.projection
            val bb = mapView.boundingBox
            val pad = 0.005
            val p = android.graphics.Point()
            val tmp = GeoPoint(0.0, 0.0)
            val tier = tierFor(mapView.zoomLevelDouble)
            val sc = ArrayList<MapCluster.ScreenCluster>(tier.clusters.size)
            for (cl in tier.clusters) {
                if (cl.lat < bb.latSouth - pad || cl.lat > bb.latNorth + pad || cl.lon < bb.lonWest - pad || cl.lon > bb.lonEast + pad) continue
                tmp.latitude = cl.lat; tmp.longitude = cl.lon
                pj.toPixels(tmp, p)
                sc += MapCluster.ScreenCluster(p.x.toFloat(), p.y.toFloat(), clusterRadiusPx(cl.members.size), cl.members)
            }
            val ss = ArrayList<MapCluster.ScreenPoint>(tier.singles.size)
            for (m in tier.singles) {
                val lat = m.drawLat; val lon = m.drawLon
                if (lat < bb.latSouth - pad || lat > bb.latNorth + pad || lon < bb.lonWest - pad || lon > bb.lonEast + pad) continue
                tmp.latitude = lat; tmp.longitude = lon
                pj.toPixels(tmp, p)
                ss += MapCluster.ScreenPoint(p.x.toFloat(), p.y.toFloat(), m)
            }
            val st = ArrayList<MapCluster.ScreenPoint>(threats.size)
            for (m in threats) {
                val lat = m.drawLat; val lon = m.drawLon
                if (lat < bb.latSouth - pad || lat > bb.latNorth + pad || lon < bb.lonWest - pad || lon > bb.lonEast + pad) continue
                tmp.latitude = lat; tmp.longitude = lon
                pj.toPixels(tmp, p)
                st += MapCluster.ScreenPoint(p.x.toFloat(), p.y.toFloat(), m)
            }
            return MapCluster.resolveTap(tx, ty, reachPx, st, ss, sc)
        }
        return MapCluster.resolveTap(tx, ty, reachPx, lastThreats, lastSingles, lastClusters)
    }

    override fun onSingleTapUp(e: android.view.MotionEvent, mapView: MapView): Boolean {
        val hits = hitItemsAt(e.x, e.y, mapView)
        if (hits.isEmpty()) return false
        handledTapDownTime = e.downTime
        if (hits.size == 1) onTapItem(hits[0]) else onTapCluster(hits)
        return true
    }

    override fun onSingleTapConfirmed(e: android.view.MotionEvent, mapView: MapView): Boolean {
        if (e.downTime == handledTapDownTime) return true
        onMiss()
        return false
    }

    override fun onDoubleTap(e: android.view.MotionEvent, mapView: MapView): Boolean =
        hitItemsAt(e.x, e.y, mapView).isNotEmpty()
}

/**
 * Live 1090 MHz ADS-B aircraft overlay:
 * - Draws each positioned aircraft with a heading-rotated vector jet or rotorcraft silhouette, flight breadcrumb trail,
 *   forward heading vector, alert ring (for Police / Military / Circling / Emergency), and a crisp glass callsign+altitude tag.
 * - Never clustered into ground dots; tapping any aircraft opens full flight telemetry in the InspectorCard.
 */
private class AircraftMapOverlay(
    private val aircraft: List<Aircraft>,
    private val density: Float,
    private val onTapAircraft: (Aircraft) -> Unit,
) : Overlay() {
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val trailPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeWidth = 2.4f * density
    }
    private val tagBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xDC0B1219.toInt()
        style = Paint.Style.FILL
    }
    private val tagTitlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = android.graphics.Color.WHITE
        typeface = android.graphics.Typeface.DEFAULT_BOLD
        textSize = 10.5f * density
    }
    private val tagSubPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFB8CAD4.toInt()
        typeface = android.graphics.Typeface.MONOSPACE
        textSize = 9.5f * density
    }
    private val jetPath = android.graphics.Path().apply {
        val s = density
        moveTo(0f, -11f * s)       // nose
        lineTo(2.4f * s, -4f * s)
        lineTo(10.5f * s, 2.2f * s) // right wingtip
        lineTo(10.5f * s, 4.4f * s)
        lineTo(2.2f * s, 1.8f * s)
        lineTo(1.8f * s, 7.2f * s)
        lineTo(5.2f * s, 9.6f * s)  // right tailplane
        lineTo(5.2f * s, 11.2f * s)
        lineTo(0f, 9.5f * s)
        lineTo(-5.2f * s, 11.2f * s)
        lineTo(-5.2f * s, 9.6f * s)
        lineTo(-1.8f * s, 7.2f * s)
        lineTo(-2.2f * s, 1.8f * s)
        lineTo(-10.5f * s, 4.4f * s)
        lineTo(-10.5f * s, 2.2f * s)
        lineTo(-2.4f * s, -4f * s)
        close()
    }
    private val heliBodyPath = android.graphics.Path().apply {
        val s = density
        addOval(-3.4f * s, -7.5f * s, 3.4f * s, 3.5f * s, android.graphics.Path.Direction.CW)
        moveTo(0f, 3.5f * s); lineTo(0f, 10.5f * s)
        moveTo(-3.2f * s, 9.5f * s); lineTo(3.2f * s, 9.5f * s)
    }
    private val hitRadiusPx = 32f * density
    @Volatile private var drawn: List<Triple<Float, Float, Aircraft>> = emptyList()

    override fun draw(canvas: android.graphics.Canvas, mapView: MapView, shadow: Boolean) {
        if (shadow || aircraft.isEmpty()) return
        val pj = mapView.projection
        val p = android.graphics.Point()
        val p2 = android.graphics.Point()
        val tmp = GeoPoint(0.0, 0.0)
        val hits = ArrayList<Triple<Float, Float, Aircraft>>(aircraft.size)

        for (ac in aircraft) {
            val lat = ac.lat ?: continue
            val lon = ac.lon ?: continue
            val col = aircraftColor(ac).toArgb()

            // 1. Flight breadcrumb trail
            if (ac.trail.size >= 2) {
                trailPaint.color = col
                trailPaint.alpha = 155
                val path = android.graphics.Path()
                var started = false
                for (pt in ac.trail) {
                    tmp.latitude = pt.lat; tmp.longitude = pt.lon
                    pj.toPixels(tmp, p2)
                    if (!started) { path.moveTo(p2.x.toFloat(), p2.y.toFloat()); started = true }
                    else path.lineTo(p2.x.toFloat(), p2.y.toFloat())
                }
                tmp.latitude = lat; tmp.longitude = lon
                pj.toPixels(tmp, p)
                path.lineTo(p.x.toFloat(), p.y.toFloat())
                canvas.drawPath(path, trailPaint)
            } else {
                tmp.latitude = lat; tmp.longitude = lon
                pj.toPixels(tmp, p)
            }

            val fx = p.x.toFloat()
            val fy = p.y.toFloat()
            hits += Triple(fx, fy, ac)

            // 2. Alert halo ring for Police / Military / Circling / Emergency
            val highAlert = ac.circling || ac.emergency != EmergencyStatus.NONE || ac.role.watchWorthy
            if (highAlert) {
                fillPaint.color = col
                fillPaint.alpha = 50
                canvas.drawCircle(fx, fy, 17f * density, fillPaint)
                strokePaint.color = col
                strokePaint.alpha = 210
                strokePaint.strokeWidth = 1.8f * density
                canvas.drawCircle(fx, fy, 17f * density, strokePaint)
            }

            // 3. Heading velocity vector (nose projection)
            val hdg = ac.headingDeg
            if (hdg != null) {
                val rad = Math.toRadians(hdg)
                val len = 24f * density
                strokePaint.color = col
                strokePaint.alpha = 180
                strokePaint.strokeWidth = 1.6f * density
                canvas.drawLine(fx, fy, fx + (kotlin.math.sin(rad) * len).toFloat(), fy - (kotlin.math.cos(rad) * len).toFloat(), strokePaint)
            }

            // 4. Rotated aircraft silhouette (helicopter vs fixed-wing jet)
            val isHeli = ac.role == AircraftRole.ROTORCRAFT || ac.category == EmitterCategory.ROTORCRAFT
            canvas.save()
            canvas.translate(fx, fy)
            if (hdg != null) canvas.rotate(hdg.toFloat())
            if (isHeli) {
                fillPaint.color = col
                fillPaint.alpha = 250
                canvas.drawPath(heliBodyPath, fillPaint)
                strokePaint.color = 0xF005080C.toInt()
                strokePaint.strokeWidth = 1.8f * density
                canvas.drawPath(heliBodyPath, strokePaint)
                // Crossed main rotor blades
                strokePaint.color = android.graphics.Color.WHITE
                strokePaint.strokeWidth = 1.7f * density
                val r = 9.5f * density
                canvas.drawLine(-r, -r * 0.7f, r, r * 0.7f, strokePaint)
                canvas.drawLine(-r, r * 0.7f, r, -r * 0.7f, strokePaint)
            } else {
                strokePaint.color = 0xF005080C.toInt()
                strokePaint.strokeWidth = 2.6f * density
                canvas.drawPath(jetPath, strokePaint)
                fillPaint.color = col
                fillPaint.alpha = 255
                canvas.drawPath(jetPath, fillPaint)
            }
            canvas.restore()

            // 5. Crisp dark-glass data tag beside icon: CALLSIGN + ALT/SPD
            val title = ac.displayName
            val altStr = formatAltShort(ac.altitudeFt, ac.onGround)
            val sub = listOfNotNull(
                altStr.ifEmpty { null },
                ac.speedKt?.let { "${it}kt" },
                if (ac.circling) "ORBIT" else null,
            ).joinToString(" ")
            val padX = 5f * density
            val padY = 3.5f * density
            val wTitle = tagTitlePaint.measureText(title)
            val wSub = if (sub.isNotEmpty()) tagSubPaint.measureText(sub) else 0f
            val boxW = maxOf(wTitle, wSub) + padX * 2f
            val lineH1 = 12f * density
            val lineH2 = if (sub.isNotEmpty()) 11f * density else 0f
            val boxH = lineH1 + lineH2 + padY * 2f
            val bx = fx + 14f * density
            val by = fy - boxH * 0.5f
            val rect = android.graphics.RectF(bx, by, bx + boxW, by + boxH)
            canvas.drawRoundRect(rect, 5f * density, 5f * density, tagBgPaint)
            strokePaint.color = col
            strokePaint.alpha = if (highAlert) 220 else 130
            strokePaint.strokeWidth = 1.1f * density
            canvas.drawRoundRect(rect, 5f * density, 5f * density, strokePaint)
            canvas.drawText(title, bx + padX, by + padY + 9.5f * density, tagTitlePaint)
            if (sub.isNotEmpty()) {
                canvas.drawText(sub, bx + padX, by + padY + lineH1 + 8.5f * density, tagSubPaint)
            }
        }
        drawn = hits
    }

    private var handledTapDownTime = -1L

    private fun hitAt(x: Float, y: Float): Aircraft? {
        var bestDist = hitRadiusPx
        var hit: Aircraft? = null
        for ((fx, fy, ac) in drawn) {
            val d = kotlin.math.hypot(x - fx, y - fy)
            if (d < bestDist) { bestDist = d; hit = ac }
        }
        return hit
    }

    override fun onSingleTapUp(e: android.view.MotionEvent, mapView: MapView): Boolean {
        val hit = hitAt(e.x, e.y) ?: return false
        handledTapDownTime = e.downTime
        onTapAircraft(hit)
        return true
    }

    override fun onSingleTapConfirmed(e: android.view.MotionEvent, mapView: MapView): Boolean =
        e.downTime == handledTapDownTime

    override fun onDoubleTap(e: android.view.MotionEvent, mapView: MapView): Boolean =
        hitAt(e.x, e.y) != null
}

/** Caches osmdroid overlays across 1 s GPS recompositions to avoid GC thrash / LMK kills. */
private class MapOverlayState {
    var offline: Boolean? = null
    var showTrack: Boolean = true
    var track: List<List<GeoPoint>>? = null
    var trackOverlays: List<Overlay> = emptyList()
    var layers: List<Overlay>? = null
    var aircraft: List<Aircraft>? = null
    var aircraftOverlay: Overlay? = null
    var showCameras: Boolean = true
    var cameras: List<com.hunt.app.CameraPoi>? = null
    var cameraOverlay: Overlay? = null
    var selected: Sel? = null
    var selectedOverlays: List<Overlay> = emptyList()
    var followers: List<com.hunt.core.detect.Finding>? = null
    var followerOverlays: List<Overlay> = emptyList()
    var spots: List<AlertSpot>? = null
    var hidden: Set<String>? = null
    var spotMarkers: List<Overlay> = emptyList()
    var youMarker: Marker? = null
    var youAccCircle: Overlay? = null
    var lastLat = Double.NaN
    var lastLon = Double.NaN
    var lastAcc = -1
}

private class AlertSpot(val e: MapEvent, val n: Int, val firstT: Double)

private enum class Period(val label: String) {
    WALK("This walk"), TODAY("Today"), WEEK("This week"), MONTH("This month"), ALL("All time")
}

private fun Period.since(walkStart: Double): Double {
    if (this == Period.WALK) return walkStart
    if (this == Period.ALL) return 0.0
    val c = java.util.Calendar.getInstance()
    c.set(java.util.Calendar.HOUR_OF_DAY, 0); c.set(java.util.Calendar.MINUTE, 0); c.set(java.util.Calendar.SECOND, 0); c.set(java.util.Calendar.MILLISECOND, 0)
    if (this == Period.WEEK) { c.firstDayOfWeek = java.util.Calendar.MONDAY; c.set(java.util.Calendar.DAY_OF_WEEK, java.util.Calendar.MONDAY) }
    if (this == Period.MONTH) c.set(java.util.Calendar.DAY_OF_MONTH, 1)
    return c.timeInMillis / 1000.0
}

private val BtEveryday = listOf(
    Category.PHONES, Category.COMPUTERS, Category.AUDIO, Category.WEARABLES, Category.MEDICAL, Category.TV,
    Category.SMART_HOME, Category.LOCKS, Category.VEHICLES, Category.MARINE, Category.AGRICULTURE,
    Category.ENVIRONMENT, Category.INFRASTRUCTURE, Category.ENERGY, Category.TOOLS, Category.RETAIL,
    Category.INPUT, Category.BEACONS, Category.NAMED, Category.UNNAMED
)
private val WifiEveryday = listOf(Category.ROUTERS, Category.HOTSPOTS, Category.HIDDEN_NETS)
private val CellEveryday = listOf(Category.TOWERS)

private class MapIndex(
    val ble: List<MapItem> = emptyList(),
    val wifi: List<MapItem> = emptyList(),
    val cells: List<MapItem> = emptyList(),
    val aircraft: List<MapItem> = emptyList(),
    val threats: Int = 0,
    val byCat: Map<Category, Int> = emptyMap(),
)

private enum class MapViewMode(val label: String) {
    THREATS("Threats"), LIVE("Live"), ALL("All")
}

private fun buildLayers(
    ix: MapIndex,
    viewMode: MapViewMode,
    collapseGenericBle: Boolean,
    liveKeys: Set<String>,
    liveAircraftIcaos: Set<String>,
    hidden: Set<String>,
    hiddenItems: Set<String>,
    shownItems: Set<String>,
    density: Float,
    tapItem: (MapItem) -> Unit,
    tapCluster: (List<MapItem>) -> Unit,
    miss: () -> Unit,
): List<Overlay> {
    // Live aircraft are drawn on top by AircraftMapOverlay with rotated silhouettes & flight trails,
    // so skip their historical dot here to avoid duplicate markers.
    val histAir = ix.aircraft.filter { it.id !in liveAircraftIcaos }
    val filtered = (ix.ble + ix.wifi + ix.cells + histAir).filter { m ->
        val k = MapAgg.key(m.layer, m.id)
        when (viewMode) {
            MapViewMode.THREATS -> m.category.threat && k !in hiddenItems
            MapViewMode.LIVE -> k in liveKeys && k !in hiddenItems
            MapViewMode.ALL -> MapAgg.isItemVisible(k, m.category, hidden, hiddenItems, shownItems)
        }
    }
    val shown = if (collapseGenericBle && viewMode == MapViewMode.ALL) {
        // Clean map: drop no-payload/unknown + edge-of-range one-offs (never threats/trackers), then collapse
        // the generic rotating-MAC phone churn. All captures stay in the DB — this only hides them from the view.
        MapAgg.collapseMapClutter(filtered.filterNot { MapAgg.isHideableNoise(it) })
    } else filtered
    return listOf(TacticalClusterOverlay(shown, density, tapItem, tapCluster, miss))
}

private enum class SheetSnap { PEEK, HALF, FULL }

/**
 * Calm, decluttered tactical capture map:
 * - Zoom-aware spatial clustering for everyday devices (no dot confetti); threats always stay crisp on top
 * - Clean 2-row top HUD: single Search + Period + Layers bar, plus 4 fixed zero-scroll mode pills (Threats | Live | All | Track)
 * - Minimal 2-button bottom-right controls (Fit all, Follow/My location)
 * - Floating Inspector Card with 2D trilateration badges, bearing rays from spatial hearing spots, and quick Track / Mine / Hide / Copy
 * - Cluster Picker Card when tapping densely co-located devices
 * - Unified 3-detent Bottom Sheet (Peek / Half / Full) with Live | Captures (folding category tabs + per-device toggles) | Timeline
 */
@Composable
fun MapScreen(hub: HubState) {
    val ctx = LocalContext.current
    var follow by rememberSaveable { mutableStateOf(true) }
    var showTrack by rememberSaveable { mutableStateOf(true) }
    var periodName by rememberSaveable { mutableStateOf(Hub.store?.mapPeriod ?: Period.TODAY.name) }
    val period = runCatching { Period.valueOf(periodName) }.getOrDefault(Period.TODAY)
    var viewModeName by rememberSaveable { mutableStateOf(MapViewMode.ALL.name) }
    val viewMode = runCatching { MapViewMode.valueOf(viewModeName) }.getOrDefault(MapViewMode.ALL)
    var hidden by remember { mutableStateOf(Hub.store?.mapHidden ?: setOf(Category.UNNAMED.name)) }
    var collapseGenericBle by remember { mutableStateOf(Hub.store?.mapCollapseGenericBle ?: true) }
    var hiddenItems by remember { mutableStateOf<Set<String>>(emptySet()) }
    var shownItems by remember { mutableStateOf<Set<String>>(emptySet()) }
    val setHidden: (Set<String>) -> Unit = { hidden = it; Hub.store?.mapHidden = it }
    val setCollapseGenericBle: (Boolean) -> Unit = { collapseGenericBle = it; Hub.store?.mapCollapseGenericBle = it }
    val cameraPois by com.hunt.app.CameraPoiStore.pois.collectAsState()
    var showKnownCameras by rememberSaveable { mutableStateOf(true) }

    var sheetSnap by rememberSaveable { mutableStateOf(SheetSnap.PEEK) }
    var sheetTab by rememberSaveable { mutableIntStateOf(1) } // 0 Live, 1 Captures, 2 Timeline
    var layersOpen by rememberSaveable { mutableStateOf(false) }
    var selected by remember { mutableStateOf<Sel?>(null) }
    var clusterPick by remember { mutableStateOf<List<MapItem>?>(null) }
    var clusterOrigin by remember { mutableStateOf<List<MapItem>?>(null) }
    var query by rememberSaveable { mutableStateOf("") }
    var showMinor by rememberSaveable { mutableStateOf(false) }

    BackHandler(enabled = layersOpen || clusterPick != null || selected != null || sheetSnap != SheetSnap.PEEK) {
        when {
            layersOpen -> layersOpen = false
            clusterPick != null -> { clusterPick = null; clusterOrigin = null }
            selected != null -> {
                selected = null
                clusterOrigin?.let { clusterPick = it }
            }
            else -> sheetSnap = SheetSnap.PEEK
        }
    }

    val map = remember {
        Configuration.getInstance().apply {
            userAgentValue = "Hunt/0.4 osmdroid"
            osmdroidBasePath = ctx.getExternalFilesDir(null)
            osmdroidTileCache = java.io.File(ctx.getExternalFilesDir(null), "tiles")
        }
        MapView(ctx).apply {
            setTileSource(TileSourceFactory.MAPNIK)
            setMultiTouchControls(true)
            zoomController.setVisibility(org.osmdroid.views.CustomZoomButtonsController.Visibility.NEVER)
            controller.setZoom(16.5)
            setMapCenterOffset(0, 0)
            // Dark-ish tiles so the map matches Hunt's tactical dark theme.
            overlayManager.tilesOverlay.setColorFilter(android.graphics.ColorMatrixColorFilter(floatArrayOf(
                -0.8f, 0f, 0f, 0f, 235f,
                0f, -0.8f, 0f, 0f, 235f,
                0f, 0f, -0.8f, 0f, 235f,
                0f, 0f, 0f, 1f, 0f,
            )))
            // Release GPS follow lock whenever the user manually pans or pinch-zooms the map so 2 s GPS ticks don't yank it back.
            val touchSlop = android.view.ViewConfiguration.get(ctx).scaledTouchSlop
            var downX = 0f; var downY = 0f
            setOnTouchListener { _, ev ->
                when (ev.actionMasked) {
                    android.view.MotionEvent.ACTION_DOWN -> { downX = ev.x; downY = ev.y }
                    android.view.MotionEvent.ACTION_POINTER_DOWN -> if (follow) follow = false
                    android.view.MotionEvent.ACTION_MOVE -> {
                        if (follow && kotlin.math.hypot((ev.x - downX).toDouble(), (ev.y - downY).toDouble()) > touchSlop) {
                            follow = false
                        }
                    }
                }
                false
            }
        }
    }
    DisposableEffect(Unit) { map.onResume(); onDispose { map.onPause() } }

    val store = Hub.map
    var snap by remember(store) { mutableStateOf(emptyList<MapItem>() to emptyList<MapEvent>()) }
    LaunchedEffect(store) {
        val s = store ?: return@LaunchedEffect
        s.version.collect {
            val next = withContext(Dispatchers.Default) { s.snapshot() }
            snap = next
            // Avoid GC thrash / LMK kills when historical database is large.
            if (s.loaded && next.first.size > 1500) delay(25_000)
        }
    }
    val since = remember(period, store) { period.since(store?.sessionStart ?: 0.0) }
    val filtered by produceState(emptyList<MapItem>() to MapIndex(), snap, since) {
        value = withContext(Dispatchers.Default) {
            val its = if (since <= 0.0) snap.first else snap.first.filter { it.lastT >= since }
            val ix = MapIndex(
                ble = its.filter { it.layer == Layer.BLE },
                wifi = its.filter { it.layer == Layer.WIFI },
                cells = its.filter { it.layer == Layer.CELL },
                aircraft = its.filter { it.layer == Layer.AIRCRAFT },
                threats = its.count { it.category.threat },
                byCat = its.groupingBy { it.category }.eachCount(),
            )
            its to ix
        }
    }
    val items = filtered.first
    val index = filtered.second

    val allEvents = remember(snap, since) {
        val src = snap.second.ifEmpty {
            hub.hunt?.log.orEmpty().filter { it.lat != null }.map {
                MapEvent(it.t, it.finding.kind, it.finding.tier.name, it.finding.title, it.finding.freqMHz, it.finding.strengthDb,
                    it.lat!!, it.lon!!, it.finding.detail, it.finding.assessment?.mostLikely ?: "", it.finding.assessment?.likelihood ?: "",
                    it.finding.deviceId)
            }
        }
        src.filter { it.t >= since && it.kind != "rx_artefact" }
    }
    val alerts = remember(allEvents) { allEvents.filter { tierOf(it.tier) != Tier.QUIET } }
    val spots = remember(alerts) {
        alerts.groupBy { Triple(it.kind, Math.round(it.lat * 3000), Math.round(it.lon * 3000)) }.values
            .map { g -> AlertSpot(g.maxBy { it.t }, g.size, g.minOf { it.t }) }
    }

    val liveKeys = remember(hub.sensors.ble, hub.sensors.wifi, hub.sensors.cells, hub.aircraft) {
        buildSet {
            for (d in hub.sensors.ble) add(MapAgg.key(Layer.BLE, d.addr))
            for (w in hub.sensors.wifi) if (w.bssid.isNotEmpty()) add(MapAgg.key(Layer.WIFI, w.bssid))
            for (c in hub.sensors.cells) com.hunt.app.MapStore.cellId(c)?.let { add(MapAgg.key(Layer.CELL, it)) }
            for (ac in hub.aircraft) add(MapAgg.key(Layer.AIRCRAFT, ac.icao))
        }
    }
    val visibleAircraft = remember(hub.aircraft, viewMode, hidden, hiddenItems, shownItems) {
        hub.aircraft.filter { ac ->
            if (!ac.hasPosition) return@filter false
            val k = MapAgg.key(Layer.AIRCRAFT, ac.icao)
            val watchCat = when {
                ac.role == AircraftRole.POLICE -> Category.POLICE
                ac.role == AircraftRole.MILITARY -> Category.MILITARY
                ac.circling || ac.emergency != EmergencyStatus.NONE -> Category.AIRCRAFT_WATCH
                else -> Category.AIRCRAFT
            }
            when (viewMode) {
                MapViewMode.THREATS -> watchCat.threat && k !in hiddenItems
                MapViewMode.LIVE -> k !in hiddenItems
                MapViewMode.ALL -> MapAgg.isItemVisible(k, watchCat, hidden, hiddenItems, shownItems)
            }
        }
    }
    val liveAircraftIcaos = remember(visibleAircraft) { visibleAircraft.map { it.icao }.toSet() }

    val onAircraftTap: (Aircraft) -> Unit = { ac ->
        clusterPick = null
        clusterOrigin = null
        selected = aircraftSel(ac)
        layersOpen = false
        sheetSnap = SheetSnap.PEEK
        follow = false
    }

    // Jump directly to an aircraft tapped in the Scope tab
    val jumpAircraftIcao by Hub.goMapAircraft.collectAsState()
    LaunchedEffect(jumpAircraftIcao, hub.aircraft) {
        val targetIcao = jumpAircraftIcao ?: return@LaunchedEffect
        val ac = hub.aircraft.firstOrNull { it.icao == targetIcao }
        if (ac != null) {
            follow = false
            layersOpen = false
            clusterPick = null
            clusterOrigin = null
            sheetSnap = SheetSnap.PEEK
            selected = aircraftSel(ac)
            val acLat = ac.lat
            val acLon = ac.lon
            if (acLat != null && acLon != null) {
                map.controller.animateTo(GeoPoint(acLat, acLon))
                if (map.zoomLevelDouble > 13.0) map.controller.setZoom(12.0)
            }
        }
        Hub.goMapAircraft.value = null
    }

    // Jump directly to a captured device or coordinate tapped in Alerts / Devices / Radar / ESP / Walk Diff
    val jumpMapTarget by Hub.goMapTarget.collectAsState()
    LaunchedEffect(jumpMapTarget, snap.first) {
        val req = jumpMapTarget ?: return@LaunchedEffect
        val matched = req.deviceId?.let { id ->
            snap.first.firstOrNull { it.id.equals(id, ignoreCase = true) } ?: Hub.map?.findByDeviceId(id)
        }
        if (matched != null) {
            follow = false
            layersOpen = false
            clusterPick = null
            clusterOrigin = null
            sheetSnap = SheetSnap.PEEK
            selected = itemSel(matched)
            val lat = matched.drawLat
            val lon = matched.drawLon
            if (lat != 0.0 || lon != 0.0) {
                map.controller.animateTo(GeoPoint(lat, lon))
                if (map.zoomLevelDouble < 16.5) map.controller.setZoom(17.5)
            }
            Hub.goMapTarget.value = null
        } else if (req.lat != null && req.lon != null && (req.lat != 0.0 || req.lon != 0.0)) {
            follow = false
            layersOpen = false
            clusterPick = null
            clusterOrigin = null
            sheetSnap = SheetSnap.PEEK
            selected = Sel(
                title = req.title ?: "Logged event",
                accent = C.amber,
                lines = listOf("Coordinates: ${"%.6f, %.6f".format(java.util.Locale.US, req.lat, req.lon)}"),
                lat = req.lat,
                lon = req.lon,
                placeBadge = "EVENT",
                placeBadgeColor = C.amber,
                copyText = "${req.title ?: "Event"} | ${"%.6f, %.6f".format(java.util.Locale.US, req.lat, req.lon)}",
            )
            map.controller.animateTo(GeoPoint(req.lat, req.lon))
            if (map.zoomLevelDouble < 16.5) map.controller.setZoom(17.5)
            Hub.goMapTarget.value = null
        } else if (store?.loaded == true) {
            Hub.goMapTarget.value = null
        }
    }

    val onCameraPoiTap: (com.hunt.app.CameraPoi) -> Unit = { poi ->
        clusterPick = null
        clusterOrigin = null
        selected = cameraPoiSel(poi)
        layersOpen = false
        sheetSnap = SheetSnap.PEEK
        follow = false
    }
    val onDotTap: (MapItem) -> Unit = {
        clusterPick = null
        clusterOrigin = null
        selected = itemSel(it)
        layersOpen = false
        sheetSnap = SheetSnap.PEEK
        follow = false
    }
    val onClusterTap: (List<MapItem>) -> Unit = { members ->
        follow = false
        layersOpen = false
        selected = null
        sheetSnap = SheetSnap.PEEK
        clusterOrigin = members
        clusterPick = members
    }
    val onMapMiss: () -> Unit = {
        if (selected != null) selected = null
        if (clusterPick != null) clusterPick = null
        if (clusterOrigin != null) clusterOrigin = null
        if (layersOpen) layersOpen = false
    }

    // Only react to 2 s liveKeys churn in Live mode so All / Threats modes never tear down overlays mid-touch.
    val effectiveLiveKeys = if (viewMode == MapViewMode.LIVE) liveKeys else emptySet()
    val layers by produceState(emptyList<Overlay>(), index, viewMode, collapseGenericBle, effectiveLiveKeys, liveAircraftIcaos, hidden, hiddenItems, shownItems) {
        value = withContext(Dispatchers.Default) {
            buildLayers(
                ix = index,
                viewMode = viewMode,
                collapseGenericBle = collapseGenericBle,
                liveKeys = effectiveLiveKeys,
                liveAircraftIcaos = liveAircraftIcaos,
                hidden = hidden,
                hiddenItems = hiddenItems,
                shownItems = shownItems,
                density = ctx.resources.displayMetrics.density,
                tapItem = onDotTap,
                tapCluster = onClusterTap,
                miss = onMapMiss,
            )
        }
    }

    val toggleCat: (Category) -> Unit = { c ->
        val catKeys = items.filter { it.category == c }.map { MapAgg.key(it.layer, it.id) }.toSet()
        if (catKeys.isNotEmpty()) {
            hiddenItems = hiddenItems - catKeys
            shownItems = shownItems - catKeys
        }
        setHidden(if (c.name in hidden) hidden - c.name else hidden + c.name)
    }

    val toggleDeviceKeys: (List<String>, Category) -> Unit = { keys, cat ->
        if (keys.isNotEmpty()) {
            val anyVisible = keys.any { MapAgg.isItemVisible(it, cat, hidden, hiddenItems, shownItems) }
            if (anyVisible) {
                shownItems = shownItems - keys.toSet()
                hiddenItems = hiddenItems + keys
            } else {
                hiddenItems = hiddenItems - keys.toSet()
                shownItems = shownItems + keys
            }
        }
    }

    val clearOverrides: () -> Unit = {
        hiddenItems = emptySet()
        shownItems = emptySet()
    }

    val followers = remember(hub.hunt?.active) { hub.hunt?.active.orEmpty().filter { it.kind == "follower" } }
    val dotCache = remember(ctx) { DotIconCache(ctx) }
    val overlayState = remember(map) { MapOverlayState() }
    val track = hub.sensors.track
    val trackPieces = remember(track) { track.map { seg -> seg.map { GeoPoint(it.lat, it.lon) } } }
    val walkDistanceM = remember(track) { MapAgg.trackDistanceM(track) }
    val nearbyKnownCamera = remember(cameraPois, showKnownCameras, hub.sensors.location) {
        val loc = hub.sensors.location
        if (!showKnownCameras || loc == null || cameraPois.isEmpty()) null
        else {
            cameraPois
                .map { c -> Triple(c, MapAgg.distanceBearing(loc.lat, loc.lon, c.lat, c.lon).first, MapAgg.distanceBearing(loc.lat, loc.lon, c.lat, c.lon).second) }
                .filter { it.second <= 250.0 }
                .minByOrNull { it.second }
        }
    }

    val visibleSpots = remember(spots, viewMode, hub.hunt?.active) {
        if (viewMode == MapViewMode.LIVE) {
            val cutoff = (System.currentTimeMillis() / 1000.0) - 180.0
            spots.filter { it.e.t >= cutoff }
        } else spots
    }

    val threatsTotal = index.threats + spots.size
    val liveCount = hub.sensors.ble.size + hub.sensors.wifi.size + hub.sensors.cells.size + hub.aircraft.size

    val goTo: (Double, Double, Sel) -> Unit = { lat, lon, sel ->
        follow = false
        layersOpen = false
        clusterPick = null
        clusterOrigin = null
        sheetSnap = SheetSnap.PEEK
        selected = sel
        if (lat != 0.0 || lon != 0.0) {
            map.controller.animateTo(GeoPoint(lat, lon))
            if (map.zoomLevelDouble < 16.5) map.controller.setZoom(17.5)
        }
    }

    BoxWithConstraints(Modifier.fillMaxSize().clipToBounds()) {
        val density = LocalDensity.current
        val peekPx = with(density) { 58.dp.toPx() }
        val halfPx = with(density) { (maxHeight * 0.52f).toPx() }.coerceAtLeast(peekPx + 120f)
        // Stop cleanly below the top Search + Period bar so the single search bar stays pinned in FULL view.
        val fullPx = with(density) { (maxHeight - 60.dp).toPx() }.coerceAtLeast(halfPx + 80f)
        val scope = rememberCoroutineScope()
        val sheetHeightPx = remember { Animatable(peekPx) }
        fun targetPx(s: SheetSnap) = when (s) { SheetSnap.PEEK -> peekPx; SheetSnap.HALF -> halfPx; SheetSnap.FULL -> fullPx }
        LaunchedEffect(sheetSnap, halfPx, fullPx) { sheetHeightPx.animateTo(targetPx(sheetSnap)) }

        // ---- Layer 0: 100% full-bleed map ----
        AndroidView({ map }, Modifier.fillMaxSize().clipToBounds()) { m ->
            val st = overlayState
            if (st.offline != hub.offlineMap) {
                st.offline = hub.offlineMap
                m.setUseDataConnection(!hub.offlineMap)
            }
            var overlaysDirty = false
            if (st.track !== trackPieces || st.showTrack != showTrack) {
                st.track = trackPieces
                st.showTrack = showTrack
                st.trackOverlays = if (!showTrack) emptyList() else trackPieces.map { piece ->
                    Polyline(m).apply {
                        setPoints(piece)
                        outlinePaint.color = Color.White.copy(alpha = 0.42f).toArgb()
                        outlinePaint.strokeWidth = 3.5f
                        outlinePaint.strokeCap = Paint.Cap.ROUND
                    }
                }
                overlaysDirty = true
            }
            if (st.layers !== layers) {
                st.layers = layers
                overlaysDirty = true
            }
            if (st.aircraft !== visibleAircraft) {
                st.aircraft = visibleAircraft
                st.aircraftOverlay = if (visibleAircraft.isEmpty()) null else AircraftMapOverlay(
                    visibleAircraft, ctx.resources.displayMetrics.density, onAircraftTap,
                )
                overlaysDirty = true
            }
            if (st.cameras !== cameraPois || st.showCameras != showKnownCameras) {
                st.cameras = cameraPois
                st.showCameras = showKnownCameras
                st.cameraOverlay = if (!showKnownCameras || cameraPois.isEmpty()) null else CameraPoiOverlay(
                    cameraPois, ctx.resources.displayMetrics.density, onCameraPoiTap,
                )
                overlaysDirty = true
            }
            if (st.selected !== selected) {
                st.selected = selected
                val selList = ArrayList<Overlay>()
                selected?.let { s ->
                    if (s.radiusM > 0 && (s.lat != 0.0 || s.lon != 0.0)) {
                        selList += Polygon(m).apply {
                            points = Polygon.pointsAsCircle(GeoPoint(s.lat, s.lon), s.radiusM)
                            fillPaint.color = s.accent.copy(alpha = 0.16f).toArgb()
                            outlinePaint.color = s.accent.toArgb()
                            outlinePaint.strokeWidth = 3f
                            setOnClickListener { _, _, _ -> false }
                        }
                    }
                    // Show spatial hearing spots (blue=weak -> amber -> red=strong) + subtle triangulation rays to estimated position.
                    if (s.readings.size >= 2) {
                        val lo = s.readings.minOf { it.rssi }
                        val span = (s.readings.maxOf { it.rssi } - lo).coerceAtLeast(1)
                        val targetPt = GeoPoint(s.lat, s.lon)
                        for ((idx, r) in s.readings.withIndex()) {
                            val k = (r.rssi - lo).toFloat() / span
                            val col = when {
                                k >= 0.7f -> C.red
                                k >= 0.35f -> C.amber
                                else -> C.blue
                            }
                            if (idx < 8 && (s.lat != 0.0 || s.lon != 0.0)) {
                                selList += Polyline(m).apply {
                                    setPoints(listOf(GeoPoint(r.lat, r.lon), targetPt))
                                    outlinePaint.color = col.copy(alpha = 0.42f).toArgb()
                                    outlinePaint.strokeWidth = 2.2f
                                    outlinePaint.pathEffect = FollowerDashEffect
                                }
                            }
                            selList += Marker(m).apply {
                                position = GeoPoint(r.lat, r.lon)
                                icon = dotCache.get(col, if (k >= 0.7f) 10 else 8)
                                setAnchor(Marker.ANCHOR_CENTER, Marker.ANCHOR_CENTER)
                                setOnMarkerClickListener { _, _ -> true }
                            }
                        }
                    }
                    // Highlight ring on the selected point itself so it pops clearly against dense clusters.
                    if (s.lat != 0.0 || s.lon != 0.0) {
                        selList += Marker(m).apply {
                            position = GeoPoint(s.lat, s.lon)
                            icon = dotCache.get(s.accent, 16)
                            setAnchor(Marker.ANCHOR_CENTER, Marker.ANCHOR_CENTER)
                            setOnMarkerClickListener { _, _ -> true }
                        }
                    }
                }
                st.selectedOverlays = selList
                overlaysDirty = true
            }
            if (st.followers !== followers) {
                st.followers = followers
                val list = ArrayList<Overlay>()
                for (f in followers) {
                    val pts = Hub.engine.followerPlaces(f.deviceId)
                    if (pts.size >= 2) list += Polyline(m).apply {
                        setPoints(pts.map { GeoPoint(it.lat, it.lon) })
                        outlinePaint.color = C.red.toArgb()
                        outlinePaint.strokeWidth = 5f
                        outlinePaint.pathEffect = FollowerDashEffect
                    }
                    for (p in pts) list += TapMarker(m) {
                        clusterPick = null; clusterOrigin = null
                        selected = Sel(
                            title = f.title, accent = C.red,
                            lines = listOf("Seen here with you · ${p.rssi} dBm"),
                            lat = p.lat, lon = p.lon, placeBadge = "FOLLOWER", placeBadgeColor = C.red,
                            trackId = f.deviceId.ifEmpty { null }, trackLabel = f.title,
                        )
                        layersOpen = false; sheetSnap = SheetSnap.PEEK; follow = false
                    }.apply {
                        position = GeoPoint(p.lat, p.lon)
                        icon = dotCache.get(C.red, 11)
                        setAnchor(Marker.ANCHOR_CENTER, Marker.ANCHOR_CENTER)
                    }
                }
                st.followerOverlays = list
                overlaysDirty = true
            }
            if (st.spots !== visibleSpots || st.hidden !== hidden) {
                st.spots = visibleSpots; st.hidden = hidden
                val list = ArrayList<Overlay>(visibleSpots.size)
                for (s in visibleSpots) if (Category.of(s.e.kind).name !in hidden) list += TapMarker(m) {
                    clusterPick = null; clusterOrigin = null
                    selected = eventSel(s.e, s)
                    layersOpen = false; sheetSnap = SheetSnap.PEEK; follow = false
                }.apply {
                    position = GeoPoint(s.e.lat, s.e.lon)
                    icon = dotCache.get(kindColour(s.e.kind, tierOf(s.e.tier)), if (s.n > 1) 14 else 11)
                    setAnchor(Marker.ANCHOR_CENTER, Marker.ANCHOR_CENTER)
                }
                st.spotMarkers = list
                overlaysDirty = true
            }
            var moved = false
            val loc = hub.sensors.location
            if (loc != null) {
                if (st.youMarker == null) {
                    st.youMarker = PassiveMarker(m).apply {
                        icon = dotCache.get(Color.White, 15)
                        setAnchor(Marker.ANCHOR_CENTER, Marker.ANCHOR_CENTER)
                    }
                    overlaysDirty = true
                }
                val acc = loc.accM.toInt()
                if (loc.lat != st.lastLat || loc.lon != st.lastLon || acc != st.lastAcc) {
                    val accChanged = kotlin.math.abs(acc - st.lastAcc) >= 4 || st.youAccCircle == null
                    st.lastLat = loc.lat; st.lastLon = loc.lon; st.lastAcc = acc
                    st.youMarker!!.position = GeoPoint(loc.lat, loc.lon)
                    if (accChanged) {
                        st.youAccCircle = if (loc.accM in 4.0..80.0) Polygon(m).apply {
                            points = Polygon.pointsAsCircle(GeoPoint(loc.lat, loc.lon), loc.accM)
                            fillPaint.color = C.cyan.copy(alpha = 0.08f).toArgb()
                            outlinePaint.color = C.cyan.copy(alpha = 0.35f).toArgb()
                            outlinePaint.strokeWidth = 2f
                            setOnClickListener { _, _, _ -> false }
                        } else null
                        overlaysDirty = true
                    }
                    moved = true
                }
            } else if (st.youMarker != null) {
                st.youMarker = null
                st.youAccCircle = null
                overlaysDirty = true
            }
            if (overlaysDirty) {
                m.overlays.clear()
                m.overlays.addAll(st.trackOverlays)
                st.cameraOverlay?.let { m.overlays += it }   // known-camera context, under live captures
                m.overlays.addAll(layers)
                st.selectedOverlays.forEach { m.overlays += it }
                m.overlays.addAll(st.followerOverlays)
                m.overlays.addAll(st.spotMarkers)
                st.youAccCircle?.let { m.overlays += it }
                st.youMarker?.let { m.overlays += it }
                // Live ADS-B aircraft stay cleanly on top of ground dots/clusters & handle taps first
                st.aircraftOverlay?.let { m.overlays += it }
            }
            if (follow && loc != null && (moved || overlaysDirty)) m.controller.setCenter(GeoPoint(loc.lat, loc.lon))
            if (overlaysDirty || moved) m.invalidate()
        }

        // ---- Layer 1: Floating Top HUD (Single Search + Period bar, plus edge-to-edge 1-tap layer toggles) ----
        Column(
            Modifier.align(Alignment.TopCenter).fillMaxWidth().padding(top = 8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            // Single glass search + period bar (edits live and opens sheet automatically; no duplicate search inside sheet)
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 10.dp).height(44.dp)
                    .background(GlassBg, RoundedCornerShape(14.dp))
                    .border(1.dp, C.line, RoundedCornerShape(14.dp))
                    .padding(start = 12.dp, end = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(Icons.Filled.Search, "Search captures", tint = C.muted, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                    if (query.isEmpty()) {
                        Text(
                            "Search ${items.size} captures…",
                            color = C.muted, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                        )
                    }
                    BasicTextField(
                        value = query,
                        onValueChange = { v ->
                            query = v
                            if (v.isNotEmpty() && sheetSnap == SheetSnap.PEEK) {
                                selected = null; layersOpen = false
                                if (sheetTab == 2) sheetTab = 1
                                sheetSnap = SheetSnap.HALF
                            }
                        },
                        modifier = Modifier.fillMaxWidth().semantics { contentDescription = "Search captures" },
                        singleLine = true,
                        textStyle = TextStyle(color = C.text, fontSize = 13.sp),
                        cursorBrush = SolidColor(C.cyan),
                    )
                }
                if (query.isNotEmpty()) {
                    Box(Modifier.size(34.dp).clickable { query = "" }.semantics { contentDescription = "Clear search" },
                        contentAlignment = Alignment.Center) {
                        Icon(Icons.Filled.Close, null, tint = C.muted, modifier = Modifier.size(15.dp))
                    }
                }
                Box(Modifier.width(1.dp).height(20.dp).background(C.line))
                PeriodPicker(period) {
                    periodName = it.name; Hub.store?.mapPeriod = it.name; selected = null; clusterPick = null; clusterOrigin = null
                }
                Box(Modifier.width(1.dp).height(20.dp).background(C.line))
                val layersFiltered = hidden.size > 1 || hiddenItems.isNotEmpty() || shownItems.isNotEmpty() || hub.offlineMap
                Box(
                    Modifier.size(38.dp).clickable {
                        selected = null; clusterPick = null; clusterOrigin = null; layersOpen = !layersOpen
                    }.semantics { contentDescription = "Map layers & legend" },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(Icons.Filled.Layers, null, tint = if (layersOpen || layersFiltered) C.cyan else C.muted, modifier = Modifier.size(19.dp))
                    if (layersFiltered && !layersOpen) {
                        Box(Modifier.align(Alignment.TopEnd).padding(top = 7.dp, end = 7.dp).size(6.dp).background(C.cyan, CircleShape))
                    }
                }
            }

            // Clean 4-pill zero-scroll tactical mode bar (Threats | Live | All | Track)
            if (sheetSnap != SheetSnap.FULL) {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 10.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    ModePill(
                        label = if (threatsTotal > 0) "Threats $threatsTotal" else "Threats",
                        dotColor = C.red,
                        active = viewMode == MapViewMode.THREATS,
                        modifier = Modifier.weight(1.1f),
                    ) {
                        selected = null; clusterPick = null; clusterOrigin = null
                        viewModeName = if (viewMode == MapViewMode.THREATS) MapViewMode.ALL.name else MapViewMode.THREATS.name
                    }
                    ModePill(
                        label = "Live $liveCount",
                        dotColor = C.green,
                        active = viewMode == MapViewMode.LIVE,
                        modifier = Modifier.weight(1f),
                    ) {
                        selected = null; clusterPick = null; clusterOrigin = null
                        viewModeName = if (viewMode == MapViewMode.LIVE) MapViewMode.ALL.name else MapViewMode.LIVE.name
                    }
                    ModePill(
                        label = "All",
                        dotColor = C.cyan,
                        active = viewMode == MapViewMode.ALL,
                        modifier = Modifier.weight(0.75f),
                    ) {
                        selected = null; clusterPick = null; clusterOrigin = null
                        viewModeName = MapViewMode.ALL.name
                    }
                    ModePill(
                        label = "Track",
                        dotColor = Color.White,
                        active = showTrack,
                        modifier = Modifier.weight(0.8f),
                    ) { showTrack = !showTrack }
                }

                // Compact status pill only for transient states
                val status = when {
                    store?.loaded == false -> "Loading saved walks…" to C.amber
                    hub.sensors.location == null -> "Waiting for GPS…" to C.amber
                    else -> null
                }
                status?.let { (msg, col) ->
                    Text(
                        msg, color = col, fontSize = 11.5.sp, fontWeight = FontWeight.Medium,
                        modifier = Modifier.align(Alignment.CenterHorizontally)
                            .background(GlassBg, RoundedCornerShape(10.dp))
                            .border(1.dp, col.copy(alpha = 0.4f), RoundedCornerShape(10.dp))
                            .padding(horizontal = 10.dp, vertical = 4.dp),
                    )
                }
                nearbyKnownCamera?.let { (cam, distM, brg) ->
                    val camCol = when (cam.kind) { "speed_camera" -> C.red; "alpr" -> C.amber; else -> C.blue }
                    Text(
                        "📷 ${cam.label} · ${MapAgg.formatDistanceBearing(distM, brg)}",
                        color = camCol,
                        fontSize = 11.sp,
                        fontFamily = Mono,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.align(Alignment.CenterHorizontally)
                            .background(GlassBg, RoundedCornerShape(10.dp))
                            .border(1.dp, camCol.copy(alpha = 0.55f), RoundedCornerShape(10.dp))
                            .clickable { goTo(cam.lat, cam.lon, cameraPoiSel(cam)) }
                            .padding(horizontal = 10.dp, vertical = 4.dp),
                    )
                }
            }
        }

        // ---- Layer 2: Minimal right-edge controls (Fit + Centre; pinch-to-zoom keeps viewport clean) ----
        val controlsVisible = sheetSnap == SheetSnap.PEEK && !layersOpen && selected == null && clusterPick == null
        if (controlsVisible) {
            Column(
                Modifier.align(Alignment.BottomEnd).padding(end = 10.dp, bottom = 70.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                MapIconButton("Fit everything shown", false, {
                    val pts = ArrayList<GeoPoint>()
                    for (m in index.ble + index.wifi + index.cells + index.aircraft) {
                        val k = MapAgg.key(m.layer, m.id)
                        val vis = when (viewMode) {
                            MapViewMode.THREATS -> m.category.threat && k !in hiddenItems
                            MapViewMode.LIVE -> k in liveKeys && k !in hiddenItems
                            MapViewMode.ALL -> MapAgg.isItemVisible(k, m.category, hidden, hiddenItems, shownItems)
                        }
                        if (vis) pts += GeoPoint(m.drawLat, m.drawLon)
                    }
                    for (ac in visibleAircraft) {
                        val lat = ac.lat; val lon = ac.lon
                        if (lat != null && lon != null) pts += GeoPoint(lat, lon)
                    }
                    for (s in visibleSpots) if (Category.of(s.e.kind).name !in hidden) pts += GeoPoint(s.e.lat, s.e.lon)
                    hub.sensors.location?.let { pts += GeoPoint(it.lat, it.lon) }
                    if (pts.size >= 2) {
                        follow = false
                        runCatching { map.zoomToBoundingBox(BoundingBox.fromGeoPoints(pts).increaseByScale(1.25f), true) }
                    }
                }) { Icon(Icons.Filled.ZoomOutMap, null, tint = C.text, modifier = Modifier.size(20.dp)) }

                MapIconButton("Centre on me", follow, {
                    follow = true
                    hub.sensors.location?.let { map.controller.animateTo(GeoPoint(it.lat, it.lon)) }
                }) { Icon(Icons.Filled.MyLocation, null, tint = if (follow) C.cyan else C.text, modifier = Modifier.size(20.dp)) }
            }
        }

        // ---- Layer 3: Bottom UI (mutually exclusive: Layers, Cluster Picker, Inspector Card, or Unified Sheet) ----
        when {
            layersOpen -> {
                LayersOverlay(
                    modifier = Modifier.align(Alignment.BottomCenter).padding(horizontal = 10.dp, vertical = 10.dp),
                    byCat = index.byCat,
                    spotCounts = remember(spots) { spots.groupingBy { Category.of(it.e.kind) }.eachCount() },
                    hidden = hidden,
                    showTrack = showTrack,
                    offlineMap = hub.offlineMap,
                    collapseGenericBle = collapseGenericBle,
                    knownCameraCount = cameraPois.size,
                    showKnownCameras = showKnownCameras,
                    onToggleKnownCameras = { showKnownCameras = it },
                    onToggleCat = toggleCat,
                    onShowAll = { clearOverrides(); viewModeName = MapViewMode.ALL.name; setHidden(emptySet()) },
                    onThreatsOnly = { clearOverrides(); viewModeName = MapViewMode.THREATS.name; setHidden(MapAgg.threatsOnlyHidden()) },
                    onToggleTrack = { showTrack = it },
                    onToggleOffline = { Hub.setOfflineMap(it) },
                    onToggleCollapseBle = setCollapseGenericBle,
                    onClose = { layersOpen = false },
                )
            }
            clusterPick != null -> {
                ClusterPickerCard(
                    items = clusterPick!!,
                    modifier = Modifier.align(Alignment.BottomCenter).padding(horizontal = 10.dp, vertical = 10.dp),
                    onPick = { m ->
                        clusterPick = null
                        selected = itemSel(m)
                    },
                    onClose = { clusterPick = null; clusterOrigin = null },
                )
            }
            selected != null -> {
                val s = selected!!
                val itemVisible = s.itemKey?.let { k ->
                    s.itemCategory?.let { c -> MapAgg.isItemVisible(k, c, hidden, hiddenItems, shownItems) }
                }
                InspectorCard(
                    sel = s,
                    hub = hub,
                    modifier = Modifier.align(Alignment.BottomCenter).padding(horizontal = 10.dp, vertical = 10.dp),
                    onClose = { selected = null; clusterOrigin = null },
                    onBackToList = clusterOrigin?.let { origin -> { selected = null; clusterPick = origin } },
                    backListCount = clusterOrigin?.size ?: 0,
                    onCenter = if (s.lat != 0.0 || s.lon != 0.0) ({
                        follow = false
                        map.controller.animateTo(GeoPoint(s.lat, s.lon))
                    }) else null,
                    onToggleHide = if (s.itemKey != null && s.itemCategory != null) ({
                        toggleDeviceKeys(listOf(s.itemKey), s.itemCategory)
                    }) else null,
                    itemVisible = itemVisible ?: true,
                    onCopy = if (s.copyText.isNotEmpty()) ({
                        val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        cm.setPrimaryClip(ClipData.newPlainText("Hunt map item", s.copyText))
                        Toast.makeText(ctx, "Copied to clipboard", Toast.LENGTH_SHORT).show()
                    }) else null,
                )
            }
            else -> {
                val sheetShape = RoundedCornerShape(topStart = 18.dp, topEnd = 18.dp)
                val heightDp = with(density) { sheetHeightPx.value.toDp() }
                Column(
                    Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(heightDp)
                        .background(SheetBg, sheetShape)
                        .border(1.dp, C.line, sheetShape),
                ) {
                    // Drag handle + compact live summary bar
                    Column(
                        Modifier.fillMaxWidth()
                            .draggable(
                                state = rememberDraggableState { delta ->
                                    scope.launch { sheetHeightPx.snapTo((sheetHeightPx.value - delta).coerceIn(peekPx, fullPx)) }
                                },
                                orientation = Orientation.Vertical,
                                onDragStopped = { v ->
                                    val cur = sheetHeightPx.value
                                    sheetSnap = when {
                                        v < -500f -> if (cur < halfPx) SheetSnap.HALF else SheetSnap.FULL
                                        v > 500f -> if (cur > halfPx) SheetSnap.HALF else SheetSnap.PEEK
                                        cur > (halfPx + fullPx) / 2f -> SheetSnap.FULL
                                        cur > (peekPx + halfPx) / 2f -> SheetSnap.HALF
                                        else -> SheetSnap.PEEK
                                    }
                                    sheetHeightPx.animateTo(targetPx(sheetSnap))
                                },
                            )
                            .clickable {
                                sheetSnap = when (sheetSnap) {
                                    SheetSnap.PEEK -> SheetSnap.HALF
                                    SheetSnap.HALF -> SheetSnap.FULL
                                    SheetSnap.FULL -> SheetSnap.PEEK
                                }
                            }
                            .padding(horizontal = 14.dp, vertical = 8.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Box(Modifier.size(width = 38.dp, height = 4.dp).background(C.muted.copy(alpha = 0.55f), RoundedCornerShape(2.dp)))
                        Spacer(Modifier.height(7.dp))
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            if (threatsTotal > 0) {
                                Row(
                                    Modifier.background(C.red.copy(alpha = 0.16f), RoundedCornerShape(8.dp))
                                        .border(1.dp, C.red.copy(alpha = 0.5f), RoundedCornerShape(8.dp))
                                        .padding(horizontal = 7.dp, vertical = 2.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Box(Modifier.size(7.dp).background(C.red, CircleShape))
                                    Spacer(Modifier.width(5.dp))
                                    Text("$threatsTotal threat${if (threatsTotal == 1) "" else "s"}", color = C.red, fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold)
                                }
                                Spacer(Modifier.width(8.dp))
                            }
                            val distTag = when {
                                walkDistanceM >= 1000.0 -> " · ${"%.1f".format(walkDistanceM / 1000.0)} km"
                                walkDistanceM >= 25.0 -> " · ${walkDistanceM.toInt()} m"
                                else -> ""
                            }
                            Text(
                                "${items.size} saved · $liveCount live$distTag",
                                color = C.text, fontSize = 12.5.sp, fontWeight = FontWeight.Medium,
                                maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f),
                            )
                            if (hub.aircraft.isNotEmpty()) {
                                Chip("✈ ${hub.aircraft.size}", Color(0xFF38BDF8), Modifier.padding(end = 6.dp))
                            }
                            if (hub.espConnected) {
                                Chip("ESP32", C.green, Modifier.padding(end = 6.dp))
                            }
                            if (hub.offlineMap) {
                                Chip("OFFLINE", C.cyan, Modifier.padding(end = 6.dp))
                            }
                            Icon(
                                if (sheetSnap == SheetSnap.PEEK) Icons.Filled.KeyboardArrowUp else Icons.Filled.KeyboardArrowDown,
                                contentDescription = if (sheetSnap == SheetSnap.PEEK) "Expand panel" else "Collapse panel",
                                tint = C.muted, modifier = Modifier.size(20.dp),
                            )
                        }
                    }

                    // Expanded sheet body: Live | Captures | Timeline
                    if (sheetHeightPx.value > peekPx + 24f) {
                        Column(Modifier.weight(1f).fillMaxWidth()) {
                            Seg(
                                listOf("Live ($liveCount)", "Captures (${items.size})", "Timeline (${alerts.size})"),
                                sheetTab,
                                Modifier.padding(horizontal = 12.dp, vertical = 4.dp),
                            ) { sheetTab = it }
                            Box(Modifier.weight(1f).fillMaxWidth()) {
                                when (sheetTab) {
                                    0 -> LiveSheetTab(
                                        hub = hub,
                                        items = items,
                                        query = query,
                                        hidden = hidden,
                                        hiddenItems = hiddenItems,
                                        shownItems = shownItems,
                                        onToggleDevice = toggleDeviceKeys,
                                        onClearOverrides = clearOverrides,
                                        goTo = goTo,
                                    )
                                    1 -> CapturesSheetTab(
                                        items = items,
                                        events = allEvents,
                                        track = track,
                                        period = period,
                                        query = query,
                                        hidden = hidden,
                                        hiddenItems = hiddenItems,
                                        shownItems = shownItems,
                                        onToggleCat = toggleCat,
                                        onToggleDevice = toggleDeviceKeys,
                                        onClearOverrides = clearOverrides,
                                        goTo = goTo,
                                    )
                                    else -> TimelineSheetTab(
                                        events = if (showMinor) allEvents else alerts,
                                        minor = showMinor,
                                        onMinor = { showMinor = !showMinor },
                                        onShow = { e -> goTo(e.lat, e.lon, eventSel(e, null)) },
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

// ---------------- Floating HUD controls ----------------

@Composable
private fun PeriodPicker(period: Period, onPick: (Period) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        Row(
            Modifier.defaultMinSize(minHeight = 40.dp).clickable { open = true }
                .semantics { contentDescription = "Time period: ${period.label}" }
                .padding(horizontal = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(period.label, color = C.cyan, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, softWrap = false)
            Text(" ▾", color = C.cyan, fontSize = 11.sp)
        }
        DropdownMenu(open, { open = false }, Modifier.background(C.raised)) {
            for (p in Period.entries) DropdownMenuItem(
                text = { Text(p.label, color = if (p == period) C.cyan else C.text, fontSize = 14.sp) },
                onClick = { open = false; onPick(p) },
            )
        }
    }
}

@Composable
private fun ModePill(
    label: String,
    dotColor: Color,
    active: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val shape = RoundedCornerShape(12.dp)
    val bg = if (active) dotColor.copy(alpha = 0.22f) else GlassBg
    val borderCol = if (active) dotColor else C.line.copy(alpha = 0.7f)
    Row(
        modifier.height(34.dp).background(bg, shape).border(if (active) 1.5.dp else 1.dp, borderCol, shape)
            .clickable(onClick = onClick).padding(horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
    ) {
        Box(Modifier.size(7.dp).background(if (active) dotColor else dotColor.copy(alpha = 0.35f), CircleShape))
        Spacer(Modifier.width(5.dp))
        Text(
            label,
            color = if (active) C.text else C.muted,
            fontSize = 11.5.sp,
            fontWeight = if (active) FontWeight.Bold else FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun ClusterPickerCard(
    items: List<MapItem>,
    modifier: Modifier = Modifier,
    onPick: (MapItem) -> Unit,
    onClose: () -> Unit,
) {
    val shape = RoundedCornerShape(16.dp)
    val threatCount = remember(items) { items.count { it.category.threat } }
    Column(
        modifier.fillMaxWidth().heightIn(max = 360.dp)
            .background(SheetBg, shape)
            .border(1.5.dp, C.cyan.copy(alpha = 0.55f), shape)
            .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) {}
            .padding(12.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("${items.size} captures here", color = C.text, fontSize = 14.sp, fontWeight = FontWeight.Bold)
                if (threatCount > 0) {
                    Text(
                        "$threatCount threat${if (threatCount == 1) "" else "s"} listed first · tap any to inspect",
                        color = C.red, fontSize = 11.sp, fontWeight = FontWeight.Medium,
                    )
                }
            }
            Box(Modifier.size(34.dp).clickable(onClick = onClose), contentAlignment = Alignment.Center) {
                Icon(Icons.Filled.Close, "Close cluster list", tint = C.muted, modifier = Modifier.size(18.dp))
            }
        }
        Spacer(Modifier.height(6.dp))
        // Group the tapped captures by device type/category (threats first, then DB order), strongest first
        // within each group, so a mixed cluster reads as "2 computers / 2 phones / …" instead of a flat jumble.
        val groups = remember(items) {
            items.groupBy { it.category }
                .toList()
                .sortedWith(
                    compareByDescending<Pair<Category, List<MapItem>>> { it.first.threat }
                        .thenBy { it.first.ordinal },
                )
                .map { (cat, list) -> cat to list.sortedByDescending { it.bestRssi } }
        }
        LazyColumn(Modifier.weight(1f, fill = false), verticalArrangement = Arrangement.spacedBy(1.dp)) {
            for ((cat, rows) in groups) {
                item(key = "cl-hdr-${cat.name}") {
                    val catCol = categoryColor(cat)
                    Row(
                        Modifier.fillMaxWidth().padding(top = 7.dp, bottom = 1.dp, end = 2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(Modifier.size(7.dp).background(catCol, CircleShape))
                        Spacer(Modifier.width(7.dp))
                        Text(categoryIcon(cat), fontSize = 12.sp)
                        Spacer(Modifier.width(5.dp))
                        Text(
                            cat.title.uppercase(),
                            color = if (cat.threat) catCol else C.muted,
                            fontSize = 10.5.sp, fontWeight = FontWeight.SemiBold, letterSpacing = 0.8.sp,
                            maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f),
                        )
                        Text(
                            "${rows.size}",
                            color = if (cat.threat) catCol else C.cyan,
                            fontSize = 10.5.sp, fontWeight = FontWeight.Bold,
                        )
                    }
                }
                items(rows.size, key = { MapAgg.key(rows[it].layer, rows[it].id) }) { i ->
                    val m = rows[i]
                    val col = categoryColor(m.category)
                    val (badge, badgeCol) = placeBadgeOf(m.place)
                    Row(
                        Modifier.fillMaxWidth().clickable { onPick(m) }
                            .padding(vertical = 7.dp, horizontal = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(Modifier.size(9.dp).background(col, CircleShape))
                        Spacer(Modifier.width(8.dp))
                        Column(Modifier.weight(1f)) {
                            Text(m.label, color = C.text, fontSize = 13.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text("${m.category.short} · ${m.bestRssi} dBm · $badge", color = badgeCol.copy(alpha = 0.85f), fontSize = 11.sp, maxLines = 1)
                        }
                        Text("›", color = C.muted, fontSize = 18.sp)
                    }
                }
            }
        }
    }
}

@Composable
private fun MapIconButton(label: String, active: Boolean, onClick: () -> Unit, content: @Composable () -> Unit) {
    Box(
        Modifier.size(42.dp).background(GlassBg, CircleShape)
            .border(1.dp, if (active) C.cyan else C.line, CircleShape)
            .clickable(onClick = onClick).semantics { contentDescription = label },
        contentAlignment = Alignment.Center,
    ) { content() }
}

// ---------------- Floating Inspector Card (replaces side-drawer DetailPane) ----------------

@Composable
private fun InspectorCard(
    sel: Sel,
    hub: HubState,
    modifier: Modifier = Modifier,
    onClose: () -> Unit,
    onBackToList: (() -> Unit)? = null,
    backListCount: Int = 0,
    onCenter: (() -> Unit)?,
    onToggleHide: (() -> Unit)? = null,
    itemVisible: Boolean = true,
    onCopy: (() -> Unit)?,
) {
    val loc = hub.sensors.location
    val distLine = remember(loc, sel.lat, sel.lon) {
        if (loc != null && (sel.lat != 0.0 || sel.lon != 0.0)) {
            val (d, b) = MapAgg.distanceBearing(loc.lat, loc.lon, sel.lat, sel.lon)
            "${MapAgg.formatDistanceBearing(d, b)} from you"
        } else null
    }
    val shape = RoundedCornerShape(16.dp)
    Column(
        modifier.fillMaxWidth().heightIn(max = 280.dp)
            .background(SheetBg, shape)
            .border(1.5.dp, sel.accent.copy(alpha = 0.7f), shape)
            .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) {}
            .padding(12.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (onBackToList != null) {
                ActionChip("← $backListCount", C.cyan, onBackToList)
                Spacer(Modifier.width(8.dp))
            }
            Box(Modifier.size(10.dp).background(sel.accent, CircleShape))
            Spacer(Modifier.width(8.dp))
            Text(
                sel.title, color = C.text, fontSize = 15.sp, fontWeight = FontWeight.Bold,
                maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f),
            )
            sel.placeBadge?.let {
                Spacer(Modifier.width(6.dp))
                Chip(it, sel.placeBadgeColor)
            }
            Box(
                Modifier.size(34.dp).clickable(onClick = onClose).semantics { contentDescription = "Close details" },
                contentAlignment = Alignment.Center,
            ) { Icon(Icons.Filled.Close, null, tint = C.muted, modifier = Modifier.size(18.dp)) }
        }
        distLine?.let {
            Text(it + if (sel.readings.size >= 2) " · ${sel.readings.size} spatial fixes" else "",
                color = C.cyan, fontSize = 12.sp, fontFamily = Mono, modifier = Modifier.padding(top = 3.dp))
        }
        Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()).padding(top = 4.dp)) {
            for ((i, line) in sel.lines.withIndex()) {
                Text(
                    line,
                    color = if (i == 0 && line.startsWith("⚠")) C.red else if (i == 0) C.text else C.muted,
                    fontSize = 12.sp,
                    modifier = Modifier.padding(top = 2.dp),
                )
            }
        }
        val hasActions = sel.trackId != null || onCenter != null || onCopy != null || onToggleHide != null
        if (hasActions) {
            Row(
                Modifier.fillMaxWidth().padding(top = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                sel.trackId?.let { id ->
                    ActionChip("⌖ Track", C.cyan) { Hub.trackRadio(id, sel.trackLabel ?: sel.title) }
                    val mine = id in hub.mine
                    ActionChip(if (mine) "★ Mine" else "☆ Mine", if (mine) C.green else C.muted) { Hub.toggleMine(id) }
                }
                Spacer(Modifier.weight(1f))
                onToggleHide?.let {
                    Box(
                        Modifier.size(36.dp).background(C.raised, CircleShape).border(1.dp, if (itemVisible) C.line else C.amber, CircleShape)
                            .clickable(onClick = it).semantics { contentDescription = if (itemVisible) "Hide on map" else "Show on map" },
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            if (itemVisible) Icons.Filled.Visibility else Icons.Filled.VisibilityOff,
                            null, tint = if (itemVisible) C.muted else C.amber, modifier = Modifier.size(17.dp),
                        )
                    }
                }
                onCenter?.let {
                    Box(
                        Modifier.size(36.dp).background(C.raised, CircleShape).border(1.dp, C.line, CircleShape)
                            .clickable(onClick = it).semantics { contentDescription = "Centre on map" },
                        contentAlignment = Alignment.Center,
                    ) { Icon(Icons.Filled.MyLocation, null, tint = C.cyan, modifier = Modifier.size(17.dp)) }
                }
                onCopy?.let {
                    Box(
                        Modifier.size(36.dp).background(C.raised, CircleShape).border(1.dp, C.line, CircleShape)
                            .clickable(onClick = it).semantics { contentDescription = "Copy details" },
                        contentAlignment = Alignment.Center,
                    ) { Icon(Icons.Filled.ContentCopy, null, tint = C.muted, modifier = Modifier.size(16.dp)) }
                }
            }
        }
    }
}

@Composable
private fun ActionChip(text: String, color: Color, onClick: () -> Unit) {
    Box(
        Modifier.height(36.dp).background(color.copy(alpha = 0.14f), RoundedCornerShape(10.dp))
            .border(1.dp, color.copy(alpha = 0.6f), RoundedCornerShape(10.dp))
            .clickable(onClick = onClick).padding(horizontal = 12.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(text, color = color, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, softWrap = false)
    }
}

// ---------------- Layers & Display Sheet ----------------

@Composable
private fun LayersOverlay(
    modifier: Modifier,
    byCat: Map<Category, Int>,
    spotCounts: Map<Category, Int>,
    hidden: Set<String>,
    showTrack: Boolean,
    offlineMap: Boolean,
    collapseGenericBle: Boolean,
    knownCameraCount: Int,
    showKnownCameras: Boolean,
    onToggleKnownCameras: (Boolean) -> Unit,
    onToggleCat: (Category) -> Unit,
    onShowAll: () -> Unit,
    onThreatsOnly: () -> Unit,
    onToggleTrack: (Boolean) -> Unit,
    onToggleOffline: (Boolean) -> Unit,
    onToggleCollapseBle: (Boolean) -> Unit,
    onClose: () -> Unit,
) {
    val shape = RoundedCornerShape(18.dp)
    Column(
        modifier.fillMaxWidth().heightIn(max = 460.dp)
            .background(SheetBg, shape).border(1.dp, C.line, shape)
            .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) {}
            .padding(14.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Layers", color = C.text, fontSize = 15.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
            ActionChip("Threats only", C.red, onThreatsOnly)
            Spacer(Modifier.width(6.dp))
            ActionChip("Show all", C.cyan, onShowAll)
            Spacer(Modifier.width(4.dp))
            Box(Modifier.size(34.dp).clickable(onClick = onClose), contentAlignment = Alignment.Center) {
                Icon(Icons.Filled.Close, "Close layers", tint = C.muted, modifier = Modifier.size(18.dp))
            }
        }
        Spacer(Modifier.height(8.dp))
        Row(Modifier.fillMaxWidth().background(C.panel, RoundedCornerShape(10.dp)).padding(horizontal = 12.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Text("Walk track", color = C.text, fontSize = 13.sp, modifier = Modifier.weight(1f))
            Switch(showTrack, onToggleTrack, colors = SwitchDefaults.colors(checkedTrackColor = C.cyan))
            Spacer(Modifier.width(12.dp))
            Text("Offline tiles", color = C.text, fontSize = 13.sp)
            Spacer(Modifier.width(6.dp))
            Switch(offlineMap, onToggleOffline, colors = SwitchDefaults.colors(checkedTrackColor = C.cyan))
        }
        Spacer(Modifier.height(6.dp))
        Row(Modifier.fillMaxWidth().background(C.panel, RoundedCornerShape(10.dp)).padding(horizontal = 12.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Clean map (BLE)", color = C.text, fontSize = 13.sp)
                Text("Groups rotating phone/OS MACs; hides no-payload & weak one-offs. Data kept.", color = C.muted, fontSize = 10.5.sp)
            }
            Switch(collapseGenericBle, onToggleCollapseBle, colors = SwitchDefaults.colors(checkedTrackColor = C.cyan))
        }
        if (knownCameraCount > 0) {
            Spacer(Modifier.height(6.dp))
            Row(Modifier.fillMaxWidth().background(C.panel, RoundedCornerShape(10.dp)).padding(horizontal = 12.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Known cameras ($knownCameraCount)", color = C.text, fontSize = 13.sp)
                    Text("Imported speed / ANPR / CCTV locations (tap diamonds on map to inspect)", color = C.muted, fontSize = 10.5.sp)
                }
                Switch(showKnownCameras, onToggleKnownCameras, colors = SwitchDefaults.colors(checkedTrackColor = C.cyan))
            }
        }
        Spacer(Modifier.height(10.dp))
        val cats = remember(byCat, spotCounts, hidden) {
            Category.entries.filter { it != Category.OTHER }
        }
        LazyColumn(Modifier.weight(1f, fill = false), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            val threats = cats.filter { it.threat }
            val everyday = cats.filter { !it.threat }
            if (threats.isNotEmpty()) {
                item { SectionTitle("Threats & alerts", Modifier.padding(bottom = 4.dp)) }
                items(threats.size) { i ->
                    val c = threats[i]
                    LayerRow(c, (byCat[c] ?: 0) + (spotCounts[c] ?: 0), c.name !in hidden) { onToggleCat(c) }
                }
            }
            if (everyday.isNotEmpty()) {
                item { SectionTitle("Everyday devices & infrastructure", Modifier.padding(top = 8.dp, bottom = 4.dp)) }
                items(everyday.size) { i ->
                    val c = everyday[i]
                    LayerRow(c, byCat[c] ?: 0, c.name !in hidden) { onToggleCat(c) }
                }
            }
        }
    }
}

@Composable
private fun LayerRow(c: Category, count: Int, on: Boolean, onToggle: () -> Unit) {
    val col = categoryColor(c)
    val icon = bleIcon("", c.title).takeIf { it != "ᛒ" }
    Row(
        Modifier.fillMaxWidth().clickable(onClick = onToggle).padding(vertical = 6.dp, horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(11.dp).background(if (on) col else col.copy(alpha = 0.25f), CircleShape))
        Spacer(Modifier.width(8.dp))
        if (icon != null) {
            Text(icon, fontSize = 13.sp, modifier = Modifier.padding(end = 6.dp))
        }
        Text(c.title, color = if (on) C.text else C.muted, fontSize = 13.sp, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text("$count", color = if (count > 0) C.text else C.muted, fontSize = 12.sp, fontFamily = Mono, modifier = Modifier.padding(end = 10.dp))
        Icon(
            if (on) Icons.Filled.Visibility else Icons.Filled.VisibilityOff,
            contentDescription = (if (on) "Hide " else "Show ") + c.title,
            tint = if (on) C.cyan else C.muted,
            modifier = Modifier.size(19.dp),
        )
    }
}

// ---------------- Unified Bottom Sheet Tabs ----------------

@Composable
private fun FilterPill(text: String, c: Color, on: Boolean, onClick: () -> Unit) {
    Box(
        Modifier.defaultMinSize(minHeight = 32.dp)
            .background(if (on) c.copy(alpha = 0.2f) else C.panel, RoundedCornerShape(16.dp))
            .border(1.dp, if (on) c else C.line, RoundedCornerShape(16.dp))
            .clickable(onClick = onClick).padding(horizontal = 11.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(text, color = if (on) C.text else C.muted, fontSize = 11.5.sp, maxLines = 1, softWrap = false)
    }
}

private enum class CaptureDomain(val label: String) {
    ALL("All"), THREATS("Threats"), AIRCRAFT("Aircraft"), BT("Bluetooth"), WIFI("Wi-Fi"), CELLS("Cells")
}

/** Tab 1: Unified Captures list with folding category tabs + per-category and per-device map visibility toggles. */
@Composable
private fun CapturesSheetTab(
    items: List<MapItem>,
    events: List<MapEvent>,
    track: List<List<com.hunt.core.engine.Location>>,
    period: Period,
    query: String,
    hidden: Set<String>,
    hiddenItems: Set<String>,
    shownItems: Set<String>,
    onToggleCat: (Category) -> Unit,
    onToggleDevice: (List<String>, Category) -> Unit,
    onClearOverrides: () -> Unit,
    goTo: (Double, Double, Sel) -> Unit,
) {
    val ctx = LocalContext.current
    val exportScope = rememberCoroutineScope()
    var exportMenuOpen by remember { mutableStateOf(false) }
    var domainName by rememberSaveable { mutableStateOf(CaptureDomain.ALL.name) }
    val domain = runCatching { CaptureDomain.valueOf(domainName) }.getOrDefault(CaptureDomain.ALL)
    var sort by rememberSaveable { mutableIntStateOf(0) }
    val openCats = remember { mutableStateMapOf<String, Boolean>() }

    val domainCounts by produceState(IntArray(6), items) {
        value = withContext(Dispatchers.Default) {
            intArrayOf(
                items.size,
                items.count { it.category.threat },
                items.count { it.layer == Layer.AIRCRAFT },
                items.count { it.layer == Layer.BLE },
                items.count { it.layer == Layer.WIFI },
                items.count { it.layer == Layer.CELL },
            )
        }
    }

    val sections by produceState<List<Pair<Category, List<MapAgg.DbRow>>>?>(null, items, query, domain, sort) {
        if (query.isNotEmpty()) delay(150)
        value = withContext(Dispatchers.Default) {
            val q = query.trim()
            val dbSort = MapAgg.DbSort.entries[sort]
            val filtered = items.filter { m ->
                val domOk = when (domain) {
                    CaptureDomain.ALL -> true
                    CaptureDomain.THREATS -> m.category.threat
                    CaptureDomain.AIRCRAFT -> m.layer == Layer.AIRCRAFT
                    CaptureDomain.BT -> m.layer == Layer.BLE
                    CaptureDomain.WIFI -> m.layer == Layer.WIFI
                    CaptureDomain.CELLS -> m.layer == Layer.CELL
                }
                domOk && MapAgg.matches(m, q)
            }
            val grouped = filtered.groupBy { it.category }
                .mapValues { (_, list) -> MapAgg.dbRows(list, dbSort) }
            val domainCats = when (domain) {
                CaptureDomain.ALL -> Category.entries.filter { it != Category.OTHER }
                CaptureDomain.THREATS -> Category.threats
                CaptureDomain.AIRCRAFT -> listOf(Category.POLICE, Category.AIRCRAFT_WATCH, Category.AIRCRAFT)
                CaptureDomain.BT -> Category.threats.filter { it in grouped } + BtEveryday
                CaptureDomain.WIFI -> Category.threats.filter { it in grouped } + WifiEveryday
                CaptureDomain.CELLS -> listOf(Category.FAKE_CELLS, Category.NEW_CELLS, Category.TOWERS)
            }.distinct()
            val nonEmpty = domainCats.filter { grouped[it].orEmpty().isNotEmpty() }.map { it to grouped.getValue(it) }
            val empty = if (q.isEmpty()) domainCats.filter { grouped[it].orEmpty().isEmpty() }.map { it to emptyList<MapAgg.DbRow>() } else emptyList()
            nonEmpty + empty
        }
    }

    val overrideCount = hiddenItems.size + shownItems.size
    val totalMatched = sections?.sumOf { it.second.size }

    Column(Modifier.fillMaxSize()) {
        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Spacer(Modifier.width(6.dp))
            FilterPill("All ${domainCounts[0]}", C.cyan, domain == CaptureDomain.ALL) { domainName = CaptureDomain.ALL.name }
            FilterPill("Threats ${domainCounts[1]}", C.red, domain == CaptureDomain.THREATS) { domainName = CaptureDomain.THREATS.name }
            FilterPill("Aircraft ${domainCounts[2]}", categoryColor(Category.AIRCRAFT), domain == CaptureDomain.AIRCRAFT) { domainName = CaptureDomain.AIRCRAFT.name }
            FilterPill("Bluetooth ${domainCounts[3]}", categoryColor(Category.PHONES), domain == CaptureDomain.BT) { domainName = CaptureDomain.BT.name }
            FilterPill("Wi-Fi ${domainCounts[4]}", categoryColor(Category.ROUTERS), domain == CaptureDomain.WIFI) { domainName = CaptureDomain.WIFI.name }
            FilterPill("Cells ${domainCounts[5]}", categoryColor(Category.TOWERS), domain == CaptureDomain.CELLS) { domainName = CaptureDomain.CELLS.name }
            if (overrideCount > 0) {
                FilterPill("Reset ($overrideCount)", C.amber, true) { onClearOverrides() }
            }
            Spacer(Modifier.width(6.dp))
        }
        Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 3.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(
                if (totalMatched == null) "Loading…" else "$totalMatched in ${period.label.lowercase()}",
                color = C.muted, fontSize = 11.sp, modifier = Modifier.weight(1f),
            )
            listOf("Newest", "Strongest", "Most seen").forEachIndexed { i, label ->
                Text(
                    label,
                    color = if (sort == i) C.cyan else C.muted,
                    fontSize = 11.5.sp,
                    fontWeight = if (sort == i) FontWeight.SemiBold else FontWeight.Normal,
                    modifier = Modifier.clickable { sort = i }.padding(horizontal = 7.dp, vertical = 3.dp),
                )
            }
            if (items.isNotEmpty() || events.isNotEmpty()) {
                Box {
                    Text(
                        "⬇ Export",
                        color = C.blue,
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.clickable { exportMenuOpen = true }.padding(start = 6.dp, top = 3.dp, bottom = 3.dp),
                    )
                    DropdownMenu(exportMenuOpen, { exportMenuOpen = false }, Modifier.background(C.raised)) {
                        fun exportNow(ext: String, mime: String, make: () -> String) {
                            exportMenuOpen = false
                            exportScope.launch(Dispatchers.IO) {
                                val res = runCatching {
                                    val stamp = java.text.SimpleDateFormat("yyyyMMdd-HHmmss", java.util.Locale.US).format(java.util.Date())
                                    val pTag = period.name.lowercase(java.util.Locale.US)
                                    com.hunt.app.Sessions.exportTextToDownloads(ctx, "Hunt-$pTag-$stamp.$ext", mime, make())
                                }
                                withContext(Dispatchers.Main) {
                                    Toast.makeText(
                                        ctx,
                                        res.fold({ "Saved Downloads/$it" }, { "Export failed: ${it.message}" }),
                                        Toast.LENGTH_SHORT,
                                    ).show()
                                }
                            }
                        }
                        DropdownMenuItem(
                            text = { Text("Export ${period.label} GeoJSON", color = C.text, fontSize = 13.sp) },
                            onClick = {
                                exportNow("geojson", "application/geo+json") {
                                    com.hunt.core.map.MapExports.toGeoJson(items, events, track)
                                }
                            },
                        )
                        DropdownMenuItem(
                            text = { Text("Export ${period.label} KML (Google Earth)", color = C.text, fontSize = 13.sp) },
                            onClick = {
                                exportNow("kml", "application/vnd.google-earth.kml+xml") {
                                    com.hunt.core.map.MapExports.toKml(items, events, track)
                                }
                            },
                        )
                        DropdownMenuItem(
                            text = { Text("Export ${period.label} WiGLE CSV", color = C.text, fontSize = 13.sp) },
                            onClick = {
                                exportNow("csv", "text/csv") {
                                    com.hunt.core.map.MapExports.toWigleCsv(items, android.os.Build.MODEL, com.hunt.app.BuildConfig.VERSION_NAME)
                                }
                            },
                        )
                    }
                }
            }
        }
        val list = sections.orEmpty()
        val searching = query.isNotBlank()
        LazyColumn(Modifier.fillMaxSize().padding(horizontal = 12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            if (sections != null && totalMatched == 0 && searching) {
                item {
                    Text("Nothing matches that search.", color = C.muted, fontSize = 12.sp, modifier = Modifier.padding(12.dp))
                }
            }
            list.forEach { (cat, rows) ->
                val catCol = categoryColor(cat)
                val catOn = cat.name !in hidden
                val hasPinned = !catOn && rows.any { r -> r.keys.any { it in shownItems } }
                val hasHidden = catOn && rows.any { r -> r.keys.any { it in hiddenItems } }
                val isOpen = rows.isNotEmpty() && (searching || (openCats[cat.name] ?: false))
                val icon = bleIcon("", cat.title).takeIf { it != "ᛒ" }
                item(key = "cat-${cat.name}") {
                    Row(
                        Modifier.fillMaxWidth()
                            .background(if (isOpen) C.panel else C.panel.copy(alpha = 0.65f), RoundedCornerShape(10.dp))
                            .border(
                                1.dp,
                                if (isOpen) catCol.copy(alpha = 0.45f) else C.line.copy(alpha = 0.6f),
                                RoundedCornerShape(10.dp),
                            )
                            .clickable(enabled = rows.isNotEmpty()) { openCats[cat.name] = !isOpen }
                            .padding(start = 8.dp, end = 2.dp, top = 2.dp, bottom = 2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            if (rows.isEmpty()) "·" else if (isOpen) "▾" else "▸",
                            color = if (rows.isEmpty()) C.muted.copy(alpha = 0.4f) else C.muted,
                            fontSize = 14.sp,
                            modifier = Modifier.width(18.dp),
                        )
                        Box(Modifier.size(10.dp).background(if (catOn || hasPinned) catCol else catCol.copy(alpha = 0.25f), CircleShape))
                        Spacer(Modifier.width(8.dp))
                        if (icon != null) {
                            Text(icon, fontSize = 13.sp, modifier = Modifier.padding(end = 6.dp))
                        }
                        Text(
                            cat.title,
                            color = if ((catOn || hasPinned) && rows.isNotEmpty()) C.text else C.muted,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        Text(
                            "${rows.size}",
                            color = if (rows.isNotEmpty()) C.text else C.muted,
                            fontSize = 12.sp,
                            fontFamily = Mono,
                            modifier = Modifier.padding(horizontal = 6.dp),
                        )
                        Box(
                            Modifier.size(40.dp).clickable { onToggleCat(cat) }
                                .semantics { contentDescription = (if (catOn) "Hide " else "Show ") + cat.title + " on map" },
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                if (catOn || hasPinned) Icons.Filled.Visibility else Icons.Filled.VisibilityOff,
                                contentDescription = null,
                                tint = when {
                                    hasPinned || hasHidden -> C.amber
                                    catOn -> C.cyan
                                    else -> C.muted
                                },
                                modifier = Modifier.size(19.dp),
                            )
                        }
                    }
                }
                if (isOpen) {
                    val visibleRows = rows.take(150)
                    items(visibleRows.size, key = { idx -> "row-${cat.name}-${visibleRows[idx].rep.layer}-${visibleRows[idx].rep.id}" }) { idx ->
                        val r = visibleRows[idx]
                        val m = r.rep
                        val itemOn = r.keys.any { MapAgg.isItemVisible(it, m.category, hidden, hiddenItems, shownItems) }
                        val sub = listOfNotNull(makerOf(m), ts(r.lastT)).joinToString(" · ")
                        Row(
                            Modifier.fillMaxWidth().padding(start = 14.dp)
                                .background(C.bg.copy(alpha = 0.7f), RoundedCornerShape(9.dp))
                                .border(1.dp, if (itemOn) C.line.copy(alpha = 0.5f) else C.line.copy(alpha = 0.25f), RoundedCornerShape(9.dp))
                                .clickable { goTo(m.drawLat, m.drawLon, itemSel(m, r.addresses)) }
                                .padding(start = 10.dp, end = 2.dp, top = 4.dp, bottom = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Box(Modifier.size(8.dp).background(if (itemOn) catCol else catCol.copy(alpha = 0.22f), CircleShape))
                            Spacer(Modifier.width(8.dp))
                            Column(Modifier.weight(1f)) {
                                Text(
                                    m.label + if (r.addresses > 1) "  ×${r.addresses}" else "",
                                    color = if (itemOn) C.text else C.muted,
                                    fontSize = 12.5.sp,
                                    fontWeight = FontWeight.Medium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                if (sub.isNotEmpty()) {
                                    Text(sub, color = C.muted, fontSize = 10.5.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                            }
                            if (m.place.kind == PlaceKind.EXACT) {
                                Text("GPS", color = C.green, fontSize = 9.5.sp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(end = 6.dp))
                            }
                            Text("${m.bestRssi}", color = C.muted, fontSize = 11.sp, fontFamily = Mono, modifier = Modifier.padding(end = 2.dp))
                            Box(
                                Modifier.size(38.dp).clickable { onToggleDevice(r.keys, m.category) }
                                    .semantics { contentDescription = (if (itemOn) "Hide " else "Show ") + m.label + " on map" },
                                contentAlignment = Alignment.Center,
                            ) {
                                Icon(
                                    if (itemOn) Icons.Filled.Visibility else Icons.Filled.VisibilityOff,
                                    contentDescription = null,
                                    tint = if (itemOn) C.cyan else C.muted.copy(alpha = 0.65f),
                                    modifier = Modifier.size(17.dp),
                                )
                            }
                        }
                    }
                    if (rows.size > visibleRows.size) {
                        item(key = "more-${cat.name}") {
                            Text(
                                "+${rows.size - visibleRows.size} more in ${cat.title} (use Search to narrow)",
                                color = C.muted, fontSize = 11.sp, modifier = Modifier.padding(start = 20.dp, top = 2.dp, bottom = 4.dp),
                            )
                        }
                    }
                }
            }
            item { Spacer(Modifier.height(14.dp)) }
        }
    }
}

private val dayFmt = java.text.SimpleDateFormat("EEE d MMM", java.util.Locale.getDefault())
private val hmFmt = java.text.SimpleDateFormat("HH:mm", java.util.Locale.getDefault())

private fun dayLabel(t: Double): String {
    val cal = java.util.Calendar.getInstance()
    val today = cal.get(java.util.Calendar.DAY_OF_YEAR) to cal.get(java.util.Calendar.YEAR)
    cal.timeInMillis = (t * 1000).toLong()
    val d = cal.get(java.util.Calendar.DAY_OF_YEAR) to cal.get(java.util.Calendar.YEAR)
    return when {
        d == today -> "Today"
        d.second == today.second && d.first == today.first - 1 -> "Yesterday"
        else -> dayFmt.format(java.util.Date((t * 1000).toLong()))
    }
}

private class HistRow(val e: MapEvent, val n: Int, val firstT: Double)

/** Tab 2: Day-grouped alert timeline + quick field drone log button. */
@Composable
private fun TimelineSheetTab(events: List<MapEvent>, minor: Boolean, onMinor: () -> Unit, onShow: (MapEvent) -> Unit) {
    val days = remember(events) {
        val rows = ArrayList<HistRow>()
        for (e in events.sortedByDescending { it.t }) {
            val last = rows.lastOrNull()
            if (last != null && last.e.title == e.title && last.firstT - e.t < 900) rows[rows.size - 1] = HistRow(last.e, last.n + 1, e.t)
            else rows += HistRow(e, 1, e.t)
        }
        rows.groupBy { dayLabel(it.e.t) }.toList()
    }
    LazyColumn(Modifier.fillMaxSize().padding(horizontal = 12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        item {
            Row(Modifier.padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Seg(listOf("Alerts", "Everything"), if (minor) 1 else 0, Modifier.weight(1f)) { if ((it == 1) != minor) onMinor() }
                Spacer(Modifier.width(8.dp))
                ActionChip("🔊 Heard drone", C.red) { Hub.engine.reportDroneHeard(Hub.now()) }
            }
        }
        if (days.isEmpty()) item { Text("Nothing logged in this period.", color = C.muted, fontSize = 13.sp, modifier = Modifier.padding(top = 8.dp)) }
        for ((day, rows) in days) {
            item(key = "d-$day") { SectionTitle("$day (${rows.sumOf { it.n }})", Modifier.padding(top = 8.dp, bottom = 2.dp)) }
            items(rows.size, key = { i -> "$day-$i" }) { i ->
                val r = rows[i]; val e = r.e
                Row(
                    Modifier.fillMaxWidth().background(C.panel, RoundedCornerShape(10.dp)).clickable { onShow(e) }.padding(10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(Modifier.size(10.dp).background(kindColour(e.kind, tierOf(e.tier)), CircleShape))
                    Spacer(Modifier.width(10.dp))
                    Column(Modifier.weight(1f)) {
                        Text(e.title + if (r.n > 1) "  ×${r.n}" else "", color = C.text, fontSize = 13.sp, maxLines = 2)
                        Text(
                            (if (r.n > 1) "${hmFmt.format(java.util.Date((r.firstT * 1000).toLong()))}–" else "") +
                                hmFmt.format(java.util.Date((e.t * 1000).toLong())) +
                                (if (e.mostLikely.isNotEmpty()) " · ${e.mostLikely}" else ""),
                            color = C.muted, fontSize = 11.sp, maxLines = 1,
                        )
                    }
                    Text("›", color = C.muted, fontSize = 18.sp)
                }
            }
        }
        item { Spacer(Modifier.height(14.dp)) }
    }
}

private fun LazyListScope.groupHeader(title: String, n: Int, open: Boolean = true, onToggle: (() -> Unit)? = null) {
    item(key = "hdr-$title") {
        Row(
            Modifier.fillMaxWidth()
                .then(if (onToggle != null) Modifier.clickable(onClick = onToggle) else Modifier)
                .padding(top = 8.dp, bottom = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (onToggle != null) {
                Text(if (open) "▾" else "▸", color = C.muted, fontSize = 13.sp, modifier = Modifier.width(16.dp))
            }
            Text("${title.uppercase()}  $n", color = C.muted, fontSize = 11.sp, fontWeight = FontWeight.SemiBold, letterSpacing = 1.2.sp)
        }
    }
}

@Composable
private fun SheetRow(
    c: Color,
    title: String,
    sub: String,
    right: String,
    visibleOnMap: Boolean? = null,
    onToggleEye: (() -> Unit)? = null,
    onClick: () -> Unit,
) {
    val on = visibleOnMap != false
    Row(
        Modifier.fillMaxWidth().background(C.panel, RoundedCornerShape(10.dp))
            .clickable(onClick = onClick)
            .padding(start = 10.dp, end = if (onToggleEye != null) 2.dp else 10.dp, top = 6.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(9.dp).background(if (on) c else c.copy(alpha = 0.25f), CircleShape))
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Text(title, color = if (on) C.text else C.muted, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (sub.isNotEmpty()) Text(sub, color = C.muted, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (right.isNotEmpty()) Text(right, color = C.muted, fontSize = 11.5.sp, fontFamily = Mono, modifier = Modifier.padding(start = 8.dp, end = if (onToggleEye != null) 2.dp else 0.dp))
        if (onToggleEye != null) {
            Box(
                Modifier.size(38.dp).clickable(onClick = onToggleEye)
                    .semantics { contentDescription = (if (on) "Hide " else "Show ") + title + " on map" },
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    if (on) Icons.Filled.Visibility else Icons.Filled.VisibilityOff,
                    contentDescription = null,
                    tint = if (on) C.cyan else C.muted.copy(alpha = 0.65f),
                    modifier = Modifier.size(18.dp),
                )
            }
        }
    }
}

/** Tab 0: Live radio hearings right now; tap any row to inspect & locate, or tap its eye to toggle it on the map. */
@Composable
private fun LiveSheetTab(
    hub: HubState,
    items: List<MapItem>,
    query: String,
    hidden: Set<String>,
    hiddenItems: Set<String>,
    shownItems: Set<String>,
    onToggleDevice: (List<String>, Category) -> Unit,
    onClearOverrides: () -> Unit,
    goTo: (Double, Double, Sel) -> Unit,
) {
    val byKey = remember(items) { items.associateBy { MapAgg.key(it.layer, it.id) } }
    fun item(layer: Layer, id: String) = byKey[MapAgg.key(layer, id)]
    fun open(m: MapItem) = goTo(m.drawLat, m.drawLon, itemSel(m))
    val q = query.trim()
    fun hit(vararg s: String?) = q.isEmpty() || s.any { it?.contains(q, true) == true }
    val listState = remember { LazyListState() }
    val openSec = remember { mutableStateMapOf<String, Boolean>() }
    val overrideCount = hiddenItems.size + shownItems.size

    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(
                listOfNotNull(
                    if (hub.aircraft.isNotEmpty()) "${hub.aircraft.size} air" else null,
                    "${hub.sensors.ble.size} BT",
                    "${hub.sensors.wifi.size} Wi-Fi",
                    "${hub.sensors.cells.size} cells",
                ).joinToString(" · ") + " right now",
                color = C.muted, fontSize = 11.5.sp, modifier = Modifier.weight(1f),
            )
            if (overrideCount > 0) {
                ActionChip("Reset ($overrideCount)", C.amber) { onClearOverrides() }
                Spacer(Modifier.width(6.dp))
            }
            ActionChip("🔊 Heard drone", C.red) { Hub.engine.reportDroneHeard(Hub.now()) }
        }
        LazyColumn(Modifier.fillMaxSize().padding(horizontal = 12.dp), state = listState, verticalArrangement = Arrangement.spacedBy(4.dp)) {
            val s = hub.sensors
            val now = hub.hunt?.active.orEmpty().filter { it.tier != Tier.QUIET && it.kind != "rx_artefact" && hit(it.title) }
            if (now.isNotEmpty()) {
                val isOpen = openSec["alerts"] ?: true
                groupHeader("Alerts now", now.size, isOpen) { openSec["alerts"] = !isOpen }
                if (isOpen) items(now.size) { i ->
                    val f = now[i]
                    SheetRow(
                        kindColour(f.kind, f.tier), f.title, f.assessment?.mostLikely ?: category(f.kind),
                        if (f.freqMHz > 0) "%.0f MHz".format(f.freqMHz) else "",
                    ) {
                        goTo(0.0, 0.0, Sel(f.title, kindColour(f.kind, f.tier),
                            listOfNotNull(f.assessment?.let { "Most likely: ${it.mostLikely}" }, f.detail),
                            placeBadge = f.tier.name, placeBadgeColor = C.tier(f.tier)))
                    }
                }
            }
            val airLive = hub.aircraft.filter { hit(it.callsign, it.icao, it.country, it.role.label, it.squawk) }
            if (airLive.isNotEmpty()) {
                val isOpen = openSec["aircraft"] ?: true
                groupHeader("Aircraft live (1090 MHz ADS-B)", airLive.size, isOpen) { openSec["aircraft"] = !isOpen }
                if (isOpen) items(airLive.size, key = { i -> "live-ac-${airLive[i].icao}" }) { i ->
                    val ac = airLive[i]
                    val k = MapAgg.key(Layer.AIRCRAFT, ac.icao)
                    val cat = if (ac.role == AircraftRole.POLICE) Category.POLICE
                        else if (ac.circling || ac.role == AircraftRole.MILITARY || ac.emergency != EmergencyStatus.NONE) Category.AIRCRAFT_WATCH
                        else Category.AIRCRAFT
                    val vis = MapAgg.isItemVisible(k, cat, hidden, hiddenItems, shownItems)
                    val sub = listOfNotNull(
                        ac.role.label,
                        ac.telemetryLine().ifEmpty { null },
                        if (!ac.hasPosition) "no GPS frame yet" else null,
                    ).joinToString(" · ")
                    SheetRow(
                        aircraftColor(ac),
                        "${aircraftIcon(ac)} ${ac.displayName}" + if (ac.callsign.isNotEmpty()) " (${ac.icao})" else "",
                        sub,
                        formatAltShort(ac.altitudeFt, ac.onGround).ifEmpty { "${ac.levelDbfs.toInt()} dB" },
                        visibleOnMap = vis,
                        onToggleEye = { onToggleDevice(listOf(k), cat) },
                    ) {
                        goTo(ac.lat ?: 0.0, ac.lon ?: 0.0, aircraftSel(ac))
                    }
                }
            }
            val btAll = s.ble.filter { hit(it.label, it.addr, it.vendor, it.group) }
            val bt = btAll.sortedByDescending { it.rssi }.take(40)
            if (bt.isNotEmpty()) {
                val isOpen = openSec["bt"] ?: true
                groupHeader("Bluetooth now", btAll.size, isOpen) { openSec["bt"] = !isOpen }
                if (isOpen) items(bt.size, key = { i -> "live-bt-${bt[i].addr}" }) { i ->
                    val d = bt[i]
                    val mapped = item(Layer.BLE, d.addr)
                    val cat = mapped?.category ?: Category.ofGroup(d.group)
                    val k = MapAgg.key(Layer.BLE, d.addr)
                    val vis = MapAgg.isItemVisible(k, cat, hidden, hiddenItems, shownItems)
                    SheetRow(
                        categoryColor(cat), d.label,
                        listOfNotNull(d.group, d.vendor, if (d.viaHackRf) "HackRF" else null).joinToString(" · "), "${d.rssi}",
                        visibleOnMap = vis,
                        onToggleEye = { onToggleDevice(listOf(k), cat) },
                    ) {
                        mapped?.let(::open) ?: goTo(0.0, 0.0, Sel(
                            d.label, categoryColor(cat),
                            listOfNotNull(d.vendor, d.detail.ifEmpty { null }, "${d.addr} · ${d.rssi} dBm (not placed on map yet)"),
                            trackId = d.addr, trackLabel = d.label,
                        ))
                    }
                }
            }
            val wfAll = s.wifi.filter { hit(it.ssid, it.label, it.bssid, it.vendor, it.ident) }
            val wf = wfAll.take(30)
            if (wf.isNotEmpty()) {
                val isOpen = openSec["wifi"] ?: true
                groupHeader("Wi-Fi now", wfAll.size, isOpen) { openSec["wifi"] = !isOpen }
                if (isOpen) items(wf.size, key = { i -> "live-wf-${wf[i].bssid}" }) { i ->
                    val w = wf[i]
                    val name = w.label ?: w.ssid.ifEmpty { "(hidden network)" }
                    val mapped = item(Layer.WIFI, w.bssid)
                    val cat = mapped?.category ?: MapAgg.wifiCategory(w.kind ?: "ap", name, w.ssid)
                    val k = MapAgg.key(Layer.WIFI, w.bssid)
                    val vis = MapAgg.isItemVisible(k, cat, hidden, hiddenItems, shownItems)
                    SheetRow(
                        if (w.kind != null || w.rid != null) C.amber else categoryColor(cat), name,
                        listOfNotNull(w.ident, w.vendor, "${w.centreMHz.toInt()} MHz").joinToString(" · "), "${w.rssi}",
                        visibleOnMap = vis,
                        onToggleEye = { onToggleDevice(listOf(k), cat) },
                    ) {
                        mapped?.let(::open) ?: goTo(0.0, 0.0, Sel(
                            name, categoryColor(cat),
                            listOfNotNull(w.ident, w.vendor, "${w.bssid} · ${w.rssi} dBm"),
                            trackId = w.bssid, trackLabel = name,
                        ))
                    }
                }
            }
            val cl = s.cells.filter { hit(MapAgg.network(it.mccMnc), it.rat, it.channel) }
            if (cl.isNotEmpty()) {
                val isOpen = openSec["cells"] ?: true
                groupHeader("Cells now", cl.size, isOpen) { openSec["cells"] = !isOpen }
                if (isOpen) items(cl.size) { i ->
                    val c = cl[i]
                    val cid = com.hunt.app.MapStore.cellId(c)
                    val mapped = cid?.let { item(Layer.CELL, it) }
                    val cat = mapped?.category ?: if (c.rat.startsWith("2G")) Category.FAKE_CELLS else Category.TOWERS
                    val k = cid?.let { MapAgg.key(Layer.CELL, it) }
                    val vis = k?.let { MapAgg.isItemVisible(it, cat, hidden, hiddenItems, shownItems) }
                    SheetRow(
                        if (c.rat.startsWith("2G")) C.red else categoryColor(cat),
                        "${MapAgg.network(c.mccMnc)} ${c.rat}" + if (c.serving) " (serving)" else "",
                        "${c.channel} · ${c.pciPsc}", "${c.dbm}",
                        visibleOnMap = vis,
                        onToggleEye = k?.let { keyStr -> { onToggleDevice(listOf(keyStr), cat) } },
                    ) {
                        mapped?.let(::open)
                            ?: goTo(0.0, 0.0, Sel("${c.rat} cell", categoryColor(cat), listOf("${c.channel} · ${c.pciPsc} · ${c.dbm} dBm")))
                    }
                }
            }
            if (now.isEmpty() && airLive.isEmpty() && bt.isEmpty() && wf.isEmpty() && cl.isEmpty()) {
                item { Text(if (q.isEmpty()) "Nothing heard right now." else "Nothing live matches that search.", color = C.muted, fontSize = 12.sp, modifier = Modifier.padding(12.dp)) }
            }
            item { Spacer(Modifier.height(14.dp)) }
        }
    }
}
