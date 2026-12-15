package com.x3dled.app.ui.play

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.PhotoCamera
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/** What the tree locator says. */
enum class LocatorState {
    /** No WLED controller is connected, so the animation cannot play and nothing is tracked. */
    WAITING,

    /** Connected, but the tracker has no recent fix (or the animation is not playing yet). */
    SEARCHING,

    /** The tracker has had a fix in the last couple of seconds. */
    LOCATED
}

/**
 * Shows that an animation follows the phone with the camera, and whether the phone tracker knows
 * where the tree is: a glowing pill with a camera, gray "Waiting to connect..." until a controller
 * is connected, amber "Searching... Point phone at tree" until the tracker has a fix, then green
 * "Tree Located". The amber dot pulses while the tracker is actually [searching] (the animation is
 * playing); before Play it stays still.
 *
 * The glow is drawn inside the badge's own bounds (an outer margin of [GLOW_MARGIN]): a fade
 * renders the badge into a layer the size of its bounds, which would cut off a glow drawn outside.
 */
@Composable
fun TreeLocatorBadge(state: LocatorState, searching: Boolean, modifier: Modifier = Modifier) {
    val target =
        when (state) {
            LocatorState.WAITING -> MaterialTheme.colorScheme.onSurfaceVariant
            LocatorState.SEARCHING -> MaterialTheme.colorScheme.secondary
            LocatorState.LOCATED -> MaterialTheme.colorScheme.primary
        }
    val accent by animateColorAsState(target, tween(300), label = "locator color")
    val text =
        when (state) {
            LocatorState.WAITING -> WAITING
            LocatorState.SEARCHING -> SEARCHING
            LocatorState.LOCATED -> LOCATED
        }
    val shape = RoundedCornerShape(50)
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        modifier =
        modifier
            .semantics {
                contentDescription = text
                stateDescription = state.name.lowercase()
            }
            .testTag("tree_locator")
            .padding(GLOW_MARGIN)
            .drawBehind {
                // A soft glow: a few widening outlines, fading out.
                val r = size.height / 2
                for (i in 1..GLOW_RINGS) {
                    val grow = i * 2.dp.toPx()
                    drawRoundRect(
                        color = accent.copy(alpha = 0.16f / i),
                        topLeft = Offset(-grow, -grow),
                        size = Size(size.width + 2 * grow, size.height + 2 * grow),
                        cornerRadius = CornerRadius(r + grow),
                        style = Stroke(width = 2.dp.toPx())
                    )
                }
            }
            .background(Color(0xE60B1118), shape)
            .background(accent.copy(alpha = 0.10f), shape)
            .border(1.5.dp, accent.copy(alpha = 0.85f), shape)
            .padding(start = 14.dp, end = 12.dp, top = 8.dp, bottom = 8.dp)
    ) {
        Icon(
            Icons.Outlined.PhotoCamera,
            contentDescription = null,
            tint = accent,
            modifier = Modifier.size(20.dp)
        )
        Text(
            text = text,
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.Medium,
            color = Color.White.copy(alpha = 0.92f),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
        StatusDot(accent, pulse = searching && state == LocatorState.SEARCHING)
    }
}

/** The status light at the pill's end, with a halo; it breathes while [pulse]. */
@Composable
private fun StatusDot(color: Color, pulse: Boolean) {
    val glow =
        if (pulse) {
            val t = rememberInfiniteTransition(label = "locator pulse")
            val v by t.animateFloat(
                initialValue = 0.35f,
                targetValue = 1f,
                animationSpec = infiniteRepeatable(tween(700), RepeatMode.Reverse),
                label = "locator glow"
            )
            v
        } else {
            1f
        }
    Box(
        contentAlignment = Alignment.Center,
        modifier =
        Modifier
            .size(18.dp)
            .drawBehind {
                drawCircle(
                    Brush.radialGradient(
                        listOf(color.copy(alpha = 0.55f * glow), Color.Transparent),
                        radius = size.minDimension / 2
                    )
                )
            }
    ) {
        Box(Modifier.size(10.dp).background(color.copy(alpha = 0.6f + 0.4f * glow), CircleShape))
    }
}

private const val WAITING = "Waiting to connect..."
private const val LOCATED = "Tree Located"
private const val SEARCHING = "Searching... Point phone at tree"
private const val GLOW_RINGS = 4

/** Room around the pill for its glow: the widest ring and half its stroke. */
val GLOW_MARGIN = (GLOW_RINGS * 2 + 1).dp
