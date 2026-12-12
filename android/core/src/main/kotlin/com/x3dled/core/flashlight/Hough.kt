package com.x3dled.core.flashlight

import kotlin.math.sqrt

/**
 * One Hough vote of the [PassiveLocalizer]'s search: for each (azimuth, distance) cell of eye
 * positions around the trunk, every spot–LED pair votes for the one (height, heading) it fits,
 * and the cell's best (height, heading) bin, scored against its neighbours in heading, is kept.
 *
 * Spots are given by the tangent of their elevation ([te]) and their bearing in heading bins
 * ([bs], sorted ascending); LEDs as `x, y, z` triples. Cells are indexed `a * nDist + d`.
 */
class HoughJob(
    val nSpots: Int,
    val te: DoubleArray,
    val bs: DoubleArray,
    val nLeds: Int,
    val leds: DoubleArray,
    /** The azimuths (radians) and distances (m) searched. */
    val azs: DoubleArray,
    val dists: DoubleArray,
    /** Per distance, the lowest height row outside the tree (eyes inside it are not searched). */
    val firstRow: IntArray,
    val nH: Int,
    val hMin: Double,
    val hStep: Double,
    /** Heading bins in a turn, and their width (radians). */
    val nY: Int,
    val yawStep: Double,
    /** With a heading hint, its bin and the window's half-width in bins; else -1. */
    val hintBin: Int,
    val tolBins: Int,
    /** A cell is compared with this many heading bins on each side. */
    val nbr: Int,
    /** An LED votes only if at most this far behind the trunk as seen from the cell's azimuth. */
    val backM: Double
) {
    val nAz get() = azs.size
    val nDist get() = dists.size
    val cells get() = azs.size * dists.size

    /** Heading bins open to votes, and the first of them. */
    val len get() = if (hintBin < 0) nY else minOf(nY, 2 * tolBins + 1)
    val start get() = if (hintBin >= 0) hintBin - tolBins + nY else 0
    val circular get() = hintBin < 0 || len == nY
}

/** Where a [HoughJob]'s results go, per cell: the score, the best bin (`row * nY + yawBin`) and its votes. */
class HoughResult(n: Int) {
    var best = IntArray(n)
    var cell = IntArray(n)
    var votes = IntArray(n)

    fun ensure(n: Int) {
        if (best.size < n) {
            best = IntArray(n)
            cell = IntArray(n)
            votes = IntArray(n)
        }
    }
}

/** Runs [HoughJob]s: on the CPU ([CpuHoughVoter]) or a GPU (the app's `GlPoseScorer`). */
interface HoughVoter {
    fun vote(job: HoughJob, out: HoughResult)
}

/** The CPU vote, optionally split by azimuth over a thread pool. */
class CpuHoughVoter(private val pool: java.util.concurrent.ExecutorService? = null, private val parts: Int = 1) : HoughVoter {
    override fun vote(job: HoughJob, out: HoughResult) {
        out.ensure(job.cells)
        if (pool == null || parts <= 1) {
            scan(job, 0, job.nAz, out)
        } else {
            (0 until parts).map { p -> pool.submit { scan(job, p * job.nAz / parts, (p + 1) * job.nAz / parts, out) } }.forEach { it.get() }
        }
    }

    private fun scan(job: HoughJob, a0: Int, a1: Int, out: HoughResult) {
        val nl = job.nLeds
        val ns = job.nSpots
        val nH = job.nH
        val nY = job.nY
        val te = job.te
        val bs = job.bs
        val leds = job.leds
        val hintBin = job.hintBin
        val tolBins = job.tolBins
        val acc = IntArray(nY * nH)
        val rows = IntArray(nH)
        val rho = DoubleArray(nl)
        val bl = DoubleArray(nl)
        val invH = 1.0 / job.hStep
        val prefix = IntArray(nY + 1)
        val nbr = job.nbr
        val seg = IntArray(12)
        val side = BooleanArray(nl)
        val start = job.start
        val len = job.len
        val circular = job.circular
        for (a in a0 until a1) {
            val az = job.azs[a]
            val ca = kotlin.math.cos(az)
            val sa = kotlin.math.sin(az)
            for (j in 0 until nl) side[j] = leds[3 * j] * ca + leds[3 * j + 1] * sa >= -job.backM
            for ((di, d) in job.dists.withIndex()) {
                val r0 = job.firstRow[di]
                val ex = d * ca
                val ey = d * sa
                for (j in 0 until nl) {
                    val dx = leds[3 * j] - ex
                    val dy = leds[3 * j + 1] - ey
                    rho[j] = sqrt(dx * dx + dy * dy)
                    bl[j] = fastAtan2(dy, dx) / job.yawStep
                }
                java.util.Arrays.fill(acc, 0)
                java.util.Arrays.fill(rows, 0)
                for (j in 0 until nl) {
                    if (!side[j]) continue
                    val zj = (leds[3 * j + 2] - job.hMin) * invH
                    val rj = rho[j] * invH
                    val bj = bl[j] + nY // keep the difference positive
                    // The spots that can pair with this LED: all, or with a heading hint only
                    // those whose bearing puts the pair inside the window.
                    var nSeg = 0
                    if (hintBin < 0) {
                        seg[0] = 0
                        seg[1] = ns
                        nSeg = 1
                    } else {
                        val cen = bl[j] - hintBin
                        for (off in -2..2) {
                            val lo = cen - tolBins - 1 + off * nY
                            val hi = cen + tolBins + 1 + off * nY
                            if (hi < -nY || lo > nY) continue
                            val sa0 = lowerBound(bs, ns, lo)
                            val sb0 = lowerBound(bs, ns, hi)
                            if (sb0 > sa0) {
                                seg[2 * nSeg] = sa0
                                seg[2 * nSeg + 1] = sb0
                                nSeg++
                            }
                        }
                    }
                    for (sg in 0 until nSeg) for (i in seg[2 * sg] until seg[2 * sg + 1]) {
                        val hf = zj - rj * te[i]
                        if (hf < r0 || hf >= nH) continue
                        var yb = (bj - bs[i]).toInt()
                        if (yb >= nY) yb -= nY
                        if (yb >= nY) yb -= nY
                        if (yb < 0) yb += nY
                        if (hintBin >= 0) {
                            var dd = yb - hintBin
                            if (dd < 0) dd = -dd
                            if (dd > nY - dd) dd = nY - dd
                            if (dd > tolBins) continue
                        }
                        val hb = hf.toInt()
                        acc[hb * nY + yb]++
                        rows[hb]++
                    }
                }
                // Wrong pairs pile up broadly (the camera points at the tree, so most pairs agree
                // roughly on the heading); right pairs pile up in one cell. Score a cell by how
                // far it stands above its neighbours in heading.
                var best = 0.0
                var bestCell = 0
                var bestVotes = 0
                for (r in 0 until nH) {
                    if (rows[r] == 0) continue
                    val base = r * nY
                    prefix[0] = 0
                    for (q in 0 until len) prefix[q + 1] = prefix[q] + acc[base + (start + q) % nY]
                    val minV = rows[r].toDouble() / len + 3
                    for (q in 0 until len) {
                        val v = acc[base + (start + q) % nY]
                        if (v < minV) continue
                        // Sum over q-W..q+W without q-1..q+1.
                        var sum: Int
                        var cnt: Int
                        if (circular) {
                            sum = ringSum(prefix, len, q - nbr, q + nbr) - ringSum(prefix, len, q - 1, q + 1)
                            cnt = 2 * nbr - 2
                        } else {
                            val lo = maxOf(0, q - nbr)
                            val hi = minOf(len - 1, q + nbr)
                            val lo1 = maxOf(0, q - 1)
                            val hi1 = minOf(len - 1, q + 1)
                            sum = prefix[hi + 1] - prefix[lo] - (prefix[hi1 + 1] - prefix[lo1])
                            cnt = (hi - lo + 1) - (hi1 - lo1 + 1)
                        }
                        val mu = if (cnt > 0) sum.toDouble() / cnt else 0.0
                        val e = v - mu - 2 * sqrt(mu) - 1
                        if (e > best) {
                            best = e
                            bestCell = base + (start + q) % nY
                            bestVotes = v
                        }
                    }
                }
                val k = a * job.nDist + di
                out.best[k] = best.toInt()
                out.cell[k] = bestCell
                out.votes[k] = bestVotes
            }
        }
    }

    private companion object {
        /** First index of sorted [v] (first [n]) whose value is >= [x]. */
        fun lowerBound(v: DoubleArray, n: Int, x: Double): Int {
            var lo = 0
            var hi = n
            while (lo < hi) {
                val mid = (lo + hi) ushr 1
                if (v[mid] < x) lo = mid + 1 else hi = mid
            }
            return lo
        }

        /** Sum of a circular row's cells [lo]..[hi] (may wrap) from its prefix sums. */
        fun ringSum(prefix: IntArray, len: Int, lo: Int, hi: Int): Int {
            var s = 0
            var a = lo
            while (a <= hi) {
                val i = ((a % len) + len) % len
                val run = minOf(hi - a, len - 1 - i)
                s += prefix[i + run + 1] - prefix[i]
                a += run + 1
            }
            return s
        }
    }
}

/** atan2 to about 1e-5 rad, several times faster than the library's. */
internal fun fastAtan2(y: Double, x: Double): Double {
    val ax = kotlin.math.abs(x)
    val ay = kotlin.math.abs(y)
    val mx = maxOf(ax, ay)
    if (mx == 0.0) return 0.0
    val a = minOf(ax, ay) / mx
    val s = a * a
    var r = ((-0.0464964749 * s + 0.15931422) * s - 0.327622764) * s * a + a
    if (ay > ax) r = kotlin.math.PI / 2 - r
    if (x < 0) r = kotlin.math.PI - r
    return if (y < 0) -r else r
}

/** Debug: with a GPU voter, the localizer also votes on the CPU and counts the cells that differ. */
object HoughCheck {
    @JvmStatic @Volatile var enabled = false

    /** The last job voted (for benches). */
    @JvmStatic @Volatile var lastJob: HoughJob? = null

    /** Cells compared, scores off by more than 1, best bins different. */
    @JvmStatic val stats = LongArray(3)
}
