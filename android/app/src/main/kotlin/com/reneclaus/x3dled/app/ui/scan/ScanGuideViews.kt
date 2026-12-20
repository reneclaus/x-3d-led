package com.reneclaus.x3dled.app.ui.scan

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.reneclaus.x3dled.app.ui.components.LedStatusColors
import com.reneclaus.x3dled.core.colorscan.ColorScanSession
import com.reneclaus.x3dled.core.colorscan.ScanGuide
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/** Colors of the scan page: on the camera, in the guide views and on the progress bar. */
object ScanColors {
    /** Localized: the live map has placed it. */
    val Localized = LedStatusColors.Measured

    /** Identified, but not yet localized (needs more views). */
    val Partial = Color(0xFFFACC15)

    /** Not identified yet: a dashed ring. */
    val Unseen = Color(0xFFE2C08D)

    val Card = Color(0xFF14181E)
    val CardBorder = Color(0xFF2A313B)
    val Grid = Color(0xFF39424E)
}

/**
 * The guide views' frame: the camera faces [azimuth] (tree frame, radians); [forward] is that
 * direction and [right] the viewer's right, both horizontal. Before the heading is known the
 * views look along +y.
 */
private class ViewFrame(azimuth: Double) {
    val known = !azimuth.isNaN()
    private val a = if (known) azimuth else PI / 2
    val fx = cos(a).toFloat()
    val fy = sin(a).toFloat()
    val rx = fy
    val ry = -fx

    fun right(x: Float, y: Float) = x * rx + y * ry

    fun depth(x: Float, y: Float) = x * fx + y * fy
}

/** A guide view's card: rounded, outlined, with [label] in its corner and [empty] text without a map. */
@Composable
private fun GuideCard(label: String, hasMap: Boolean, empty: String, modifier: Modifier, content: @Composable () -> Unit) {
    val shape = RoundedCornerShape(16.dp)
    Box(
        modifier
            .clip(shape)
            .background(ScanColors.Card)
            .border(1.dp, ScanColors.CardBorder, shape)
    ) {
        if (hasMap) {
            content()
        } else {
            Text(
                empty,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
                modifier = Modifier.align(Alignment.Center).padding(12.dp)
            )
        }
        Text(
            label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
            modifier = Modifier.align(Alignment.TopStart).padding(horizontal = 10.dp, vertical = 6.dp)
        )
    }
}

/**
 * The tree seen from the side, from where the camera is (orthographic, so LEDs keep their
 * places as they would on a drawing): near LEDs bright, far ones dim, LEDs not yet identified
 * as dashed rings on top, so the gaps on the side facing the user stand out.
 */
@Composable
fun TreeSideView(guide: ScanGuide?, coverage: ByteArray, azimuth: Double, modifier: Modifier = Modifier) {
    GuideCard("Side", guide != null, "The tree appears here once the scan has placed a few LEDs.", modifier) {
        Canvas(Modifier.fillMaxSize()) { if (guide != null) drawSide(guide, coverage, ViewFrame(azimuth)) }
    }
}

/**
 * The tree from above, turned so that the user is always at the bottom of the circle (the
 * marker): the side of the tree still to walk to is where the rings are.
 */
@Composable
fun TreeTopView(guide: ScanGuide?, coverage: ByteArray, azimuth: Double, modifier: Modifier = Modifier) {
    GuideCard("Top", guide != null, "", modifier) {
        Canvas(Modifier.fillMaxSize()) { if (guide != null) drawTop(guide, coverage, ViewFrame(azimuth)) }
    }
}

private fun stateOf(coverage: ByteArray, led: Int): Int = coverage.getOrNull(led)?.toInt() ?: -1

private fun DrawScope.drawSide(g: ScanGuide, coverage: ByteArray, v: ViewFrame) {
    val pad = 14.dp.toPx()
    val top = 22.dp.toPx()
    val r = g.radius * 1.15f
    val s = min((size.height - top - pad) / (g.height * 1.05f), (size.width - 2 * pad) / (2 * r))
    val cx = size.width / 2
    val ground = size.height - pad
    // Ground: a line and a few ticks.
    drawLine(ScanColors.Grid, Offset(cx - r * s, ground), Offset(cx + r * s, ground), 1.dp.toPx())
    for (k in -2..2) {
        val x = cx + k * r * s / 2
        drawLine(ScanColors.Grid, Offset(x, ground), Offset(x, ground - 4.dp.toPx()), 1.dp.toPx())
    }
    val order = (0 until g.ledCount).filter { g.placed(it) }.sortedByDescending { v.depth(g.x(it), g.y(it)) }
    fun at(led: Int) = Offset(cx + v.right(g.x(led), g.y(led)) * s, ground - g.z(led) * s)
    fun near(led: Int) = (1f - (v.depth(g.x(led), g.y(led)) / r + 1f) / 2f).coerceIn(0f, 1f)
    val dot = 2.6.dp.toPx()
    for (led in order) {
        val st = stateOf(coverage, led)
        if (st == ColorScanSession.UNSEEN) continue
        val alpha = 0.3f + 0.7f * near(led)
        drawLed(st, at(led), dot, alpha)
    }
    for (led in order) {
        if (stateOf(coverage, led) != ColorScanSession.UNSEEN) continue
        drawUnseen(at(led), dot * 1.5f, 0.35f + 0.65f * near(led))
    }
}

private fun DrawScope.drawTop(g: ScanGuide, coverage: ByteArray, v: ViewFrame) {
    val pad = 12.dp.toPx()
    val cx = size.width / 2
    val cy = size.height / 2 + 4.dp.toPx()
    val outer = min(size.width, size.height) / 2 - pad
    val s = outer / (g.radius * 1.15f)
    fun at(x: Float, y: Float) = Offset(cx + v.right(x, y) * s, cy - v.depth(x, y) * s)
    // Rings, and spokes every 30 degrees fixed to the tree, so they turn as the user walks.
    val line = 1.dp.toPx()
    for (k in 1..3) drawCircle(ScanColors.Grid, outer * k / 3f, Offset(cx, cy), style = Stroke(line))
    for (k in 0 until 12) {
        val a = k * PI / 6
        val e = at((cos(a) * g.radius * 1.15f).toFloat(), (sin(a) * g.radius * 1.15f).toFloat())
        drawLine(ScanColors.Grid, Offset(cx, cy), e, line)
    }
    val order = (0 until g.ledCount).filter { g.placed(it) }.sortedBy { g.z(it) }
    val dot = 2.6.dp.toPx()
    for (led in order) {
        val st = stateOf(coverage, led)
        if (st == ColorScanSession.UNSEEN) continue
        drawLed(st, at(g.x(led), g.y(led)), dot, 0.45f + 0.55f * (g.z(led) / g.height).coerceIn(0f, 1f))
    }
    for (led in order) {
        if (stateOf(coverage, led) != ColorScanSession.UNSEEN) continue
        drawUnseen(at(g.x(led), g.y(led)), dot * 1.5f, 0.9f)
    }
    if (v.known) {
        // The user: a marker at the bottom of the outer ring, pointing at the tree.
        val h = 9.dp.toPx()
        val tip = Offset(cx, cy + outer - h * 0.2f)
        val path = Path().apply {
            moveTo(tip.x, tip.y)
            lineTo(tip.x - h * 0.6f, tip.y + h)
            lineTo(tip.x + h * 0.6f, tip.y + h)
            close()
        }
        drawPath(path, Color.White)
    }
}

private fun DrawScope.drawLed(state: Int, at: Offset, radius: Float, alpha: Float) {
    val c = when (state) {
        ColorScanSession.CAPTURED -> ScanColors.Localized
        ColorScanSession.WEAK -> ScanColors.Partial
        else -> Color.Gray
    }
    drawCircle(c.copy(alpha = alpha), radius, at)
}

private fun DrawScope.drawUnseen(at: Offset, radius: Float, alpha: Float) {
    val d = 1.6.dp.toPx()
    drawCircle(
        ScanColors.Unseen.copy(alpha = alpha),
        radius,
        at,
        style = Stroke(width = 1.2.dp.toPx(), pathEffect = PathEffect.dashPathEffect(floatArrayOf(d, d)))
    )
}
