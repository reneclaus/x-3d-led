package com.x3dled.core.flashlight

/**
 * The last second or so of frames the app sent to the tree, with when it sent them, so a camera
 * frame can be matched to what the tree was showing when it was taken ([litMask]). The playback
 * loop records every frame; [listener] lets a recording keep them all.
 */
object SentFrames {
    private const val SLOTS = 96
    private val times = LongArray(SLOTS)
    private val frames = arrayOfNulls<ByteArray>(SLOTS)
    private var next = 0
    private var count = 0

    /** Called with each recorded frame (time, RGB bytes; the array is reused after the call). */
    @Volatile var listener: ((Long, ByteArray) -> Unit)? = null

    @Synchronized
    fun record(timeNs: Long, rgb: ByteArray) {
        val slot = frames[next]?.takeIf { it.size == rgb.size } ?: ByteArray(rgb.size).also { frames[next] = it }
        rgb.copyInto(slot)
        times[next] = timeNs
        next = (next + 1) % SLOTS
        if (count < SLOTS) count++
        listener?.invoke(timeNs, slot)
    }

    @Synchronized
    fun clear() {
        count = 0
        next = 0
    }

    /**
     * Which LEDs were lit (any channel at least [minLevel]) in any frame shown between [fromNs]
     * and [toNs], counting the frame already showing at [fromNs]; null when no frame covers that
     * window (nothing has been sent lately).
     */
    @Synchronized
    fun litMask(fromNs: Long, toNs: Long, ledCount: Int, minLevel: Int = 6): BooleanArray? =
        levels(fromNs, toNs, ledCount)?.let { lv -> BooleanArray(ledCount) { lv[it] >= minLevel } }

    /**
     * Each LED's brightest channel over the frames shown between [fromNs] and [toNs] (as
     * [litMask]); null when no frame covers that window.
     */
    @Synchronized
    fun levels(fromNs: Long, toNs: Long, ledCount: Int): IntArray? {
        if (count == 0) return null
        val out = IntArray(ledCount)
        var any = false
        // Newest first; stop after the frame that was showing at fromNs.
        for (k in 1..count) {
            val s = Math.floorMod(next - k, SLOTS)
            val t = times[s]
            if (t > toNs) continue
            val f = frames[s] ?: continue
            val n = minOf(ledCount, f.size / 3)
            for (i in 0 until n) {
                val r = f[3 * i].toInt() and 0xFF
                val g = f[3 * i + 1].toInt() and 0xFF
                val b = f[3 * i + 2].toInt() and 0xFF
                out[i] = maxOf(out[i], r, g, b)
            }
            any = true
            if (t <= fromNs) break
        }
        return if (any) out else null
    }
}
