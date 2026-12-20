package com.reneclaus.x3dled.app.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

private val DarkColors =
    darkColorScheme(
        primary = Color(0xFF4ADE80),
        onPrimary = Color(0xFF003919),
        primaryContainer = Color(0xFF005226),
        onPrimaryContainer = Color(0xFFA7F3D0),
        secondary = Color(0xFFFBBF24),
        onSecondary = Color(0xFF3F2E00),
        tertiary = Color(0xFF38BDF8),
        background = Color(0xFF0B1118),
        surface = Color(0xFF111822),
        surfaceVariant = Color(0xFF1B2634),
        onBackground = Color(0xFFE5EDF5),
        onSurface = Color(0xFFE5EDF5),
        onSurfaceVariant = Color(0xFFA2B1C2),
        error = Color(0xFFF87171)
    )

@Composable
fun X3dLedTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = DarkColors,
        content = content
    )
}
