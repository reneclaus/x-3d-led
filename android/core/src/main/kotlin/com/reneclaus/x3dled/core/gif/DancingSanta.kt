package com.reneclaus.x3dled.core.gif

import kotlin.math.PI
import kotlin.math.hypot
import kotlin.math.sin

/**
 * A small dancing Santa drawn in code: the picture the projection animation shows until the user
 * picks a GIF. 48 x 64 pixels, [FRAMES] frames of a bounce with swinging arms.
 */
object DancingSanta {
    const val FRAMES = 12
    private const val W = 48
    private const val H = 64
    private const val RED = 0xFFE02020.toInt()
    private const val DARK_RED = 0xFFA01010.toInt()
    private const val WHITE = 0xFFFFFFFF.toInt()
    private const val SKIN = 0xFFFFC9A0.toInt()
    private const val BLACK = 0xFF202020.toInt()
    private const val GOLD = 0xFFFFD020.toInt()

    val frames: GifFrames by lazy {
        GifFrames(W, H, List(FRAMES) { draw(it) }, List(FRAMES) { 90 })
    }

    private fun draw(f: Int): IntArray {
        val img = IntArray(W * H)
        val ph = 2 * PI * f / FRAMES
        val bounce = (sin(2 * ph) * 2.0)
        val sway = sin(ph) * 2.5
        val cx = W / 2.0 + sway
        val top = 6.0 - bounce
        fun disc(x: Double, y: Double, r: Double, c: Int) {
            for (py in 0 until H) for (px in 0 until W) {
                if (hypot(px + 0.5 - x, py + 0.5 - y) <= r) img[py * W + px] = c
            }
        }
        fun rect(x0: Double, y0: Double, x1: Double, y1: Double, c: Int) {
            for (py in 0 until H) for (px in 0 until W) {
                if (px + 0.5 in x0..x1 && py + 0.5 in y0..y1) img[py * W + px] = c
            }
        }
        fun limb(x0: Double, y0: Double, x1: Double, y1: Double, r: Double, c: Int) {
            val n = 24
            for (i in 0..n) disc(x0 + (x1 - x0) * i / n, y0 + (y1 - y0) * i / n, r, c)
        }
        // Legs and boots kick in turn.
        val kickL = sin(ph) * 3.0
        val kickR = -sin(ph) * 3.0
        limb(cx - 5, top + 38, cx - 6 + kickL, top + 50, 3.0, DARK_RED)
        limb(cx + 5, top + 38, cx + 6 + kickR, top + 50, 3.0, DARK_RED)
        rect(cx - 9 + kickL, top + 50, cx - 2 + kickL, top + 54, BLACK)
        rect(cx + 2 + kickR, top + 50, cx + 9 + kickR, top + 54, BLACK)
        // Body, belt, trim.
        disc(cx, top + 30, 12.0, RED)
        rect(cx - 12, top + 31, cx + 12, top + 35, BLACK)
        rect(cx - 3, top + 31, cx + 3, top + 35, GOLD)
        rect(cx - 1.2, top + 20, cx + 1.2, top + 31, WHITE)
        // Arms swing up and down, with mittens.
        val armA = sin(ph + 0.6) * 0.9 + 0.5
        val armB = sin(ph + PI + 0.6) * 0.9 + 0.5
        for ((side, a) in listOf(-1 to armA, 1 to armB)) {
            val sx = cx + side * 10.0
            val sy = top + 24
            val ex = sx + side * 11 * kotlin.math.cos(a)
            val ey = sy - 11 * sin(a)
            limb(sx, sy, ex, ey, 2.8, RED)
            disc(ex, ey, 3.0, WHITE)
        }
        // Head: beard, face, hat.
        disc(cx, top + 15, 8.0, WHITE)
        disc(cx, top + 12, 6.5, SKIN)
        rect(cx - 7, top + 15, cx + 7, top + 17, SKIN)
        disc(cx, top + 19, 6.0, WHITE)
        disc(cx - 2.6, top + 11, 0.9, BLACK)
        disc(cx + 2.6, top + 11, 0.9, BLACK)
        limb(cx - 7, top + 8, cx + 6, top + 1, 5.0, RED)
        limb(cx - 6, top + 4, cx - 12 - sway, top + 8 + bounce, 2.5, RED)
        rect(cx - 8, top + 6, cx + 8, top + 9, WHITE)
        disc(cx - 12.5 - sway, top + 9 + bounce, 2.6, WHITE)
        return img
    }
}
