package com.reneclaus.x3dled.core.phonetrack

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

    /** Slot of the frame sent last at or before [timeNs], or -1 (newest first: recent times are cheap). */
    private fun slotAt(timeNs: Long): Int {
        for (k in 1..count) {
            val s = Math.floorMod(next - k, SLOTS)
            if (times[s] <= timeNs) return if (frames[s] != null) s else -1
        }
        return -1
    }

    /** Copies the frame sent last at or before [timeNs] into [out]; false if none is kept. */
    @Synchronized
    fun sentAt(timeNs: Long, out: ByteArray): Boolean {
        val s = slotAt(timeNs)
        if (s < 0) return false
        val f = frames[s]!!
        System.arraycopy(f, 0, out, 0, minOf(f.size, out.size))
        return true
    }

    /** LED [led]'s brightest channel in the frame sent last at or before [timeNs]; -1 if none. */
    @Synchronized
    fun levelAt(timeNs: Long, led: Int): Int {
        val s = slotAt(timeNs)
        if (s < 0) return -1
        val f = frames[s]!!
        val o = 3 * led
        if (o + 2 >= f.size) return -1
        return maxOf(f[o].toInt() and 0xFF, f[o + 1].toInt() and 0xFF, f[o + 2].toInt() and 0xFF)
    }

    /**
     * Channel-wise maximum of the frames sent between [fromNs] and [toNs], counting the one
     * already sent at [fromNs], into [out]; false if none.
     */
    @Synchronized
    fun maxOver(fromNs: Long, toNs: Long, out: ByteArray): Boolean {
        var any = false
        java.util.Arrays.fill(out, 0)
        for (k in 1..count) {
            val s = Math.floorMod(next - k, SLOTS)
            val t = times[s]
            if (t > toNs) continue
            val f = frames[s] ?: continue
            for (i in 0 until minOf(f.size, out.size)) {
                val v = f[i].toInt() and 0xFF
                if (v > (out[i].toInt() and 0xFF)) out[i] = v.toByte()
            }
            any = true
            if (t <= fromNs) break
        }
        return any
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
