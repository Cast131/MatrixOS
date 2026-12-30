package com.matrixos.note60.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

val ObsidianBg = Color(0xFF090B0E)
val SurfaceCard = Color(0xFF12161D)
val SurfaceElevated = Color(0xFF1A2029)
val BorderSubtle = Color(0xFF262F3D)
val LedCyan = Color(0xFF38BDF8)
val LedAmber = Color(0xFFFFB020)
val LedSuccess = Color(0xFF22C55E)
val LedError = Color(0xFFEF4444)
val TextPrimary = Color(0xFFF1F5F9)
val TextSecondary = Color(0xFF94A3B8)

private val MatrixDarkScheme = darkColorScheme(
    primary = LedCyan,
    onPrimary = Color(0xFF04131D),
    primaryContainer = Color(0xFF0F2B3D),
    onPrimaryContainer = Color(0xFFBAE6FD),
    secondary = LedAmber,
    onSecondary = Color(0xFF1F1300),
    background = ObsidianBg,
    onBackground = TextPrimary,
    surface = SurfaceCard,
    onSurface = TextPrimary,
    surfaceVariant = SurfaceElevated,
    onSurfaceVariant = TextSecondary,
    outline = BorderSubtle,
    error = LedError
)

@Composable
fun MatrixOSTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = MatrixDarkScheme,
        content = content
    )
}
