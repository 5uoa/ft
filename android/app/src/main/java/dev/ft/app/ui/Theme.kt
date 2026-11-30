package dev.ft.app.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

val Bg = Color(0xFFF5F6FA)
val CardBg = Color.White
val Border = Color(0xFFE3E6EE)
val Primary = Color(0xFF5070DD)
val PrimarySoft = Color(0xFFEAEFFB)
val Ink = Color(0xFF2B2F38)
val Muted = Color(0xFF8A909E)
val OkColor = Color(0xFF3FBE95)
val Warn = Color(0xFFFF994D)
val Danger = Color(0xFFFB628B)
val Accent = Color(0xFF0CA8DF)

private val colors = lightColorScheme(
    primary = Primary,
    onPrimary = Color.White,
    primaryContainer = PrimarySoft,
    onPrimaryContainer = Primary,
    background = Bg,
    onBackground = Ink,
    surface = CardBg,
    onSurface = Ink,
    surfaceVariant = Bg,
    onSurfaceVariant = Muted,
    outline = Border,
    error = Danger,
)

private val typography = Typography(
    titleMedium = TextStyle(fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = Ink),
    bodyLarge = TextStyle(fontSize = 14.sp, color = Ink),
    bodyMedium = TextStyle(fontSize = 13.sp, color = Ink),
    bodySmall = TextStyle(fontSize = 11.5.sp, color = Muted),
    labelLarge = TextStyle(fontSize = 13.sp, fontWeight = FontWeight.Medium),
)

@Composable
fun FtTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = colors, typography = typography, content = content)
}
