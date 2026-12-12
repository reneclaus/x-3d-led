package com.x3dled.app.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.GridOn
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Remove
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Fill
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.dp
import com.x3dled.core.model.LedCloud
import com.x3dled.core.model.LedPoint
import com.x3dled.core.model.LedStatus
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.sin

enum class TreePreviewColorMode {
    CONFIDENCE_STATUS,
    LIVE_RGB
}

private data class ProjectedLed(
    val xPx: Float,
    val yPx: Float,
    val depth: Double,
    val radiusPx: Float,
    val color: Color,
    /** The animation's colour and level (brightest channel, 0–1) of a lit LED; null when unlit. */
    val light: Color? = null,
    val level: Float = 0f
)

/**
 * Interactive depth-sorted 3D point cloud viewer built on Compose [Canvas].
 * Supports touch drag-to-orbit (`azimuth`, `elevation`), zoom controls, a toggleable reference
 * floor (square + grid at z = 0), high-contrast status colors,
 * and live per-LED RGB animation colors. With [interactive] false it ignores touch (a plain display).
 */
@Composable
fun Tree3DPreviewCanvas(
    cloud: LedCloud,
    modifier: Modifier = Modifier,
    colorMode: TreePreviewColorMode = TreePreviewColorMode.CONFIDENCE_STATUS,
    liveRgbBytes: ByteArray? = null,
    showControls: Boolean = true,
    interactive: Boolean = true,
    diorama: Boolean = false,
    /** Overrides the status colour of a LED in [TreePreviewColorMode.CONFIDENCE_STATUS]. */
    ledColor: ((LedPoint) -> Color)? = null
) {
    var azimuthRad by remember {
        mutableFloatStateOf(if (diorama) TreeDiorama.AZIMUTH.toFloat() else 0.55f)
    }
    var elevationRad by remember { mutableFloatStateOf(if (diorama) TreeDiorama.ELEVATION.toFloat() else 0.28f) }
    var zoom by remember { mutableFloatStateOf(1.0f) }
    var showRoom by remember { mutableStateOf(true) }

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
            val camDist = (if (scene != null) TreeDiorama.CAMERA_DISTANCE else 3.2) / zoom.toDouble().coerceIn(0.4, 2.8)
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

            // 1. Draw floor and wall reference framing behind the LEDs
            if (scene != null) {
                scene.drawBackdrop(this, projector)
                scene.drawPresents(this, projector, behind = true, axisDepth = axisDepth)
                scene.drawTrunk(this, projector)
                scene.drawCone(this, projector, front = false)
            } else if (showRoom) {
                val projectedVerts = FLOOR_CORNERS.mapNotNull { (x, y) -> projectPoint(x, y, 0.0) }
                if (projectedVerts.size == FLOOR_CORNERS.size) {
                    val path =
                        Path().apply {
                            moveTo(projectedVerts[0].first, projectedVerts[0].second)
                            for (k in 1 until projectedVerts.size) {
                                lineTo(projectedVerts[k].first, projectedVerts[k].second)
                            }
                            close()
                        }
                    drawPath(
                        path = path,
                        color = Color(0xFF1E293B).copy(alpha = 0.45f),
                        style = Fill
                    )
                    drawPath(
                        path = path,
                        color = Color(0xFF64748B).copy(alpha = 0.55f),
                        style = Stroke(width = 1.6f)
                    )
                }

                // Subtle reference floor grid lines at z = 0
                val gridExtent = 1.0
                val gridStep = 0.5
                var g = -gridExtent
                while (g <= gridExtent + 1e-6) {
                    val a1 = projectPoint(g, -gridExtent, 0.0)
                    val a2 = projectPoint(g, gridExtent, 0.0)
                    if (a1 != null && a2 != null) {
                        drawLine(
                            color = Color(0xFF475569).copy(alpha = 0.32f),
                            start = Offset(a1.first, a1.second),
                            end = Offset(a2.first, a2.second),
                            strokeWidth = 1f
                        )
                    }
                    val b1 = projectPoint(-gridExtent, g, 0.0)
                    val b2 = projectPoint(gridExtent, g, 0.0)
                    if (b1 != null && b2 != null) {
                        drawLine(
                            color = Color(0xFF475569).copy(alpha = 0.32f),
                            start = Offset(b1.first, b1.second),
                            end = Offset(b2.first, b2.second),
                            strokeWidth = 1f
                        )
                    }
                    g += gridStep
                }
            }

            // 2. Project and depth-sort LEDs
            val projected = ArrayList<ProjectedLed>(leds.size)
            for (led in leds) {
                if (led.status == LedStatus.UNSEEN) continue
                val p = projectPoint(led.x, led.y, led.z + (scene?.lift ?: 0.0)) ?: continue
                val zCam = p.third
                val baseRadius =
                    when (colorMode) {
                        TreePreviewColorMode.LIVE_RGB ->
                            if (scene != null) {
                                (20f / zCam.toFloat()).coerceIn(2.4f, 9f)
                            } else {
                                (7.5f / zCam.toFloat()).coerceIn(2.5f, 9f)
                            }
                        TreePreviewColorMode.CONFIDENCE_STATUS ->
                            (6.5f / zCam.toFloat()).coerceIn(2.2f, 8f)
                    }

                var light: Color? = null
                var level = 0f
                val dotColor =
                    when (colorMode) {
                        TreePreviewColorMode.CONFIDENCE_STATUS ->
                            if (ledColor != null) {
                                ledColor(led)
                            } else {
                                when (led.status) {
                                    LedStatus.MEASURED -> Color(0xFF22C55E)
                                    LedStatus.INTERPOLATED -> Color(0xFFE879F9)
                                    LedStatus.UNSEEN -> Color(0xFFEF4444)
                                }
                            }
                        TreePreviewColorMode.LIVE_RGB -> {
                            val rgbOffset = led.index * 3
                            if (liveRgbBytes != null && rgbOffset + 2 < liveRgbBytes.size) {
                                val r = liveRgbBytes[rgbOffset].toInt() and 0xFF
                                val g = liveRgbBytes[rgbOffset + 1].toInt() and 0xFF
                                val b = liveRgbBytes[rgbOffset + 2].toInt() and 0xFF
                                val m = maxOf(r, g, b)
                                if (m > 8) {
                                    light = Color(r, g, b)
                                    level = m / 255f
                                }
                                // Unlit LEDs show as dim bulbs rather than holes; light adds
                                // on top, so even a faint colour still shows.
                                if (scene != null) {
                                    Color(46 + r * 209 / 255, 56 + g * 199 / 255, 70 + b * 185 / 255)
                                } else {
                                    Color(r, g, b)
                                }
                            } else {
                                Color(0xFF334155)
                            }
                        }
                    }

                projected.add(ProjectedLed(p.first, p.second, zCam, baseRadius, dotColor, light, level))
            }

            // Back-to-front painter's sort
            projected.sortByDescending { it.depth }
            for (dot in projected) {
                if (colorMode == TreePreviewColorMode.LIVE_RGB) {
                    val luma = dot.color.red + dot.color.green + dot.color.blue
                    if (luma > 0.15f) {
                        drawCircle(
                            color = dot.color.copy(alpha = 0.28f),
                            radius = dot.radiusPx * 2.1f,
                            center = Offset(dot.xPx, dot.yPx)
                        )
                    }
                }
                drawCircle(
                    color = dot.color,
                    radius = dot.radiusPx,
                    center = Offset(dot.xPx, dot.yPx)
                )
            }

            if (scene != null) {
                scene.drawCone(this, projector, front = true)
                // Lit LEDs shine through the foliage: their glow and a bright core go over the cone.
                if (colorMode == TreePreviewColorMode.LIVE_RGB) {
                    for (dot in projected) {
                        val c = dot.light ?: continue
                        val center = Offset(dot.xPx, dot.yPx)
                        drawCircle(c.copy(alpha = 0.3f * dot.level), dot.radiusPx * 2.6f, center)
                        drawCircle(c.copy(alpha = 0.5f + 0.5f * dot.level), dot.radiusPx * 0.7f, center)
                    }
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

        if (showControls) {
            Row(
                modifier =
                Modifier
                    .align(Alignment.BottomEnd)
                    .padding(8.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                FilledTonalIconButton(
                    onClick = { showRoom = !showRoom },
                    colors =
                    if (showRoom) {
                        IconButtonDefaults.filledTonalIconButtonColors()
                    } else {
                        IconButtonDefaults.filledTonalIconButtonColors(
                            containerColor = Color.Black.copy(alpha = 0.5f)
                        )
                    },
                    modifier = Modifier.size(34.dp)
                ) {
                    Icon(Icons.Filled.GridOn, contentDescription = "Toggle floor and walls")
                }
                FilledTonalIconButton(
                    onClick = { zoom = (zoom * 1.2f).coerceAtMost(2.5f) },
                    modifier = Modifier.size(34.dp)
                ) {
                    Icon(Icons.Filled.Add, contentDescription = "Zoom in")
                }
                FilledTonalIconButton(
                    onClick = { zoom = (zoom / 1.2f).coerceAtLeast(0.45f) },
                    modifier = Modifier.size(34.dp)
                ) {
                    Icon(Icons.Filled.Remove, contentDescription = "Zoom out")
                }
                FilledTonalIconButton(
                    onClick = {
                        azimuthRad = 0.55f
                        elevationRad = 0.28f
                        zoom = 1.0f
                    },
                    modifier = Modifier.size(34.dp)
                ) {
                    Icon(Icons.Filled.Refresh, contentDescription = "Reset view")
                }
            }
        }
    }
}

/** 2 m x 2 m reference floor square at z = 0 under the tree. */
private val FLOOR_CORNERS = listOf(-1.0 to -1.0, 1.0 to -1.0, 1.0 to 1.0, -1.0 to 1.0)
