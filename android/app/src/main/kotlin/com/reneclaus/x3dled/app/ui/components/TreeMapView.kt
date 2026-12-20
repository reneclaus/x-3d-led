package com.reneclaus.x3dled.app.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.unit.dp
import com.reneclaus.x3dled.core.model.LedCloud
import com.reneclaus.x3dled.core.model.LedPoint
import com.reneclaus.x3dled.core.model.LedStatus
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * The tree map on a small stage: LEDs as glowing dots over a round base with a dial, in front of a
 * curved back wall. Drag to orbit, pinch to zoom (two fingers also pan), double tap to reset.
 *
 * The wall is always the half cylinder on the far side of the tree from the camera, and the base
 * fades out when the camera goes below it. LEDs are colored by status, or by [ledColor] when given;
 * those not measured (estimated) glow more and get a dashed ring so they stand out. With
 * [highlight], the LEDs it picks are drawn larger and on top of the rest, and the rest are drawn
 * flat and dim (the colors untouched, no whitening), so a few changed LEDs show among hundreds.
 */
@Composable
fun TreeMapView(
    cloud: LedCloud,
    modifier: Modifier = Modifier,
    ledColor: ((LedPoint) -> Color)? = null,
    highlight: ((LedPoint) -> Boolean)? = null
) {
    var azimuth by remember { mutableFloatStateOf(TreeStage.DEFAULT_AZIMUTH) }
    var elevation by remember { mutableFloatStateOf(TreeStage.DEFAULT_ELEVATION) }
    var zoom by remember { mutableFloatStateOf(1f) }
    var pan by remember { mutableStateOf(Offset.Zero) }
    val stage = remember(cloud) { TreeStage.of(cloud) }

    Box(
        modifier =
        modifier
            .clip(RoundedCornerShape(16.dp))
            .pointerInput(Unit) {
                orbitGestures(
                    onRotate = { dx, dy ->
                        azimuth += dx * 0.008f
                        elevation =
                            (elevation + dy * 0.006f)
                                .coerceIn(TreeStage.MIN_ELEVATION, TreeStage.MAX_ELEVATION)
                    },
                    onZoomPan = { factor, centroid, move ->
                        val newZoom = (zoom * factor).coerceIn(MIN_ZOOM, MAX_ZOOM)
                        val s = newZoom / zoom
                        // Keep the point under the fingers where it is, then follow them.
                        val center = Offset(size.width / 2f, size.height / 2f)
                        pan = (centroid - center) - (centroid - center - pan) * s + move
                        zoom = newZoom
                    },
                    onDoubleTap = {
                        azimuth = TreeStage.DEFAULT_AZIMUTH
                        elevation = TreeStage.DEFAULT_ELEVATION
                        zoom = 1f
                        pan = Offset.Zero
                    }
                )
            }
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            drawRect(Brush.verticalGradient(listOf(Color(0xFF111A26), Color(0xFF0A1018))))
            if (stage == null) return@Canvas
            val view = stage.view(size.width, size.height, azimuth, elevation, zoom, pan)
            drawStage(stage, view, cloud.leds, ledColor, highlight)
        }
        if (stage == null) {
            Text(
                text = "No LEDs loaded",
                color = Color.White.copy(alpha = 0.7f),
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.align(Alignment.Center)
            )
        }
    }
}

private const val MIN_ZOOM = 0.6f
private const val MAX_ZOOM = 6f

/**
 * One finger orbits (after the touch slop, so a tap does not turn the tree); two or more zoom and
 * pan about their centroid; two quick taps reset.
 */
private suspend fun PointerInputScope.orbitGestures(
    onRotate: (dx: Float, dy: Float) -> Unit,
    onZoomPan: (factor: Float, centroid: Offset, move: Offset) -> Unit,
    onDoubleTap: () -> Unit
) {
    var lastTapUpMs = 0L
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false)
        var moved = 0f
        var dragging = false
        var multi = false
        var upMs = down.uptimeMillis
        while (true) {
            val event = awaitPointerEvent()
            val pressed = event.changes.filter { it.pressed }
            if (pressed.isEmpty()) {
                upMs = event.changes.maxOf { it.uptimeMillis }
                break
            }
            if (pressed.size >= 2) {
                multi = true
                val prev = pressed.map { it.previousPosition }
                val cur = pressed.map { it.position }
                val prevC = centroid(prev)
                val curC = centroid(cur)
                val prevSpread = prev.sumOf { (it - prevC).getDistance().toDouble() }
                val curSpread = cur.sumOf { (it - curC).getDistance().toDouble() }
                val factor = if (prevSpread > 1e-3) (curSpread / prevSpread).toFloat() else 1f
                onZoomPan(factor, curC, curC - prevC)
                pressed.forEach { it.consume() }
            } else if (!multi) {
                val change = pressed[0]
                val delta = change.positionChange()
                moved += delta.getDistance()
                if (!dragging && moved > viewConfiguration.touchSlop) dragging = true
                if (dragging) {
                    onRotate(delta.x, delta.y)
                    change.consume()
                }
            }
        }
        val tap = !dragging && !multi && upMs - down.uptimeMillis < viewConfiguration.longPressTimeoutMillis
        if (tap) {
            if (down.uptimeMillis - lastTapUpMs < viewConfiguration.doubleTapTimeoutMillis) {
                onDoubleTap()
                lastTapUpMs = 0L
            } else {
                lastTapUpMs = upMs
            }
        } else {
            lastTapUpMs = 0L
        }
    }
}

private fun centroid(points: List<Offset>): Offset =
    points.fold(Offset.Zero) { sum, p -> sum + p } / points.size.toFloat()

/**
 * The stage's geometry for one tree, in the tree frame (meters, z up): a base disc a little below
 * the lowest LED, and the back wall's cylinder around it. Both are centered on the LEDs' centroid
 * ([centerX], [centerY]) rather than the trunk, so a map whose trunk estimate is off, or a tree
 * with lopsided branches, still sits on its base; the view orbits that axis. Positions passed to
 * [View.project] are in the tree frame; the stage's own shapes are drawn about its axis.
 */
internal class TreeStage(
    val centerX: Double,
    val centerY: Double,
    val baseRadius: Double,
    val baseZ: Double,
    val treeTop: Double
) {
    val wallRadius = baseRadius * 1.45
    val wallTop = treeTop + (treeTop - baseZ) * 0.12

    /** The point the camera orbits, halfway up the stage. */
    val targetZ = (baseZ + treeTop) / 2
    val cameraDistance = 2.6 * ((treeTop - baseZ) + baseRadius)

    /** Fit at the default view, so the stage fills the canvas; zoom and pan go on top. */
    private val fit: Fit by lazy {
        val probe = View(this, 0f, 0f, 1f, DEFAULT_AZIMUTH.toDouble(), DEFAULT_ELEVATION.toDouble())
        val out = FloatArray(3)
        var minU = Float.MAX_VALUE
        var maxU = -Float.MAX_VALUE
        var minV = Float.MAX_VALUE
        var maxV = -Float.MAX_VALUE
        fun add(x: Double, y: Double, z: Double) {
            if (!probe.projectLocal(x, y, z, out)) return
            minU = min(minU, out[0])
            maxU = max(maxU, out[0])
            minV = min(minV, out[1])
            maxV = max(maxV, out[1])
        }
        for (k in 0 until 64) {
            val a = 2 * PI * k / 64
            add(baseRadius * cos(a), baseRadius * sin(a), baseZ)
        }
        add(0.0, 0.0, treeTop)
        Fit(maxU - minU, maxV - minV, (minU + maxU) / 2, (minV + maxV) / 2)
    }

    private class Fit(val width: Float, val height: Float, val centerU: Float, val centerV: Float)

    fun view(width: Float, height: Float, azimuth: Float, elevation: Float, zoom: Float, pan: Offset): View {
        val f = fit
        val focal = min(width * 0.96f / f.width, height * 0.94f / f.height) * zoom
        val cx = width / 2 - f.centerU * focal + pan.x
        val cy = height / 2 - f.centerV * focal + pan.y
        return View(this, cx, cy, focal, azimuth.toDouble(), elevation.toDouble())
    }

    /**
     * A camera orbiting the stage at [azimuth] around the stage's axis and [elevation] above the
     * horizontal (positive looks down), [cameraDistance] from the target.
     */
    internal class View(
        val stage: TreeStage,
        private val cx: Float,
        private val cy: Float,
        val focalPx: Float,
        val azimuth: Double,
        val elevation: Double
    ) {
        private val cosAz = cos(azimuth)
        private val sinAz = sin(azimuth)
        private val cosEl = cos(elevation)
        private val sinEl = sin(elevation)
        private val dist = stage.cameraDistance

        /** Camera height in the tree frame. */
        val cameraZ = stage.targetZ + dist * sinEl

        /** Direction (angle around the stage's axis) from the axis to the camera. */
        val cameraBearing = atan2(-cosAz, -sinAz)

        /** How much of the base shows, 0 below it to 1 a little above. */
        val baseVisibility: Float
            get() = ((cameraZ - stage.baseZ) / (0.04 * dist)).coerceIn(0.0, 1.0).toFloat()

        /** Screen x, y and depth into [out] of a point of the stage, [x], [y] about its axis. */
        fun projectLocal(x: Double, y: Double, z: Double, out: FloatArray): Boolean =
            project(x + stage.centerX, y + stage.centerY, z, out)

        /** Screen x, y and depth into [out] of a point in the tree frame; false behind the camera. */
        fun project(x: Double, y: Double, z: Double, out: FloatArray): Boolean {
            val dx = x - stage.centerX
            val dy = y - stage.centerY
            val x1 = dx * cosAz - dy * sinAz
            val y1 = dx * sinAz + dy * cosAz
            val zr = z - stage.targetZ
            val depth = y1 * cosEl - zr * sinEl + dist
            if (depth <= 0.05) return false
            val down = -(zr * cosEl + y1 * sinEl)
            out[0] = cx + (x1 / depth).toFloat() * focalPx
            out[1] = cy + (down / depth).toFloat() * focalPx
            out[2] = depth.toFloat()
            return true
        }
    }

    companion object {
        const val DEFAULT_AZIMUTH = 0.55f
        const val DEFAULT_ELEVATION = 0.34f
        const val MIN_ELEVATION = -1.1f
        const val MAX_ELEVATION = 1.45f

        /** Null when no LED has a position. */
        fun of(cloud: LedCloud): TreeStage? {
            val placed = cloud.leds.filter { it.status != LedStatus.UNSEEN }
            if (placed.isEmpty()) return null
            val cx = placed.sumOf { it.x } / placed.size
            val cy = placed.sumOf { it.y } / placed.size
            // A robust radius, so one stray LED does not make the base huge.
            val radii = placed.map { hypot(it.x - cx, it.y - cy) }.sorted()
            val r99 = radii[((radii.size - 1) * 0.99).toInt()]
            val bottom = placed.minOf { it.z }
            val top = placed.maxOf { it.z }
            val height = max(top - bottom, 0.3)
            val baseRadius = max(r99 * 1.2, height * 0.12)
            return TreeStage(cx, cy, baseRadius, bottom - height * 0.07, bottom + height)
        }

        /**
         * Angles around the stage's axis of the back wall, the half on the far side from the camera, from
         * one cut edge to the other.
         */
        fun wallAngles(cameraBearing: Double, steps: Int): DoubleArray {
            val far = cameraBearing + PI
            return DoubleArray(steps + 1) { far - PI / 2 + PI * it / steps }
        }
    }
}

private val WallLine = Color(0xFF8FA3B8)
private val BaseLine = Color(0xFFA9BCCF)
private val StageGlow = Color(0xFF2DD4BF)

private fun DrawScope.drawStage(
    stage: TreeStage,
    view: TreeStage.View,
    leds: List<LedPoint>,
    ledColor: ((LedPoint) -> Color)?,
    highlight: ((LedPoint) -> Boolean)?
) {
    val p = FloatArray(3)
    val q = FloatArray(3)

    // Teal glow behind the tree, centered a little above the base.
    if (view.projectLocal(0.0, 0.0, stage.baseZ + (stage.treeTop - stage.baseZ) * 0.2, p)) {
        val r = stage.baseRadius * 1.6 * view.focalPx / p[2]
        drawCircle(
            Brush.radialGradient(
                listOf(StageGlow.copy(alpha = 0.16f), StageGlow.copy(alpha = 0.05f), Color.Transparent),
                center = Offset(p[0], p[1]),
                radius = r.toFloat()
            ),
            radius = r.toFloat(),
            center = Offset(p[0], p[1])
        )
    }

    // Back wall: rings on the far half cylinder, fading towards the cut edges.
    val steps = 60
    val angles = TreeStage.wallAngles(view.cameraBearing, steps)
    val rings = 7
    val lineWidth = 1.dp.toPx()
    for (ring in 0 until rings) {
        val z = stage.baseZ + (stage.wallTop - stage.baseZ) * (ring + 1) / rings
        // The top ring is the wall's edge and reads a little stronger.
        val ringAlpha = if (ring == rings - 1) 0.40f else 0.28f
        for (k in 0 until steps) {
            val a0 = angles[k]
            val a1 = angles[k + 1]
            if (!view.projectLocal(stage.wallRadius * cos(a0), stage.wallRadius * sin(a0), z, p)) continue
            if (!view.projectLocal(stage.wallRadius * cos(a1), stage.wallRadius * sin(a1), z, q)) continue
            val edge = min(k + 0.5f, steps - k - 0.5f) / (steps * 0.16f)
            drawLine(
                WallLine.copy(alpha = ringAlpha * edge.coerceIn(0f, 1f)),
                Offset(p[0], p[1]),
                Offset(q[0], q[1]),
                strokeWidth = lineWidth
            )
        }
    }

    // Base: a disc with a dial, only while the camera is above it.
    val baseAlpha = view.baseVisibility
    if (baseAlpha > 0f) drawBase(stage, view, baseAlpha)

    // LEDs, back to front.
    val placed = leds.filter { it.status != LedStatus.UNSEEN }
    val n = placed.size
    val xs = FloatArray(n)
    val ys = FloatArray(n)
    val ds = FloatArray(n)
    val ok = BooleanArray(n)
    for (i in 0 until n) {
        val led = placed[i]
        if (view.project(led.x, led.y, led.z, p)) {
            xs[i] = p[0]
            ys[i] = p[1]
            ds[i] = p[2]
            ok[i] = true
        }
    }
    val lit = BooleanArray(n) { highlight?.invoke(placed[it]) ?: false }
    // Back to front, highlighted LEDs after all the others.
    val order = (0 until n).filter { ok[it] }.sortedWith(compareBy<Int> { lit[it] }.thenByDescending { ds[it] })
    val near = stage.cameraDistance - stage.baseRadius
    val dashed = PathEffect.dashPathEffect(floatArrayOf(3.dp.toPx(), 2.5.dp.toPx()))
    val minR = 1.6.dp.toPx()
    val maxR = 7.dp.toPx()
    val ringStroke = 1.dp.toPx()
    for (i in order) {
        val led = placed[i]
        val base = ledColor?.invoke(led) ?: LedStatusColors.of(led.status)
        val estimated = led.status != LedStatus.MEASURED
        val dim = highlight != null && !lit[i]
        val r = (0.012f * view.focalPx / ds[i]).coerceIn(minR, maxR) * (if (lit[i]) 1.5f else 1f)
        // Farther LEDs a little dimmer, for depth.
        val far = ((ds[i] - near) / (2 * stage.baseRadius)).toFloat().coerceIn(0f, 1f)
        val fade = 1f - 0.3f * far
        val c = Offset(xs[i], ys[i])
        val glowR = r * (if (estimated || lit[i]) 4.2f else 2.6f)
        val glowAlpha = when {
            estimated || lit[i] -> 0.55f
            dim -> 0.12f
            else -> 0.30f
        }
        drawCircle(
            Brush.radialGradient(
                listOf(base.copy(alpha = glowAlpha * fade), Color.Transparent),
                center = c,
                radius = glowR
            ),
            radius = glowR,
            center = c
        )
        if (estimated) {
            drawCircle(
                base.copy(alpha = 0.65f * fade),
                radius = r * 3.4f,
                center = c,
                style = Stroke(width = ringStroke, pathEffect = dashed)
            )
        }
        drawCircle((if (dim) base else lerp(base, Color.White, 0.35f)).copy(alpha = fade), radius = r, center = c)
    }
}

private fun DrawScope.drawBase(stage: TreeStage, view: TreeStage.View, alpha: Float) {
    val p = FloatArray(3)
    val q = FloatArray(3)
    val rb = stage.baseRadius
    val z = stage.baseZ
    val rim = Path()
    var started = false
    val segments = 96
    for (k in 0..segments) {
        val a = 2 * PI * k / segments
        if (!view.projectLocal(rb * cos(a), rb * sin(a), z, p)) return
        if (!started) {
            rim.moveTo(p[0], p[1])
            started = true
        } else {
            rim.lineTo(p[0], p[1])
        }
    }
    rim.close()
    if (!view.projectLocal(0.0, 0.0, z, p)) return
    val center = Offset(p[0], p[1])
    val spread = (rb * view.focalPx / p[2]).toFloat()
    drawPath(
        rim,
        Brush.radialGradient(
            listOf(StageGlow.copy(alpha = 0.20f * alpha), StageGlow.copy(alpha = 0.04f * alpha)),
            center = center,
            radius = max(spread, 1f)
        )
    )
    drawPath(rim, BaseLine.copy(alpha = 0.55f * alpha), style = Stroke(width = 1.5.dp.toPx()))

    // Dial ticks inside the rim: every 5 degrees, longer every 45, longest at the quarters.
    val thin = 1.dp.toPx()
    for (k in 0 until 72) {
        val a = 2 * PI * k / 72
        val (length, width, a1) =
            when {
                k % 18 == 0 -> Triple(0.13, 2.dp.toPx(), 0.75f)
                k % 9 == 0 -> Triple(0.09, 1.5.dp.toPx(), 0.6f)
                else -> Triple(0.045, thin, 0.4f)
            }
        val inner = rb * (0.965 - length)
        val outer = rb * 0.965
        if (!view.projectLocal(inner * cos(a), inner * sin(a), z, p)) continue
        if (!view.projectLocal(outer * cos(a), outer * sin(a), z, q)) continue
        drawLine(
            BaseLine.copy(alpha = a1 * alpha),
            Offset(p[0], p[1]),
            Offset(q[0], q[1]),
            strokeWidth = width
        )
    }
}
