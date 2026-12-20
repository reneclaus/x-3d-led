package com.reneclaus.x3dled.app.ui.play

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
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
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/** What the tree locator says. */
enum class LocatorState {
    /** No WLED controller is connected, so the animation cannot play and nothing is tracked. */
    WAITING,

    /** Connected but not playing: the tracker is not running yet. */
    READY,

    /** Playing, and the tracker has no recent fix. */
    SEARCHING,

    /** The tracker has had a fix in the last couple of seconds. */
    LOCATED
}

/**
 * Shows that an animation follows the phone with the camera, and whether the phone tracker knows
 * where the tree is: a glowing pill with a camera, gray "Waiting to connect..." until a controller
 * is connected, gray "Tracking starts on Play" until the animation plays (the tracker only runs
 * then), amber "Searching... Point phone at tree" with a pulsing dot until the tracker has a fix,
 * then green "Tree Located".
 *
 * With [onRecordToggle], a long press on the status light calls it (debug builds use it to start
 * and stop recording what the tracker sees). The light turns red while [recording] is on and
 * breathes while frames are actually being [captured]. Only the light takes the long press, and it
 * does not consume anything until the press fires, so a swipe up that starts on it still opens the
 * parameters; the pill around it lets every touch through to the strip below.
 *
 * The glow is drawn inside the badge's own bounds (an outer margin of [GLOW_MARGIN]): a fade
 * renders the badge into a layer the size of its bounds, which would cut off a glow drawn outside.
 */
@Composable
fun TreeLocatorBadge(
    state: LocatorState,
    modifier: Modifier = Modifier,
    recording: Boolean = false,
    captured: Boolean = false,
    onRecordToggle: (() -> Unit)? = null
) {
    val target =
        when (state) {
            LocatorState.WAITING, LocatorState.READY -> MaterialTheme.colorScheme.onSurfaceVariant
            LocatorState.SEARCHING -> MaterialTheme.colorScheme.secondary
            LocatorState.LOCATED -> MaterialTheme.colorScheme.primary
        }
    val accent by animateColorAsState(target, tween(300), label = "locator color")
    val text =
        when (state) {
            LocatorState.WAITING -> WAITING
            LocatorState.READY -> READY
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
        StatusDot(
            color = if (recording) RECORDING_RED else accent,
            pulse = if (recording) captured else state == LocatorState.SEARCHING,
            onLongPress = onRecordToggle,
            recording = recording
        )
    }
}

/**
 * The status light at the pill's end, with a halo; it breathes while [pulse]. With [onLongPress]
 * it takes a long press (with a haptic tick), also offered to accessibility services.
 */
@Composable
private fun StatusDot(color: Color, pulse: Boolean, onLongPress: (() -> Unit)?, recording: Boolean) {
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
    val haptics = LocalHapticFeedback.current
    // The caller's lambda changes with every status update; the gesture must not restart for it.
    val currentOnLongPress by rememberUpdatedState(onLongPress)
    val press =
        if (onLongPress == null) {
            Modifier
        } else {
            Modifier
                .testTag("tree_locator_dot")
                .semantics {
                    stateDescription = if (recording) "recording" else "not recording"
                    onLongClick(if (recording) "Stop recording" else "Record") {
                        onLongPress()
                        true
                    }
                }
                .pointerInput(Unit) {
                    detectLongPressOnly {
                        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                        currentOnLongPress?.invoke()
                    }
                }
        }
    Box(
        contentAlignment = Alignment.Center,
        modifier =
        Modifier
            .then(press)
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

/**
 * Calls [onLongPress] when a finger rests here for the long-press time without moving past the
 * touch slop. Until then it consumes nothing, so ancestors (the swipe up to the parameters) see
 * the gesture as usual; once it fires it consumes the rest of the gesture, so the hold does not
 * also end as a swipe.
 */
private suspend fun androidx.compose.ui.input.pointer.PointerInputScope.detectLongPressOnly(onLongPress: () -> Unit) {
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false)
        val endedEarly =
            withTimeoutOrNull(viewConfiguration.longPressTimeoutMillis) {
                while (true) {
                    val change = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: break
                    if (!change.pressed || change.isConsumed) break
                    if ((change.position - down.position).getDistance() > viewConfiguration.touchSlop) break
                }
            }
        if (endedEarly != null) return@awaitEachGesture
        onLongPress()
        do {
            val event = awaitPointerEvent()
            event.changes.forEach { it.consume() }
        } while (event.changes.any { it.pressed })
    }
}

private val RECORDING_RED = Color(0xFFEF4444)
private const val WAITING = "Waiting to connect..."
private const val READY = "Tracking starts on Play"
private const val LOCATED = "Tree Located"
private const val SEARCHING = "Searching... Point phone at tree"
private const val GLOW_RINGS = 4

/** Room around the pill for its glow: the widest ring and half its stroke. */
val GLOW_MARGIN = (GLOW_RINGS * 2 + 1).dp
