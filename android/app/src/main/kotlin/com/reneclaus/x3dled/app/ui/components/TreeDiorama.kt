package com.reneclaus.x3dled.app.ui.components

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.lerp
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * Perspective camera shared by the tree viewer and the diorama: world meters (z up) to canvas
 * pixels, plus the camera-space depth in `out[2]`.
 */
internal class Projector(
    private val cx: Float,
    private val cy: Float,
    val focalPx: Float,
    val azimuth: Double,
    val elevation: Double,
    val camDist: Double,
    private val zMid: Double
) {
    private val cosAz = cos(azimuth)
    private val sinAz = sin(azimuth)
    private val cosEl = cos(elevation)
    private val sinEl = sin(elevation)

    /** World position of the camera on the floor plane. */
    val camX = -camDist * sinAz
    val camY = -camDist * cosAz

    fun project(wx: Double, wy: Double, wz: Double, out: FloatArray): Boolean {
        val z = wz - zMid
        val x1 = wx * cosAz - wy * sinAz
        val y1 = wx * sinAz + wy * cosAz
        val yCam = -(z * cosEl - y1 * sinEl)
        val zCam = z * sinEl + y1 * cosEl + camDist
        if (zCam <= 0.25) return false
        out[0] = cx + (x1 / zCam).toFloat() * focalPx
        out[1] = cy + (yCam / zCam).toFloat() * focalPx
        out[2] = zCam.toFloat()
        return true
    }
}

private class Present(
    val x: Double,
    val y: Double,
    val w: Double,
    val d: Double,
    val h: Double,
    val yaw: Double,
    val body: Color,
    val ribbon: Color
)

/**
 * A little room around the tree: a plank floor with a rug, two papered walls with a window and a
 * picture, presents under the tree, and the tree's own translucent green cone and star. The scene
 * is sized from the tree so any tree sits in it. The room occupies `[-ROOM, ROOM]` on x and y with
 * its corner at (+ROOM, +ROOM); view it from azimuth [AZIMUTH].
 */
internal class TreeDiorama(
    private val treeRadius: Double,
    private val treeBottom: Double,
    private val treeTop: Double
) {
    private val room = ROOM

    /** Height of the tree's lowest LED above the floor. */
    val lift = LIFT
    private val wallHeight = maxOf(2.25, treeTop + LIFT + 0.5)
    private val pt = FloatArray(3)
    private val path = Path()

    private val presents: List<Present> =
        listOf(
            Present(0.62, -0.30, 0.24, 0.24, 0.20, 0.35, Color(0xFF8A4F57), Color(0xFFB5A573)),
            Present(0.30, -0.70, 0.20, 0.20, 0.15, -0.25, Color(0xFF55708F), Color(0xFFB8B8B2)),
            Present(-0.20, -0.74, 0.30, 0.22, 0.17, 0.12, Color(0xFF517F70), Color(0xFF8A4F57)),
            Present(-0.68, -0.30, 0.22, 0.22, 0.22, 0.55, Color(0xFF70668F), Color(0xFFB5A06A)),
            Present(0.74, 0.28, 0.20, 0.20, 0.26, -0.4, Color(0xFF8F6580), Color(0xFFB8B8B2)),
            Present(-0.58, 0.52, 0.26, 0.26, 0.15, 0.2, Color(0xFF8F7A4D), Color(0xFF8A4F57))
        ).map { it.scaledTo(treeRadius) }

    private fun Present.scaledTo(r: Double): Present {
        // Presents were laid out for a tree of ~0.6 m radius; keep them near the branches.
        val k = (r / 0.6).coerceIn(0.7, 1.4)
        return Present(x * k, y * k, w, d, h, yaw, body, ribbon)
    }

    // ---------- backdrop: floor, rug, walls, window, picture, shadows ----------

    fun drawBackdrop(scope: DrawScope, p: Projector) {
        scope.drawFloor(p)
        scope.drawWalls(p)
        scope.drawShadows(p)
    }

    private fun DrawScope.drawFloor(p: Projector) {
        val plank = 0.22
        var i = 0
        var y = -room
        while (y < room - 1e-6) {
            val y1 = minOf(y + plank, room)
            val c = if (i % 2 == 0) Color(0xFF5B4838) else Color(0xFF54422F)
            quad(p, c, -room, y, 0.0, room, y, 0.0, room, y1, 0.0, -room, y1, 0.0)
            y += plank
            i++
        }
        // Plank seams.
        var yy = -room
        while (yy <= room + 1e-6) {
            line(p, Color(0x33000000), -room, yy, 0.0, room, yy, 0.0, 1.2f)
            yy += plank
        }
        // Round rug under the tree.
        val rugR = maxOf(0.95, treeRadius * 1.5)
        ring(p, Color(0xFF4E2F36), 0.0, 0.0, 0.002, rugR)
        ring(p, Color(0xFF7D7667), 0.0, 0.0, 0.003, rugR * 0.86)
        ring(p, Color(0xFF603A42), 0.0, 0.0, 0.004, rugR * 0.78)
    }

    private fun DrawScope.drawWalls(p: Projector) {
        val h = wallHeight
        val stripe = 0.25
        // Wall A: plane y = room, wall B: plane x = room; u runs along each, the corner at u = room.
        for (wall in 0..1) {
            val base = if (wall == 0) Color(0xFF28303F) else Color(0xFF2C3545)
            val alt = if (wall == 0) Color(0xFF252C3A) else Color(0xFF283040)
            quadWall(p, wall, base, -room, room, 0.0, h)
            var u = -room
            var i = 0
            while (u < room - 1e-6) {
                if (i % 2 == 1) quadWall(p, wall, alt, u, minOf(u + stripe, room), 0.0, h)
                u += stripe
                i++
            }
            // Wainscot panel and rail, then baseboard.
            quadWall(p, wall, Color(0xFF202735), -room, room, 0.0, 0.55)
            quadWall(p, wall, Color(0xFF7F796D), -room, room, 0.52, 0.58)
            quadWall(p, wall, Color(0xFF7F796D), -room, room, 0.0, 0.09)
            // Crown molding.
            quadWall(p, wall, Color(0xFF7F796D), -room, room, h - 0.07, h)
        }
        // Corner seam.
        wallLine(p, 0, room, 0.0, room, h, Color(0x55000000), 2f)

        // Window on wall A: night sky, moon, stars, cross bars, sill, curtains.
        val wu0 = -0.55
        val wu1 = 0.15
        val wz0 = 0.95
        val wz1 = 1.8
        quadWall(p, 0, Color(0xFF7F796D), wu0 - 0.06, wu1 + 0.06, wz0 - 0.06, wz1 + 0.06)
        quadWall(p, 0, Color(0xFF0A1122), wu0, wu1, wz0, wz1)
        val moon = wallPoint(0, -0.12, 1.55)
        disc(p, moon, 0.075, Color(0xFFB5B193))
        disc(p, wallPoint(0, -0.16, 1.58), 0.065, Color(0xFF0A1122))
        val stars = listOf(-0.45 to 1.7, -0.3 to 1.35, 0.0 to 1.7, 0.05 to 1.25, -0.5 to 1.12, -0.25 to 1.62)
        for ((su, sz) in stars) disc(p, wallPoint(0, su, sz), 0.012, Color(0xFFB8B8B2))
        val mu = (wu0 + wu1) / 2
        val mz = (wz0 + wz1) / 2
        quadWall(p, 0, Color(0xFF7F796D), mu - 0.02, mu + 0.02, wz0, wz1)
        quadWall(p, 0, Color(0xFF7F796D), wu0, wu1, mz - 0.02, mz + 0.02)
        quadWall(p, 0, Color(0xFF7F796D), wu0 - 0.1, wu1 + 0.1, wz0 - 0.1, wz0 - 0.05)
        quadWall(p, 0, Color(0xFF8A4F57), wu1 + 0.06, wu1 + 0.22, wz0 - 0.1, wz1 + 0.1)
        quadWall(p, 0, Color(0xFF8A4F57), wu0 - 0.22, wu0 - 0.06, wz0 - 0.1, wz1 + 0.1)

        // Framed picture on wall B: a tiny tree on a warm card.
        val pu0 = -0.25
        val pu1 = 0.35
        val pz0 = 1.15
        val pz1 = 1.7
        quadWall(p, 1, Color(0xFF6E5A3F), pu0 - 0.05, pu1 + 0.05, pz0 - 0.05, pz1 + 0.05)
        quadWall(p, 1, Color(0xFF8E8878), pu0, pu1, pz0, pz1)
        val cu = (pu0 + pu1) / 2
        triWall(p, 1, Color(0xFF3C5C49), cu - 0.13, pz0 + 0.08, cu + 0.13, pz0 + 0.08, cu, pz1 - 0.08)
        quadWall(p, 1, Color(0xFF4A3A2A), cu - 0.02, cu + 0.02, pz0 + 0.03, pz0 + 0.08)
        disc(p, wallPoint(1, cu, pz1 - 0.08), 0.02, Color(0xFF9A8A55))
    }

    private fun DrawScope.drawShadows(p: Projector) {
        ring(p, Color(0x44000000), 0.0, 0.0, 0.006, treeRadius * 0.7)
        for (pr in presents) {
            ring(p, Color(0x44000000), pr.x + 0.03, pr.y + 0.03, 0.006, maxOf(pr.w, pr.d) * 0.85)
        }
    }

    // ---------- presents ----------

    /** Presents behind (or in front of) the tree's axis as seen from the camera. */
    fun drawPresents(scope: DrawScope, p: Projector, behind: Boolean, axisDepth: Float) {
        val sorted =
            presents
                .map { it to depthOf(p, it) }
                .filter { (_, depth) -> (depth >= axisDepth) == behind }
                .sortedByDescending { it.second }
        for ((pr, _) in sorted) scope.drawPresent(p, pr)
    }

    private fun depthOf(p: Projector, pr: Present): Float {
        p.project(pr.x, pr.y, pr.h / 2, pt)
        return pt[2]
    }

    private fun DrawScope.drawPresent(p: Projector, pr: Present) {
        val cy = cos(pr.yaw)
        val sy = sin(pr.yaw)
        fun cornerX(i: Int): Double = pr.x + CORNERS[i][0] * pr.w / 2 * cy - CORNERS[i][1] * pr.d / 2 * sy
        fun cornerY(i: Int): Double = pr.y + CORNERS[i][0] * pr.w / 2 * sy + CORNERS[i][1] * pr.d / 2 * cy
        val ribbonW = 0.26
        for (i in 0 until 4) {
            val j = (i + 1) % 4
            val x0 = cornerX(i)
            val y0 = cornerY(i)
            val x1 = cornerX(j)
            val y1 = cornerY(j)
            val mx = (x0 + x1) / 2
            val my = (y0 + y1) / 2
            // Outward normal of this side.
            val nx = (y1 - y0)
            val ny = -(x1 - x0)
            val facing = (p.camX - mx) * nx + (p.camY - my) * ny
            if (facing <= 0) continue
            val len = kotlin.math.hypot(nx, ny).coerceAtLeast(1e-9)
            // Light from the camera's upper left: faces turned that way are brighter.
            val shade = (0.62 + 0.38 * ((nx * -0.7 + ny * -0.7) / len).coerceIn(-1.0, 1.0)).toFloat()
            val c = lerp(Color.Black, pr.body, shade.coerceIn(0.45f, 1f))
            quad(p, c, x0, y0, 0.0, x1, y1, 0.0, x1, y1, pr.h, x0, y0, pr.h)
            // Ribbon band down the side.
            val a = 0.5 - ribbonW / 2
            val b = 0.5 + ribbonW / 2
            val rc = lerp(Color.Black, pr.ribbon, shade.coerceIn(0.55f, 1f))
            quad(
                p, rc,
                x0 + (x1 - x0) * a, y0 + (y1 - y0) * a, 0.0,
                x0 + (x1 - x0) * b, y0 + (y1 - y0) * b, 0.0,
                x0 + (x1 - x0) * b, y0 + (y1 - y0) * b, pr.h,
                x0 + (x1 - x0) * a, y0 + (y1 - y0) * a, pr.h
            )
        }
        // Lid and crossed ribbons.
        quad(
            p, lerp(Color.White, pr.body, 0.82f),
            cornerX(0), cornerY(0), pr.h, cornerX(1), cornerY(1), pr.h,
            cornerX(2), cornerY(2), pr.h, cornerX(3), cornerY(3), pr.h
        )
        val top = pr.h
        fun lerpC(i: Int, j: Int, t: Double, axisX: Boolean): Double =
            if (axisX) cornerX(i) + (cornerX(j) - cornerX(i)) * t else cornerY(i) + (cornerY(j) - cornerY(i)) * t
        val a = 0.5 - ribbonW / 2
        val b = 0.5 + ribbonW / 2
        // Strip between sides 0-1 and 3-2, and between 1-2 and 0-3.
        quad(
            p, pr.ribbon,
            lerpC(0, 1, a, true), lerpC(0, 1, a, false), top,
            lerpC(0, 1, b, true), lerpC(0, 1, b, false), top,
            lerpC(3, 2, b, true), lerpC(3, 2, b, false), top,
            lerpC(3, 2, a, true), lerpC(3, 2, a, false), top
        )
        quad(
            p, pr.ribbon,
            lerpC(1, 2, a, true), lerpC(1, 2, a, false), top,
            lerpC(1, 2, b, true), lerpC(1, 2, b, false), top,
            lerpC(0, 3, b, true), lerpC(0, 3, b, false), top,
            lerpC(0, 3, a, true), lerpC(0, 3, a, false), top
        )
        // Bow: two loops and a knot.
        if (p.project(pr.x, pr.y, top, pt)) {
            val r = p.focalPx * 0.034f / pt[2] * (pr.w / 0.22).toFloat().coerceIn(0.8f, 1.3f)
            val x = pt[0]
            val y = pt[1]
            val loop = lerp(pr.ribbon, Color.Black, 0.12f)
            drawCircle(loop, r, Offset(x - r * 0.9f, y - r * 0.55f))
            drawCircle(loop, r, Offset(x + r * 0.9f, y - r * 0.55f))
            drawCircle(pr.ribbon, r * 0.62f, Offset(x - r * 0.9f, y - r * 0.55f))
            drawCircle(pr.ribbon, r * 0.62f, Offset(x + r * 0.9f, y - r * 0.55f))
            drawCircle(loop, r * 0.55f, Offset(x, y - r * 0.35f))
        }
    }

    // ---------- the tree: trunk, translucent cone, star ----------

    fun drawTrunk(scope: DrawScope, p: Projector) {
        val r = 0.05
        val top = treeBottom + LIFT + 0.02
        for (i in 0 until 8) {
            val a0 = i * 2 * PI / 8
            val a1 = (i + 1) * 2 * PI / 8
            val mid = (a0 + a1) / 2
            // Only the half facing the camera.
            val nx = cos(mid)
            val ny = sin(mid)
            if ((p.camX) * nx + (p.camY) * ny <= 0) continue
            val shade = (0.7 + 0.3 * (-nx * 0.7 - ny * 0.7)).coerceIn(0.5, 1.0).toFloat()
            scope.quad(
                p, lerp(Color.Black, Color(0xFF7A5230), shade),
                r * cos(a0), r * sin(a0), 0.0, r * cos(a1), r * sin(a1), 0.0,
                r * cos(a1), r * sin(a1), top, r * cos(a0), r * sin(a0), top
            )
        }
    }

    private val coneSegments = 40
    private fun coneRadius() = treeRadius * 1.08
    private fun coneBase() = (treeBottom - 0.06).coerceAtLeast(0.0) + LIFT
    private fun coneApex() = treeTop + LIFT + 0.07

    /** Faces of the green cone turned away from (back) or toward (front) the camera. */
    fun drawCone(scope: DrawScope, p: Projector, front: Boolean) {
        val r = coneRadius()
        val z0 = coneBase()
        val z1 = coneApex()
        for (i in 0 until coneSegments) {
            val a0 = i * 2 * PI / coneSegments
            val a1 = (i + 1) * 2 * PI / coneSegments
            val mid = (a0 + a1) / 2
            val nx = cos(mid)
            val ny = sin(mid)
            val isFront = (p.camX - r * nx) * nx + (p.camY - r * ny) * ny > 0
            if (isFront != front) continue
            val light = (0.5 + 0.5 * (-nx * 0.6 - ny * 0.4 + 0.3)).coerceIn(0.0, 1.0).toFloat()
            val green = lerp(Color(0xFF1B7F46), Color(0xFF7BE0A0), light)
            val alpha = if (front) 0.2f else 0.15f
            // Stack of bands whose opacity fades to nothing at the base, so the cone has no hard
            // lower edge.
            for (k in 0 until CONE_BANDS) {
                val f0 = k.toDouble() / CONE_BANDS
                val f1 = (k + 1).toDouble() / CONE_BANDS
                val fade = bandFade((f0 + f1) / 2).toFloat()
                if (fade <= 0.01f) continue
                val ra0 = r * (1 - f0)
                val ra1 = r * (1 - f1)
                val za = z0 + (z1 - z0) * f0
                val zb = z0 + (z1 - z0) * f1
                scope.quad(
                    p, green.copy(alpha = alpha * fade),
                    ra0 * cos(a0), ra0 * sin(a0), za, ra0 * cos(a1), ra0 * sin(a1), za,
                    ra1 * cos(a1), ra1 * sin(a1), zb, ra1 * cos(a0), ra1 * sin(a0), zb
                )
            }
        }
    }

    /** Opacity of the cone at height fraction [f]: zero at the base, full from [FADE_TOP] up. */
    private fun bandFade(f: Double): Double {
        val t = (f / FADE_TOP).coerceIn(0.0, 1.0)
        return t * t * (3 - 2 * t)
    }

    fun drawStar(scope: DrawScope, p: Projector) {
        if (!p.project(0.0, 0.0, coneApex() + 0.06, pt)) return
        val x = pt[0]
        val y = pt[1]
        val r = p.focalPx * 0.075f / pt[2]
        scope.drawCircle(
            Brush.radialGradient(
                listOf(Color(0x88FFE27A), Color(0x00FFE27A)),
                center = Offset(x, y),
                radius = r * 2.6f
            ),
            r * 2.6f,
            Offset(x, y)
        )
        val star = Path()
        for (i in 0 until 10) {
            val rr = if (i % 2 == 0) r else r * 0.45f
            val a = -PI / 2 + i * PI / 5
            val px = x + (rr * cos(a)).toFloat()
            val py = y + (rr * sin(a)).toFloat()
            if (i == 0) star.moveTo(px, py) else star.lineTo(px, py)
        }
        star.close()
        scope.drawPath(star, Color(0xFFFFD84D))
        scope.drawPath(star, Color(0xFFFFF3B0), style = Stroke(width = 1.2f))
    }

    /** Camera-space depth of the tree's axis, used to order presents around it. */
    fun axisDepth(p: Projector): Float {
        p.project(0.0, 0.0, (treeBottom + treeTop) / 2 + LIFT, pt)
        return pt[2]
    }

    // ---------- drawing helpers ----------

    private fun wallPoint(wall: Int, u: Double, z: Double): DoubleArray =
        if (wall == 0) doubleArrayOf(u, room, z) else doubleArrayOf(room, u, z)

    private fun DrawScope.quadWall(
        p: Projector,
        wall: Int,
        color: Color,
        u0: Double,
        u1: Double,
        z0: Double,
        z1: Double
    ) {
        val a = wallPoint(wall, u0, z0)
        val b = wallPoint(wall, u1, z0)
        val c = wallPoint(wall, u1, z1)
        val d = wallPoint(wall, u0, z1)
        quad(p, color, a[0], a[1], a[2], b[0], b[1], b[2], c[0], c[1], c[2], d[0], d[1], d[2])
    }

    private fun DrawScope.triWall(
        p: Projector,
        wall: Int,
        color: Color,
        u0: Double,
        z0: Double,
        u1: Double,
        z1: Double,
        u2: Double,
        z2: Double
    ) {
        val a = wallPoint(wall, u0, z0)
        val b = wallPoint(wall, u1, z1)
        val c = wallPoint(wall, u2, z2)
        tri(p, color, a[0], a[1], a[2], b[0], b[1], b[2], c[0], c[1], c[2])
    }

    private fun DrawScope.wallLine(
        p: Projector,
        wall: Int,
        u0: Double,
        z0: Double,
        u1: Double,
        z1: Double,
        color: Color,
        width: Float
    ) {
        val a = wallPoint(wall, u0, z0)
        val b = wallPoint(wall, u1, z1)
        line(p, color, a[0], a[1], a[2], b[0], b[1], b[2], width)
    }

    /** A flat disc of world radius [r] on a wall, drawn as a screen circle. */
    private fun DrawScope.disc(p: Projector, c: DoubleArray, r: Double, color: Color) {
        if (!p.project(c[0], c[1], c[2], pt)) return
        drawCircle(color, (p.focalPx * r / pt[2]).toFloat(), Offset(pt[0], pt[1]))
    }

    private fun DrawScope.ring(p: Projector, color: Color, cx: Double, cy: Double, z: Double, r: Double) {
        path.reset()
        val n = 36
        for (i in 0 until n) {
            val a = i * 2 * PI / n
            if (!p.project(cx + r * cos(a), cy + r * sin(a), z, pt)) return
            if (i == 0) path.moveTo(pt[0], pt[1]) else path.lineTo(pt[0], pt[1])
        }
        path.close()
        drawPath(path, color)
    }

    private fun DrawScope.quad(
        p: Projector,
        color: Color,
        x0: Double, y0: Double, z0: Double,
        x1: Double, y1: Double, z1: Double,
        x2: Double, y2: Double, z2: Double,
        x3: Double, y3: Double, z3: Double
    ) {
        path.reset()
        if (!p.project(x0, y0, z0, pt)) return
        path.moveTo(pt[0], pt[1])
        if (!p.project(x1, y1, z1, pt)) return
        path.lineTo(pt[0], pt[1])
        if (!p.project(x2, y2, z2, pt)) return
        path.lineTo(pt[0], pt[1])
        if (!p.project(x3, y3, z3, pt)) return
        path.lineTo(pt[0], pt[1])
        path.close()
        drawPath(path, color)
    }

    private fun DrawScope.tri(
        p: Projector,
        color: Color,
        x0: Double, y0: Double, z0: Double,
        x1: Double, y1: Double, z1: Double,
        x2: Double, y2: Double, z2: Double
    ) {
        path.reset()
        if (!p.project(x0, y0, z0, pt)) return
        path.moveTo(pt[0], pt[1])
        if (!p.project(x1, y1, z1, pt)) return
        path.lineTo(pt[0], pt[1])
        if (!p.project(x2, y2, z2, pt)) return
        path.lineTo(pt[0], pt[1])
        path.close()
        drawPath(path, color)
    }

    private fun DrawScope.line(
        p: Projector,
        color: Color,
        x0: Double, y0: Double, z0: Double,
        x1: Double, y1: Double, z1: Double,
        width: Float
    ) {
        if (!p.project(x0, y0, z0, pt)) return
        val ax = pt[0]
        val ay = pt[1]
        if (!p.project(x1, y1, z1, pt)) return
        drawLine(color, Offset(ax, ay), Offset(pt[0], pt[1]), width)
    }

    companion object {
        const val ROOM = 1.05
        const val LIFT = 0.22
        private const val CONE_BANDS = 12
        private const val FADE_TOP = 0.4
        const val AZIMUTH = 0.7853982

        /** The view's camera: looking slightly down (negative elevation) from this far away. */
        const val ELEVATION = -0.3
        const val CAMERA_DISTANCE = 7.0

        /**
         * Where the diorama's camera is in the tree's own frame (meters, LED coordinates), as
         * `Tree3DPreviewCanvas` places it when it is not being dragged: what a picture projected
         * for the screen should face.
         */
        fun cameraEye(cloud: com.reneclaus.x3dled.core.model.LedCloud): DoubleArray {
            val active = cloud.leds.filter { it.status != com.reneclaus.x3dled.core.model.LedStatus.UNSEEN }
            val zMid = if (active.isEmpty()) 0.85 else active.map { it.z }.average()
            // The canvas puts the camera at depth -distance along its view axis.
            val back = -CAMERA_DISTANCE * cos(ELEVATION)
            return doubleArrayOf(back * sin(AZIMUTH), back * cos(AZIMUTH), zMid - CAMERA_DISTANCE * sin(ELEVATION))
        }

        val CORNERS = arrayOf(doubleArrayOf(-1.0, -1.0), doubleArrayOf(1.0, -1.0), doubleArrayOf(1.0, 1.0), doubleArrayOf(-1.0, 1.0))
    }
}
