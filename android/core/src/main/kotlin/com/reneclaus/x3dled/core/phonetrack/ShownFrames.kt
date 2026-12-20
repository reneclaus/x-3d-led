package com.reneclaus.x3dled.core.phonetrack

/**
 * The frames sent to the tree, by send time (System.nanoTime clock): what each LED was told to
 * show. The tree shows a frame some latency after it is sent ([LatencyEstimator]).
 */
interface ShownFrames {
    /** Copies the frame sent last at or before [timeNs] into [out] (3 bytes per LED); false if none. */
    fun sentAt(timeNs: Long, out: ByteArray): Boolean

    /**
     * Channel-wise maximum of the frames sent between [fromNs] and [toNs], counting the one already
     * sent at [fromNs], into [out]; false if none.
     */
    fun maxOver(fromNs: Long, toNs: Long, out: ByteArray): Boolean

    /** LED [led]'s brightest channel in the frame sent last at or before [timeNs]; -1 if none. */
    fun levelAt(timeNs: Long, led: Int): Int
}

/** [ShownFrames] over what the app sent lately ([SentFrames], recorded by the playback loop). */
object SentShownFrames : ShownFrames {
    override fun sentAt(timeNs: Long, out: ByteArray) = com.reneclaus.x3dled.core.phonetrack.SentFrames.sentAt(timeNs, out)

    override fun maxOver(fromNs: Long, toNs: Long, out: ByteArray) = com.reneclaus.x3dled.core.phonetrack.SentFrames.maxOver(fromNs, toNs, out)

    override fun levelAt(timeNs: Long, led: Int) = com.reneclaus.x3dled.core.phonetrack.SentFrames.levelAt(timeNs, led)
}

/** [ShownFrames] over recorded frames (sorted by time): replays, the simulator and tests. */
class ListShownFrames(initialCapacity: Int = 1024) : ShownFrames {
    private var times = LongArray(initialCapacity)
    private val frames = ArrayList<ByteArray>(initialCapacity)

    val size: Int get() = frames.size

    /** Adds a frame sent at [timeNs] (not before the last one). */
    fun add(timeNs: Long, rgb: ByteArray) {
        if (frames.size == times.size) times = times.copyOf(times.size * 2)
        times[frames.size] = timeNs
        frames.add(rgb)
    }

    /** Index of the last frame sent at or before [t], or -1. */
    private fun at(t: Long): Int {
        var lo = 0
        var hi = frames.size - 1
        var best = -1
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            if (times[mid] <= t) {
                best = mid
                lo = mid + 1
            } else {
                hi = mid - 1
            }
        }
        return best
    }

    override fun sentAt(timeNs: Long, out: ByteArray): Boolean {
        val i = at(timeNs)
        if (i < 0) return false
        val f = frames[i]
        System.arraycopy(f, 0, out, 0, minOf(f.size, out.size))
        return true
    }

    override fun levelAt(timeNs: Long, led: Int): Int {
        val i = at(timeNs)
        if (i < 0) return -1
        val f = frames[i]
        val o = 3 * led
        if (o + 2 >= f.size) return -1
        return maxOf(f[o].toInt() and 0xFF, f[o + 1].toInt() and 0xFF, f[o + 2].toInt() and 0xFF)
    }

    override fun maxOver(fromNs: Long, toNs: Long, out: ByteArray): Boolean {
        var i = at(toNs)
        if (i < 0) return false
        java.util.Arrays.fill(out, 0)
        while (i >= 0) {
            val f = frames[i]
            for (k in 0 until minOf(f.size, out.size)) {
                val v = f[k].toInt() and 0xFF
                if (v > (out[k].toInt() and 0xFF)) out[k] = v.toByte()
            }
            if (times[i] <= fromNs) break
            i--
        }
        return true
    }

    /** Drops frames sent before [timeNs] except the one showing then (keeps memory bounded). */
    fun trimBefore(timeNs: Long) {
        val i = at(timeNs)
        if (i <= 0) return
        val keep = frames.size - i
        System.arraycopy(times, i, times, 0, keep)
        frames.subList(0, i).clear()
    }
}

/**
 * What the tree showed while a frame was exposed, per LED: the brightest channel over the
 * exposure (with rolling shutter and timing slack), and the color at mid-exposure, which is
 * [ambiguous] when the LED changed color or brightness during the exposure.
 */
class LitInfo(val level: IntArray, val rgb: ByteArray, val ambiguous: BooleanArray) {
    fun lit(led: Int, minLevel: Int) = level[led] >= minLevel

    companion object {
        /**
         * @param latencyNs from sending a frame to the tree showing it.
         * @param slackNs extra time allowed on either side (network and display jitter).
         */
        fun of(frames: ShownFrames, f: SpotFrame, ledCount: Int, latencyNs: Long, slackNs: Long = 8_000_000L): LitInfo? {
            val half = f.exposureNs / 2 + f.rollingSkewNs / 2
            val maxRgb = ByteArray(3 * ledCount)
            if (!frames.maxOver(f.timeNs - half - latencyNs - slackNs, f.timeNs + half - latencyNs + slackNs, maxRgb)) return null
            val mid = ByteArray(3 * ledCount)
            if (!frames.sentAt(f.timeNs - latencyNs, mid)) return null
            val level = IntArray(ledCount)
            val amb = BooleanArray(ledCount)
            for (i in 0 until ledCount) {
                val r = maxRgb[3 * i].toInt() and 0xFF
                val g = maxRgb[3 * i + 1].toInt() and 0xFF
                val b = maxRgb[3 * i + 2].toInt() and 0xFF
                level[i] = maxOf(r, g, b)
                val mr = mid[3 * i].toInt() and 0xFF
                val mg = mid[3 * i + 1].toInt() and 0xFF
                val mb = mid[3 * i + 2].toInt() and 0xFF
                // Ambiguous: the color shown at mid-exposure is not what the window's brightest
                // channels say (it changed during the exposure).
                amb[i] = maxOf(mr, mg, mb) * 1.4 + 4 < level[i] || ColorGate.chromaDist(mr, mg, mb, r, g, b) > 0.06
            }
            return LitInfo(level, mid, amb)
        }
    }
}
