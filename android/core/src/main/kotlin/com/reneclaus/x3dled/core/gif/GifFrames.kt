package com.reneclaus.x3dled.core.gif

/**
 * An animated picture: [argb] holds one full `width * height` frame per entry (row-major, 0xAARRGGBB,
 * alpha 0 where transparent) and [delaysMs] how long each is shown.
 */
class GifFrames(val width: Int, val height: Int, val argb: List<IntArray>, val delaysMs: List<Int>) {
    init {
        require(argb.isNotEmpty() && argb.size == delaysMs.size) { "frames and delays differ" }
    }

    val totalMs: Long = delaysMs.sumOf { it.toLong() }.coerceAtLeast(1)

    /** The frame showing [timeSec] seconds into the loop (looping). */
    fun frameAt(timeSec: Double): IntArray {
        var ms = ((timeSec * 1000.0).toLong() % totalMs + totalMs) % totalMs
        for (i in argb.indices) {
            if (ms < delaysMs[i]) return argb[i]
            ms -= delaysMs[i]
        }
        return argb.last()
    }

    /** A copy with the longer side at most [maxSide] pixels (box filter): LEDs are far coarser. */
    fun downscaled(maxSide: Int): GifFrames {
        val f = maxOf(width, height) / maxSide
        if (f < 2) return this
        val nw = width / f
        val nh = height / f
        val out =
            argb.map { src ->
                IntArray(nw * nh).also { dst ->
                    for (y in 0 until nh) for (x in 0 until nw) {
                        var a = 0
                        var r = 0
                        var g = 0
                        var b = 0
                        for (dy in 0 until f) for (dx in 0 until f) {
                            val p = src[(y * f + dy) * width + x * f + dx]
                            val pa = p ushr 24
                            a += pa
                            r += ((p shr 16) and 0xFF) * pa
                            g += ((p shr 8) and 0xFF) * pa
                            b += (p and 0xFF) * pa
                        }
                        val n = f * f
                        dst[y * nw + x] =
                            if (a == 0) 0
                            else ((a / n) shl 24) or ((r / a) shl 16) or ((g / a) shl 8) or (b / a)
                    }
                }
            }
        return GifFrames(nw, nh, out, delaysMs)
    }
}
