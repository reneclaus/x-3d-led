package com.x3dled.app.ui.components

import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Box
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Park
import androidx.compose.material.icons.filled.Wifi
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp

/** Green while a WLED controller is connected. */
val ConnectedGreen = Color(0xFF4CD964)

/** Gray while nothing is connected. */
val DisconnectedGray = Color(0xFF8A8F98)

/** The connection button in the top-right corner: green when connected, gray when not. */
@Composable
fun ConnectButton(connected: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier) {
    IconButton(onClick = onClick, modifier = modifier.testTag("connect_button")) {
        Icon(
            Icons.Filled.Wifi,
            contentDescription = if (connected) "Connected. Connection settings" else "Not connected. Connect",
            tint = if (connected) ConnectedGreen else DisconnectedGray
        )
    }
}

/** Opens the Trees page. While [glowing] (no tree is selected yet), the icon pulses red. */
@Composable
fun TreesButton(onClick: () -> Unit, modifier: Modifier = Modifier, glowing: Boolean = false) {
    val pulse by rememberInfiniteTransition(label = "trees_glow").animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(animation = tween(durationMillis = 900), repeatMode = RepeatMode.Reverse),
        label = "trees_glow_pulse"
    )
    Box(
        contentAlignment = Alignment.Center,
        modifier = modifier.drawBehind {
            if (glowing) {
                val radius = GlowRadius.toPx()
                drawCircle(
                    brush = Brush.radialGradient(
                        colors = listOf(GlowRed.copy(alpha = 0.55f * pulse), GlowRed.copy(alpha = 0f)),
                        center = center,
                        radius = radius
                    ),
                    radius = radius,
                    center = center
                )
            }
        }
    ) {
        IconButton(onClick = onClick, modifier = Modifier.testTag("trees_button")) {
            Icon(
                Icons.Filled.Park,
                contentDescription = "Trees",
                tint =
                if (glowing) lerp(GlowRed.copy(alpha = 0.6f), GlowRed, pulse) else MaterialTheme.colorScheme.onSurface
            )
        }
    }
}

private val GlowRed = Color(0xFFEF4444)
private val GlowRadius = 30.dp
