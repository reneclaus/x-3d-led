package com.reneclaus.x3dled.core.phonetrack

import java.util.concurrent.Callable
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Scores many candidate camera poses against one frame, the inner loop of the
 * [PassiveLocalizer]'s search: for each pose, how many of the frame's spots have a lit LED
 * projecting near them.
 *
 * The frame is given as a label map: each cell holds the index of the nearest spot within the
 * gate of it (or -1), so scoring a pose is one projection and one lookup per LED, and a bit set
 * per pose counts each spot once. Each label also carries the cell's distance to its spot (see
 * [label]), so poses can be scored with gates of their own, below the map's, in one batch. That makes it a good fit for a GPU (one work group per pose); this
 * interface lets the app swap in a GPU scorer while the CPU one serves tests and replays.
 */
interface PoseScorer {
    /**
     * Sets the frame to score against.
     * @param leds lit LED positions, `3 * nLeds` values (tree frame, meters).
     * @param labels `lw * lh` labels (-1 for none, else [label]), row-major.
     * @param nSpots spots in the frame; labels are below this, and at most [MAX_SPOTS].
     * @param intr fx, fy, cx, cy mapping normalized camera coordinates to label cells.
     */
    fun setScene(leds: FloatArray, nLeds: Int, labels: IntArray, lw: Int, lh: Int, nSpots: Int, intr: FloatArray)

    /**
     * Scores [nPoses] poses, 12 values each in [poses] (R row-major, then t; `x_cam = R X + t`),
     * into [out]. With [gates], pose k counts only cells whose distance code (see [label]) is at
     * most `gates[k]`; without, every labeled cell.
     */
    fun score(poses: FloatArray, nPoses: Int, out: IntArray, gates: IntArray? = null)

    fun close() = Unit

    val name: String

    /** Whether large batches are cheap (a GPU): the search then tries more. */
    val parallel: Boolean get() = false

    /** A Hough voter on the same device (a GPU's), or null to vote on the CPU. */
    val hough: HoughVoter? get() = null

    companion object {
        const val MAX_SPOTS = 1024
        const val SPOT_BITS = 10
        const val SPOT_MASK = (1 shl SPOT_BITS) - 1

        /** A cell's distance (squared, in cells) as an integer code, comparable with [gateCode]. */
        fun distCode(d2Cells: Double): Int = (d2Cells * 1024).toInt().coerceAtMost((1 shl (31 - SPOT_BITS)) - 1)

        /** The code a pose's gate (radius in cells) compares against: cells with a code at most this are in. */
        fun gateCode(gateCells: Double): Int = distCode(gateCells * gateCells)

        /** A label: the spot and its distance code. */
        fun label(spot: Int, distCode: Int): Int = spot or (distCode shl SPOT_BITS)
    }
}

/** [PoseScorer] on the CPU, split over [threads] threads. */
class CpuPoseScorer(private val threads: Int = Runtime.getRuntime().availableProcessors().coerceIn(1, 4)) : PoseScorer {
    override val name: String = "cpu x$threads"
    private var leds = FloatArray(0)
    private var nLeds = 0
    private var labels = IntArray(0)
    private var lw = 0
    private var lh = 0
    private var words = 1
    private var fx = 0f
    private var fy = 0f
    private var cx = 0f
    private var cy = 0f
    private val pool: ExecutorService? =
        if (threads > 1) {
            Executors.newFixedThreadPool(threads) { r -> Thread(r, "PoseScorer").apply { isDaemon = true } }
        } else {
            null
        }

    override fun setScene(leds: FloatArray, nLeds: Int, labels: IntArray, lw: Int, lh: Int, nSpots: Int, intr: FloatArray) {
        this.leds = leds
        this.nLeds = nLeds
        this.labels = labels
        this.lw = lw
        this.lh = lh
        words = (nSpots.coerceAtMost(PoseScorer.MAX_SPOTS) + 63) / 64
        fx = intr[0]
        fy = intr[1]
        cx = intr[2]
        cy = intr[3]
    }

    override fun score(poses: FloatArray, nPoses: Int, out: IntArray, gates: IntArray?) {
        val p = pool
        if (p == null || nPoses < 64) {
            scoreRange(poses, 0, nPoses, out, gates)
            return
        }
        val chunk = (nPoses + threads - 1) / threads
        val tasks =
            (0 until threads).map { k ->
                Callable { scoreRange(poses, k * chunk, minOf(nPoses, (k + 1) * chunk), out, gates) }
            }
        p.invokeAll(tasks).forEach { it.get() }
    }

    private fun scoreRange(poses: FloatArray, from: Int, to: Int, out: IntArray, gates: IntArray?) {
        val bits = LongArray(words)
        for (h in from until to) {
            bits.fill(0L)
            // Without gates every label is in (codes are non-negative).
            val gate = gates?.get(h) ?: Int.MAX_VALUE
            val o = 12 * h
            val r0 = poses[o]; val r1 = poses[o + 1]; val r2 = poses[o + 2]
            val r3 = poses[o + 3]; val r4 = poses[o + 4]; val r5 = poses[o + 5]
            val r6 = poses[o + 6]; val r7 = poses[o + 7]; val r8 = poses[o + 8]
            val t0 = poses[o + 9]; val t1 = poses[o + 10]; val t2 = poses[o + 11]
            for (i in 0 until nLeds) {
                val x = leds[3 * i]
                val y = leds[3 * i + 1]
                val z = leds[3 * i + 2]
                val zc = r6 * x + r7 * y + r8 * z + t2
                if (zc < 0.1f) continue
                val u = fx * (r0 * x + r1 * y + r2 * z + t0) / zc + cx
                val v = fy * (r3 * x + r4 * y + r5 * z + t1) / zc + cy
                if (u < 0f || v < 0f) continue
                val iu = u.toInt()
                val iv = v.toInt()
                if (iu >= lw || iv >= lh) continue
                val lab = labels[iv * lw + iu]
                if (lab < 0 || (lab ushr PoseScorer.SPOT_BITS) > gate) continue
                val l = lab and PoseScorer.SPOT_MASK
                bits[l ushr 6] = bits[l ushr 6] or (1L shl (l and 63))
            }
            var s = 0
            for (b in bits) s += java.lang.Long.bitCount(b)
            out[h] = s
        }
    }

    override fun close() {
        pool?.shutdown()
    }
}

/**
 * Sends large batches to [big] (a GPU scorer, which pays a fixed cost per call) and small ones
 * to [small]; the scene is handed to whichever needs it, when it needs it.
 */
class HybridPoseScorer(private val big: PoseScorer, private val small: PoseScorer, private val minBig: Int = 300) : PoseScorer {
    override val name: String = "${big.name}+${small.name}"
    override val parallel: Boolean get() = big.parallel
    override val hough: HoughVoter? get() = big.hough
    private var scene: (PoseScorer) -> Unit = {}
    private var bigFresh = false
    private var smallFresh = false

    override fun setScene(leds: FloatArray, nLeds: Int, labels: IntArray, lw: Int, lh: Int, nSpots: Int, intr: FloatArray) {
        scene = { it.setScene(leds, nLeds, labels, lw, lh, nSpots, intr) }
        bigFresh = false
        smallFresh = false
    }

    override fun score(poses: FloatArray, nPoses: Int, out: IntArray, gates: IntArray?) {
        if (nPoses >= minBig) {
            if (!bigFresh) scene(big).also { bigFresh = true }
            big.score(poses, nPoses, out, gates)
        } else {
            if (!smallFresh) scene(small).also { smallFresh = true }
            small.score(poses, nPoses, out, gates)
        }
    }

    override fun close() {
        big.close()
        small.close()
    }
}
