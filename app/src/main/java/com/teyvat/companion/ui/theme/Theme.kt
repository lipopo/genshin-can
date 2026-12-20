package com.teyvat.companion.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

val CelestialGold = Color(0xFFD4A74A)
val CelestialGoldLight = Color(0xFFF4D078)
val CelestialNavy = Color(0xFF1B2A4A)
val CelestialSlate = Color(0xFF243456)
val FiveStarGold = Color(0xFFD99A26)
val FourStarPurple = Color(0xFF8B5CF6)
val ThreeStarBlue = Color(0xFF3B82F6)
val LuckyGreen = Color(0xFF16A34A)
val UnluckyRed = Color(0xFFDC2626)

private val DarkColors = darkColorScheme(
    primary = CelestialGoldLight,
    onPrimary = Color(0xFF2B1F00),
    primaryContainer = Color(0xFF4A380E),
    onPrimaryContainer = Color(0xFFFFE7AE),
    secondary = Color(0xFF93C5FD),
    onSecondary = Color(0xFF0A2444),
    secondaryContainer = Color(0xFF1E3A5F),
    onSecondaryContainer = Color(0xFFD6E6FF),
    background = Color(0xFF0F172A),
    onBackground = Color(0xFFE2E8F0),
    surface = Color(0xFF111C33),
    onSurface = Color(0xFFE2E8F0),
    surfaceVariant = Color(0xFF1E293B),
    onSurfaceVariant = Color(0xFF94A3B8),
    outline = Color(0xFF334155)
)

private val LightColors = lightColorScheme(
    primary = Color(0xFF9E7119),
    onPrimary = Color.White,
    primaryContainer = Color(0xFFFFE7AE),
    onPrimaryContainer = Color(0xFF382700),
    secondary = Color(0xFF2D558B),
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFD6E6FF),
    onSecondaryContainer = Color(0xFF0B2545),
    background = Color(0xFFF6F7FB),
    onBackground = Color(0xFF141B2D),
    surface = Color.White,
    onSurface = Color(0xFF141B2D),
    surfaceVariant = Color(0xFFEBEEF5),
    onSurfaceVariant = Color(0xFF526077),
    outline = Color(0xFFCBD5E1)
)

@Composable
fun TeyvatTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit
) {
    MaterialTheme(
        colorScheme = if (darkTheme) DarkColors else LightColors,
        content = content
    )
}

fun elementColor(element: String): Color = when (element) {
    "火" -> Color(0xFFEF6C45)
    "水" -> Color(0xFF3B9BF5)
    "雷" -> Color(0xFF9B6EF3)
    "冰" -> Color(0xFF5CC8DC)
    "风" -> Color(0xFF3FC19B)
    "岩" -> Color(0xFFD6A93C)
    "草" -> Color(0xFF72C040)
    else -> CelestialGold
}

fun gradeColor(grade: String): Color = when (grade) {
    "ACE" -> Color(0xFFDC2626)
    "SS" -> Color(0xFFD97706)
    "S" -> Color(0xFF9333EA)
    "A" -> Color(0xFF2563EB)
    "B" -> Color(0xFF16A34A)
    else -> Color(0xFF64748B)
}
