package com.reneclaus.x3dled.core.phonetrack

import kotlin.math.max
import kotlin.math.min

/** Lit spots found in one camera frame: positions in full-resolution buffer pixels. */
class Spots(
    val count: Int,
    val x: FloatArray,
    val y: FloatArray,
    val peak: FloatArray,
    /** The detector's strength (weaker Hessian eigenvalue), when known. */
    val strength: FloatArray = FloatArray(count)
) {
    companion object {
        val NONE = Spots(0, FloatArray(0), FloatArray(0), FloatArray(0))
    }
}

/**
 * Finds the LEDs in a single camera frame. An LED, even a dim one, is a small round bright dot;
 * most other things that are bright in a lit room are edges, bars and lines (furniture, a crib,
 * pine needles, garland). So after a light blur (about one pixel), a spot is where the brightness
 * curves down steeply in every direction: both eigenvalues of the Hessian are strongly negative
 * ([Config.minStrength], the weaker one), and of similar size ([Config.minRoundness]: an edge or a
 * bar curves in one direction only). Spots weaker than [Config.relStrength] of the frame's strong
 * spots are dropped (faint reflections next to a bright beam).
 *
 * Works on a box-downsampled brightness image ([downsample]).
 */
class SpotFinder(private val config: Config = Config()) {
    data class Config(
        /** Weaker Hessian eigenvalue (brightness units per pixel², after the blur) a spot needs. */
        val minStrength: Float = 5f,
        /** Weaker over stronger eigenvalue: 1 for a round dot, near 0 for an edge or a bar. */
        val minRoundness: Float = 0.4f,
        /** Of the 98th-percentile strength of the frame's spots. */
        val relStrength: Float = 0.08f,
        /** How far the ring around a spot must stay below it, as a share of the spot's contrast. */
        val isolation: Float = 0.3f,
        /** A spot must be the strongest within this many pixels. */
        val radius: Int = 2,
        val maxSpots: Int = 1000
    )

    private var blur = FloatArray(0)
    private var tmp = FloatArray(0)
    private var curve = FloatArray(0)

    /**
     * @param img brightness, `w * h` values, as from [downsample].
     * @param scale buffer pixels per image pixel (the downsampling step).
     */
    fun find(img: FloatArray, w: Int, h: Int, scale: Int): Spots {
        val r = config.radius
        val m = maxOf(r, RING) + 2
        if (w <= 2 * m || h <= 2 * m) return Spots.NONE
        val n = w * h
        if (blur.size < n) {
            blur = FloatArray(n)
            tmp = FloatArray(n)
            curve = FloatArray(n)
        }
        blur(img, w, h)
        // Per pixel: the stronger curvature (-l1, for picking the center) where the pixel is blob-like.
        val g = blur
        java.util.Arrays.fill(curve, 0, n, 0f)
        for (y in 1 until h - 1) {
            val row = y * w
            for (x in 1 until w - 1) {
                val i = row + x
                val c = g[i]
                val fxx = g[i - 1] - 2 * c + g[i + 1]
                val fyy = g[i - w] - 2 * c + g[i + w]
                if (fxx >= 0f || fyy >= 0f) continue
                val fxy = 0.25f * (g[i - w - 1] + g[i + w + 1] - g[i - w + 1] - g[i + w - 1])
                val half = 0.5f * (fxx + fyy)
                val disc = kotlin.math.sqrt(0.25f * (fxx - fyy) * (fxx - fyy) + fxy * fxy)
                val l1 = half - disc // the more negative
                val l2 = half + disc
                if (-l2 < config.minStrength || l2 > config.minRoundness * l1) continue
                curve[i] = -l2
            }
        }
        val cand = ArrayList<Int>()
        for (y in m until h - m) {
            val row = y * w
            for (x in m until w - m) {
                val v = curve[row + x]
                if (v <= 0f || !isMax(curve, w, x, y, r, v)) continue
                if (!isolated(g, w, x, y)) continue
                cand.add(row + x)
            }
        }
        if (cand.isEmpty()) return Spots.NONE
        val str = FloatArray(cand.size) { curve[cand[it]] }
        val sorted = str.copyOf().also { it.sort() }
        val floor = max(config.minStrength, config.relStrength * sorted[((sorted.size - 1) * 0.98).toInt()])
        val order = cand.indices.filter { str[it] >= floor }.sortedByDescending { str[it] }
        val k = min(order.size, config.maxSpots)
        val xs = FloatArray(k)
        val ys = FloatArray(k)
        val ps = FloatArray(k)
        val ss = FloatArray(k)
        for (j in 0 until k) {
            ss[j] = str[order[j]]
            var i = cand[order[j]]
            // Center on the brightest blurred pixel next to it, then a parabola through its neighbors.
            var best = g[i]
            var bi = i
            for (dy in -1..1) for (dx in -1..1) {
                val q = i + dy * w + dx
                if (g[q] > best) {
                    best = g[q]
                    bi = q
                }
            }
            i = bi
            val px = i % w
            val py = i / w
            fun off(a: Float, b: Float, c: Float): Float {
                val d = a - 2 * b + c
                return if (d < 0f) (0.5f * (a - c) / d).coerceIn(-0.5f, 0.5f) else 0f
            }
            val ox = off(g[i - 1], g[i], g[i + 1])
            val oy = off(g[i - w], g[i], g[i + w])
            xs[j] = ((px + 0.5f + ox) * scale)
            ys[j] = ((py + 0.5f + oy) * scale)
            var pk = 0f
            for (dy in -1..1) for (dx in -1..1) pk = max(pk, img[i + dy * w + dx])
            ps[j] = pk
        }
        return Spots(k, xs, ys, ps, ss)
    }

    /** Binomial [1 4 6 4 1] / 16 blur in both directions (sigma about one pixel) into [blur]. */
    private fun blur(img: FloatArray, w: Int, h: Int) {
        for (y in 0 until h) {
            val row = y * w
            for (x in 0 until w) {
                val a = img[row + (x - 2).coerceAtLeast(0)]
                val b = img[row + (x - 1).coerceAtLeast(0)]
                val c = img[row + x]
                val d = img[row + (x + 1).coerceAtMost(w - 1)]
                val e = img[row + (x + 2).coerceAtMost(w - 1)]
                tmp[row + x] = (a + 4 * b + 6 * c + 4 * d + e) * (1f / 16)
            }
        }
        for (y in 0 until h) {
            val r0 = (y - 2).coerceAtLeast(0) * w
            val r1 = (y - 1).coerceAtLeast(0) * w
            val r2 = y * w
            val r3 = (y + 1).coerceAtMost(h - 1) * w
            val r4 = (y + 2).coerceAtMost(h - 1) * w
            for (x in 0 until w) {
                blur[r2 + x] = (tmp[r0 + x] + 4 * tmp[r1 + x] + 6 * tmp[r2 + x] + 4 * tmp[r3 + x] + tmp[r4 + x]) * (1f / 16)
            }
        }
    }

    /**
     * Whether the blurred brightness falls away on every side: the brightest pixel on the ring
     * [RING] pixels out must be well below the center (a bar's end or a string of beads keeps
     * one side bright).
     */
    private fun isolated(g: FloatArray, w: Int, x: Int, y: Int): Boolean {
        var c = g[y * w + x]
        for (dy in -1..1) for (dx in -1..1) c = max(c, g[(y + dy) * w + x + dx])
        var lo = Float.MAX_VALUE
        var hi = -Float.MAX_VALUE
        for (d in -RING..RING) {
            val a = g[(y - RING) * w + x + d]
            val b = g[(y + RING) * w + x + d]
            val e = g[(y + d) * w + x - RING]
            val f = g[(y + d) * w + x + RING]
            lo = min(lo, min(min(a, b), min(e, f)))
            hi = max(hi, max(max(a, b), max(e, f)))
        }
        return c - hi >= config.isolation * (c - lo)
    }

    private fun isMax(img: FloatArray, w: Int, x: Int, y: Int, r: Int, v: Float): Boolean {
        for (dy in -r..r) {
            val row = (y + dy) * w
            for (dx in -r..r) {
                if (dx == 0 && dy == 0) continue
                val u = img[row + x + dx]
                // Ties go to the first pixel in scan order, so a flat-topped spot gives one maximum.
                if (u > v || (u == v && (dy < 0 || (dy == 0 && dx < 0)))) return false
            }
        }
        return true
    }

    companion object {
        private const val RING = 3

        /**
         * Box-averages a Y plane by [step] into [out] (`(width / step) * (height / step)` values);
         * returns it (allocating when [out] is too small).
         */
        fun downsample(
            luma: ByteArray,
            width: Int,
            height: Int,
            rowStride: Int,
            step: Int,
            out: FloatArray? = null
        ): FloatArray {
            val gw = width / step
            val gh = height / step
            val dst = if (out != null && out.size >= gw * gh) out else FloatArray(gw * gh)
            val inv = 1f / (step * step)
            for (gy in 0 until gh) {
                for (gx in 0 until gw) {
                    var s = 0
                    for (dy in 0 until step) {
                        val row = (gy * step + dy) * rowStride + gx * step
                        for (dx in 0 until step) s += luma[row + dx].toInt() and 0xFF
                    }
                    dst[gy * gw + gx] = s * inv
                }
            }
            return dst
        }
    }
}
