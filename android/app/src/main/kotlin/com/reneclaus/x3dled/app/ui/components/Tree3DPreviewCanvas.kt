package com.reneclaus.x3dled.app.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.dp
import com.reneclaus.x3dled.core.model.LedCloud
import com.reneclaus.x3dled.core.model.LedStatus
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.sin

/** An unlit bulb in the diorama: a faint glint added to whatever is behind it. */
private val BULB = Color(0xFF262B33)

private data class ProjectedLed(
    val xPx: Float,
    val yPx: Float,
    val depth: Double,
    val radiusPx: Float,
    val color: Color,
    /** A lit LED's hue at full brightness and its level (brightest channel, 0–1); null when unlit. */
    val light: Color? = null,
    val level: Float = 0f
)

/**
 * The Play page's tree: a depth-sorted 3D view of the LEDs in the animation's live colors
 * ([liveRgbBytes]), optionally inside the [TreeDiorama] scene. Drag to orbit when [interactive].
 * The tree map on the Trees and scan result pages is [TreeMapView].
 */
@Composable
fun Tree3DPreviewCanvas(
    cloud: LedCloud,
    modifier: Modifier = Modifier,
    liveRgbBytes: ByteArray? = null,
    interactive: Boolean = true,
    diorama: Boolean = false
) {
    var azimuthRad by remember {
        mutableFloatStateOf(if (diorama) TreeDiorama.AZIMUTH.toFloat() else 0.55f)
    }
    var elevationRad by remember { mutableFloatStateOf(if (diorama) TreeDiorama.ELEVATION.toFloat() else 0.28f) }

    val zMid =
        remember(cloud, diorama) {
            val active = cloud.leds.filter { it.status != LedStatus.UNSEEN }
            (if (active.isEmpty()) 0.85 else active.map { it.z }.average()) + (if (diorama) TreeDiorama.LIFT else 0.0)
        }

    val scene =
        remember(cloud, diorama) {
            if (!diorama) {
                null
            } else {
                val active = cloud.leds.filter { it.status != LedStatus.UNSEEN }
                TreeDiorama(
                    treeRadius = active.maxOfOrNull { hypot(it.x, it.y) } ?: 0.6,
                    treeBottom = active.minOfOrNull { it.z } ?: 0.0,
                    treeTop = active.maxOfOrNull { it.z } ?: 1.8
                )
            }
        }

    Box(
        modifier =
        modifier
            .clip(RoundedCornerShape(16.dp))
            .background(if (diorama) Color(0xFF0D121C) else Color(0xFF0B1018))
            .then(
                if (interactive) {
                    Modifier.pointerInput(Unit) {
                        detectDragGestures { change, dragAmount ->
                            change.consume()
                            azimuthRad -= dragAmount.x * 0.008f
                            elevationRad =
                                (elevationRad + dragAmount.y * 0.006f).coerceIn(-1.2f, 1.3f)
                        }
                    }
                } else {
                    Modifier
                }
            )
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val leds = cloud.leds
            if (leds.isEmpty()) return@Canvas

            val cosAz = cos(azimuthRad.toDouble())
            val sinAz = sin(azimuthRad.toDouble())
            val cosEl = cos(elevationRad.toDouble())
            val sinEl = sin(elevationRad.toDouble())
            val camDist = (if (scene != null) TreeDiorama.CAMERA_DISTANCE else 3.2)
            val focalPx = min(size.width, size.height) * (if (scene != null) 2.0f else 1.18f)
            val cx = size.width * 0.5f
            val cy = size.height * (if (scene != null) 0.5f else 0.52f)
            val projector =
                Projector(
                    cx,
                    cy,
                    focalPx,
                    azimuthRad.toDouble(),
                    elevationRad.toDouble(),
                    camDist,
                    zMid
                )
            val axisDepth = scene?.axisDepth(projector) ?: 0f

            fun projectPoint(wx: Double, wy: Double, wz: Double): Triple<Float, Float, Double>? {
                val z = wz - zMid
                val x1 = wx * cosAz - wy * sinAz
                val y1 = wx * sinAz + wy * cosAz
                val yCam = -(z * cosEl - y1 * sinEl)
                val zCam = z * sinEl + y1 * cosEl + camDist
                if (zCam <= 0.25) return null
                val u = cx + (x1 / zCam).toFloat() * focalPx
                val v = cy + (yCam / zCam).toFloat() * focalPx
                return Triple(u, v, zCam)
            }

            // 1. The diorama's room, presents, trunk and the back of the cone behind the LEDs
            if (scene != null) {
                scene.drawBackdrop(this, projector)
                scene.drawPresents(this, projector, behind = true, axisDepth = axisDepth)
                scene.drawTrunk(this, projector)
                scene.drawCone(this, projector, front = false)
            }

            // 2. Project and depth-sort LEDs
            val projected = ArrayList<ProjectedLed>(leds.size)
            for (led in leds) {
                if (led.status == LedStatus.UNSEEN) continue
                val p = projectPoint(led.x, led.y, led.z + (scene?.lift ?: 0.0)) ?: continue
                val zCam = p.third
                val baseRadius =
                    if (scene != null) {
                        (20f / zCam.toFloat()).coerceIn(2.4f, 9f)
                    } else {
                        (7.5f / zCam.toFloat()).coerceIn(2.5f, 9f)
                    }

                var light: Color? = null
                var level = 0f
                val rgbOffset = led.index * 3
                val dotColor =
                    if (liveRgbBytes != null && rgbOffset + 2 < liveRgbBytes.size) {
                        val r = liveRgbBytes[rgbOffset].toInt() and 0xFF
                        val g = liveRgbBytes[rgbOffset + 1].toInt() and 0xFF
                        val b = liveRgbBytes[rgbOffset + 2].toInt() and 0xFF
                        val m = maxOf(r, g, b)
                        if (m > 8) {
                            // The hue at full brightness; [level] says how bright it is.
                            light = Color(r * 255 / m, g * 255 / m, b * 255 / m)
                            level = m / 255f
                        }
                        if (scene != null) BULB else Color(r, g, b)
                    } else {
                        Color(0xFF334155)
                    }

                projected.add(ProjectedLed(p.first, p.second, zCam, baseRadius, dotColor, light, level))
            }

            if (scene != null) {
                // Bulbs and their light only ever add to what is behind them, so a dim or unlit
                // LED never shows as a dark spot on the cone, the walls or the presents.
                for (dot in projected) {
                    drawCircle(dot.color, dot.radiusPx * 0.8f, Offset(dot.xPx, dot.yPx), blendMode = BlendMode.Plus)
                }
            } else {
                // Back-to-front painter's sort
                projected.sortByDescending { it.depth }
                for (dot in projected) {
                    val luma = dot.color.red + dot.color.green + dot.color.blue
                    if (luma > 0.15f) {
                        drawCircle(
                            color = dot.color.copy(alpha = 0.28f),
                            radius = dot.radiusPx * 2.1f,
                            center = Offset(dot.xPx, dot.yPx)
                        )
                    }
                    drawCircle(
                        color = dot.color,
                        radius = dot.radiusPx,
                        center = Offset(dot.xPx, dot.yPx)
                    )
                }
            }

            if (scene != null) {
                scene.drawCone(this, projector, front = true)
                // Lit LEDs shine through the foliage: their glow and a bright core go over the cone.
                // Added, not painted over: a faint LED adds a faint tint instead of a dark spot.
                for (dot in projected) {
                    val c = dot.light ?: continue
                    val center = Offset(dot.xPx, dot.yPx)
                    drawCircle(c.copy(alpha = 0.3f * dot.level), dot.radiusPx * 2.6f, center, blendMode = BlendMode.Plus)
                    drawCircle(c.copy(alpha = dot.level), dot.radiusPx * 0.7f, center, blendMode = BlendMode.Plus)
                }
                scene.drawStar(this, projector)
                scene.drawPresents(this, projector, behind = false, axisDepth = axisDepth)
            }
        }

        if (cloud.leds.isEmpty()) {
            Text(
                text = "No LEDs loaded",
                color = Color.White.copy(alpha = 0.7f),
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.align(Alignment.Center)
            )
        }
    }
}
