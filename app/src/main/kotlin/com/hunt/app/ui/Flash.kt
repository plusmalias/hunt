package com.hunt.app.ui

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.hunt.app.Hub
import com.hunt.core.detect.Finding
import com.hunt.core.engine.LockedTarget
import kotlinx.coroutines.delay

/** Colours per alert: police = red/blue, fire = red/amber, ambulance = emerald/white, military = olive/amber, hub/cameras = violet. */
private fun flashColours(f: Finding): Pair<Color, Color> = when (f.kind) {
    "police_ble", "aircraft_police" -> Color(0xFFE0102A) to Color(0xFF1046E0)
    "fire_ble" -> Color(0xFFFF1744) to Color(0xFFFF9100)
    "ambulance_ble" -> Color(0xFF00C853) to Color(0xFFE8F5E9)
    "military_ble", "aircraft_military" -> Color(0xFF558B2F) to Color(0xFFFFB300)
    "surveillance_hub" -> Color(0xFF7C2BD9) to Color(0xFF1A237E)
    "gov_radio", "safety_ble" -> Color(0xFF1046E0) to Color(0xFFE8EEF6)
    "emergency_vehicle" -> Color(0xFFE0102A) to Color(0xFF1046E0)
    "camera_glasses", "camera_wifi_ap", "camera_analog" -> Color(0xFF7C2BD9) to Color(0xFF14061F)
    "deauth_attack", "wifi_pineapple", "ble_spam" -> Color(0xFFD97706) to Color(0xFF1C0A00)
    else -> Color(0xFFE0102A) to Color(0xFF2A0006)
}

private fun headline(f: Finding) = when (f.kind) {
    "police_ble" -> "POLICE EQUIPMENT NEARBY"
    "fire_ble" -> "FIRE TRUCK / RESCUE NEARBY"
    "ambulance_ble" -> "AMBULANCE / EMS NEARBY"
    "military_ble" -> "MILITARY / DEFENCE NEARBY"
    "aircraft_military" -> "MILITARY AIRCRAFT OVERHEAD"
    "surveillance_hub" -> "SURVEILLANCE HUB / STATION NEARBY"
    "aircraft_police" -> "POLICE AIRCRAFT OVERHEAD"
    "aircraft_orbit" -> "CIRCLING AIRCRAFT OVERHEAD"
    "emergency_vehicle" -> "EMERGENCY VEHICLE NEARBY"
    "camera_glasses" -> "CAMERA GLASSES NEARBY"
    "gov_radio" -> "EMERGENCY / GOVT RADIO NEARBY"
    "safety_ble" -> "PUBLIC-SAFETY RADIO NEARBY"
    "follower" -> "SOMETHING IS FOLLOWING YOU"
    "camera_wifi_ap", "camera_analog" -> "CAMERA NEARBY"
    "drone_link", "fpv_video" -> "DRONE NEARBY"
    "deauth_attack" -> "WI-FI DEAUTH ATTACK"
    "wifi_pineapple" -> "ROGUE WI-FI AP NEARBY"
    "hpm_pulse", "rf_frontend_shock" -> "HIGH-POWER RF SURGE"
    else -> f.title.uppercase()
}

@Composable
fun FlashOverlay(f: Finding, onTrack: () -> Unit) {
    val (a, b) = flashColours(f)
    val t = rememberInfiniteTransition(label = "flash")
    val k by t.animateFloat(0f, 1f, infiniteRepeatable(tween(420, easing = LinearEasing), RepeatMode.Reverse), label = "k")
    LaunchedEffect(f.key, f.t) { delay(9000); if (Hub.flash.value === f) Hub.flash.value = null }
    val bg = lerp(a, b, k)
    val fg = if (bg.red + bg.green + bg.blue > 2.1f) Color(0xFF0A1020) else Color.White
    Box(Modifier.fillMaxSize().background(bg).clickable { Hub.flash.value = null }, contentAlignment = Alignment.Center) {
        Column(Modifier.padding(28.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Text(headline(f), color = fg, fontSize = 30.sp, fontWeight = FontWeight.Black, textAlign = TextAlign.Center, lineHeight = 34.sp)
            Spacer(Modifier.height(14.dp))
            Text(f.title, color = fg, fontSize = 17.sp, fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center)
            f.assessment?.let { Text("Most likely: ${it.mostLikely}", color = fg.copy(alpha = 0.9f), fontSize = 15.sp, textAlign = TextAlign.Center,
                modifier = Modifier.padding(top = 6.dp)) }
            Text(f.detail.substringBefore(" [CO-TRAVEL"), color = fg.copy(alpha = 0.85f), fontSize = 13.sp, textAlign = TextAlign.Center,
                modifier = Modifier.padding(top = 10.dp), maxLines = 4)
            Spacer(Modifier.height(26.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                Box(
                    modifier = Modifier
                        .defaultMinSize(minHeight = 48.dp)
                        .background(Color.White, RoundedCornerShape(24.dp))
                        .clickable {
                            Hub.trackFinding(f)
                            Hub.flash.value = null; onTrack()
                        }
                        .padding(horizontal = 22.dp, vertical = 12.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text("TRACK IT", color = Color.Black, fontWeight = FontWeight.Bold)
                }
                Box(
                    modifier = Modifier
                        .defaultMinSize(minHeight = 48.dp)
                        .background(Color(0x66000000), RoundedCornerShape(24.dp))
                        .clickable { Hub.flash.value = null }
                        .padding(horizontal = 22.dp, vertical = 12.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text("DISMISS", color = Color.White, fontWeight = FontWeight.Bold)
                }
            }
        }
    }
}
