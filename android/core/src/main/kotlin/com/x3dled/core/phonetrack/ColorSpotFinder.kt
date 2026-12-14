package com.x3dled.core.phonetrack

import com.x3dled.core.flashlight.SpotFinder
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * The phone tracker's spot detector on the CPU: the reference for the GPU shader the phone runs
 * (`SpotGlPipeline`), used by replays, the simulator and tests.
 *
 * The test for a spot is [SpotFinder]'s (round, isolated dots on a 2x box-downsampled image,
 * tested on the phone's real takes), but on the brightest of R, G and B instead of luma: the
 * flashlight's blue glow is about twice as bright that way. Each spot's colour is measured as the
 * scan's detector does it: the mean of the pixels above half the spot's height over its
 * background that are not saturated (the halo), falling back to the brightness-weighted colour.
 */
class ColorSpotFinder(config: SpotFinder.Config = SpotFinder.Config()) {
    private val finder = SpotFinder(config)
    private var half = FloatArray(0)

    /** @param rgb `w * h * 3` bytes, row-major, rows top first (the camera buffer). */
    fun find(rgb: ByteArray, w: Int, h: Int): RawSpots {
        val hw = w / STEP
        val hh = h / STEP
        if (half.size < hw * hh) half = FloatArray(hw * hh)
        for (gy in 0 until hh) {
            for (gx in 0 until hw) {
                var s = 0
                for (dy in 0 until STEP) for (dx in 0 until STEP) {
                    val o = 3 * ((gy * STEP + dy) * w + gx * STEP + dx)
                    s += maxOf(rgb[o].toInt() and 0xFF, rgb[o + 1].toInt() and 0xFF, rgb[o + 2].toInt() and 0xFF)
                }
                half[gy * hw + gx] = s / (STEP * STEP).toFloat()
            }
        }
        val spots = finder.find(half, hw, hh, STEP)
        val n = spots.count
        val r = FloatArray(n)
        val g = FloatArray(n)
        val b = FloatArray(n)
        val c = FloatArray(3)
        for (i in 0 until n) {
            spotColour(rgb, w, h, spots.x[i], spots.y[i], c)
            r[i] = c[0]
            g[i] = c[1]
            b[i] = c[2]
        }
        return RawSpots(n, spots.x, spots.y, spots.peak, spots.strength, r, g, b)
    }

    companion object {
        const val STEP = 2

        /**
         * The colour of the spot centred at ([cx], [cy]) (buffer pixels), as the GPU shader measures
         * it, into [out] (0..255).
         */
        fun spotColour(rgb: ByteArray, w: Int, h: Int, cx: Float, cy: Float, out: FloatArray) {
            val px = cx.toInt().coerceIn(0, w - 1)
            val py = cy.toInt().coerceIn(0, h - 1)
            fun ch(x: Int, y: Int, c: Int): Float {
                val xx = x.coerceIn(0, w - 1)
                val yy = y.coerceIn(0, h - 1)
                return (rgb[3 * (yy * w + xx) + c].toInt() and 0xFF).toFloat()
            }
            fun mx(x: Int, y: Int) = max(ch(x, y, 0), max(ch(x, y, 1), ch(x, y, 2)))
            var peak = 0f
            for (dy in -1..1) for (dx in -1..1) peak = max(peak, mx(px + dx, py + dy))
            var bg = 0f
            for (k in 0 until 16) {
                val a = k * 0.39269908
                bg += mx(px + (RING * cos(a)).roundToInt(), py + (RING * sin(a)).roundToInt())
            }
            bg /= 16f
            val halfLevel = bg + 0.5f * max(peak - bg, 0f)
            var sw = 0f
            val sc = FloatArray(3)
            val hc = FloatArray(3)
            var hn = 0f
            for (dy in -WIN..WIN) for (dx in -WIN..WIN) {
                val m = mx(px + dx, py + dy)
                val wgt = max(m - halfLevel, 0f)
                for (c in 0 until 3) sc[c] += wgt * ch(px + dx, py + dy, c)
                sw += wgt
                if (m < SATURATED && m >= halfLevel) {
                    for (c in 0 until 3) hc[c] += ch(px + dx, py + dy, c)
                    hn += 1f
                }
            }
            for (c in 0 until 3) {
                out[c] = if (hn > 0f) hc[c] / hn else if (sw > 0f) sc[c] / sw else ch(px, py, c)
            }
        }

        /** Background ring radius and colour window half-size (buffer pixels), as in the shader. */
        const val RING = 8
        const val WIN = 5
        const val SATURATED = 250f

        /**
         * The detector's last step, shared with the GPU path (which finds candidates and leaves
         * this to the CPU): drop candidates weaker than [SpotFinder.Config.relStrength] of the
         * frame's strong ones, sort strongest first and keep at most [SpotFinder.Config.maxSpots].
         */
        fun select(c: RawSpots, config: SpotFinder.Config = SpotFinder.Config()): RawSpots {
            if (c.n == 0) return RawSpots.NONE
            val sorted = c.strength.copyOf(c.n).also { it.sort() }
            val floor = max(config.minStrength, config.relStrength * sorted[((c.n - 1) * 0.98).toInt()])
            val order = (0 until c.n).filter { c.strength[it] >= floor }.sortedByDescending { c.strength[it] }
            val k = min(order.size, config.maxSpots)
            fun pick(a: FloatArray) = FloatArray(k) { a[order[it]] }
            return RawSpots(k, pick(c.px), pick(c.py), pick(c.peak), pick(c.strength), pick(c.r), pick(c.g), pick(c.b))
        }
    }
}
