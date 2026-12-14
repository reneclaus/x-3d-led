package com.x3dled.core.flashlight

/**
 * Where the lit tree is in a camera frame: [cx], [cy] are the center of its bounding box and
 * [spanX], [spanY] its size, all as fractions of the image (center offsets run -0.5..0.5, x to
 * the right, y downward). [touchesEdge] means the tree is cut off by the frame.
 */
data class TreeBlob(
    val cx: Double,
    val cy: Double,
    val spanX: Double,
    val spanY: Double,
    val touchesEdge: Boolean
)

/**
 * Finds the glowing tree in a camera luma image: it is the extent of the pixels clearly brighter
 * than the background, ignoring a few stray pixels at the extremes.
 */
object TreeBlobDetector {
    fun detect(
        luma: ByteArray,
        width: Int,
        height: Int,
        rowStride: Int = width,
        step: Int = 4
    ): TreeBlob? {
        val gw = width / step
        val gh = height / step
        if (gw < 8 || gh < 8) return null
        val grid = IntArray(gw * gh)
        val hist = IntArray(256)
        for (gy in 0 until gh) {
            val row = gy * step * rowStride
            for (gx in 0 until gw) {
                val v = luma[row + gx * step].toInt() and 0xFF
                grid[gy * gw + gx] = v
                hist[v]++
            }
        }
        val total = gw * gh
        val median = percentile(hist, total, 0.5)
        val top = percentile(hist, total, 0.995)
        if (top - median < 20) return null
        val thresh = median + maxOf(12.0, 0.08 * (top - median))

        val xs = IntArray(total)
        val ys = IntArray(total)
        var n = 0
        for (gy in 0 until gh) {
            for (gx in 0 until gw) {
                if (grid[gy * gw + gx] > thresh) {
                    xs[n] = gx
                    ys[n] = gy
                    n++
                }
            }
        }
        if (n < 12) return null
        val sx = xs.copyOf(n).also { it.sort() }
        val sy = ys.copyOf(n).also { it.sort() }
        val lo = (n * 0.02).toInt()
        val hi = (n * 0.98).toInt().coerceAtMost(n - 1)
        val x0 = sx[lo]
        val x1 = sx[hi]
        val y0 = sy[lo]
        val y1 = sy[hi]
        return TreeBlob(
            cx = (x0 + x1 + 1) / 2.0 / gw - 0.5,
            cy = (y0 + y1 + 1) / 2.0 / gh - 0.5,
            spanX = (x1 - x0 + 1).toDouble() / gw,
            spanY = (y1 - y0 + 1).toDouble() / gh,
            touchesEdge = x0 <= 1 || y0 <= 1 || x1 >= gw - 2 || y1 >= gh - 2
        )
    }

    private fun percentile(hist: IntArray, total: Int, p: Double): Double {
        val target = total * p
        var acc = 0
        for (v in hist.indices) {
            acc += hist[v]
            if (acc >= target) return v.toDouble()
        }
        return 255.0
    }
}
