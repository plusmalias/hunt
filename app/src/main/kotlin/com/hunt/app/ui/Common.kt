package com.hunt.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.hunt.app.Hub

/** Segmented control: one row of equal options, the selected one highlighted. */
@Composable
fun Seg(options: List<String>, selected: Int, modifier: Modifier = Modifier, onSelect: (Int) -> Unit) {
    Row(modifier.fillMaxWidth().border(1.dp, C.line, RoundedCornerShape(10.dp))) {
        options.forEachIndexed { i, label ->
            val on = i == selected
            Box(Modifier.weight(1f).defaultMinSize(minHeight = 44.dp)
                .background(if (on) C.cyan.copy(alpha = 0.14f) else C.bg, RoundedCornerShape(10.dp))
                .clickable { onSelect(i) }, contentAlignment = Alignment.Center) {
                Text(label, color = if (on) C.cyan else C.muted, fontSize = 12.5.sp,
                    fontWeight = if (on) FontWeight.SemiBold else FontWeight.Normal, maxLines = 1, softWrap = false)
            }
        }
    }
}

/** Section header that opens / closes its list ("▾ Phones & computers  12"). */
@Composable
fun Expander(title: String, count: Int?, open: Boolean, onToggle: () -> Unit) {
    Row(Modifier.fillMaxWidth().defaultMinSize(minHeight = 44.dp).clickable(onClick = onToggle).padding(top = 6.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Text(if (open) "▾" else "▸", color = C.muted, fontSize = 14.sp, modifier = Modifier.width(18.dp))
        Text(title.uppercase(), color = C.muted, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, letterSpacing = 1.5.sp,
            modifier = Modifier.weight(1f))
        count?.let { Text("$it", color = C.muted, fontSize = 12.sp, fontFamily = Mono) }
    }
}

/**
 * The one device row used everywhere (Devices tab, room sweep, track picker): icon, name, detail line, signal,
 * ⌖ track and ★ mine. [id] null = display only.
 */
@Composable
fun DevRow(icon: String, title: String, sub: String, rssi: Int?, accent: Color, id: String? = null, mine: Boolean = false,
           hackrf: Boolean = false, broadcastsPos: Boolean = false, onClick: (() -> Unit)? = null) {
    Row(Modifier.fillMaxWidth().padding(vertical = 2.dp).background(C.panel, RoundedCornerShape(10.dp)),
        verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.width(4.dp).defaultMinSize(minHeight = 52.dp).background(if (mine) C.green else accent, RoundedCornerShape(2.dp)))
        Spacer(Modifier.width(8.dp))
        val infoMod = Modifier.weight(1f).then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
        Row(infoMod, verticalAlignment = Alignment.CenterVertically) {
            if (icon.isNotEmpty()) { Text(icon, fontSize = 18.sp); Spacer(Modifier.width(8.dp)) }
            Column(Modifier.weight(1f).padding(vertical = 7.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(title, color = if (mine) C.green else C.text, fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold, maxLines = 1,
                        overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
                    // Device broadcasts its own GPS (e.g. drone Remote ID) — the position is exact, not estimated from your phone.
                    if (broadcastsPos) { Spacer(Modifier.width(6.dp)); Text("📡", fontSize = 12.sp, modifier = Modifier.semantics { contentDescription = "Broadcasts its own GPS position" }) }
                }
                if (sub.isNotEmpty() || hackrf) Text(listOfNotNull(if (hackrf) "HackRF" else null, sub.ifEmpty { null }).joinToString(" · "),
                    color = if (hackrf) C.blue else C.muted, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            rssi?.let { Text("$it", color = C.muted, fontFamily = Mono, fontSize = 12.sp, modifier = Modifier.padding(horizontal = 6.dp)) }
        }
        if (id != null) {
            Box(Modifier.size(44.dp).clickable { Hub.trackRadio(id, title) }.semantics { contentDescription = "Track $title" },
                contentAlignment = Alignment.Center) { Text("⌖", color = C.cyan, fontSize = 22.sp) }
            Box(Modifier.size(44.dp).clickable { Hub.toggleMine(id) }
                .semantics { contentDescription = if (mine) "Marked as mine. Tap to unmark." else "Mark $title as mine" },
                contentAlignment = Alignment.Center) { Text(if (mine) "★" else "☆", color = if (mine) C.green else C.muted, fontSize = 20.sp) }
        }
    }
}

/** Bold, solid colour of a category: the same everywhere (panel dot, map dot, list). */
fun categoryColor(c: com.hunt.core.detect.Category): Color = when (c) {
    com.hunt.core.detect.Category.FIRE_RESCUE -> Color(0xFFFF5722)
    com.hunt.core.detect.Category.AMBULANCE -> Color(0xFF00E676)
    com.hunt.core.detect.Category.MILITARY -> Color(0xFF7CB342)
    com.hunt.core.detect.Category.SURVEILLANCE_HUB -> Color(0xFFD500F9)
    com.hunt.core.detect.Category.MARINE -> Color(0xFF00B0FF)
    com.hunt.core.detect.Category.AGRICULTURE -> Color(0xFF9CCC65)
    com.hunt.core.detect.Category.ENVIRONMENT -> Color(0xFF00ACC1)
    com.hunt.core.detect.Category.INFRASTRUCTURE -> Color(0xFFFFB300)
    else -> when (c.tile) {
        com.hunt.core.detect.Tile.DRONES -> Color(0xFFFF1744)
        com.hunt.core.detect.Tile.TRACKERS -> Color(0xFFE6007E)
        com.hunt.core.detect.Tile.CAMERAS -> Color(0xFF8E24FF)
        com.hunt.core.detect.Tile.POLICE -> Color(0xFF1E5BFF)
        com.hunt.core.detect.Tile.RADIO -> Color(0xFF00BCD4)
        com.hunt.core.detect.Tile.CELL -> Color(0xFFFF9100)
        com.hunt.core.detect.Tile.JAMMING -> Color(0xFFFF3D00)
        com.hunt.core.detect.Tile.HACKING -> Color(0xFFFFD600)
        null -> when (c) {
            com.hunt.core.detect.Category.PHONES -> Color(0xFF1E9BFF)
            com.hunt.core.detect.Category.COMPUTERS -> Color(0xFF5C6BFF)
            com.hunt.core.detect.Category.AUDIO -> Color(0xFFFFC400)
            com.hunt.core.detect.Category.WEARABLES -> Color(0xFFFF6D00)
            com.hunt.core.detect.Category.MEDICAL -> Color(0xFFFF4081)
            com.hunt.core.detect.Category.TV -> Color(0xFFAA00FF)
            com.hunt.core.detect.Category.SMART_HOME -> Color(0xFF00A88F)
            com.hunt.core.detect.Category.LOCKS -> Color(0xFFAB47BC)
            com.hunt.core.detect.Category.VEHICLES -> Color(0xFFC77700)
            com.hunt.core.detect.Category.ENERGY -> Color(0xFF76FF03)
            com.hunt.core.detect.Category.TOOLS -> Color(0xFFFFA000)
            com.hunt.core.detect.Category.RETAIL -> Color(0xFF26A69A)
            com.hunt.core.detect.Category.INPUT -> Color(0xFFD500A0)
            com.hunt.core.detect.Category.BEACONS -> Color(0xFF8BC400)
            com.hunt.core.detect.Category.NAMED -> Color(0xFFF5F5F5)
            com.hunt.core.detect.Category.ROUTERS -> Color(0xFF00C853)
            com.hunt.core.detect.Category.HOTSPOTS -> Color(0xFF00D68F)
            com.hunt.core.detect.Category.HIDDEN_NETS -> Color(0xFF2E9E4F)
            com.hunt.core.detect.Category.TOWERS -> Color(0xFFB0BEC5)
            com.hunt.core.detect.Category.AIRCRAFT -> Color(0xFF38BDF8)
            else -> Color(0xFF78909C)
        }
    }
}

/** Consistent icon for every strict [Category] across Devices, Map Layers, and Captures. */
fun categoryIcon(c: com.hunt.core.detect.Category): String = when (c) {
    com.hunt.core.detect.Category.DRONES -> "🛸"
    com.hunt.core.detect.Category.DRONE_LINKS -> "🎮"
    com.hunt.core.detect.Category.TRACKERS -> "📍"
    com.hunt.core.detect.Category.FOLLOWERS -> "👣"
    com.hunt.core.detect.Category.FLEET -> "🚚"
    com.hunt.core.detect.Category.CAMERAS -> "📷"
    com.hunt.core.detect.Category.GLASSES -> "🕶"
    com.hunt.core.detect.Category.PLATE_READERS -> "🚘"
    com.hunt.core.detect.Category.SURVEILLANCE_HUB -> "🏛"
    com.hunt.core.detect.Category.POLICE -> "🚓"
    com.hunt.core.detect.Category.FIRE_RESCUE -> "🚒"
    com.hunt.core.detect.Category.AMBULANCE -> "🚑"
    com.hunt.core.detect.Category.EMERGENCY -> "🚨"
    com.hunt.core.detect.Category.MILITARY -> "🎖"
    com.hunt.core.detect.Category.AIRCRAFT_WATCH -> "🚁"
    com.hunt.core.detect.Category.VHF -> "📻"
    com.hunt.core.detect.Category.UHF_CB -> "🚧"
    com.hunt.core.detect.Category.FAKE_CELLS -> "🗼"
    com.hunt.core.detect.Category.NEW_CELLS -> "📶"
    com.hunt.core.detect.Category.UPLINKS -> "📤"
    com.hunt.core.detect.Category.JAMMING -> "📡"
    com.hunt.core.detect.Category.DIRECTED_ENERGY -> "⚡"
    com.hunt.core.detect.Category.HACKING -> "⚠"
    com.hunt.core.detect.Category.PHONES -> "📱"
    com.hunt.core.detect.Category.COMPUTERS -> "💻"
    com.hunt.core.detect.Category.AUDIO -> "🎧"
    com.hunt.core.detect.Category.WEARABLES -> "⌚"
    com.hunt.core.detect.Category.MEDICAL -> "🏥"
    com.hunt.core.detect.Category.TV -> "📺"
    com.hunt.core.detect.Category.SMART_HOME -> "🏠"
    com.hunt.core.detect.Category.LOCKS -> "🔒"
    com.hunt.core.detect.Category.VEHICLES -> "🚗"
    com.hunt.core.detect.Category.MARINE -> "⚓"
    com.hunt.core.detect.Category.AGRICULTURE -> "🚜"
    com.hunt.core.detect.Category.ENVIRONMENT -> "🌊"
    com.hunt.core.detect.Category.INFRASTRUCTURE -> "🛣"
    com.hunt.core.detect.Category.ENERGY -> "🔋"
    com.hunt.core.detect.Category.TOOLS -> "🔧"
    com.hunt.core.detect.Category.RETAIL -> "💳"
    com.hunt.core.detect.Category.INPUT -> "⌨"
    com.hunt.core.detect.Category.BEACONS -> "📍"
    com.hunt.core.detect.Category.NAMED -> "🏷"
    com.hunt.core.detect.Category.ROUTERS -> "📶"
    com.hunt.core.detect.Category.HOTSPOTS -> "📲"
    com.hunt.core.detect.Category.HIDDEN_NETS -> "🕵"
    com.hunt.core.detect.Category.TOWERS -> "🗼"
    com.hunt.core.detect.Category.AIRCRAFT -> "✈"
    com.hunt.core.detect.Category.UNNAMED -> "ᛒ"
    com.hunt.core.detect.Category.OTHER -> "•"
}

/** Icon for a Hunt Bluetooth kind / device group. */
fun bleIcon(kind: String, group: String = "") = when (kind) {
    "remote_id", "drone_ble" -> "🛸"; "tracker", "notice" -> "📍"; "police" -> "🚓"; "fire_rescue", "fire_ble" -> "🚒"
    "ambulance", "ambulance_ble" -> "🚑"; "military", "military_ble" -> "🎖"; "surveillance_hub" -> "🏛"
    "public_safety" -> "📻"; "emergency_vehicle" -> "🚨"
    "camera_glasses" -> "🕶"; "alpr" -> "📷"; "gunshot" -> "🎙"
    else -> com.hunt.core.detect.Category.entries.firstOrNull { it.title == group }?.let { categoryIcon(it) } ?: "ᛒ"
}
