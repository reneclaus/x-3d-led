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
import com.x3dled.core.model.LedStatus
import com.x3dled.core.model.RoomPlane
import com.x3dled.core.model.SurfaceKind
import com.x3dled.core.model.Vec3
import kotlin.math.cos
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
    val color: Color
)

/**
 * Interactive depth-sorted 3D point cloud viewer built on Compose [Canvas].
 * Supports touch drag-to-orbit (`azimuth`, `elevation`), zoom controls, toggleable room
 * floor/wall framing (`cloud.roomPlanes` + subtle default floor grid), high-contrast status colors,
 * and live per-LED RGB animation colors.
 */
@Composable
fun Tree3DPreviewCanvas(
    cloud: LedCloud,
    modifier: Modifier = Modifier,
    colorMode: TreePreviewColorMode = TreePreviewColorMode.CONFIDENCE_STATUS,
    liveRgbBytes: ByteArray? = null,
    showControls: Boolean = true
) {
    var azimuthRad by remember { mutableFloatStateOf(0.55f) }
    var elevationRad by remember { mutableFloatStateOf(0.28f) }
    var zoom by remember { mutableFloatStateOf(1.0f) }
    var showRoom by remember { mutableStateOf(true) }

    val zMid =
        remember(cloud) {
            val active = cloud.leds.filter { it.status != LedStatus.UNSEEN }
            if (active.isEmpty()) 0.85 else active.map { it.z }.average()
        }

    Box(
        modifier =
        modifier
            .clip(RoundedCornerShape(16.dp))
            .background(Color(0xFF0B1018))
            .pointerInput(Unit) {
                detectDragGestures { change, dragAmount ->
                    change.consume()
                    azimuthRad -= dragAmount.x * 0.008f
                    elevationRad = (elevationRad + dragAmount.y * 0.006f).coerceIn(-1.2f, 1.3f)
                }
            }
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val leds = cloud.leds
            if (leds.isEmpty()) return@Canvas

            val cosAz = cos(azimuthRad.toDouble())
            val sinAz = sin(azimuthRad.toDouble())
            val cosEl = cos(elevationRad.toDouble())
            val sinEl = sin(elevationRad.toDouble())
            val camDist = 3.2 / zoom.toDouble().coerceIn(0.4, 2.8)
            val focalPx = min(size.width, size.height) * 1.18f
            val cx = size.width * 0.5f
            val cy = size.height * 0.52f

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
            if (showRoom) {
                val hasFloor = cloud.roomPlanes.any { it.kind == SurfaceKind.FLOOR }
                val planesToDraw =
                    if (hasFloor) {
                        cloud.roomPlanes
                    } else {
                        listOf(DEFAULT_FLOOR_PLANE) + cloud.roomPlanes
                    }

                // Draw floor planes before walls so walls cleanly border the floor
                val sortedPlanes = planesToDraw.sortedBy {
                    if (it.kind ==
                        SurfaceKind.FLOOR
                    ) {
                        0
                    } else {
                        1
                    }
                }
                for (plane in sortedPlanes) {
                    val projectedVerts =
                        plane.polygon.mapNotNull { v -> projectPoint(v.x, v.y, v.z) }
                    if (projectedVerts.size < 3) continue
                    val path =
                        Path().apply {
                            moveTo(projectedVerts[0].first, projectedVerts[0].second)
                            for (k in 1 until projectedVerts.size) {
                                lineTo(projectedVerts[k].first, projectedVerts[k].second)
                            }
                            close()
                        }
                    val fillColor =
                        when (plane.kind) {
                            SurfaceKind.FLOOR -> Color(0xFF1E293B).copy(alpha = 0.45f)
                            SurfaceKind.WALL -> Color(0xFF38BDF8).copy(alpha = 0.11f)
                        }
                    val strokeColor =
                        when (plane.kind) {
                            SurfaceKind.FLOOR -> Color(0xFF64748B).copy(alpha = 0.55f)
                            SurfaceKind.WALL -> Color(0xFF38BDF8).copy(alpha = 0.42f)
                        }
                    drawPath(path = path, color = fillColor, style = Fill)
                    drawPath(path = path, color = strokeColor, style = Stroke(width = 1.6f))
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
                val p = projectPoint(led.x, led.y, led.z) ?: continue
                val zCam = p.third
                val baseRadius =
                    when (colorMode) {
                        TreePreviewColorMode.LIVE_RGB -> (7.5f / zCam.toFloat()).coerceIn(2.5f, 9f)
                        TreePreviewColorMode.CONFIDENCE_STATUS ->
                            (6.5f / zCam.toFloat()).coerceIn(2.2f, 8f)
                    }

                val dotColor =
                    when (colorMode) {
                        TreePreviewColorMode.CONFIDENCE_STATUS ->
                            when (led.status) {
                                LedStatus.MEASURED -> Color(0xFF22C55E)
                                LedStatus.INTERPOLATED -> Color(0xFFE879F9)
                                LedStatus.UNSEEN -> Color(0xFFEF4444)
                            }
                        TreePreviewColorMode.LIVE_RGB -> {
                            val rgbOffset = led.index * 3
                            if (liveRgbBytes != null && rgbOffset + 2 < liveRgbBytes.size) {
                                val r = liveRgbBytes[rgbOffset].toInt() and 0xFF
                                val g = liveRgbBytes[rgbOffset + 1].toInt() and 0xFF
                                val b = liveRgbBytes[rgbOffset + 2].toInt() and 0xFF
                                Color(r, g, b)
                            } else {
                                Color(0xFF334155)
                            }
                        }
                    }

                projected.add(ProjectedLed(p.first, p.second, zCam, baseRadius, dotColor))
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

private val DEFAULT_FLOOR_PLANE =
    RoomPlane(
        kind = SurfaceKind.FLOOR,
        polygon =
        listOf(
            Vec3(-1.0, -1.0, 0.0),
            Vec3(1.0, -1.0, 0.0),
            Vec3(1.0, 1.0, 0.0),
            Vec3(-1.0, 1.0, 0.0)
        )
    )
