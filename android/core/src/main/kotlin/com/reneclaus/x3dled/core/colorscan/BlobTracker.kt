package com.reneclaus.x3dled.core.colorscan

import kotlin.math.floor

/**
 * Frame-to-frame tracking of always-lit LED blobs (reference: `sim/colorscan/tracker.py`).
 *
 * Each frame's motion is estimated as one global image shift: the median displacement of mutual
 * nearest neighbors within [rCoarse] between consecutive frames. Live tracks are predicted along
 * the shift accumulated since they were last seen and take the closest blob within [rTight]
 * (closest pairs first, one blob per track). A track survives [maxGap] frames without a blob.
 */
class BlobTracker(
    private val rTight: Float = 5f,
    private val rCoarse: Float = 40f,
    private val maxGap: Int = 3,
    private val minShiftPairs: Int = 8
) {
    private var frame = 0
    private var nextId = 0
    private var cumX = 0.0
    private var cumY = 0.0

    // active tracks
    private var aId = IntArray(1024)
    private var aX = FloatArray(1024)
    private var aY = FloatArray(1024)
    private var aCumX = DoubleArray(1024)
    private var aCumY = DoubleArray(1024)
    private var aFrame = IntArray(1024)
    private var aN = 0

    private var prevX = FloatArray(0)
    private var prevY = FloatArray(0)
    private var prevN = 0

    var lastShiftX = 0f
        private set
    var lastShiftY = 0f
        private set

    /**
     * Ends every track and forgets the previous frame (no motion estimate against it): the next
     * frame's blobs all start new tracks. For a break in the frames, such as a paused scan.
     */
    fun reset() {
        aN = 0
        prevN = 0
    }

    /** Track ids for blobs `(xs[i], ys[i])`, `i < n`. Ids are never reused. */
    fun update(xs: FloatArray, ys: FloatArray, n: Int): IntArray {
        val (sx, sy) = globalShift(xs, ys, n)
        lastShiftX = sx
        lastShiftY = sy
        cumX += sx
        cumY += sy
        // expire
        var w = 0
        for (i in 0 until aN) {
            if (aFrame[i] >= frame - maxGap) {
                if (w != i) copyActive(i, w)
                w++
            }
        }
        aN = w
        val ids = IntArray(n) { -1 }
        if (n > 0 && aN > 0) {
            val px = FloatArray(aN)
            val py = FloatArray(aN)
            for (i in 0 until aN) {
                px[i] = (aX[i] + (cumX - aCumX[i])).toFloat()
                py[i] = (aY[i] + (cumY - aCumY[i])).toFloat()
            }
            val grid = Grid(px, py, aN, rTight)
            val cand = ArrayList<Long>(n)
            val candD = FloatArray(n)
            val candJ = IntArray(n)
            var nc = 0
            for (i in 0 until n) {
                val j = grid.nearest(xs[i], ys[i], rTight)
                if (j >= 0) {
                    candJ[i] = j
                    candD[i] = dist2(xs[i], ys[i], px[j], py[j])
                    cand.add(i.toLong())
                    nc++
                } else {
                    candJ[i] = -1
                }
            }
            val order = cand.map { it.toInt() }.sortedBy { candD[it] }
            val used = BooleanArray(aN)
            for (i in order) {
                val j = candJ[i]
                if (!used[j]) {
                    used[j] = true
                    ids[i] = aId[j]
                    aX[j] = xs[i]
                    aY[j] = ys[i]
                    aCumX[j] = cumX
                    aCumY[j] = cumY
                    aFrame[j] = frame
                }
            }
        }
        for (i in 0 until n) {
            if (ids[i] < 0) {
                ids[i] = nextId++
                ensureCapacity(aN + 1)
                aId[aN] = ids[i]
                aX[aN] = xs[i]
                aY[aN] = ys[i]
                aCumX[aN] = cumX
                aCumY[aN] = cumY
                aFrame[aN] = frame
                aN++
            }
        }
        if (n > 0) {
            prevX = xs.copyOf(n)
            prevY = ys.copyOf(n)
            prevN = n
        }
        frame++
        return ids
    }

    private fun globalShift(xs: FloatArray, ys: FloatArray, n: Int): Pair<Float, Float> {
        if (prevN < minShiftPairs || n < minShiftPairs) return 0f to 0f
        val gPrev = Grid(prevX, prevY, prevN, rCoarse)
        val gCur = Grid(xs, ys, n, rCoarse)
        val dx = ArrayList<Float>()
        val dy = ArrayList<Float>()
        for (i in 0 until n) {
            val j = gPrev.nearest(xs[i], ys[i], rCoarse)
            if (j < 0) continue
            if (gCur.nearest(prevX[j], prevY[j], rCoarse) != i) continue
            dx.add(xs[i] - prevX[j])
            dy.add(ys[i] - prevY[j])
        }
        if (dx.size < minShiftPairs) return 0f to 0f
        return median(dx) to median(dy)
    }

    private fun copyActive(from: Int, to: Int) {
        aId[to] = aId[from]
        aX[to] = aX[from]
        aY[to] = aY[from]
        aCumX[to] = aCumX[from]
        aCumY[to] = aCumY[from]
        aFrame[to] = aFrame[from]
    }

    private fun ensureCapacity(need: Int) {
        if (need <= aId.size) return
        val cap = need * 2
        aId = aId.copyOf(cap)
        aX = aX.copyOf(cap)
        aY = aY.copyOf(cap)
        aCumX = aCumX.copyOf(cap)
        aCumY = aCumY.copyOf(cap)
        aFrame = aFrame.copyOf(cap)
    }

    /** Uniform hash grid over points for radius-limited nearest-neighbor queries. */
    private class Grid(private val xs: FloatArray, private val ys: FloatArray, n: Int, cell: Float) {
        private val inv = 1f / cell
        private val map = HashMap<Long, IntArrayList>(n * 2)

        init {
            for (i in 0 until n) map.getOrPut(key(cx(xs[i]), cx(ys[i]))) { IntArrayList() }.add(i)
        }

        private fun cx(v: Float) = floor(v * inv).toInt()

        private fun key(a: Int, b: Int) = (a.toLong() shl 32) xor (b.toLong() and 0xffffffffL)

        fun nearest(x: Float, y: Float, r: Float): Int {
            val gx = cx(x)
            val gy = cx(y)
            var best = -1
            var bd = r * r
            for (ox in -1..1) for (oy in -1..1) {
                val l = map[key(gx + ox, gy + oy)] ?: continue
                for (k in 0 until l.size) {
                    val j = l.data[k]
                    val d = dist2(x, y, xs[j], ys[j])
                    if (d < bd || (d == bd && best >= 0 && j < best)) {
                        bd = d
                        best = j
                    }
                }
            }
            return best
        }
    }

    private class IntArrayList {
        var data = IntArray(4)
        var size = 0

        fun add(v: Int) {
            if (size == data.size) data = data.copyOf(size * 2)
            data[size++] = v
        }
    }

    private companion object {
        fun dist2(ax: Float, ay: Float, bx: Float, by: Float): Float {
            val dx = ax - bx
            val dy = ay - by
            return dx * dx + dy * dy
        }

        fun median(l: ArrayList<Float>): Float {
            l.sort()
            val m = l.size / 2
            return if (l.size % 2 == 1) l[m] else 0.5f * (l[m - 1] + l[m])
        }
    }
}
