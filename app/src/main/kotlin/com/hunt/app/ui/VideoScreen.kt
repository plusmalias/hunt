package com.hunt.app.ui

import android.app.Activity
import android.content.pm.ActivityInfo
import android.graphics.Bitmap
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.hunt.app.HubState
import com.hunt.app.Video
import com.hunt.core.video.Deinterlace
import com.hunt.core.video.Polarity
import com.hunt.core.video.StdMode
import com.hunt.core.video.VideoScan
import kotlin.math.roundToInt

/**
 * Scope → Drones → Live video: live analog FPV drone camera (5.8 GHz PAL/NTSC) from the HackRF. Pick a channel or Scan,
 * picture + lock / USB / decode readouts, picture and radio controls, snapshot and raw-IQ capture.
 */
@Composable
fun VideoScreen(hub: HubState) {
    val st by Video.status.collectAsState()
    val ctx = LocalContext.current
    var fullscreen by rememberSaveable { mutableStateOf(false) }

    if (fullscreen) {
        val act = ctx as? Activity
        DisposableEffect(Unit) {
            val before = act?.requestedOrientation ?: ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            act?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            onDispose { act?.requestedOrientation = before }
        }
        BackHandler { fullscreen = false }
        Box(Modifier.fillMaxSize().background(Color.Black).clickable { fullscreen = false }) {
            VideoSurface(Modifier.fillMaxSize())
            Overlay(st, Modifier.align(Alignment.TopStart).padding(8.dp))
        }
        return
    }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        // ---- picture
        Box(Modifier.fillMaxWidth().aspectRatio(4f / 3f).background(Color.Black, RoundedCornerShape(10.dp))
            .border(1.dp, if (st.locked) C.green.copy(alpha = 0.6f) else C.line, RoundedCornerShape(10.dp))
            .clickable(enabled = st.active) { fullscreen = true }) {
            VideoSurface(Modifier.fillMaxSize())
            if (st.active) Overlay(st, Modifier.align(Alignment.TopStart).padding(8.dp))
            val centre = when {
                st.scanning -> st.scanText
                st.active && !st.locked && st.fps == 0f -> if (st.testPattern) "Starting test pattern…" else "No video lock yet — tune / Scan / check antenna"
                !st.active && !hub.hackrfPresent -> "Plug the HackRF in via USB-OTG\n(5.8 GHz antenna, amp on)\n\nor tap Test pattern"
                !st.active -> "Pick a channel or tap Scan"
                else -> null
            }
            if (centre != null) Text(centre, color = C.muted, fontSize = 13.sp, modifier = Modifier.align(Alignment.Center).padding(16.dp),
                textAlign = androidx.compose.ui.text.style.TextAlign.Center)
            if (st.active) Text("tap = full screen", color = C.muted.copy(alpha = 0.7f), fontSize = 10.sp, modifier = Modifier.align(Alignment.BottomEnd).padding(6.dp))
        }

        // ---- start / stop / scan / test
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            if (st.active) PillButton("■ Stop", C.red) { Video.stop() }
            else PillButton("▶ Start", C.green) { Video.watch(if (Video.wantMhz > 0) Video.wantMhz else st.mhz.takeIf { it > 0 } ?: VideoScan.channels.first().second) }
            PillButton(if (st.scanning) "Scanning…" else "⟳ Scan 5.8G", C.cyan) { if (!st.scanning) Video.scan() }
            PillButton(if (st.testPattern) "Test ✓" else "Test pattern", C.violet) { if (st.testPattern) Video.stopTest() else Video.startTest(ctx) }
        }
        if (st.scanText.isNotEmpty() && !st.scanning) Text(st.scanText, color = if (st.scanTop.any { it.hasVideo }) C.green else C.amber, fontSize = 12.sp)
        if (st.scanTop.isNotEmpty()) {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                st.scanTop.forEach { c ->
                    VChip("${c.name} ${(c.syncFrac * 100).roundToInt()}%", c.hasVideo, if (c.hasVideo) C.green else C.muted) { Video.watch(c.mhz) }
                }
            }
        }

        // ---- channels
        Card {
            SectionTitle("Channel")
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(if (st.mhz > 0) "${st.channel.ifEmpty { "—" }}  ${"%.0f".format(st.mhz)} MHz" else "not tuned", color = C.text,
                    fontSize = 15.sp, fontWeight = FontWeight.SemiBold, fontFamily = Mono, modifier = Modifier.weight(1f))
                PillButton("−1", C.muted) { Video.stepMhz(-1.0) }
                PillButton("+1", C.muted) { Video.stepMhz(1.0) }
            }
            val bands = VideoScan.channels.groupBy { it.first.take(1) }
            for (band in listOf("R", "F", "A", "E")) {
                val list = com.hunt.core.detect.Bands.fpvNamedChannels.filter { it.first.startsWith(band) }
                if (list.isEmpty() && bands[band] == null) continue
                Row(Modifier.fillMaxWidth().padding(top = 4.dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    list.forEach { (name, mhz) ->
                        val on = st.active && kotlin.math.abs(st.mhz - mhz) < 0.6
                        Box(Modifier.weight(1f).defaultMinSize(minHeight = 40.dp)
                            .background(if (on) C.cyan.copy(alpha = 0.18f) else C.bg, RoundedCornerShape(8.dp))
                            .border(1.dp, if (on) C.cyan else C.line, RoundedCornerShape(8.dp))
                            .clickable { Video.watch(mhz) }, contentAlignment = Alignment.Center) {
                            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                Text(name, color = if (on) C.cyan else C.text, fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold)
                                Text("%.0f".format(mhz), color = C.muted, fontSize = 9.sp, fontFamily = Mono)
                            }
                        }
                    }
                }
            }
        }

        // ---- picture controls
        Card {
            SectionTitle("Picture")
            Label("Standard")
            var std by remember { mutableIntStateOf(Video.stdMode.ordinal) }
            Seg(listOf("Auto", "PAL", "NTSC"), std) { std = it; Video.stdMode = StdMode.entries[it] }
            Label("Polarity")
            var pol by remember { mutableIntStateOf(Video.polarity.ordinal) }
            Seg(listOf("Auto", "Normal", "Inverted"), pol) { pol = it; Video.polarity = Polarity.entries[it] }
            Label("Interlace")
            var dei by remember { mutableIntStateOf(Video.deinterlace.ordinal) }
            Seg(listOf("Bob (smooth)", "Weave (sharp)"), dei) { dei = it; Video.deinterlace = Deinterlace.entries[it] }
            var br by remember { mutableFloatStateOf(Video.brightness) }
            Label("Brightness ${"%+.0f".format(br * 100)}")
            Slider(br, { br = it; Video.brightness = it }, valueRange = -0.4f..0.4f, colors = sliderColors())
            var ct by remember { mutableFloatStateOf(Video.contrast) }
            Label("Contrast ${"%.0f".format(ct * 100)}%")
            Slider(ct, { ct = it; Video.contrast = it }, valueRange = 0.5f..2f, colors = sliderColors())
        }

        // ---- radio controls
        Card {
            SectionTitle("Radio")
            Label("Sample rate (lower if USB % < 95)")
            Seg(Video.rates.map { if (it % 1_000_000 == 0) "${it / 1_000_000}M" else "${it / 1e6}M" }, Video.rates.indexOf(st.rate).coerceAtLeast(0)) { Video.setRate(Video.rates[it]) }
            val lnas = listOf(0, 8, 16, 24, 32, 40)
            val vgas = listOf(8, 16, 24, 32, 40, 48)
            var lna by remember { mutableIntStateOf(Video.lna) }
            var vga by remember { mutableIntStateOf(Video.vga) }
            var amp by remember { mutableStateOf(Video.amp) }
            Label("LNA $lna dB")
            Seg(lnas.map { "$it" }, lnas.indexOf(lna).coerceAtLeast(0)) { lna = lnas[it]; Video.setGain(lna, vga, amp) }
            Label("VGA $vga dB")
            Seg(vgas.map { "$it" }, vgas.indexOf(vga).coerceAtLeast(0)) { vga = vgas[it]; Video.setGain(lna, vga, amp) }
            Label("RF amp (+14 dB, needed at 5.8 GHz)")
            Seg(listOf("Off", "On"), if (amp) 1 else 0) { amp = it == 1; Video.setGain(lna, vga, amp) }
        }

        // ---- save
        Card {
            SectionTitle("Save")
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                PillButton("📷 Snapshot", C.cyan) { Video.snapshot(ctx) }
                PillButton("⏺ Save 2 s IQ", C.amber) { Video.captureIq(2) }
            }
            if (st.capture.isNotEmpty()) Text(st.capture, color = C.muted, fontSize = 11.5.sp)
            if (st.note.isNotEmpty()) Text(st.note, color = C.muted, fontSize = 11.5.sp)
            Text("IQ capture = 80 MB at 20 Msps (SigMF). If a real drone won't lock, save one: it can be replayed into the decoder offline.",
                color = C.muted, fontSize = 11.sp)
        }

        // ---- readouts
        if (st.active) Card {
            SectionTitle("Link")
            Readout("USB", if (st.testPattern) "— (test)" else "${st.usbPct}%  ${"%.1f".format(st.usbMBps)} MB/s", if (st.testPattern || st.usbPct >= 95) C.green else C.amber)
            Readout("Decode speed", "×${"%.2f".format(st.decodeX)} real time", if (st.decodeX >= 1.1f) C.green else C.red)
            Readout("Dropped blocks", "${st.droppedBlocks}", if (st.droppedBlocks == 0L) C.muted else C.amber)
            Readout("Signal", "${"%.0f".format(st.powerDb)} dBFS", C.muted)
            Readout("Lock", buildString {
                append(if (st.locked) "lines ✓" else "searching"); if (st.vsync) append(" · frames ✓")
                if (st.standard.isNotEmpty()) append(" · ${st.standard}"); if (st.inverted) append(" · inverted")
            }, if (st.locked) C.green else C.amber)
        }

        Text("Analog 5.8 GHz FPV only (PAL/NTSC composite video, shown in grayscale). DJI, Walksnail and HDZero are digital: " +
            "they show no picture here. Receive only.", color = C.muted, fontSize = 11.sp)
        Spacer(Modifier.height(12.dp))
    }
}

/** Draws the newest decoded frame, letterboxed to fit (draw-phase invalidation only: no recomposition per frame). */
@Composable
private fun VideoSurface(modifier: Modifier) {
    val seq by Video.frameSeq.collectAsState()
    var bmp by remember { mutableStateOf<Bitmap?>(null) }
    var tick by remember { mutableIntStateOf(0) }
    LaunchedEffect(seq) {
        val b = Video.copyFrame(bmp)
        if (b !== bmp) bmp = b
        tick++
    }
    Canvas(modifier) {
        @Suppress("UNUSED_EXPRESSION") tick
        val b = bmp ?: return@Canvas
        val img = b.asImageBitmap()
        val ar = 4f / 3f
        var w = size.width
        var h = w / ar
        if (h > size.height) { h = size.height; w = h * ar }
        drawImage(img, srcSize = IntSize(b.width, b.height),
            dstOffset = IntOffset(((size.width - w) / 2).toInt(), ((size.height - h) / 2).toInt()),
            dstSize = IntSize(w.toInt(), h.toInt()), filterQuality = FilterQuality.Low)
    }
}

@Composable
private fun Overlay(st: Video.Status, modifier: Modifier) {
    val line1 = buildString {
        append(if (st.testPattern) "TEST" else "${st.channel.ifEmpty { "—" }} ${"%.0f".format(st.mhz)} MHz")
        if (st.standard.isNotEmpty()) append(" · ${st.standard}")
        append(" · ${"%.0f".format(st.fps)} fps")
    }
    val line2 = buildString {
        append("sync ${st.syncPct}%")
        if (!st.testPattern) append(" · ${"%.0f".format(st.powerDb)} dB · USB ${st.usbPct}%")
        append(" · ×${"%.1f".format(st.decodeX)}")
    }
    Column(modifier.background(Color.Black.copy(alpha = 0.45f), RoundedCornerShape(6.dp)).padding(horizontal = 6.dp, vertical = 3.dp)) {
        Text(line1, color = if (st.locked) C.green else C.amber, fontSize = 11.sp, fontFamily = Mono)
        Text(line2, color = Color(0xFFD0DCE4), fontSize = 10.sp, fontFamily = Mono)
    }
}

@Composable
private fun Label(text: String) = Text(text, color = C.muted, fontSize = 11.5.sp, modifier = Modifier.padding(top = 8.dp, bottom = 3.dp))

@Composable
private fun Readout(k: String, v: String, color: Color) {
    Row(Modifier.fillMaxWidth().padding(vertical = 2.dp)) {
        Text(k, color = C.muted, fontSize = 12.sp, modifier = Modifier.width(120.dp))
        Text(v, color = color, fontSize = 12.sp, fontFamily = Mono)
    }
}

@Composable
private fun VChip(text: String, on: Boolean, color: Color, onClick: () -> Unit) {
    Text(text, color = color, fontSize = 11.5.sp, fontWeight = if (on) FontWeight.SemiBold else FontWeight.Normal,
        modifier = Modifier.border(1.dp, color.copy(alpha = 0.6f), RoundedCornerShape(12.dp)).clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 8.dp))
}

@Composable
private fun sliderColors() = SliderDefaults.colors(thumbColor = C.cyan, activeTrackColor = C.cyan, inactiveTrackColor = C.line)
