package com.hunt.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.hunt.core.detect.Tier

object C {
    val bg = Color(0xFF080D12)
    val panel = Color(0xFF0E161D)
    val raised = Color(0xFF141E27)
    val line = Color(0xFF25333E)
    val text = Color(0xFFE7EEF2)
    val muted = Color(0xFF8FA0AB)
    val cyan = Color(0xFF55E0C3)
    val red = Color(0xFFFF6577)
    val amber = Color(0xFFFFC66D)
    val green = Color(0xFF63E6A5)
    val blue = Color(0xFF72BDFF)
    val violet = Color(0xFFC084FC)

    fun tier(t: Tier) = when (t) { Tier.LOUD -> red; Tier.NOTIFY -> amber; Tier.QUIET -> blue }
    fun likelihood(l: String) = when (l) {
        "confirmed", "very likely" -> red; "likely" -> amber; "possible" -> blue; else -> muted
    }
}

val Mono = FontFamily.Monospace

@Composable
fun HuntTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = darkColorScheme(
            primary = C.cyan, onPrimary = C.bg, secondary = C.violet, background = C.bg, surface = C.panel,
            onBackground = C.text, onSurface = C.text, error = C.red, outline = C.line,
        ),
        content = content,
    )
}

@Composable
fun Card(modifier: Modifier = Modifier, accent: Color? = null, content: @Composable ColumnScope.() -> Unit) {
    Box(
        modifier
            .fillMaxWidth()
            .background(Brush.verticalGradient(listOf(Color(0xFF121C25), C.panel)), RoundedCornerShape(14.dp))
            .border(1.dp, accent?.copy(alpha = 0.55f) ?: C.line, RoundedCornerShape(14.dp))
    ) { Column(Modifier.padding(14.dp), content = content) }
}

@Composable
fun SectionTitle(text: String, modifier: Modifier = Modifier) {
    Text(text.uppercase(), modifier, color = Color(0xFFB5C3CB), style = TextStyle(fontSize = 11.sp, fontWeight = FontWeight.SemiBold, letterSpacing = 1.6.sp))
}

@Composable
fun Chip(text: String, color: Color, modifier: Modifier = Modifier) {
    Text(
        text, modifier
            .background(color.copy(alpha = 0.16f), RoundedCornerShape(6.dp))
            .padding(horizontal = 7.dp, vertical = 2.dp),
        color = color, fontSize = 10.5.sp, fontWeight = FontWeight.SemiBold, letterSpacing = 0.6.sp,
        maxLines = 1, softWrap = false,
    )
}
