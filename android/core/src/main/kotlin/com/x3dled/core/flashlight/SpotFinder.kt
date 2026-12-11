package com.x3dled.core.flashlight

import kotlin.math.max
import kotlin.math.min

/** Lit spots found in one camera frame: positions in full-resolution buffer pixels. */
class Spots(val count: Int, val x: FloatArray, val y: FloatArray, val peak: FloatArray) {
    companion object {
        val NONE = Spots(0, FloatArray(0), FloatArray(0), FloatArray(0))
    }
}

/**
 * Finds the LEDs in a single camera frame: local brightness maxima that stand out from their
 * surroundings. Works on a box-downsampled brightness image ([downsample]); a spot must be the
 * brightest pixel within [Config.radius] and exceed the darkest pixel on the ring just outside
 * that by [Config.minContrast] (so a lit wall or lamp, which is bright but flat, gives no spots),
 * and be at least [Config.relPeak] of the frame's strong spots (so faint reflections of a bright
 * beam drop out).
 */
class SpotFinder(private val config: Config = Config()) {
    data class Config(
        val radius: Int = 2,
        val minContrast: Float = 10f,
        val relPeak: Float = 0.05f,
        val maxSpots: Int = 1000
    )

    /**
     * @param img brightness, `w * h` values, as from [downsample].
     * @param scale buffer pixels per image pixel (the downsampling step).
     */
    fun find(img: FloatArray, w: Int, h: Int, scale: Int): Spots {
        val r = config.radius
        val ring = r + 1
        if (w <= 2 * ring || h <= 2 * ring) return Spots.NONE
        // Candidates: local maxima with enough contrast against the ring around them.
        val cx = ArrayList<Int>()
        val contrast = ArrayList<Float>()
        for (y in ring until h - ring) {
            val row = y * w
            for (x in ring until w - ring) {
                val v = img[row + x]
                if (v < config.minContrast) continue
                if (!isMax(img, w, x, y, r, v)) continue
                var lo = Float.MAX_VALUE
                for (d in -ring..ring) {
                    lo = min(lo, img[(y - ring) * w + x + d])
                    lo = min(lo, img[(y + ring) * w + x + d])
                    lo = min(lo, img[(y + d) * w + x - ring])
                    lo = min(lo, img[(y + d) * w + x + ring])
                }
                val c = v - lo
                if (c < config.minContrast) continue
                cx.add(row + x)
                contrast.add(c)
            }
        }
        if (cx.isEmpty()) return Spots.NONE
        val sorted = contrast.toFloatArray().also { it.sort() }
        val top = sorted[((sorted.size - 1) * 0.98).toInt()]
        val floor = max(config.minContrast, config.relPeak * top)
        val order = cx.indices.filter { contrast[it] >= floor }.sortedByDescending { contrast[it] }
        val n = min(order.size, config.maxSpots)
        val xs = FloatArray(n)
        val ys = FloatArray(n)
        val ps = FloatArray(n)
        for (k in 0 until n) {
            val i = cx[order[k]]
            val px = i % w
            val py = i / w
            val v = img[i]
            val base = v - contrast[order[k]]
            // Centroid of the part above half height.
            val half = base + 0.5f * (v - base)
            var sw = 0.0
            var sx = 0.0
            var sy = 0.0
            for (dy in -r..r) {
                for (dx in -r..r) {
                    val wv = img[(py + dy) * w + px + dx] - half
                    if (wv <= 0f) continue
                    sw += wv
                    sx += wv * (px + dx + 0.5)
                    sy += wv * (py + dy + 0.5)
                }
            }
            val fx = if (sw > 0) sx / sw else px + 0.5
            val fy = if (sw > 0) sy / sw else py + 0.5
            xs[k] = (fx * scale).toFloat()
            ys[k] = (fy * scale).toFloat()
            ps[k] = v
        }
        return Spots(n, xs, ys, ps)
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
