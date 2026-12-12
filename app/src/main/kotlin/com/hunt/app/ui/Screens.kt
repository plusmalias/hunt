package com.hunt.app.ui

import android.media.AudioManager
import android.media.ToneGenerator
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import com.hunt.core.detect.SignatureFromAdvert
import androidx.compose.runtime.Composable
import kotlinx.coroutines.launch
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.ui.input.pointer.pointerInput
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.hunt.app.Hub
import com.hunt.app.HubState
import com.hunt.app.RadioSettings
import com.hunt.core.detect.Finding
import com.hunt.core.detect.Tier
import androidx.compose.ui.draw.drawWithCache
import com.hunt.core.engine.DfSample
import com.hunt.core.engine.LockedTarget
import com.hunt.core.engine.Mode
import kotlinx.coroutines.delay
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.cos
import kotlin.math.sin


private val SpectrumBg = Color(0xFF0B1218)
private val SpectrumStroke = Stroke(width = 2f)

/**
 * Waterfall history for the spectrum card: each sweep becomes one row of [W] columns (strongest bin per column),
 * newest on top. Also keeps a slowly decaying peak-hold per column. Reset when the sweep's shape changes (new scan).
 */
private class Waterfall {
    val W = 256
    val H = 96
    val pixels = IntArray(W * H) { 0xFF0B1218.toInt() }
    val now = FloatArray(W)
    val peak = FloatArray(W) { -200f }
    var lo = -90f; var range = 40f
    var bins = 0; var firstHz = 0.0
    var lastT = -1.0
    var rows = 0
    var freqs: DoubleArray = DoubleArray(0)

    /** Colour for 0..1: dark blue -> cyan -> yellow -> red. */
    private fun colour(v: Float): Int {
        val x = v.coerceIn(0f, 1f)
        val r: Float; val g: Float; val b: Float
        when {
            x < 0.33f -> { val t = x / 0.33f; r = 0.04f; g = 0.07f + 0.63f * t; b = 0.12f + 0.68f * t }
            x < 0.66f -> { val t = (x - 0.33f) / 0.33f; r = 0.04f + 0.96f * t; g = 0.70f + 0.20f * t; b = 0.80f - 0.70f * t }
            else -> { val t = (x - 0.66f) / 0.34f; r = 1f; g = 0.90f - 0.70f * t; b = 0.10f }
        }
        return (0xFF shl 24) or ((r * 255).toInt() shl 16) or ((g * 255).toInt() shl 8) or (b * 255).toInt()
    }

    /** Returns true when a new row was added. */
    fun push(sw: com.hunt.core.hackrf.Sweep): Boolean {
        val n = sw.power.size
        if (n < 2 || sw.t == lastT) return false
        lastT = sw.t
        if (n != bins || sw.freqs[0] != firstHz) {          // a different scan: start again
            bins = n; firstHz = sw.freqs[0]; rows = 0
            java.util.Arrays.fill(pixels, 0xFF0B1218.toInt()); java.util.Arrays.fill(peak, -200f)
        }
        freqs = sw.freqs
        for (c in 0 until W) {
            val a = c * n / W; val b = maxOf(a + 1, (c + 1) * n / W)
            var mx = -200.0
            for (k in a until minOf(b, n)) if (sw.power[k] > mx) mx = sw.power[k]
            now[c] = mx.toFloat()
        }
        val sorted = now.sortedArray()
        val floor = sorted[W / 10] - 3f
        lo = if (rows == 0) floor else lo + 0.2f * (floor - lo)       // steady colours: the scale follows slowly
        range = maxOf(30f, sorted[W - 1] + 3f - lo).let { if (rows == 0) it else range + 0.2f * (it - range) }
        System.arraycopy(pixels, 0, pixels, W, W * (H - 1))
        for (c in 0 until W) {
            pixels[c] = colour((now[c] - lo) / range)
            peak[c] = maxOf(now[c], peak[c] - 0.4f)
        }
        rows++
        return true
    }

    /** Frequency (Hz) of the strongest bin in column [c], from the latest sweep. */
    fun freqAt(c: Int, power: DoubleArray): Double? {
        val n = minOf(freqs.size, power.size)
        if (n < 2) return null
        val a = c.coerceIn(0, W - 1) * n / W; val b = minOf(n, maxOf(a + 1, (c.coerceIn(0, W - 1) + 1) * n / W))
        var best = a
        for (k in a until b) if (power[k] > power[best]) best = k
        return freqs[best]
    }
}

@Composable
internal fun SpectrumCard(hub: HubState) {
    val live = hub.hunt?.radioLive == true
    val s = if (live) hub.hunt?.spectrum else null       // never show a stale sweep
    val wf = remember { Waterfall() }
    var tick by remember { mutableStateOf(0) }
    var big by rememberSaveable { mutableStateOf(false) }
    var picked by remember { mutableStateOf<Double?>(null) }
    if (s != null && wf.push(s)) tick++
    Card {
        Row(Modifier.clickable { big = !big }, verticalAlignment = Alignment.CenterVertically) {
            SectionTitle("Live spectrum", Modifier.weight(1f))
            Text((s?.let { "${(it.freqs.firstOrNull() ?: 0.0).div(1e6).toInt()}–${(it.freqs.lastOrNull() ?: 0.0).div(1e6).toInt()} MHz" }
                ?: if (hub.radioOk) "waiting for data" else "HackRF not connected") + if (big) "  ▴" else "  ▾", color = C.muted, fontSize = 11.sp)
        }
        Spacer(Modifier.height(8.dp))
        // Spectrum: now (cyan) and peak hold (amber), on the same scale as the waterfall below.
        Box(
            Modifier
                .fillMaxWidth()
                .height(if (big) 130.dp else 90.dp)
                .background(SpectrumBg, RoundedCornerShape(8.dp))
                .semantics { contentDescription = "Live spectrum graph" }
                .drawWithCache {
                    val path = Path(); val hold = Path()
                    @Suppress("UNUSED_EXPRESSION") tick
                    if (s == null || wf.rows == 0) {
                        onDrawBehind { }
                    } else {
                        val xInc = size.width / (wf.W - 1)
                        for (c in 0 until wf.W) {
                            val y = size.height - ((wf.now[c] - wf.lo) / wf.range).coerceIn(0f, 1f) * size.height
                            val yp = size.height - ((wf.peak[c] - wf.lo) / wf.range).coerceIn(0f, 1f) * size.height
                            if (c == 0) { path.moveTo(0f, y); hold.moveTo(0f, yp) } else { path.lineTo(c * xInc, y); hold.lineTo(c * xInc, yp) }
                        }
                        onDrawBehind {
                            drawPath(hold, C.amber.copy(alpha = 0.55f), style = Stroke(width = 1.5f))
                            drawPath(path, C.cyan, style = SpectrumStroke)
                        }
                    }
                }
        )
        // Waterfall: time runs downwards (newest on top). Tap a signal to read its frequency.
        Spacer(Modifier.height(4.dp))
        val img = remember(tick) {
            android.graphics.Bitmap.createBitmap(wf.pixels, wf.W, wf.H, android.graphics.Bitmap.Config.ARGB_8888).asImageBitmap()
        }
        androidx.compose.foundation.Canvas(
            Modifier.fillMaxWidth().height(if (big) 220.dp else 70.dp)
                .semantics { contentDescription = "Waterfall: signal history, newest at the top" }
                .pointerInput(Unit) {
                    detectTapGestures { o ->
                        val col = (o.x / size.width * wf.W).toInt()
                        picked = hub.hunt?.spectrum?.let { wf.freqAt(col, it.power) }
                    }
                }) {
            drawImage(img, dstSize = androidx.compose.ui.unit.IntSize(size.width.toInt(), size.height.toInt()),
                filterQuality = androidx.compose.ui.graphics.FilterQuality.None)
        }
        picked?.let { hz ->
            Row(Modifier.padding(top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("Picked ${"%.3f".format(hz / 1e6)} MHz", color = C.text, fontSize = 13.sp, fontFamily = Mono, modifier = Modifier.weight(1f))
                PillButton("Listen", C.green) { Hub.listen(hz / 1e6) }
                PillButton("✕", C.muted) { picked = null }
            }
        } ?: Text(if (big) "Tap a signal in the waterfall to read its frequency and listen. Amber line = peak hold." else "Tap the title for a bigger view.",
            color = C.muted, fontSize = 11.sp, modifier = Modifier.padding(top = 2.dp))
    }
}

@Composable
fun FindingCard(f: Finding, hub: HubState, onTrack: () -> Unit) {
    var open by rememberSaveable(f.key) { mutableStateOf(false) }
    val a = f.assessment
    val locked = hub.hunt?.lock?.key == f.key
    Card(Modifier.animateContentSize().clickable { open = !open }, accent = if (locked) C.cyan else C.tier(f.tier)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                Modifier
                    .size(10.dp)
                    .background(C.tier(f.tier), RoundedCornerShape(5.dp))
                    .semantics { contentDescription = "${f.tier.name.lowercase()} alert" }
            )
            Spacer(Modifier.width(8.dp))
            Text(f.title, color = C.text, fontWeight = FontWeight.SemiBold, fontSize = 15.sp, modifier = Modifier.weight(1f), maxLines = 2)
            a?.let { Chip(it.likelihood.uppercase(), C.likelihood(it.likelihood)) }
        }
        a?.let { Text("Most likely: ${it.mostLikely}", color = Color(0xFFD7E3EA), fontSize = 13.sp, modifier = Modifier.padding(top = 4.dp)) }
        Row(Modifier.fillMaxWidth().padding(top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            // fill = true: chips take the free width (and give way on narrow screens) so Track stays at the right edge.
            Row(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                Chip("${"%.1f".format(f.freqMHz)} MHz", C.blue)
                if (f.strengthDb != 0.0) Chip("${"%.0f".format(f.strengthDb)} dB", C.muted)
                Chip(com.hunt.core.detect.Category.of(f.kind).short, categoryColor(com.hunt.core.detect.Category.of(f.kind)))
            }
            Spacer(Modifier.width(6.dp))
            PillButton(if (locked) "Tracking" else "Track", C.cyan) {
                if (locked) Hub.lock(null) else Hub.trackFinding(f)
            }
            // Two-way radio hits can be played (analog voice only; digital radio and pagers sound like noise).
            if (hub.radioOk && f.kind in setOf("gov_radio", "vhf_radio", "uhf_cb") && f.freqMHz > 0) {
                val on = hub.listenMHz > 0 && kotlin.math.abs(hub.listenMHz - f.freqMHz) < 0.08
                PillButton(if (on) "Stop" else "Listen", if (on) C.red else C.green) { if (on) Hub.stopListen() else Hub.listen(f.freqMHz) }
            }
        }
        if (open && a != null) {
            Spacer(Modifier.height(8.dp))
            Bullets("Also possible", a.alsoPossible, C.muted)
            Bullets("Evidence for", a.evidenceFor, C.green)
            Bullets("Evidence against", a.evidenceAgainst, C.amber)
            Bullets("How to confirm", a.howToConfirm, C.cyan)
            Text(f.detail, color = C.muted, fontSize = 12.sp, modifier = Modifier.padding(top = 4.dp))
            if (f.deviceId.isNotEmpty() && f.protocol.let { "Bluetooth" in it || "Wi-Fi" in it }) Row(Modifier.padding(top = 8.dp)) {
                // A specific device: "mine" everywhere (persists).
                PillButton("This is mine — never alert", C.green) { Hub.toggleMine(f.deviceId) }
            } else if (f.fingerprintId.isNotEmpty()) Row(Modifier.padding(top = 8.dp)) {
                val muted = "[Marked as yours here]" in f.detail
                PillButton(if (muted) "Undo “mine”" else "False alarm / mine", C.muted) {
                    if (muted) Hub.engine.unsuppress(f.fingerprintId) else Hub.engine.suppress(f.fingerprintId, f.kind)
                }
            }
        }
    }
}

@Composable
private fun Bullets(title: String, xs: List<String>, color: Color) {
    if (xs.isEmpty()) return
    Text(title, color = color, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(top = 4.dp))
    for (x in xs) Text("• $x", color = Color(0xFFC9D6DE), fontSize = 12.sp)
}

@Composable
fun PillButton(text: String, color: Color, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text,
            color = color,
            fontSize = 12.sp,
            fontWeight = FontWeight.SemiBold,
            textAlign = TextAlign.Center,
            modifier = Modifier
                .border(1.dp, color.copy(alpha = 0.6f), RoundedCornerShape(16.dp))
                .padding(horizontal = 12.dp, vertical = 6.dp)
        )
    }
}

// ------------------------------------------------------------------ Track (direction finder)

@Composable
fun TrackScreen(hub: HubState) {
    val h = hub.hunt
    val lt = h?.lock
    val heading = hub.sensors.headingDeg
    var tone by rememberSaveable { mutableStateOf(false) }
    val phoneTarget = lt?.radioId != null                 // Bluetooth / Wi-Fi: phone RSSI, no HackRF needed
    val live = if (phoneTarget) hub.sensors.ble.any { it.addr == lt!!.radioId } || hub.sensors.wifi.any { it.bssid == lt!!.radioId }
               else h?.radioLive == true
    val rawLevel = if (!live) null else (lt?.currentDb ?: h?.strength?.lastOrNull()?.second)
    // Auto-range against this target's own recent floor/peak (HackRF dB is relative, not dBm).
    val hist = h?.strength
    val (floorDb, peakDb) = remember(hist) {
        if (hist.isNullOrEmpty()) {
            null to null
        } else {
            var min = Double.MAX_VALUE
            var max = -Double.MAX_VALUE
            for (p in hist) {
                val v = p.second
                if (v < min) min = v
                if (v > max) max = v
            }
            min to max
        }
    }
    val norm0 = if (rawLevel == null || floorDb == null || peakDb == null) null
        else ((rawLevel - floorDb) / maxOf(10.0, peakDb - floorDb)).coerceIn(0.0, 1.0)
    val level by rememberUpdatedState(rawLevel)
    val normLevel by rememberUpdatedState(norm0)
    LaunchedEffect(tone) {
        if (!tone) return@LaunchedEffect
        val tg = ToneGenerator(AudioManager.STREAM_MUSIC, 70)
        try {
            while (true) {
                val norm = normLevel
                if (norm == null) { delay(500); continue }
                tg.startTone(ToneGenerator.TONE_PROP_BEEP, 40)
                delay((700 - 600 * norm).toLong())
            }
        } finally { tg.release() }
    }
    Column(Modifier.fillMaxSize().padding(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        // Nothing tracked yet: just the list of things you can track (no empty meter / direction finder).
        if (lt == null) { TargetPicker(hub, Modifier.weight(1f)); return@Column }
        Card(accent = C.cyan) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    SectionTitle("Tracking")
                    Text(lt.label, color = C.text, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, maxLines = 2)
                }
                PillButton("Stop", C.muted) { Hub.lock(null) }
            }
            Row(verticalAlignment = Alignment.Bottom, modifier = Modifier.padding(top = 6.dp)) {
                Text(level?.let { "%.1f".format(it) } ?: "—", color = C.text, fontSize = 44.sp, fontFamily = Mono, fontWeight = FontWeight.Bold, maxLines = 1)
                Text(if (level == null) "  no signal" else if (phoneTarget) " dBm" else " dB", color = C.muted, fontSize = 16.sp, modifier = Modifier.padding(bottom = 8.dp), maxLines = 1, softWrap = false)
                Spacer(Modifier.weight(1f))
                if (live) {
                    val (t, c) = when (lt.trend) { "closing" -> "▲ CLOSING" to C.green; "receding" -> "▼ RECEDING" to C.blue; else -> "● STEADY" to C.muted }
                    Chip(t, c)
                }
            }
            if (!live) Text(if (phoneTarget) "Not heard by the phone right now — keep moving slowly"
                else if (hub.radioOk) "Waiting for HackRF data…" else "HackRF not connected — levels need the radio",
                color = C.amber, fontSize = 12.sp)
            if (live) {
                val bits = listOfNotNull(
                    if (phoneTarget) "phone Bluetooth/Wi-Fi signal · updates ~1/s" else "HackRF narrow sweep ${"%.1f".format(lt.freqMHz)} MHz",
                    lt.snrDb?.let { "${"%.0f".format(it)} dB above noise" },
                    if (lt.gainCutDb > 0) "gain −${lt.gainCutDb} dB for close range (reading compensated)" else null)
                Text(bits.joinToString(" · "), color = if (lt.gainCutDb > 0) C.amber else C.muted, fontSize = 11.sp)
            }
            Meter(normLevel)
            if (floorDb != null && peakDb != null && live)
                Text("range ${"%.0f".format(floorDb)} … ${"%.0f".format(peakDb)} ${if (phoneTarget) "dBm" else "dB"} (last 2 min)", color = C.muted, fontSize = 10.5.sp, fontFamily = Mono)
        }
        // Takes exactly the remaining height: the square plot used to be measured taller than the space left,
        // so Compose centred it over the help text and clipped its bottom.
        Card(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                SectionTitle("Direction finder", Modifier.weight(1f))
                Text("Tone", color = C.muted, fontSize = 12.sp); Spacer(Modifier.width(6.dp))
                Switch(tone, { tone = it }, colors = SwitchDefaults.colors(checkedTrackColor = C.cyan))
            }
            Text(h.bestHeadingDeg?.let { "Strongest toward ${it.toInt()}° (${compass(it)}). Walk that way and watch the level rise." }
                ?: "Turn slowly through a full circle (about 20 s)…", color = C.muted, fontSize = 12.sp)
            Spacer(Modifier.height(8.dp))
            Polar(h?.df.orEmpty(), heading, h?.bestHeadingDeg, Modifier.weight(1f))
        }
    }
}

/** What can be tracked right now: active alerts first, then identified nearby devices (strongest first). */
@Composable
private fun TargetPicker(hub: HubState, modifier: Modifier) {
    val alerts = remember(hub.hunt?.active) { hub.hunt?.active.orEmpty().filter { it.tier != Tier.QUIET && it.kind != "rx_artefact" } }
    val devices = remember(hub.sensors.ble, hub.mine) {
        hub.sensors.ble.filter { it.addr !in hub.mine && it.group != "Unnamed" }.sortedByDescending { it.rssi }.take(25)
    }
    Card(modifier) {
        SectionTitle("Pick a target")
        Text("Track locks the meter and direction finder on it. Bluetooth devices use the phone's own signal (no HackRF needed).",
            color = C.muted, fontSize = 11.5.sp)
        LazyColumn(Modifier.fillMaxSize().padding(top = 6.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            if (alerts.isNotEmpty()) {
                item { Text("ALERTS", color = C.muted, fontSize = 11.sp, letterSpacing = 1.5.sp, modifier = Modifier.padding(top = 4.dp)) }
                items(alerts, key = { "a-" + it.key }) { f ->
                    Row(Modifier.fillMaxWidth().background(C.panel, RoundedCornerShape(10.dp)).padding(start = 10.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f).padding(vertical = 7.dp)) {
                            Text(f.title, color = C.text, fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold, maxLines = 2)
                            Text("${"%.1f".format(f.freqMHz)} MHz · ${com.hunt.core.detect.Category.of(f.kind).title}", color = C.muted, fontSize = 11.sp)
                        }
                        PillButton("Track", C.cyan) { Hub.trackFinding(f) }
                    }
                }
            }
            if (devices.isNotEmpty()) {
                item { Text("NEARBY BLUETOOTH", color = C.muted, fontSize = 11.sp, letterSpacing = 1.5.sp, modifier = Modifier.padding(top = 8.dp)) }
                items(devices, key = { "d-" + it.addr }) { d ->
                    DevRow(bleIcon(d.kind, d.group), d.label, listOfNotNull(d.group, d.vendor).joinToString(" · "), d.rssi, C.line,
                        id = d.addr, mine = false, hackrf = d.viaHackRf)
                }
            }
            if (alerts.isEmpty() && devices.isEmpty()) item { Text("Nothing to track yet.", color = C.muted, fontSize = 13.sp, modifier = Modifier.padding(top = 8.dp)) }
        }
    }
}

private val CompassDirections = arrayOf("N", "NE", "E", "SE", "S", "SW", "W", "NW")
private fun compass(d: Double) = CompassDirections[(((d % 360) + 360) % 360 / 45 + 0.5).toInt() % 8]

/** [norm] is 0..1 within the target's own floor..peak (auto-ranged by the caller). */
@Composable
internal fun Meter(norm: Double?) {
    val bars = norm?.let { (it * 16).toInt().coerceIn(0, 16) } ?: 0
    Row(
        Modifier
            .fillMaxWidth()
            .height(34.dp)
            .padding(top = 8.dp)
            .semantics { contentDescription = if (norm != null) "Signal level ${(norm * 100).toInt()}%" else "No signal" },
        horizontalArrangement = Arrangement.spacedBy(3.dp),
        verticalAlignment = Alignment.Bottom
    ) {
        for (i in 0 until 16) {
            val col = if (i < bars) (if (i > 11) C.red else if (i > 7) C.amber else C.cyan) else Color(0xFF1A2A33)
            Box(Modifier.weight(1f).height((10 + i * 1.5).dp).background(col, RoundedCornerShape(2.dp)))
        }
    }
}

private val PolarGridColor = Color(0xFF1D2A34)
private val PolarGridStroke = Stroke(1.5f)
private val PolarSampleColor = Color(0xB255E0C3) // C.cyan with alpha 0.7f

private val PolarSpokeOffsets = (0 until 360 step 45).map { a ->
    val rad = Math.toRadians(a - 90.0)
    cos(rad).toFloat() to sin(rad).toFloat()
}

@Composable
private fun Polar(samples: List<DfSample>, heading: Double?, best: Double?, modifier: Modifier = Modifier) {
    // Fills the space it's given; the circle is centred and sized by the smaller side, so it always fits.
    Canvas(
        modifier
            .fillMaxWidth()
            .semantics { contentDescription = "Direction finder polar plot" }
    ) {
        val c = Offset(size.width / 2, size.height / 2)
        val r = minOf(size.width, size.height) / 2 * 0.92f
        for (k in 1..4) drawCircle(PolarGridColor, r * k / 4, c, style = PolarGridStroke)
        for (off in PolarSpokeOffsets) {
            drawLine(PolarGridColor, c, Offset(c.x + r * off.first, c.y + r * off.second), 1.5f)
        }
        if (samples.isNotEmpty()) {
            var lo = Double.MAX_VALUE
            var hi = -Double.MAX_VALUE
            for (s in samples) {
                if (s.levelDb < lo) lo = s.levelDb
                if (s.levelDb > hi) hi = s.levelDb
            }
            hi = maxOf(lo + 6.0, hi)
            val span = (hi - lo).toFloat()
            for (s in samples) {
                val rr = r * (0.15f + 0.85f * ((s.levelDb - lo).toFloat() / span))
                val rad = Math.toRadians(s.headingDeg - 90.0)
                drawCircle(PolarSampleColor, 4f, Offset(c.x + rr * cos(rad).toFloat(), c.y + rr * sin(rad).toFloat()))
            }
        }
        best?.let {
            val rad = Math.toRadians(it - 90.0)
            drawLine(C.amber, c, Offset(c.x + r * cos(rad).toFloat(), c.y + r * sin(rad).toFloat()), 6f)
        }
        heading?.let {
            val rad = Math.toRadians(it - 90.0)
            drawLine(C.text, c, Offset(c.x + r * 0.8f * cos(rad).toFloat(), c.y + r * 0.8f * sin(rad).toFloat()), 3f)
            drawCircle(C.text, 6f, c)
        }
        drawCircle(C.red, 6f, Offset(c.x, c.y - r))   // north marker
    }
}

// ------------------------------------------------------------------ Room sweep

private val CameraKinds = setOf("camera_analog", "camera_wifi", "cell_uplink")

@Composable
fun SweepScreen(hub: HubState) {
    val h = hub.hunt
    val inRoom = h?.mode == Mode.ROOM
    val cams = remember(h?.active) {
        h?.active.orEmpty().filter { it.kind in CameraKinds }
    }
    val best = remember(cams) { cams.maxOfOrNull { it.strengthDb } }
    val camNets = remember(hub.sensors.wifi) { hub.sensors.wifi.filter { it.kind == "camera" } }
    val trackers = remember(hub.sensors.ble) { hub.sensors.ble.filter { it.kind == "tracker" } }
    LazyColumn(Modifier.fillMaxSize().padding(horizontal = 12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        item { Spacer(Modifier.height(4.dp)) }
        item {
            Card(accent = if (inRoom) C.cyan else null) {
                SectionTitle("Room sweep")
                Text(if (inRoom) "Sweeping camera bands (1.2–1.3 / 2.4 / 5.8 GHz) and phone uplink bands." else "Finds wireless cameras, video senders and hidden 4G devices in a room.",
                    color = C.text, fontSize = 14.sp, modifier = Modifier.padding(top = 4.dp))
                Spacer(Modifier.height(8.dp))
                if (!inRoom) PillButton("Start room sweep", C.cyan) { Hub.watch(Mode.ROOM) } else PillButton("Stop (back to All)", C.muted) { Hub.watch(Mode.ALL) }
            }
        }
        item {
            Card {
                SectionTitle("Before you start")
                Step(hub.sensors.airplane, if (hub.sensors.airplane) "Airplane mode is ON — your own phone's mobile signal won't be counted"
                    else "Turn Airplane mode ON (then Wi-Fi/Bluetooth back on) so your own phone isn't counted")
                Tip("Walk slowly; hold the antenna near smoke alarms, clocks, chargers, vents, TVs, lamps")
                Tip("Watch the meter — it peaks right next to a transmitter")
                Text("Cameras that only record (no wireless) can't be found by radio — check with a lens/IR finder too.", color = C.amber, fontSize = 12.sp, modifier = Modifier.padding(top = 6.dp))
            }
        }
        if (inRoom) item {   // meter + results only once a sweep is running
            Card {
                SectionTitle("Strongest camera-band signal")
                if (!inRoom || h?.radioLive != true) Text(if (!inRoom) "Start a room sweep to use the meter" else "Waiting for HackRF data…",
                    color = C.muted, fontSize = 12.sp, modifier = Modifier.padding(top = 4.dp))
                // strengthDb for camera findings = dB above the sweep's floor: 0..40 dB -> full scale
                Meter(if (inRoom && h?.radioLive == true) best?.let { (it / 40.0).coerceIn(0.0, 1.0) } ?: 0.0 else null)
            }
        }
        // Only real candidates are counted; explained signals (your router, a phone elsewhere in the building) are
        // listed separately with their reason instead of inflating the count.
        val possibleCams = cams.filter { it.tier != Tier.QUIET && it.kind != "cell_uplink" }
        val phones4g = cams.filter { it.tier != Tier.QUIET && it.kind == "cell_uplink" }
        val explained = cams.filter { it.tier == Tier.QUIET }
        if (inRoom || possibleCams.isNotEmpty()) item { SectionTitle("Possible cameras (${possibleCams.size})") }
        if (inRoom && possibleCams.isEmpty()) item { Card { Text(if (inRoom) "Nothing camera-like yet. Keep sweeping." else "Start a room sweep to look for cameras.", color = C.muted, fontSize = 13.sp) } }
        items(possibleCams, key = { it.key }) { f -> FindingCard(f, hub, onTrack = {}) }
        if (phones4g.isNotEmpty()) {
            item { SectionTitle("Phone or 4G device in this room (${phones4g.size})") }
            items(phones4g, key = { it.key }) { f -> FindingCard(f, hub, onTrack = {}) }
        }
        if (explained.isNotEmpty()) item {
            var open by rememberSaveable { mutableStateOf(false) }
            Column {
                Expander("Explained — probably not cameras", explained.size, open) { open = !open }
                if (open) for (f in explained) Box(Modifier.padding(bottom = 8.dp)) { FindingCard(f, hub, onTrack = {}) }
            }
        }
        // Room-relevant devices only (the full lists are on the Devices tab).
        if (camNets.isNotEmpty()) {
            item { SectionTitle("Camera Wi-Fi networks (${camNets.size})") }
            items(camNets, key = { "cw-" + it.bssid }) { w -> DevRow("📷", "${w.label} · ${w.ssid.ifEmpty { "(hidden)" }}",
                listOfNotNull(w.ident, w.vendor, "${w.centreMHz.toInt()} MHz", w.bssid).joinToString(" · "), w.rssi, C.violet,
                id = w.bssid, mine = w.bssid in hub.mine) }
        }
        if (trackers.isNotEmpty()) {
            item { SectionTitle("Bluetooth trackers (${trackers.size})") }
            items(trackers, key = { "bt-" + it.addr }) { d -> DevRow("📍", d.label, listOfNotNull(d.vendor, d.addr).joinToString(" · "),
                d.rssi, C.violet, id = d.addr, mine = d.addr in hub.mine, hackrf = d.viaHackRf) }
        }
        item { Spacer(Modifier.height(16.dp)) }
    }
}

@Composable
private fun Tip(text: String) {
    Row(Modifier.padding(top = 6.dp)) {
        Text("•", color = C.muted, fontWeight = FontWeight.Bold, modifier = Modifier.width(22.dp))
        Text(text, color = Color(0xFFC9D6DE), fontSize = 13.sp)
    }
}

@Composable
private fun Step(ok: Boolean, text: String) {
    Row(Modifier.padding(top = 6.dp)) {
        Text(if (ok) "✓" else "○", color = if (ok) C.green else C.amber, fontWeight = FontWeight.Bold, modifier = Modifier.width(22.dp))
        Text(text, color = Color(0xFFC9D6DE), fontSize = 13.sp)
    }
}

// ------------------------------------------------------------------ Cell

@Composable
fun CellScreen(hub: HubState) {
    val s = hub.sensors
    val towers = hub.hunt?.towers.orEmpty()
    val cellFindings = remember(hub.hunt?.active) {
        hub.hunt?.active.orEmpty().filter { it.kind.startsWith("cell") && it.kind != "cell_uplink" }
    }
    val serving = remember(s.cells) { s.cells.firstOrNull { it.serving } }
    val neigh = remember(s.cells, serving) {
        s.cells.filter { c -> !c.serving && (serving == null || c.rat != serving.rat || c.channel != serving.channel || c.pciPsc != serving.pciPsc) }
    }
    LazyColumn(Modifier.fillMaxSize().padding(horizontal = 12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        item { Spacer(Modifier.height(4.dp)) }
        if (s.twoG) item {
            Card(accent = C.red) {
                Text("⚠ Your phone sees a 2G (GSM) cell", color = C.red, fontWeight = FontWeight.Bold)
                Text("2G is switched off in Australia. A GSM cell near you is a strong sign of a cell-site simulator forcing a downgrade.", color = C.text, fontSize = 13.sp)
            }
        }
        if (s.threeGAu) item {
            Card(accent = C.red) {
                Text("⚠ Decommissioned Australian 3G cell detected", color = C.red, fontWeight = FontWeight.Bold)
                Text("All Australian 3G networks permanently shut down in Oct 2024. A 3G cell broadcasting an AU PLMN is a high-confidence IMSI-catcher downgrade.", color = C.text, fontSize = 13.sp)
            }
        }
        val srvFlag = serving?.let { com.hunt.core.map.MapAgg.cellFlag(it.rat, it.mccMnc, it.serving, s.roaming, it.earfcnInt) }
        item {
            Card(accent = if (srvFlag != null) C.red else C.cyan) {
                SectionTitle("Your phone's serving cell")
                if (serving == null) Text("No cell info (allow Location + Phone permissions)", color = C.muted, fontSize = 13.sp)
                else {
                    val band = serving.bandLabel?.let { " · $it" } ?: ""
                    Text("${serving.rat}$band · ${serving.channel}", color = C.text, fontSize = 17.sp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(top = 4.dp))
                    Text("Cell ${serving.cellId} · ${serving.pciPsc} · TAC/LAC ${serving.tacLac} · MCC-MNC ${serving.mccMnc}", color = C.muted, fontSize = 12.sp)
                    val taText = serving.timingAdvance?.let { " · TA $it (~${(it * 78.12).toInt()} m)" } ?: ""
                    Text("${serving.dbm} dBm$taText · ${neigh.size} neighbours", color = if (srvFlag != null) C.red else C.cyan, fontFamily = Mono, fontSize = 13.5.sp)
                    if (srvFlag != null) Text("⚠ $srvFlag", color = C.red, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(top = 4.dp))
                }
                s.cellSecurityStatus?.let { sec ->
                    Text(sec, color = C.muted, fontSize = 11.sp, modifier = Modifier.padding(top = 6.dp))
                }
            }
        }
        if (cellFindings.isNotEmpty()) { item { SectionTitle("Cell-site simulator & RF anomalies") }; items(cellFindings, key = { it.key }) { FindingCard(it, hub, onTrack = {}) } }
        if (neigh.isNotEmpty()) {
            item { SectionTitle("Neighbour cells (${neigh.size})") }
            items(neigh, key = { "n-" + it.rat + it.cellId + it.pciPsc + it.channel }) { c ->
                Row(Modifier.fillMaxWidth().background(C.panel, RoundedCornerShape(10.dp)).padding(10.dp)) {
                    Text("${c.rat} · ${c.channel} · ${c.pciPsc}", color = if (c.rat.startsWith("2G")) C.red else C.text, fontSize = 13.sp, modifier = Modifier.weight(1f))
                    Text("${c.dbm} dBm", color = C.muted, fontFamily = Mono, fontSize = 12.sp)
                }
            }
        }
        if (towers.isNotEmpty()) {
            item { SectionTitle("HackRF tower roster (${towers.size}) · ${towers.count { it.status != "baseline" }} unusual") }
            items(towers, key = { "t-" + it.band + it.freqMHz }) { t ->
                val col = when (t.status) { "rogue_2g" -> C.red; "overload" -> C.amber; "new" -> C.blue; else -> C.muted }
                Row(Modifier.fillMaxWidth().background(C.panel, RoundedCornerShape(10.dp)).padding(10.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("${t.band} · ${"%.1f".format(t.freqMHz)} MHz", color = C.text, fontSize = 13.sp)
                        // A narrow carrier inside an LTE band is not "2G" unless the detector flagged it rogue.
                        val ch = if (t.status != "rogue_2g") t.channel.replace("2G Narrow", "narrow carrier") else t.channel
                        Text("$ch · ${"%.1f".format(t.widthMHz)} MHz wide · ${if (t.deltaDb >= 0) "+" else ""}${"%.0f".format(t.deltaDb)} dB vs normal", color = C.muted, fontSize = 11.sp)
                    }
                    Chip(when (t.status) { "rogue_2g" -> "ROGUE 2G"; "overload" -> "OVERLOAD"; "new" -> "NEW"; else -> "NORMAL" }, col)
                }
            }
        }
        item { Spacer(Modifier.height(16.dp)) }
    }
}

// ------------------------------------------------------------------ Settings (gear in the top bar)

@Composable
fun SettingsScreen(hub: HubState) {
    LazyColumn(Modifier.fillMaxSize().padding(horizontal = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        item { Spacer(Modifier.height(4.dp)) }
        // 1. HackRF: connection health, then gain.
        item {
            Card(accent = if (hub.drops > 0) C.amber else null) {
                SectionTitle("HackRF")
                Text(if (!hub.radioOk) "Not connected" else if (hub.drops == 0) "Connected · no drops this session"
                    else "Connected · ${hub.drops} USB drop${if (hub.drops == 1) "" else "s"} this session",
                    color = if (!hub.radioOk) C.muted else if (hub.drops > 0) C.amber else C.green, fontSize = 13.sp, modifier = Modifier.padding(top = 4.dp))
                if (hub.drops > 0) Text("A drop means the USB device itself vanished — almost always power (the phone can't supply enough, " +
                    "or the PortaPack is charging its battery from the phone) or a loose OTG adapter. A powered OTG Y-cable/hub fixes it.",
                    color = C.muted, fontSize = 11.sp, modifier = Modifier.padding(top = 4.dp))
                var log by rememberSaveable { mutableStateOf(false) }
                Expander("Connection log", hub.connLog.size.takeIf { it > 0 }, log) { log = !log }
                if (log) for (line in hub.connLog.take(12)) Text(line, color = C.muted, fontSize = 10.5.sp, fontFamily = Mono)
            }
        }
        item { RadioSettingsCard(hub.settings) }
        // 2. PortaPack companion.
        item {
            Card(accent = if (hub.companion) C.cyan else null) {
                SectionTitle("PortaPack companion")
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 6.dp)) {
                    Column(Modifier.weight(1f)) {
                        Text("Feed GPS + time to the PortaPack", color = C.text, fontSize = 13.sp)
                        Text("For Hunt Drive / Hunt Home on the PortaPack: it stays in Mayhem (no HackRF sweeps on the phone) " +
                            "and gets the phone's location every second and its clock once.", color = C.muted, fontSize = 11.sp)
                    }
                    Switch(hub.companion, { Hub.setCompanion(it) }, colors = SwitchDefaults.colors(checkedTrackColor = C.cyan))
                }
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 10.dp)) {
                    Column(Modifier.weight(1f)) {
                        Text("Live ADS-B aircraft in All mode", color = C.text, fontSize = 13.sp)
                        Text("Listens on 1090 MHz for 2.5 s every 12 s during All capture to plot live aircraft, tracks, altitude, and police/orbit alerts on the map.",
                            color = C.muted, fontSize = 11.sp)
                    }
                    Switch(hub.adsbInAll, { Hub.setAdsbInAll(it) }, colors = SwitchDefaults.colors(checkedTrackColor = C.cyan))
                }
            }
        }
        // 3. Alerts.
        item {
            Card {
                SectionTitle("Alerts")
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 6.dp)) {
                    Column(Modifier.weight(1f)) {
                        Text("Full-screen flash", color = C.text, fontSize = 13.sp)
                        Text("Police / emergency radio, followers, cameras, confirmed drones", color = C.muted, fontSize = 11.sp)
                    }
                    Switch(hub.flashOn, { Hub.setFlash(it) }, colors = SwitchDefaults.colors(checkedTrackColor = C.cyan))
                }
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 8.dp)) {
                    Column(Modifier.weight(1f)) {
                        Text("Your devices (never alert)", color = C.text, fontSize = 13.sp)
                        Text("${hub.mine.size} marked with ★ on the Devices tab", color = C.muted, fontSize = 11.sp)
                    }
                    var confirm by remember { mutableStateOf(false) }
                    if (hub.mine.isNotEmpty()) PillButton(if (confirm) "Tap again" else "Clear", if (confirm) C.red else C.muted) {
                        if (confirm) { Hub.clearMine(); confirm = false } else confirm = true
                    }
                }
            }
        }
        // 4. Map & recording.
        item {
            Card {
                SectionTitle("Map & recording")
                Text(hub.recording.ifEmpty { "Not recording" }, color = C.muted, fontSize = 11.sp, fontFamily = Mono, modifier = Modifier.padding(top = 6.dp))
                Text("Walk recordings: Android/data/com.hunt.app/files/sessions (sweeps, GPS track, events, radios)", color = C.muted, fontSize = 11.sp)
                // Storage used by saved walks. Old walks are only ever deleted by hand, here.
                val sctx = androidx.compose.ui.platform.LocalContext.current
                var refresh by remember { mutableStateOf(0) }
                val usage by androidx.compose.runtime.produceState<com.hunt.app.Sessions.Usage?>(null, refresh) {
                    value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { runCatching { com.hunt.app.Sessions.usage(sctx) }.getOrNull() }
                }
                usage?.let { u ->
                    val low = u.freeBytes < 500L * 1024 * 1024
                    Text("${u.walks} walks · ${u.usedBytes / 1_000_000} MB used · ${"%.1f".format(u.freeBytes / 1e9)} GB free" +
                        if (low) " — low: sweep recording pauses under 100 MB" else "",
                        color = if (low) C.amber else C.muted, fontSize = 11.sp, fontFamily = Mono, modifier = Modifier.padding(top = 4.dp))
                }
                run {
                    val current = hub.recording.substringAfter("Recording · ", "").substringBefore(" · ").ifEmpty { null }
                    var old by remember(refresh) { mutableStateOf<List<java.io.File>?>(null) }
                    val o = old
                    Row(Modifier.padding(top = 4.dp)) {
                        PillButton(if (o == null) "Delete walks older than 7 days…" else if (o.isEmpty()) "No walks older than 7 days"
                            else "Tap again: delete ${o.size} old walk${if (o.size == 1) "" else "s"}", if (o.isNullOrEmpty()) C.muted else C.red) {
                            if (o.isNullOrEmpty()) old = runCatching { com.hunt.app.Sessions.olderThan(sctx, 7, current) }.getOrDefault(emptyList())
                            else { runCatching { com.hunt.app.Sessions.delete(o) }; refresh++ }
                        }
                    }
                    Text("The map keeps what it already learned from them. Copy walks to a computer first if you want the raw sweeps.",
                        color = C.muted, fontSize = 11.sp)
                }
                // One-tap exports to Downloads (walk zip + WiGLE CSV / GeoJSON / KML map exports; stays on the phone).
                run {
                    var exp by remember { mutableStateOf("") }
                    val sc = androidx.compose.runtime.rememberCoroutineScope()
                    val stampFmt = remember { SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US) }
                    fun runMapExport(kind: String, ext: String, mime: String, build: (List<com.hunt.core.map.MapItem>, List<com.hunt.core.map.MapEvent>) -> String) {
                        if (exp == "…") return
                        exp = "…"
                        sc.launch(kotlinx.coroutines.Dispatchers.IO) {
                            exp = runCatching {
                                val (items, events) = Hub.map?.snapshot() ?: error("capture map not loaded")
                                if (items.isEmpty() && events.isEmpty()) error("no map captures yet")
                                val name = "Hunt-$kind-${stampFmt.format(Date())}.$ext"
                                "Saved Downloads/" + com.hunt.app.Sessions.exportTextToDownloads(sctx, name, mime, build(items, events))
                            }.getOrElse { "Export failed: ${it.message}" }
                        }
                    }
                    Row(Modifier.padding(top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                        PillButton(if (exp == "…") "Exporting…" else "Export newest walk (.zip)", C.cyan) {
                            if (exp != "…") {
                                exp = "…"
                                sc.launch(kotlinx.coroutines.Dispatchers.IO) {
                                    exp = runCatching {
                                        val w = com.hunt.app.Sessions.newest(sctx) ?: error("no walks recorded")
                                        "Saved Downloads/" + com.hunt.app.Sessions.exportZip(sctx, w)
                                    }.getOrElse { "Export failed: ${it.message}" }
                                }
                            }
                        }
                    }
                    @OptIn(ExperimentalLayoutApi::class)
                    FlowRow(Modifier.padding(top = 6.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        PillButton("WiGLE CSV", C.cyan) {
                            runMapExport("wigle", "csv", "text/csv") { items, _ ->
                                com.hunt.core.map.MapExports.toWigleCsv(items, android.os.Build.MODEL, com.hunt.app.BuildConfig.VERSION_NAME)
                            }
                        }
                        PillButton("GeoJSON", C.cyan) {
                            runMapExport("map", "geojson", "application/geo+json") { items, events ->
                                com.hunt.core.map.MapExports.toGeoJson(items, events, hub.sensors.track)
                            }
                        }
                        PillButton("KML", C.cyan) {
                            runMapExport("map", "kml", "application/vnd.google-earth.kml+xml") { items, events ->
                                com.hunt.core.map.MapExports.toKml(items, events, hub.sensors.track)
                            }
                        }
                    }
                    if (exp.isNotEmpty() && exp != "…") Text(exp, color = if (exp.startsWith("Saved")) C.green else C.amber, fontSize = 11.sp, fontFamily = Mono, modifier = Modifier.padding(top = 4.dp))
                }
                // Offline map: no tile downloads at all (only what is already saved on the phone is drawn).
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 6.dp)) {
                    Column(Modifier.weight(1f)) {
                        Text("Offline map", color = C.text, fontSize = 13.sp)
                        Text("Never fetch map tiles from the internet; areas you have not viewed before stay blank.", color = C.muted, fontSize = 11.sp)
                    }
                    Switch(hub.offlineMap, { Hub.setOfflineMap(it) }, colors = SwitchDefaults.colors(checkedTrackColor = C.cyan))
                }
                Row(Modifier.padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    PillButton("Rebuild map from recordings", C.cyan) { Hub.map?.rebuild() }
                    // Two taps so the capture map can't be wiped by accident.
                    var confirmClear by remember { mutableStateOf(false) }
                    PillButton(if (confirmClear) "Tap again to erase" else "Clear map", if (confirmClear) C.red else C.muted) {
                        if (confirmClear) { Hub.map?.clear(); confirmClear = false } else confirmClear = true
                    }
                }
            }
        }
        // 4b. Walk Diff ("what's new since earlier baseline?").
        item {
            WalkDiffCard()
        }
        // 4b2. Bluetooth Classic (BR/EDR) inquiry — catches SPP-only gear BLE can't see.
        item {
            BluetoothClassicCard(hub)
        }
        // 4b3. Known fixed cameras imported from OSM / a dataset, overlaid on the map.
        item {
            KnownCamerasCard()
        }
        // 4c. RSI-1 Signatures (import/export interoperable signature packs).
        item {
            RsiSignaturesCard()
        }
        // 5. App.
        item {
            Card {
                SectionTitle("App")
                val ctx = androidx.compose.ui.platform.LocalContext.current
                Row(Modifier.padding(top = 6.dp)) {
                    PillButton("Stop Hunt (saves battery)", C.red) {
                        ctx.stopService(android.content.Intent(ctx, com.hunt.app.HuntService::class.java))
                        (ctx as? android.app.Activity)?.finishAndRemoveTask()
                    }
                }
                // Last crash (kept on the phone only), so a field crash can be diagnosed afterwards.
                val crash = remember { runCatching { com.hunt.app.CrashLog.last(ctx)?.let { it.name to it.readText() } }.getOrNull() }
                if (crash == null) Text("No crashes recorded.", color = C.muted, fontSize = 11.sp, modifier = Modifier.padding(top = 6.dp))
                else {
                    Text("Last crash: ${crash.first.removeSuffix(".txt")}", color = C.amber, fontSize = 12.sp, modifier = Modifier.padding(top = 6.dp))
                    Text(crash.second.lineSequence().drop(3).firstOrNull { it.isNotBlank() }.orEmpty(), color = C.muted, fontSize = 10.5.sp, fontFamily = Mono, maxLines = 3)
                    PillButton("Share crash report", C.cyan) {
                        runCatching {
                            ctx.startActivity(android.content.Intent.createChooser(android.content.Intent(android.content.Intent.ACTION_SEND)
                                .setType("text/plain").putExtra(android.content.Intent.EXTRA_TEXT, crash.second.take(60_000)), "Share crash report"))
                        }
                    }
                }
            }
        }
        item { Spacer(Modifier.height(16.dp)) }
    }
}

@Composable
private fun RadioSettingsCard(s: RadioSettings) {
    // Keyed to the current settings so the sliders follow changes made elsewhere (reset, other screens).
    var lna by remember(s.lna) { mutableStateOf(s.lna.toFloat()) }
    var vga by remember(s.vga) { mutableStateOf(s.vga.toFloat()) }
    Card {
        SectionTitle("HackRF gain")
        Text("LNA ${lna.toInt()} dB", color = C.muted, fontSize = 12.sp, modifier = Modifier.padding(top = 6.dp))
        Slider(lna, { lna = it }, valueRange = 0f..40f, steps = 4, onValueChangeFinished = { Hub.setRadio(s.copy(lna = lna.toInt())) },
            colors = SliderDefaults.colors(thumbColor = C.cyan, activeTrackColor = C.cyan))
        Text("VGA ${vga.toInt()} dB", color = C.muted, fontSize = 12.sp)
        Slider(vga, { vga = it }, valueRange = 0f..62f, steps = 30, onValueChangeFinished = { Hub.setRadio(s.copy(vga = vga.toInt())) },
            colors = SliderDefaults.colors(thumbColor = C.cyan, activeTrackColor = C.cyan))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("RF amp (+11 dB)", color = C.text, fontSize = 13.sp)
                Text("Open areas only — near Wi-Fi/towers it overloads and makes ghosts", color = C.muted, fontSize = 11.sp)
            }
            Switch(s.amp, { Hub.setRadio(s.copy(amp = it)) }, colors = SwitchDefaults.colors(checkedTrackColor = C.amber))
        }
        // Total gain too high = the HackRF overloads: everything reads "strong", ghosts appear (5.6 GHz comb, fake
        // jammer floor jumps). The 2026-11-08 walk ran at VGA 62.
        val hot = lna.toInt() + vga.toInt() + (if (s.amp) 11 else 0)
        if (hot > 72 || vga.toInt() > 40) {
            Text("⚠ Gain very high (${lna.toInt()} + ${vga.toInt()}${if (s.amp) " + amp" else ""}). The HackRF overloads near Wi-Fi/towers: " +
                "readings saturate and fake signals appear. Recommended: LNA 32, VGA 20–30, amp off.",
                color = C.amber, fontSize = 11.sp, modifier = Modifier.padding(top = 6.dp))
        }
        Row(Modifier.padding(top = 8.dp)) {
            PillButton("Reset to recommended (32 / 30, amp off)", C.cyan) {
                lna = 32f; vga = 30f
                Hub.setRadio(RadioSettings())
            }
        }
    }
}

@Composable
private fun WalkDiffCard() {
    var mode by rememberSaveable { mutableStateOf(0) }   // 0 = this walk vs earlier, 1 = last 24h vs older
    var expanded by rememberSaveable { mutableStateOf(false) }
    var refresh by remember { mutableStateOf(0) }
    val diff = remember(mode, refresh) {
        val m = Hub.map ?: return@remember null
        val items = m.snapshot().first
        val split = if (mode == 0) m.sessionStart else (Hub.now() - 86_400.0)
        com.hunt.core.map.WalkDiff.since(items, split)
    }
    Card(accent = if (diff != null && diff.newThreats.isNotEmpty()) C.amber else null) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            SectionTitle("Walk Diff (What's new)")
            Spacer(Modifier.weight(1f))
            PillButton("Refresh", C.muted) { refresh++ }
        }
        Seg(listOf("This walk", "Last 24 h"), mode, Modifier.padding(top = 8.dp, bottom = 6.dp)) { mode = it }
        if (diff == null) {
            Text("Capture map still loading…", color = C.muted, fontSize = 11.5.sp)
        } else {
            Text(diff.summary(), color = if (diff.newThreats.isNotEmpty()) C.amber else C.cyan, fontSize = 12.sp, fontFamily = Mono)
            if (diff.added.isNotEmpty()) {
                Row(Modifier.padding(top = 6.dp)) {
                    PillButton(if (expanded) "Hide new devices" else "Show ${diff.added.size} new devices", C.cyan) { expanded = !expanded }
                }
                if (expanded) {
                    Spacer(Modifier.height(6.dp))
                    for (item in diff.added.take(20)) {
                        val col = if (item.category.threat) C.amber else C.text
                        Text("• [${item.category.short}] ${item.label} (${item.bestRssi} dBm · ${item.id})",
                            color = col, fontSize = 11.sp, fontFamily = Mono, maxLines = 1)
                    }
                    if (diff.added.size > 20) {
                        Text("… and ${diff.added.size - 20} more new devices", color = C.muted, fontSize = 10.5.sp, modifier = Modifier.padding(top = 2.dp))
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun RsiSignaturesCard() {
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val sc = androidx.compose.runtime.rememberCoroutineScope()
    val customCount by Hub.userSigCount.collectAsState()
    val bundledCount = remember { runCatching { com.hunt.core.detect.FingerprintDb.bundled.size }.getOrDefault(0) }
    var status by remember { mutableStateOf("") }
    var confirmClear by remember { mutableStateOf(false) }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        status = "Importing…"
        sc.launch(kotlinx.coroutines.Dispatchers.IO) {
            status = runCatching {
                val text = ctx.contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }
                    ?: error("could not read file")
                val (added, total) = com.hunt.app.UserSignatures.importRsi(ctx, text)
                "Imported +$added rules ($total custom active)"
            }.getOrElse { "Import failed: ${it.message}" }
        }
    }

    Card {
        SectionTitle("Signatures (RSI-1)")
        Text(
            "Bundled: $bundledCount rules · Custom imported: $customCount rules",
            color = C.text, fontSize = 12.sp, fontFamily = Mono, modifier = Modifier.padding(top = 6.dp),
        )
        Text(
            "Import or export radio-signature-interchange (RSI-1) JSON packs interoperable with Fieldwatch and community lists.",
            color = C.muted, fontSize = 11.sp, modifier = Modifier.padding(top = 2.dp),
        )
        FlowRow(Modifier.padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            PillButton("Import .rsi / .json", C.cyan) {
                picker.launch(arrayOf("application/json", "text/*", "*/*"))
            }
            PillButton("Export .rsi", C.cyan) {
                status = "Exporting…"
                sc.launch(kotlinx.coroutines.Dispatchers.IO) {
                    status = runCatching {
                        val all = com.hunt.core.detect.FingerprintDb.bundled.allRows + com.hunt.core.detect.FingerprintDb.userRules()
                        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
                        val iso = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply {
                            timeZone = java.util.TimeZone.getTimeZone("UTC")
                        }.format(Date())
                        val json = com.hunt.core.detect.RsiCodec.exportRsi(all, publisher = "hunt", exportedAt = iso)
                        "Saved Downloads/" + com.hunt.app.Sessions.exportTextToDownloads(ctx, "Hunt-signatures-$stamp.rsi.json", "application/json", json)
                    }.getOrElse { "Export failed: ${it.message}" }
                }
            }
            if (customCount > 0) {
                PillButton(if (confirmClear) "Tap again to clear" else "Clear custom", if (confirmClear) C.red else C.muted) {
                    if (confirmClear) {
                        com.hunt.app.UserSignatures.clear(ctx)
                        confirmClear = false
                        status = "Cleared custom rules"
                    } else confirmClear = true
                }
            }
        }
        if (status.isNotEmpty()) {
            Text(
                status,
                color = if (status.startsWith("Imported") || status.startsWith("Saved")) C.green else if (status.endsWith("…")) C.cyan else C.amber,
                fontSize = 11.sp, fontFamily = Mono, modifier = Modifier.padding(top = 6.dp),
            )
        }
    }

    var confirmClearLog by remember { mutableStateOf(false) }
    var logStatus by remember { mutableStateOf("") }
    Card {
        SectionTitle("BLE raw capture log")
        Text(
            "Records every distinct Bluetooth advert heard (phone + HackRF) with its raw payload, surviving the live list. " +
                "To pin down real gear: tap Clear, walk past the device, then Export and share the file — the exact company IDs, " +
                "service UUIDs and payload bytes let a precise signature be written from data instead of guessed.",
            color = C.muted, fontSize = 11.sp, modifier = Modifier.padding(top = 4.dp),
        )
        FlowRow(Modifier.padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            PillButton("Export BLE raw log", C.cyan) {
                logStatus = "Exporting…"
                sc.launch(kotlinx.coroutines.Dispatchers.IO) {
                    logStatus = runCatching {
                        val tsv = Hub.bleRawLog.exportTsv()
                        val rows = Hub.bleRawLog.size
                        if (rows == 0) error("log is empty — scan something first")
                        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
                        "Saved Downloads/" + com.hunt.app.Sessions.exportTextToDownloads(ctx, "Hunt-BLE-raw-$stamp.tsv", "text/tab-separated-values", tsv) + " ($rows adverts)"
                    }.getOrElse { "Export failed: ${it.message}" }
                }
            }
            PillButton(if (confirmClearLog) "Tap again to clear" else "Clear log", if (confirmClearLog) C.red else C.muted) {
                if (confirmClearLog) {
                    Hub.bleRawLog.clear()
                    confirmClearLog = false
                    logStatus = "Log cleared — ready for a fresh capture"
                } else confirmClearLog = true
            }
        }
        if (logStatus.isNotEmpty()) {
            Text(
                logStatus,
                color = if (logStatus.startsWith("Saved")) C.green else if (logStatus.endsWith("…")) C.cyan else if (logStatus.startsWith("Log cleared")) C.muted else C.amber,
                fontSize = 11.sp, fontFamily = Mono, modifier = Modifier.padding(top = 6.dp),
            )
        }
        MakeSignatureSection(ctx)
    }
}

/** Import known fixed-camera locations (OSM / GeoJSON / CSV) to overlay on the map. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun KnownCamerasCard() {
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val sc = androidx.compose.runtime.rememberCoroutineScope()
    val pois by com.hunt.app.CameraPoiStore.pois.collectAsState()
    var status by remember { mutableStateOf("") }
    var confirmClear by remember { mutableStateOf(false) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        status = "Importing…"
        sc.launch(kotlinx.coroutines.Dispatchers.IO) {
            status = runCatching {
                val text = ctx.contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() } ?: error("could not read file")
                val (added, total) = com.hunt.app.CameraPoiStore.import(ctx, text)
                "Imported +$added cameras ($total on map)"
            }.getOrElse { "Import failed: ${it.message}" }
        }
    }
    Card {
        SectionTitle("Known cameras overlay")
        Text("Import fixed camera locations (speed / ANPR / CCTV) to see them on the map even with no live hit. " +
            "Accepts OSM Overpass JSON, a GeoJSON FeatureCollection, or CSV (lat,lon,label). Offline — nothing is fetched.",
            color = C.muted, fontSize = 11.sp, modifier = Modifier.padding(top = 4.dp))
        Text("${pois.size} cameras loaded", color = if (pois.isEmpty()) C.muted else C.cyan, fontSize = 12.sp, fontFamily = Mono, modifier = Modifier.padding(top = 6.dp))
        FlowRow(Modifier.padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            PillButton("Import camera file", C.cyan) {
                runCatching { picker.launch(arrayOf("application/json", "application/geo+json", "text/csv", "text/comma-separated-values", "text/plain", "*/*")) }
            }
            if (pois.isNotEmpty()) PillButton(if (confirmClear) "Tap again to clear" else "Clear cameras", if (confirmClear) C.red else C.muted) {
                if (confirmClear) { com.hunt.app.CameraPoiStore.clear(ctx); confirmClear = false; status = "Cleared" } else confirmClear = true
            }
        }
        if (status.isNotEmpty()) Text(status, color = if (status.startsWith("Imported")) C.green else if (status.endsWith("…")) C.cyan else C.amber,
            fontSize = 11.sp, fontFamily = Mono, modifier = Modifier.padding(top = 6.dp))
    }
}

/** Opt-in Bluetooth Classic (BR/EDR) inquiry scan + the devices it finds (breathalysers, printers, older radios). */
@Composable
private fun BluetoothClassicCard(hub: HubState) {
    val devices by com.hunt.app.ClassicScanner.devices.collectAsState()
    Card {
        SectionTitle("Bluetooth Classic (BR/EDR)")
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 4.dp)) {
            Column(Modifier.weight(1f)) {
                Text("Classic inquiry scan", color = C.text, fontSize = 13.sp)
                Text("Finds older Classic/SPP gear that BLE can't see — breathalysers, label printers, handheld radios. " +
                    "Off by default: an inquiry blocks the radio ~12 s per sweep, so it slows BLE scanning while on.",
                    color = C.muted, fontSize = 11.sp)
            }
            Switch(hub.classicScan, { Hub.setClassicScan(it) }, colors = SwitchDefaults.colors(checkedTrackColor = C.cyan))
        }
        if (hub.classicScan) {
            if (devices.isEmpty()) {
                Text("Scanning… no Classic devices in range yet.", color = C.muted, fontSize = 11.sp, fontFamily = Mono, modifier = Modifier.padding(top = 6.dp))
            } else {
                Text("${devices.size} nearby", color = C.cyan, fontSize = 11.sp, fontFamily = Mono, modifier = Modifier.padding(top = 6.dp))
                for (d in devices.take(40)) {
                    Row(Modifier.fillMaxWidth().padding(vertical = 3.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(d.label, color = if (d.kind == "notice") C.amber else C.text, fontSize = 12.sp, maxLines = 1)
                            Text("${d.mac} · ${d.cls} · ${d.rssi}dBm", color = C.muted, fontSize = 10.sp, fontFamily = Mono, maxLines = 1)
                        }
                    }
                }
            }
        }
    }
}

/** Promote a captured advert's robust evidence (company ID / service UUID) into a live custom rule. */
@Composable
private fun MakeSignatureSection(ctx: android.content.Context) {
    var expanded by remember { mutableStateOf(false) }
    var refresh by remember { mutableStateOf(0) }
    var status by remember { mutableStateOf("") }
    var dialogFor by remember { mutableStateOf<Pair<com.hunt.app.BleRawLog.Rec, List<SignatureFromAdvert.Candidate>>?>(null) }
    val adverts = remember(expanded, refresh) {
        if (!expanded) emptyList()
        else Hub.bleRawLog.snapshot()
            .mapNotNull { r -> SignatureFromAdvert.candidates(r.adv).takeIf { it.isNotEmpty() }?.let { r to it } }
            .take(30)
    }

    Spacer(Modifier.height(10.dp))
    Text(
        (if (expanded) "▾ " else "▸ ") + "Make a signature from a capture",
        color = C.cyan, fontSize = 12.sp, fontFamily = Mono,
        modifier = Modifier.fillMaxWidth().clickable { expanded = !expanded }.padding(vertical = 2.dp),
    )
    if (expanded) {
        Text(
            "Only adverts carrying robust evidence (company ID / service UUID) are listed — name-only gear can't be alerted on. Promote one to a live rule.",
            color = C.muted, fontSize = 10.sp, modifier = Modifier.padding(top = 2.dp, bottom = 4.dp),
        )
        if (adverts.isEmpty()) {
            Text("No captured advert carries a robust signature yet. Clear the log, walk past the gear, then look here.",
                color = C.muted, fontSize = 11.sp, fontFamily = Mono)
        }
        for ((r, cands) in adverts) {
            Row(
                Modifier.fillMaxWidth().clickable { dialogFor = r to cands }.padding(vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text(r.label.ifBlank { r.name ?: r.addr }, color = C.text, fontSize = 12.sp, maxLines = 1)
                    Text("${r.addr} · ${r.bestRssi}dBm · ${r.adv}", color = C.muted, fontSize = 10.sp, fontFamily = Mono, maxLines = 1)
                }
                Text("＋ sig", color = C.green, fontSize = 12.sp, fontFamily = Mono)
            }
        }
        if (status.isNotEmpty()) {
            Text(status, color = if (status.startsWith("Added")) C.green else C.amber,
                fontSize = 11.sp, fontFamily = Mono, modifier = Modifier.padding(top = 4.dp))
        }
    }

    dialogFor?.let { (rec, cands) ->
        MakeSignatureDialog(rec, cands, onDismiss = { dialogFor = null }) { chosen, category, label ->
            val stamp = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(rec.firstMs))
            val note = "field capture ${rec.addr} ${rec.bestRssi}dBm $stamp"
            val rules = chosen.map { SignatureFromAdvert.rule(it, category.trim(), label, note) }
            status = runCatching {
                val (added, total) = com.hunt.app.UserSignatures.addRules(ctx, rules)
                "Added $added rule(s) — $total custom total"
            }.getOrElse { "Failed: ${it.message}" }
            dialogFor = null
            refresh++
        }
    }
}

private val SIG_CATEGORIES = listOf(
    "police", "public_safety", "surveillance_hub", "alpr_camera", "military",
    "fire_rescue", "ambulance", "tracker", "hidden_camera", "skimmer", "two_way_radio",
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun MakeSignatureDialog(
    rec: com.hunt.app.BleRawLog.Rec,
    candidates: List<SignatureFromAdvert.Candidate>,
    onDismiss: () -> Unit,
    onSave: (List<SignatureFromAdvert.Candidate>, String, String) -> Unit,
) {
    val checked = remember { mutableStateListOf<Boolean>().apply { repeat(candidates.size) { add(true) } } }
    var category by remember { mutableStateOf("police") }
    var label by remember { mutableStateOf(rec.label.ifBlank { rec.name ?: "" }) }
    AlertDialog(
        containerColor = C.panel,
        onDismissRequest = onDismiss,
        confirmButton = {
            TextButton(onClick = {
                val chosen = candidates.filterIndexed { i, _ -> checked.getOrElse(i) { false } }
                if (chosen.isNotEmpty() && category.isNotBlank()) onSave(chosen, category, label)
            }) { Text("Save rule", color = C.green) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel", color = C.muted) } },
        title = { Text("New signature", color = C.text, fontSize = 15.sp) },
        text = {
            Column {
                Text("Evidence to match (robust only):", color = C.muted, fontSize = 11.sp)
                candidates.forEachIndexed { i, c ->
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().clickable { checked[i] = !checked[i] }) {
                        Checkbox(checked = checked.getOrElse(i) { false }, onCheckedChange = { checked[i] = it },
                            colors = CheckboxDefaults.colors(checkedColor = C.green, uncheckedColor = C.muted))
                        Text(c.human, color = C.text, fontSize = 12.sp, fontFamily = Mono)
                    }
                }
                Spacer(Modifier.height(8.dp))
                Text("Category (what this gear is):", color = C.muted, fontSize = 11.sp)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    for (cat in SIG_CATEGORIES) {
                        val on = category == cat
                        Text(cat, color = if (on) C.bg else C.cyan, fontSize = 11.sp, fontFamily = Mono,
                            modifier = Modifier.clip(RoundedCornerShape(10.dp))
                                .background(if (on) C.cyan else C.raised)
                                .clickable { category = cat }
                                .padding(horizontal = 8.dp, vertical = 4.dp))
                    }
                }
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(
                    value = category, onValueChange = { category = it.trim() },
                    label = { Text("Category id", color = C.muted, fontSize = 11.sp) }, singleLine = true,
                    colors = OutlinedTextFieldDefaults.colors(focusedTextColor = C.text, unfocusedTextColor = C.text,
                        focusedBorderColor = C.cyan, unfocusedBorderColor = C.line),
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(6.dp))
                OutlinedTextField(
                    value = label, onValueChange = { label = it },
                    label = { Text("Label (shown on alert)", color = C.muted, fontSize = 11.sp) }, singleLine = true,
                    colors = OutlinedTextFieldDefaults.colors(focusedTextColor = C.text, unfocusedTextColor = C.text,
                        focusedBorderColor = C.cyan, unfocusedBorderColor = C.line),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
    )
}
