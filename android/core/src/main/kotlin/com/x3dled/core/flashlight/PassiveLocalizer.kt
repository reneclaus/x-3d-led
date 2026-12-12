package com.x3dled.core.flashlight

import com.x3dled.core.model.LedCloud
import com.x3dled.core.model.LedStatus
import kotlin.math.PI
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Finds where the phone is from one camera frame of whatever the tree is showing: no lock sweep.
 *
 * The app knows which LEDs it lit, but not which spot in the image is which LED. The rotation
 * sensor gives the camera's tilt and roll; what is left is the phone's position and how the
 * sensor's heading is turned from the tree's ([Fix.yawRad]). [locate]:
 * 1. Seeds: a Hough vote over the eye's azimuth and distance ([houghHypotheses]), which works
 *    however much of the tree is in view, plus a few from assuming the whole tree is in view
 *    (distance from how tall the spots stand, height and heading from where they sit), scored by
 *    how many spots have a lit LED projecting near them ([PoseScorer], GPU-friendly).
 * 2. Each seed is polished on a small grid, and the best few are refined: match each spot to the
 *    nearest projected LED with a shrinking gate, Gauss-Newton the pose, repeat. Close up the
 *    gates widen ([Config.mapErrM]).
 * 3. The winner must match clearly more spots than a wrong pose would by chance, a fair share
 *    of the spots on the tree, and clearly more than the best pose somewhere else.
 *
 * With a [Prior] (the last fix) it first tries tracking: the sensor's new orientation with the
 * old position and heading, refined; the search only runs when that fails.
 */
class PassiveLocalizer(
    cloud: LedCloud,
    private val geometry: CameraGeometry,
    private val width: Int,
    private val height: Int,
    private val config: Config = Config(),
    var scorer: PoseScorer = CpuPoseScorer()
) {
    data class Config(
        val azStepDeg: Double = 1.0,
        val distMults: DoubleArray = doubleArrayOf(0.86, 0.93, 1.0, 1.07, 1.15),
        val scoreGatePx: Double = 8.0,
        val cellPx: Int = 2,
        val topK: Int = 16,
        /** Polished candidates that get the full refinement. */
        val refineK: Int = 4,
        val nmsDeg: Double = 4.0,
        /** Score gates of the polishing rounds around each candidate, and the grid steps. */
        val polishGatesPx: DoubleArray = doubleArrayOf(5.0, 3.5),
        val polishAzDeg: Double = 1.5,
        val polishDistFrac: Double = 0.04,
        val polishHeightM: Double = 0.05,
        val polishYawDeg: Double = 0.4,
        /** Tracking refines this many distinct cells of the polish grid around the last fix. */
        val trackCands: Int = 3,
        val refineGatesPx: DoubleArray = doubleArrayOf(8.0, 5.0, 4.0, 4.0),
        val inlierPx: Double = 4.0,
        val minInliers: Int = 12,
        /** Of the spots inside the solved tree's outline, the share the pose must explain. */
        val minInlierShare: Double = 0.2,
        /** Inliers must exceed this many times what a wrong pose matches by chance (plus [minInliers]). */
        val minOverChance: Double = 2.5,
        /** How well the map's LEDs are known (m): close up, the pixel gates widen to match. */
        val mapErrM: Double = 0.008,
        val maxGateScale: Double = 2.5,
        /** The best pose more than [distinctM] away may have at most this share of the winner's inliers. */
        val maxRunnerUpShare: Double = 0.8,
        val distinctM: Double = 0.6,
        val maxRmsPx: Double = 3.0,
        /**
         * The phone is not inside the tree: at its height, at least the tree's radius there
         * ([TreeCone]) less [coneMarginM] from the trunk (the branch tips give), and at least
         * [minDist]; at most [maxDist].
         */
        val minDist: Double = 0.1,
        val coneMarginM: Double = 0.05,
        val maxDist: Double = 8.0,
        /** Hough search ([houghHypotheses]): grid steps and ranges, and how many spots / LEDs vote. */
        val hough: Boolean = true,
        val houghAzDeg: Double = 3.0,
        val houghDistMin: Double = 0.2,
        /** An LED votes for an eye only on its side of the tree: at most this far behind the trunk (m) as seen from it. */
        val houghBackM: Double = 0.05,
        /** Distances from which the whole tree would look smaller than the spots' spread (by this much) are not searched. */
        val houghSpanMarginDeg: Double = 4.0,
        /** Only LEDs at least this share of the tree's radius out from the trunk vote (deeper ones are often hidden). */
        val houghInnerFrac: Double = 0.0,
        val houghDistMax: Double = 5.0,
        val houghDistRatio: Double = 1.15,
        val houghHMin: Double = -0.3,
        val houghHMax: Double = 2.6,
        val houghHStep: Double = 0.06,
        val houghYawDeg: Double = 1.5,
        val houghSpots: Int = 100,
        val houghLeds: Int = 300,
        val houghThreads: Int = 1,
        /** Also seed from the whole-tree-in-view guess (scored by [scorer]); 0 for none. */
        val medianSeeds: Int = 6,
        /** A Hough cell is compared with this many heading cells on each side of it. */
        val houghNeighbourBins: Int = 14,
        /** With a heading hint (the session's heading), only headings this close are searched and accepted. */
        val yawHintTolDeg: Double = 15.0,
        /**
         * When tracking from the last fix fails (the phone moved too far since), a Hough search
         * near it first: azimuth within this many degrees, distance within this ratio, heading
         * within [localYawDeg]; its best [localTopK] cells are polished.
         */
        val localSearch: Boolean = true,
        val localAzDeg: Double = 30.0,
        val localDistRatio: Double = 1.6,
        val localYawDeg: Double = 8.0,
        val localTopK: Int = 6,
        /**
         * When no candidate passes, the best [tiltSeeds] polished cells are polished again from
         * this many tilts this far off the sensor's.
         */
        val finishTilts: Int = 8,
        val finishTiltDeg: Double = 2.0,
        /** Rings of tilts tried: at [finishTiltDeg], twice that, and so on. */
        val finishTiltRings: Int = 1,
        /** With a GPU scorer ([PoseScorer.parallel]): this many rings, from the best this many cells. */
        val wideTiltRings: Int = 2,
        val wideTiltSeeds: Int = 4,
        val tiltSeeds: Int = 1
    )

    /** The last fix, for tracking. */
    class Prior(val eye: DoubleArray, val yawRad: Double)

    class Fix(
        val pose: CamPose,
        val eye: DoubleArray,
        /** A sensor-frame direction g is `Rz(yawRad) g` in the tree frame (as [LockResult.yawRad]). */
        val yawRad: Double,
        val inliers: Int,
        val rmsPx: Double,
        /**
         * How far the sensor's tilt was off the camera's: a rotation vector (radians, horizontal,
         * in the sensor's world frame) C with the camera's true axes `C * axes(rot)`. Walking
         * throws the sensor's gravity estimate off by a few degrees.
         */
        val tilt: DoubleArray = DoubleArray(3)
    ) {
        override fun toString() =
            "Fix(eye=${eye.joinToString(prefix = "[", postfix = "]") { "%.2f".format(it) }}, " +
                "yaw=${"%.1f".format(yawRad * 180 / PI)}°, inliers=$inliers, rms=${"%.2f".format(rmsPx)} px)"
    }

    /** What one [locate] call found; [fix] is null when it was not sure. */
    class Outcome(
        val fix: Fix?,
        val spots: Int,
        val litLeds: Int,
        /** The best pose's inliers, and the spots inside its tree outline. */
        val inliers: Int,
        val inTree: Int,
        val runnerUp: Int,
        val rmsPx: Double,
        val tracked: Boolean,
        val searched: Boolean,
        val hypotheses: Int,
        val ms: Double,
        val scoreMs: Double,
        val reason: String,
        /** The best pose found, accepted or not (for debugging and replays). */
        val best: CamPose? = null,
        /** Inliers a wrong pose would get by chance, and the inlier gate (px). */
        val chance: Double = 0.0,
        val gatePx: Double = 0.0
    ) {
        /** The same outcome, not accepted. */
        fun withoutFix(why: String) =
            Outcome(null, spots, litLeds, inliers, inTree, runnerUp, rmsPx, tracked, searched, hypotheses, ms, scoreMs, why, best, chance, gatePx)

        override fun toString() =
            "Outcome(${fix ?: reason}, spots=$spots, lit=$litLeds, inl=$inliers/$inTree, chance=${"%.1f".format(chance)}, " +
                "gate=${"%.1f".format(gatePx)}, runnerUp=$runnerUp, " +
                "rms=${"%.2f".format(rmsPx)}, tracked=$tracked, searched=$searched, hyp=$hypotheses, " +
                "ms=${"%.0f".format(ms)} (score ${"%.0f".format(scoreMs)}))"
    }

    private val mapped = cloud.leds.indices.filter { cloud.leds[it].status != LedStatus.UNSEEN }.toIntArray()
    private val allPts = Array(mapped.size) { k -> cloud.leds[mapped[k]].let { doubleArrayOf(it.x, it.y, it.z) } }
    private val centre = DoubleArray(3) { a -> allPts.sumOf { it[a] } / allPts.size.coerceAtLeast(1) }
    private val cone = TreeCone(allPts)
    private val treeRadius = allPts.maxOfOrNull { cone.radiusAt(it[2]) } ?: 0.0
    private val treeHeight = (allPts.maxOfOrNull { it[2] } ?: 0.0) - (allPts.minOfOrNull { it[2] } ?: 0.0)

    /** How close to the trunk axis the eye may be at height [z] (see [Config.minDist]). */
    private fun minDistAt(z: Double) = maxOf(config.minDist, cone.radiusAt(z) - config.coneMarginM)
    private val fx = width / (2.0 * geometry.camera.tanHalfX)
    private val fy = height / (2.0 * geometry.camera.tanHalfY)
    private val lw = (width + config.cellPx - 1) / config.cellPx
    private val lh = (height + config.cellPx - 1) / config.cellPx
    private val labels = IntArray(lw * lh) { -1 }
    private val labelDist = FloatArray(lw * lh) { Float.MAX_VALUE }
    private var touched = IntArray(1 shl 14)
    private var touchedCount = 0

    // Per call: the lit LEDs and the spots (normalised camera coordinates).
    private var pts: Array<DoubleArray> = allPts
    private var nSpots = 0
    private var sx = DoubleArray(0)
    private var sy = DoubleArray(0)

    /**
     * @param spots this frame's spots (buffer pixels), strongest first.
     * @param rot the rotation sensor's reading (device to world, row-major) when it was taken.
     * @param lit which LEDs (cloud order) were lit when it was taken; null for all.
     * @param prior the last fix while it is fresh: tracked from first.
     * @param yawHint the session's heading: the search only looks within [yawTolDeg] of it.
     * @param vote the LEDs that vote in the Hough search (the brightest), else all lit ones.
     * @param near a recent fix: when tracking fails, searched around first ([Config.localSearch]).
     * @param search whether to run the full search when tracking and the search near [near] fail.
     * @param tilt a correction to the sensor's tilt ([Fix.tilt]), from recent fixes.
     */
    fun locate(
        spots: Spots,
        rot: DoubleArray,
        lit: BooleanArray? = null,
        prior: Prior? = null,
        yawHint: Double? = null,
        vote: BooleanArray? = null,
        yawTolDeg: Double = config.yawHintTolDeg,
        near: Prior? = prior,
        search: Boolean = true,
        tilt: DoubleArray? = null
    ): Outcome {
        val t0 = System.nanoTime()
        pts =
            if (lit == null) {
                allPts
            } else {
                mapped.indices.filter { k -> mapped[k] < lit.size && lit[mapped[k]] }.map { allPts[it] }.toTypedArray()
            }
        nSpots = minOf(spots.count, PoseScorer.MAX_SPOTS)
        sx = DoubleArray(nSpots) { (spots.x[it] - width / 2.0) / fx }
        sy = DoubleArray(nSpots) { (spots.y[it] - height / 2.0) / fy }
        fun fail(reason: String) =
            Outcome(null, nSpots, pts.size, 0, 0, 0, 0.0, false, false, 0, ms(t0), 0.0, reason)
        if (pts.size < config.minInliers) return fail("too few lit LEDs")
        if (nSpots < config.minInliers) return fail("too few spots")
        val rawM = geometry.axes(rot)
        val m = if (tilt == null) rawM else com.x3dled.core.colorscan.CsMath.mul3(com.x3dled.core.colorscan.CsMath.rodrigues(tilt), rawM)
        val ledF = FloatArray(3 * pts.size)
        for ((i, p) in pts.withIndex()) {
            ledF[3 * i] = p[0].toFloat()
            ledF[3 * i + 1] = p[1].toFloat()
            ledF[3 * i + 2] = p[2].toFloat()
        }
        var scoreNs = 0L
        var nHyp = 0

        /** Scores [hyps] against the spots with the given gate. */
        fun score(hyps: List<Hyp>, gatePx: Double): IntArray {
            val ts = System.nanoTime()
            buildLabels(gatePx)
            val tl = System.nanoTime()
            scorer.setScene(ledF, pts.size, labels, lw, lh, nSpots, intrinsics())
            val packed = FloatArray(12 * hyps.size)
            for ((k, hy) in hyps.withIndex()) packPose(m, hy, packed, 12 * k)
            val tp = System.nanoTime()
            val out = IntArray(hyps.size)
            scorer.score(packed, hyps.size, out)
            val te = System.nanoTime()
            scoreNs += te - ts
            if (DEBUG) println("    score ${hyps.size}: labels ${(tl - ts) / 1e6} scene+pack ${(tp - tl) / 1e6} score ${(te - tp) / 1e6}")
            nHyp += hyps.size
            return out
        }

        /**
         * Around each seed, a grid over azimuth, distance, height and heading (two rounds, the
         * second at half the steps and a tighter gate); returns the best of the seed's grid, or with
         * [keep] > 1 the best of that many distinct first-round cells (the first round's wide gate
         * can favour a wrong cell when the tree is densely lit).
         */
        fun polishMany(seed: Hyp, keep: Int): List<Pair<Hyp, Int>> {
            val scale = gateScale(seed.eye())
            var cur = listOf(seed)
            var best = IntArray(1)
            for ((round, gate0) in config.polishGatesPx.withIndex()) {
                val gate = gate0 * scale
                val f = 1.0 / (1 shl round)
                val grid = ArrayList<Hyp>()
                for (sd in cur) {
                    for (da in -1..1) for (dd in -2..2) for (dh in -2..2) for (dy in -2..2) {
                        val a = da * config.polishAzDeg * f * PI / 180
                        grid.add(
                            Hyp(
                                sd.az + a,
                                sd.d * (1 + dd * config.polishDistFrac * f),
                                sd.h + dh * config.polishHeightM * f,
                                sd.yaw + a + dy * config.polishYawDeg * f * PI / 180,
                                sd.axes
                            )
                        )
                    }
                }
                val sc = score(grid, gate)
                val per = grid.size / cur.size
                val pick =
                    if (round == 0 && keep > 1) {
                        val chosen = ArrayList<Int>()
                        for (k in grid.indices.sortedByDescending { sc[it] }) {
                            if (chosen.size >= keep) break
                            val far = chosen.all { q ->
                                dist(grid[q].eye(), grid[k].eye()) > config.polishHeightM * 1.5 ||
                                    kotlin.math.abs(wrap(grid[q].yaw - grid[k].yaw)) > config.polishYawDeg * 1.5 * PI / 180
                            }
                            if (far) chosen.add(k)
                        }
                        chosen
                    } else {
                        cur.indices.map { k -> k * per + (0 until per).maxByOrNull { sc[k * per + it] }!! }
                    }
                cur = pick.map { grid[it] }
                best = IntArray(pick.size) { sc[pick[it]] }
            }
            return cur.indices.map { cur[it] to best[it] }
        }

        fun polishOne(seed: Hyp): Pair<Hyp, Int> = polishMany(seed, 1)[0]

        /**
         * [polishOne] for each seed, the seeds' grids scored together round by round: one big
         * batch rather than many small ones, which is what the GPU scorer needs to pay off.
         */
        fun polish(seeds: List<Hyp>): List<Pair<Hyp, Int>> {
            if (seeds.isEmpty()) return emptyList()
            val scales = DoubleArray(seeds.size) { gateScale(seeds[it].eye()) }
            var cur = seeds
            var best = IntArray(seeds.size)
            for ((round, gate0) in config.polishGatesPx.withIndex()) {
                val f = 1.0 / (1 shl round)
                val grid = ArrayList<Hyp>()
                for (sd in cur) {
                    for (da in -1..1) for (dd in -2..2) for (dh in -2..2) for (dy in -2..2) {
                        val a = da * config.polishAzDeg * f * PI / 180
                        grid.add(
                            Hyp(
                                sd.az + a,
                                sd.d * (1 + dd * config.polishDistFrac * f),
                                sd.h + dh * config.polishHeightM * f,
                                sd.yaw + a + dy * config.polishYawDeg * f * PI / 180,
                                sd.axes
                            )
                        )
                    }
                }
                val per = grid.size / cur.size
                // The gate scales with each seed's distance (up to a cap, and not below 1): seeds with the same gate share a batch.
                val sc = IntArray(grid.size)
                val groups = cur.indices.groupBy { scales[it] }
                for ((_, idx) in groups) {
                    val sub = ArrayList<Hyp>(idx.size * per)
                    for (k in idx) for (j in 0 until per) sub.add(grid[k * per + j])
                    val r = score(sub, gate0 * scales[idx[0]])
                    for ((n, k) in idx.withIndex()) for (j in 0 until per) sc[k * per + j] = r[n * per + j]
                }
                val pick = cur.indices.map { k -> k * per + (0 until per).maxByOrNull { sc[k * per + it] }!! }
                cur = pick.map { grid[it] }
                best = IntArray(pick.size) { sc[pick[it]] }
            }
            return cur.indices.map { cur[it] to best[it] }
        }

        class Cand(val pose: CamPose, val ev: Eval)
        fun finish(h: Hyp): Cand {
            val sc = gateScale(h.eye())
            val pose = refine(h.pose(m), DoubleArray(config.refineGatesPx.size) { config.refineGatesPx[it] * sc })
            return Cand(pose, evaluate(pose))
        }

        // The polish and refinement do not get past a sensor tilt more than about a degree off
        // (close up, the polish moves the eye to make up for it and the refinement's gates hold
        // it there), so when nothing passes, the best few polished cells are polished again
        // from tilts a little off the sensor's.
        fun tiltRetry(polished: List<Pair<Hyp, Int>>): List<Cand> {
            if (config.finishTilts == 0) return emptyList()
            val a = config.finishTiltDeg * PI / 180
            val wide = scorer.parallel
            val ms = (1..(if (wide) config.wideTiltRings else config.finishTiltRings)).flatMap { ring ->
                List(config.finishTilts) { k ->
                    // Each ring a half step round from the last, to fill the gaps.
                    val t = 2 * PI * (k + 0.5 * (ring - 1)) / config.finishTilts
                    val r = a * ring
                    com.x3dled.core.colorscan.CsMath.mul3(com.x3dled.core.colorscan.CsMath.rodrigues(doubleArrayOf(r * cos(t), r * sin(t), 0.0)), m)
                }
            }
            val seeds = polished.take(if (wide) config.wideTiltSeeds else config.tiltSeeds).flatMap { (h, _) -> ms.map { mk -> Hyp(h.az, h.d, h.h, h.yaw, mk) } }
            return polish(seeds).sortedByDescending { it.second }.take(config.refineK).map { (h, _) -> finish(h) }
        }

        if (prior != null) {
            val e = prior.eye
            val seed = Hyp(atan2(e[1], e[0]), hypot(e[0], e[1]), e[2], prior.yawRad)
            // A few distinct polished cells, each refined; the one matching most spots wins.
            val c = polishMany(seed, config.trackCands).map { finish(it.first) }.maxByOrNull { it.ev.inliers }!!
            if (DEBUG) {
                println(
                    "  track: seed=${seed.eye().joinToString { "%.2f".format(it) }} yaw=${"%.1f".format(seed.yaw * 180 / PI)} " +
                        "-> inl=${c.ev.inliers}/${c.ev.inTree} eye=${c.pose.centre().joinToString { "%.2f".format(it) }} yaw=${"%.1f".format(yawOf(m, c.pose) * 180 / PI)}"
                )
            }
            if (accepts(c.ev, runnerUp = 0)) {
                if (TILT) println("tilt: " + tiltOf(m, c.pose).joinToString { "%.2f".format(it * 180 / PI) })
                return Outcome(
                    fixOf(m, rawM, c.pose, c.ev),
                    nSpots, pts.size, c.ev.inliers, c.ev.inTree, 0, c.ev.rmsPx, true, false, nHyp,
                    ms(t0), scoreNs / 1e6, "tracked", c.pose, c.ev.chance, c.ev.gatePx
                )
            }
        }

        val voters =
            vote?.let { v -> mapped.indices.filter { k -> mapped[k] < v.size && v[mapped[k]] }.map { allPts[it] }.toTypedArray() }
                ?.takeIf { it.size >= config.minInliers } ?: pts
        val tolRad = yawTolDeg * PI / 180

        /** The best of [cands] (within the heading window), its runner-up, and the outcome. */
        fun decide(
            cands: List<Cand>,
            polished: List<Pair<Hyp, Int>>,
            hint: Double?,
            tol: Double,
            tracked: Boolean,
            searched: Boolean,
            okReason: String,
            retried: List<Cand> = emptyList()
        ): Outcome? {
            val best =
                cands.filter { hint == null || kotlin.math.abs(wrap(yawOf(m, it.pose) - hint)) <= tol }
                    .maxWithOrNull(compareBy<Cand> { it.ev.inliers }.thenByDescending { it.ev.rmsPx })
                    ?: return null
            val eye = best.pose.centre()
            val runnerUp =
                maxOf(
                    cands.filter { c -> dist(c.pose.centre(), eye) > config.distinctM }.maxOfOrNull { it.ev.inliers } ?: 0,
                    polished.drop(config.refineK).filter { (h, _) -> dist(h.eye(), eye) > config.distinctM }.maxOfOrNull { it.second } ?: 0
                )
            val ok = accepts(best.ev, runnerUp)
            if (TILT && ok) println("tilt: " + tiltOf(m, best.pose).joinToString { "%.2f".format(it * 180 / PI) })
            val fix = if (ok) fixOf(m, rawM, best.pose, best.ev) else null
            return Outcome(
                fix, nSpots, pts.size, best.ev.inliers, best.ev.inTree, runnerUp, best.ev.rmsPx,
                tracked, searched, nHyp, ms(t0), scoreNs / 1e6,
                if (!ok) rejectReason(best.ev, runnerUp)!! else if (retried.any { it === best }) "$okReason, tilted" else okReason,
                best.pose, best.ev.chance, best.ev.gatePx
            )
        }

        var localMiss: Outcome? = null
        if (near != null && config.hough && config.localSearch) {
            // The phone moved too far for tracking: search the neighbourhood of the last fix.
            val e = near.eye
            val az = atan2(e[1], e[0])
            val d = hypot(e[0], e[1])
            val tol = minOf(tolRad, config.localYawDeg * PI / 180)
            val hh = houghHypotheses(
                m, near.yawRad, voters, tol, az, config.localAzDeg * PI / 180, d / config.localDistRatio, d * config.localDistRatio,
                config.localTopK
            )
            val polished = polish(hh.map { it.first }).sortedByDescending { it.second }
            val cands = polished.take(config.refineK).map { (h, _) -> finish(h) }
            var o = decide(cands, polished, near.yawRad, tol, tracked = true, searched = false, okReason = "near")
            if (o?.fix == null) {
                val more = tiltRetry(polished)
                o = decide(cands + more, polished, near.yawRad, tol, tracked = true, searched = false, okReason = "near", retried = more) ?: o
            }
            if (o?.fix != null) return o
            localMiss = o
            if (DEBUG) println("  local search: ${ms(t0)} ms, ${o ?: "no candidate"}")
        }
        if (!search) {
            return localMiss ?: Outcome(null, nSpots, pts.size, 0, 0, 0, 0.0, prior != null, false, nHyp, ms(t0), scoreNs / 1e6, "lost")
        }

        val tH = System.nanoTime()
        val seeds = ArrayList<Hyp>()
        if (config.hough) {
            val hh = houghHypotheses(m, yawHint, voters, tolRad)
            if (DEBUG) {
                println("  hough: ${ms(tH)} ms, hint ${yawHint?.let { "%.1f".format(it * 180 / PI) }}")
                for ((hy, v) in hh.take(6)) println("    votes=$v eye=${hy.eye().joinToString { "%.2f".format(it) }} yaw=${"%.1f".format(hy.yaw * 180 / PI)}")
            }
            hh.mapTo(seeds) { it.first }
        }
        val nMedian = if (config.hough) config.medianSeeds else config.topK
        if (nMedian > 0) {
            // Seeds that assume the whole tree is in view: quick to find when it is.
            val tM = System.nanoTime()
            val hyps = hypotheses(m).filter { yawHint == null || kotlin.math.abs(wrap(it.yaw - yawHint)) <= tolRad }
            val scores = score(hyps, config.scoreGatePx)
            // The best few, at most one per azimuth neighbourhood.
            val order = hyps.indices.sortedByDescending { scores[it] }
            val picked = ArrayList<Int>()
            for (k in order) {
                if (picked.size >= nMedian || scores[k] < 3) break
                val near = picked.any { q -> kotlin.math.abs(wrap(hyps[q].az - hyps[k].az)) <= config.nmsDeg * PI / 180 }
                if (!near) picked.add(k)
            }
            picked.mapTo(seeds) { hyps[it] }
            if (DEBUG) println("  median seeds: ${ms(tM)} ms")
        }
        val tP = System.nanoTime()
        val polished = polish(seeds).sortedByDescending { it.second }
        debugTruth?.let { tr ->
            fun near(h: Hyp) = dist(h.eye(), tr) < 0.35 && kotlin.math.abs(wrap(h.yaw - tr[3])) < 6 * PI / 180
            debugRanks = intArrayOf(seeds.indexOfFirst { near(it) }, polished.indexOfFirst { near(it.first) })
        }
        if (DEBUG) println("  coarse+polish so far: ${ms(tH)} ms, polish ${ms(tP)}")
        val tF = System.nanoTime()
        // Refine the best few; the polished score (spots within a tight gate) stands in for the rest.
        val cands = polished.take(config.refineK).map { (h, sc) ->
            finish(h).also {
                if (DEBUG) {
                    println(
                        "  cand polished=${h.eye().joinToString { "%.2f".format(it) }} score=$sc -> inl=${it.ev.inliers} " +
                            "eye=${it.pose.centre().joinToString { "%.2f".format(it) }}"
                    )
                }
            }
        }
        if (DEBUG) println("  finish: ${ms(tF)} ms")
        var found = decide(cands, polished, yawHint, tolRad, prior != null, true, "found")
        if (found?.fix == null) {
            val more = tiltRetry(polished)
            if (DEBUG) for (c in more) println("  tilt cand -> inl=${c.ev.inliers} eye=${c.pose.centre().joinToString { "%.2f".format(it) }}")
            found = decide(cands + more, polished, yawHint, tolRad, prior != null, true, "found", retried = more) ?: found
        }
        return found
            ?: Outcome(null, nSpots, pts.size, 0, 0, 0, 0.0, prior != null, true, nHyp, ms(t0), scoreNs / 1e6, "no candidate")
    }

    /** A candidate: the eye at azimuth [az], distance [d] from the trunk, height [h]; heading offset [yaw]. */
    private inner class Hyp(val az: Double, val d: Double, val h: Double, val yaw: Double, val axes: DoubleArray? = null) {
        fun eye() = doubleArrayOf(d * cos(az), d * sin(az), h)

        /** With the sensor's axes [m], unless this hypothesis has its own (a tilt retry). */
        fun pose(m: DoubleArray) = poseFrom(axes ?: m, yaw, eye())
    }

    private fun intrinsics() =
        floatArrayOf(
            (fx / config.cellPx).toFloat(),
            (fy / config.cellPx).toFloat(),
            (width / 2.0 / config.cellPx).toFloat(),
            (height / 2.0 / config.cellPx).toFloat()
        )

    /**
     * @param chance how many inliers a wrong pose would get by luck.
     * @param gatePx the inlier gate used (wider close up).
     */
    private class Eval(
        val inliers: Int,
        val inTree: Int,
        val rmsPx: Double,
        val eyeDist: Double,
        val eyeZ: Double,
        val chance: Double,
        val gatePx: Double
    )

    private fun accepts(ev: Eval, runnerUp: Int): Boolean = rejectReason(ev, runnerUp) == null

    private fun rejectReason(ev: Eval, runnerUp: Int): String? =
        when {
            ev.inliers < config.minInliers -> "too few matches"
            ev.inliers < config.minInlierShare * ev.inTree -> "explains too few spots"
            ev.inliers < config.minOverChance * ev.chance + config.minInliers -> "no better than chance"
            runnerUp > config.maxRunnerUpShare * ev.inliers -> "ambiguous"
            ev.rmsPx > config.maxRmsPx * ev.gatePx / config.inlierPx -> "loose fit"
            ev.eyeDist < minDistAt(ev.eyeZ) || ev.eyeDist > config.maxDist -> "implausible distance"
            else -> null
        }

    /** Camera at [eye] (tree frame), sensor axes [m], sensor heading turned by [yaw] from the tree's. */
    private fun poseFrom(m: DoubleArray, yaw: Double, eye: DoubleArray): CamPose {
        val c = cos(yaw)
        val s = sin(yaw)
        // R = M^T Rz(-yaw); Rz(-yaw) = [[c, s, 0], [-s, c, 0], [0, 0, 1]].
        val r = DoubleArray(9)
        for (i in 0 until 3) {
            val m0 = m[i] // M^T row i = column i of M
            val m1 = m[3 + i]
            val m2 = m[6 + i]
            r[3 * i] = m0 * c - m1 * s
            r[3 * i + 1] = m0 * s + m1 * c
            r[3 * i + 2] = m2
        }
        val t = DoubleArray(3)
        for (i in 0 until 3) t[i] = -(r[3 * i] * eye[0] + r[3 * i + 1] * eye[1] + r[3 * i + 2] * eye[2])
        return CamPose(r, t)
    }

    /** [poseFrom] for a [Hyp], written as floats (R row-major, t) into [out] at [o]. */
    private fun packPose(m0: DoubleArray, hy: Hyp, out: FloatArray, o: Int) {
        val m = hy.axes ?: m0
        val c = cos(hy.yaw)
        val s = sin(hy.yaw)
        val ex = hy.d * cos(hy.az)
        val ey = hy.d * sin(hy.az)
        val ez = hy.h
        for (i in 0 until 3) {
            val r0 = m[i] * c - m[3 + i] * s
            val r1 = m[i] * s + m[3 + i] * c
            val r2 = m[6 + i]
            out[o + 3 * i] = r0.toFloat()
            out[o + 3 * i + 1] = r1.toFloat()
            out[o + 3 * i + 2] = r2.toFloat()
            out[o + 9 + i] = (-(r0 * ex + r1 * ey + r2 * ez)).toFloat()
        }
    }

    /**
     * A [Fix] for a refined [pose]. The refinement frees the tilt and roll, which fits the spots
     * best, but the sensor's tilt is a degree or two off the camera's, and a tilt trades against
     * the eye's height. The beam and the next frame's tracking both use the sensor's tilt, so the
     * fix's eye is moved to where, with the sensor's tilt and the fix's heading, the camera still
     * looks at the same point of the tree (on its axis, at the tree's distance).
     */
    private fun fixOf(m: DoubleArray, rawM: DoubleArray, pose: CamPose, ev: Eval): Fix {
        val c = pose.centre()
        val yaw = yawOf(m, pose)
        val dist = sqrt((centre[0] - c[0]) * (centre[0] - c[0]) + (centre[1] - c[1]) * (centre[1] - c[1]) + (centre[2] - c[2]) * (centre[2] - c[2]))
        // Camera axis in the tree frame: the third row of R (R^T z).
        val target = DoubleArray(3) { c[it] + dist * pose.r[6 + it] }
        val rh = poseFrom(m, yaw, c).r
        val eye = DoubleArray(3) { target[it] - dist * rh[6 + it] }
        return Fix(pose, eye, yaw, ev.inliers, ev.rmsPx, tiltOfRaw(rawM, pose))
    }

    /**
     * [Fix.tilt] for a refined [pose]: with R = (C M)^T Rz(-yaw), C^T = M R Rz(yaw); the vertical
     * part belongs to the heading, so only the horizontal part is kept.
     */
    private fun tiltOfRaw(rawM: DoubleArray, pose: CamPose): DoubleArray {
        val yaw = yawOf(rawM, pose)
        val c = cos(yaw)
        val s = sin(yaw)
        val rz = doubleArrayOf(c, -s, 0.0, s, c, 0.0, 0.0, 0.0, 1.0)
        val ct = com.x3dled.core.colorscan.CsMath.mul3(com.x3dled.core.colorscan.CsMath.mul3(rawM, pose.r), rz)
        // C = ct^T; its rotation vector (small angles): ((C21 - C12) / 2, (C02 - C20) / 2).
        return doubleArrayOf((ct[5] - ct[7]) / 2, (ct[6] - ct[2]) / 2, 0.0)
    }

    /**
     * How far [pose]'s orientation is from the sensor's ([m] turned by its own heading): the small
     * rotation D = R Rh^T as a rotation vector in the camera frame (radians).
     */
    private fun tiltOf(m: DoubleArray, pose: CamPose): DoubleArray {
        val rh = poseFrom(m, yawOf(m, pose), doubleArrayOf(0.0, 0.0, 0.0)).r
        val d = DoubleArray(9)
        for (i in 0 until 3) for (j in 0 until 3) d[3 * i + j] = (0 until 3).sumOf { k -> pose.r[3 * i + k] * rh[3 * j + k] }
        return doubleArrayOf((d[7] - d[5]) / 2, (d[2] - d[6]) / 2, (d[3] - d[1]) / 2)
    }

    private fun yawOf(m: DoubleArray, pose: CamPose): Double {
        // A = M R should be Rz(-yaw).
        val a = DoubleArray(4)
        for (i in 0 until 2) {
            for (j in 0 until 2) {
                a[2 * i + j] = m[3 * i] * pose.r[j] + m[3 * i + 1] * pose.r[3 + j] + m[3 * i + 2] * pose.r[6 + j]
            }
        }
        return atan2(a[1] - a[2], a[0] + a[3])
    }

    /**
     * One pose per azimuth and distance multiplier: distance from the spots' vertical spread,
     * height from their mean elevation, heading from their mean bearing, all seen through the
     * sensor's tilt.
     */
    private fun hypotheses(m: DoubleArray): List<Hyp> {
        val el = DoubleArray(nSpots)
        val hd = DoubleArray(nSpots)
        val mx = median(sx)
        val my = median(sy)
        val ref = heading(m, mx, my)
        for (i in 0 until nSpots) {
            val gx = m[0] * sx[i] + m[1] * sy[i] + m[2]
            val gy = m[3] * sx[i] + m[4] * sy[i] + m[5]
            val gz = m[6] * sx[i] + m[7] * sy[i] + m[8]
            el[i] = asin(gz / sqrt(gx * gx + gy * gy + gz * gz))
            hd[i] = wrap(atan2(gy, gx) - ref)
        }
        val elS = el.copyOf().also { it.sort() }
        val spotElev = pct(elS, 0.5)
        val spotSpread = (pct(elS, 0.9) - pct(elS, 0.1)).coerceAtLeast(1e-3)
        val spotHeading = ref + median(hd)

        // A sample of the lit LEDs is plenty for these medians and spreads.
        val sample = if (pts.size <= MAX_SAMPLE) pts else Array(MAX_SAMPLE) { pts[(it.toLong() * pts.size / MAX_SAMPLE).toInt()] }
        val n = sample.size
        val zs = DoubleArray(n) { sample[it][2] }.also { it.sort() }
        val zMed = pct(zs, 0.5)
        val nAz = (360.0 / config.azStepDeg).toInt()
        val out = ArrayList<Hyp>(nAz * config.distMults.size)
        val e = DoubleArray(n)
        var d = 3.0
        var h = 1.2
        for (k in 0 until nAz) {
            val az = k * config.azStepDeg * PI / 180
            val ca = cos(az)
            val sa = sin(az)
            repeat(if (k == 0) 4 else 2) {
                val px = d * ca
                val py = d * sa
                for (j in 0 until n) e[j] = atan2(sample[j][2] - h, hypot(sample[j][0] - px, sample[j][1] - py))
                e.sort()
                val spread = (pct(e, 0.9) - pct(e, 0.1)).coerceAtLeast(1e-3)
                val elev = pct(e, 0.5)
                d = (d * spread / spotSpread).coerceIn(config.minDist, config.maxDist)
                h = (h + (elev - spotElev) * d).coerceIn(-0.5, 3.0)
            }
            val px = d * ca
            val py = d * sa
            val axis = az + PI
            for (j in 0 until n) e[j] = wrap(atan2(sample[j][1] - py, sample[j][0] - px) - axis)
            e.sort()
            val yaw = axis + pct(e, 0.5) - spotHeading
            for (mult in config.distMults) out.add(Hyp(az, d * mult, zMed - (zMed - h) * mult, yaw))
        }
        return out
    }

    /**
     * Candidates from a Hough vote that needs no idea of how much of the tree is in view (close
     * up, only part of it shows). For an eye at azimuth `az` and distance `d` from the trunk, a
     * spot i and an LED j can only be the same light at one height and one heading: the spot's
     * elevation (known from the sensor's tilt, whatever the heading) fixes the height,
     * `h = z_j - rho_j tan(el_i)`, and the bearings fix the heading, `yaw = br_j - br_i`. Every
     * pair votes; at the right (az, d) the true pairs pile up in one (h, yaw) cell. Returns the
     * best cell of each (az, d) as a hypothesis, strongest first, one per neighbourhood.
     */
    private class Peak(val az: Double, val d: Double, val h: Double, val yaw: Double, val votes: Int)

    private val houghPoolLazy = lazy {
        if (config.houghThreads <= 1) {
            null
        } else {
            java.util.concurrent.Executors.newFixedThreadPool(config.houghThreads) { r ->
                Thread(r, "PassiveHough").apply { isDaemon = true }
            }
        }
    }
    private val houghPool: java.util.concurrent.ExecutorService? by houghPoolLazy

    /** Stops the Hough search's threads (if [Config.houghThreads] started any). */
    fun close() {
        if (houghPoolLazy.isInitialized()) houghPool?.shutdown()
    }

    /**
     * @param tolRad with a [yawHint], the heading window's half-width.
     * @param azCentre with [azHalf], only azimuths this close are searched (else all).
     * @param dMin with [dMax], the distances searched (else [Config.houghDistMin]..[Config.houghDistMax]).
     */
    private fun houghHypotheses(
        m: DoubleArray,
        yawHint: Double?,
        voters: Array<DoubleArray>,
        tolRad: Double,
        azCentre: Double = 0.0,
        azHalf: Double = PI,
        dMin: Double = config.houghDistMin,
        dMax: Double = config.houghDistMax,
        topK: Int = config.topK
    ): List<Pair<Hyp, Int>> {
        val c = config
        val ns = minOf(nSpots, c.houghSpots)
        val yawStep = c.houghYawDeg * PI / 180
        // The strongest spots, as tan(elevation) and bearing (in heading bins), sorted by bearing.
        val te: DoubleArray
        val bs: DoubleArray
        run {
            val t0 = DoubleArray(ns)
            val b0 = DoubleArray(ns)
            for (i in 0 until ns) {
                val gx = m[0] * sx[i] + m[1] * sy[i] + m[2]
                val gy = m[3] * sx[i] + m[4] * sy[i] + m[5]
                val gz = m[6] * sx[i] + m[7] * sy[i] + m[8]
                t0[i] = gz / sqrt(gx * gx + gy * gy)
                b0[i] = atan2(gy, gx) / yawStep
            }
            val order = (0 until ns).sortedBy { b0[it] }
            te = DoubleArray(ns) { t0[order[it]] }
            bs = DoubleArray(ns) { b0[order[it]] }
        }
        val outer = if (c.houghInnerFrac <= 0) voters else voters.filter { hypot(it[0], it[1]) >= c.houghInnerFrac * cone.radiusAt(it[2]) }.toTypedArray().takeIf { it.size >= c.minInliers } ?: voters
        val leds = if (outer.size <= c.houghLeds) outer else Array(c.houghLeds) { outer[(it.toLong() * outer.size / c.houghLeds).toInt()] }
        val nY = kotlin.math.round(360.0 / c.houghYawDeg).toInt()
        // With a heading hint only a window of headings is open.
        val hintBin = yawHint?.let { ((wrap(it) / yawStep).toInt() % nY + nY) % nY } ?: -1
        val tolBins = if (yawHint == null) nY else kotlin.math.ceil(tolRad / yawStep).toInt()
        val openBins = if (yawHint == null) nY else minOf(nY, 2 * tolBins + 1)
        val nAzAll = kotlin.math.round(360.0 / c.houghAzDeg).toInt()
        val azStep = c.houghAzDeg * PI / 180
        // Azimuth steps k0Az until k0Az + nAz (k * azStep, any sign).
        val k0Az: Int
        val nAz: Int
        if (azHalf >= PI) {
            k0Az = 0
            nAz = nAzAll
        } else {
            val kc = kotlin.math.round(azCentre / azStep).toInt()
            val kh = minOf(nAzAll / 2, kotlin.math.ceil(azHalf / azStep).toInt())
            k0Az = kc - kh
            nAz = minOf(nAzAll, 2 * kh + 1)
        }
        // The spots' spread (most of them, not counting a few stray lights): from too far, the
        // whole tree would look smaller than that.
        var spanB = 0.0
        var spanE = 0.0
        if (ns >= 10) {
            val el = DoubleArray(ns) { kotlin.math.atan(te[it]) }.also { it.sort() }
            spanE = el[(ns * 9) / 10] - el[ns / 10]
            // Bearings about their circular mean.
            var cx = 0.0
            var cy = 0.0
            for (i in 0 until ns) {
                cx += cos(bs[i] * yawStep)
                cy += sin(bs[i] * yawStep)
            }
            val mean = atan2(cy, cx)
            val dev = DoubleArray(ns) { wrap(bs[it] * yawStep - mean) }.also { it.sort() }
            spanB = dev[(ns * 9) / 10] - dev[ns / 10]
        }
        val margin = c.houghSpanMarginDeg * PI / 180
        val dists = ArrayList<Double>()
        run {
            var d = c.houghDistMin
            while (d <= c.houghDistMax) {
                val wide = if (d <= treeRadius) 2 * PI else 2 * kotlin.math.asin(treeRadius / d)
                val tall = if (d <= treeRadius) PI else 2 * atan2(treeHeight / 2, d - treeRadius)
                if (d >= dMin / c.houghDistRatio && d <= dMax * c.houghDistRatio && spanB <= wide + margin && spanE <= tall + margin) dists.add(d)
                d *= c.houghDistRatio
            }
        }

        // Eyes inside the tree are not searched: for each distance, the lowest height row outside it.
        val nRows = ((c.houghHMax - c.houghHMin) / c.houghHStep).toInt() + 1
        val firstRow = IntArray(dists.size) { di ->
            (0 until nRows).firstOrNull { r -> dists[di] >= minDistAt(c.houghHMin + (r + 0.5) * c.houghHStep) } ?: nRows
        }

        /** The best (h, yaw) cell of each (az, d) for azimuth steps [k0] until [k1]. */
        fun scan(k0: Int, k1: Int): List<Peak> {
            val nl = leds.size
            val nH = ((c.houghHMax - c.houghHMin) / c.houghHStep).toInt() + 1
            val acc = IntArray(nY * nH)
            val rows = IntArray(nH)
            val rho = DoubleArray(nl)
            val bl = DoubleArray(nl)
            val invH = 1.0 / c.houghHStep
            val prefix = IntArray(nY + 1)
            val nbr = c.houghNeighbourBins
            val out = ArrayList<Peak>((k1 - k0) * dists.size)
            val seg = IntArray(12)
            val side = BooleanArray(nl)
            for (k in k0 until k1) {
                val az = k * c.houghAzDeg * PI / 180
                val ca = cos(az)
                val sa = sin(az)
                for (j in 0 until nl) side[j] = leds[j][0] * ca + leds[j][1] * sa >= -c.houghBackM
                for ((di, d) in dists.withIndex()) {
                    val r0 = firstRow[di]
                    val ex = d * cos(az)
                    val ey = d * sin(az)
                    for (j in 0 until nl) {
                        val dx = leds[j][0] - ex
                        val dy = leds[j][1] - ey
                        rho[j] = sqrt(dx * dx + dy * dy)
                        bl[j] = fastAtan2(dy, dx) / yawStep
                    }
                    java.util.Arrays.fill(acc, 0)
                    java.util.Arrays.fill(rows, 0)
                    for (j in 0 until nl) {
                        if (!side[j]) continue
                        val zj = (leds[j][2] - c.houghHMin) * invH
                        val rj = rho[j] * invH
                        val bj = bl[j] + nY // keep the difference positive
                        // The spots that can pair with this LED: all, or with a heading hint
                        // only those whose bearing puts the pair inside the window.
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
                                val a = lowerBound(bs, ns, lo)
                                val b = lowerBound(bs, ns, hi)
                                if (b > a) {
                                    seg[2 * nSeg] = a
                                    seg[2 * nSeg + 1] = b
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
                    // Wrong pairs pile up broadly (the camera points at the tree, so most pairs
                    // agree roughly on the heading); right pairs pile up in one cell. Score a cell
                    // by how far it stands above its neighbours in heading.
                    var best = 0.0
                    var bestCell = 0
                    var bestVotes = 0
                    val start = if (hintBin >= 0) hintBin - tolBins + nY else 0
                    val len = openBins
                    val circular = hintBin < 0 || openBins == nY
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
                            val ex = v - mu - 2 * kotlin.math.sqrt(mu) - 1
                            if (ex > best) {
                                best = ex
                                bestCell = base + (start + q) % nY
                                bestVotes = v
                            }
                        }
                    }
                    val hb = bestCell / nY
                    val yb = bestCell % nY
                    if (DEBUG && truth != null && kotlin.math.abs(wrap(az - truth[0] * PI / 180)) < c.houghAzDeg * PI / 360 &&
                        kotlin.math.abs(kotlin.math.ln(d / truth[1])) < kotlin.math.ln(c.houghDistRatio) / 2
                    ) {
                        println(
                            "    truth az=${"%.0f".format(az * 180 / PI)} d=${"%.2f".format(d)}: best ${best.toInt()} ($bestVotes votes) " +
                                "at h=${"%.2f".format(c.houghHMin + (hb + 0.5) * c.houghHStep)} yaw=${"%.1f".format((yb + 0.5) * c.houghYawDeg)}"
                        )
                    }
                    out.add(Peak(az, d, c.houghHMin + (hb + 0.5) * c.houghHStep, (yb + 0.5) * yawStep, best.toInt()))
                }
            }
            return out
        }

        val pool = houghPool
        val peaks =
            if (pool == null) {
                ArrayList(scan(k0Az, k0Az + nAz))
            } else {
                val parts = c.houghThreads * 2
                val futures = (0 until parts).map { p -> pool.submit<List<Peak>> { scan(k0Az + p * nAz / parts, k0Az + (p + 1) * nAz / parts) } }
                futures.flatMapTo(ArrayList()) { it.get() }
            }
        peaks.sortByDescending { it.votes }
        val out = ArrayList<Pair<Hyp, Int>>()
        for (p in peaks) {
            if (out.size >= topK) break
            val near = out.any { (q, _) ->
                kotlin.math.abs(wrap(q.az - p.az)) <= c.nmsDeg * PI / 180 && kotlin.math.abs(kotlin.math.ln(q.d / p.d)) < 0.2
            }
            if (!near) out.add(Hyp(p.az, p.d, p.h, p.yaw) to p.votes)
        }
        return out
    }

    /** First index of sorted [v] (first [n]) whose value is >= [x]. */
    private fun lowerBound(v: DoubleArray, n: Int, x: Double): Int {
        var lo = 0
        var hi = n
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (v[mid] < x) lo = mid + 1 else hi = mid
        }
        return lo
    }

    /** atan2 to about 1e-5 rad, several times faster than the library's (Hough voting only). */
    private fun fastAtan2(y: Double, x: Double): Double {
        val ax = kotlin.math.abs(x)
        val ay = kotlin.math.abs(y)
        val mx = maxOf(ax, ay)
        if (mx == 0.0) return 0.0
        val a = minOf(ax, ay) / mx
        val s = a * a
        var r = ((-0.0464964749 * s + 0.15931422) * s - 0.327622764) * s * a + a
        if (ay > ax) r = PI / 2 - r
        if (x < 0) r = PI - r
        return if (y < 0) -r else r
    }

    /** Sum of a circular row's cells [lo]..[hi] (may wrap) from its prefix sums. */
    private fun ringSum(prefix: IntArray, len: Int, lo: Int, hi: Int): Int {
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

    private fun heading(m: DoubleArray, ax: Double, ay: Double): Double =
        atan2(m[3] * ax + m[4] * ay + m[5], m[0] * ax + m[1] * ay + m[2])

    /** Each label-map cell within the score gate of a spot holds the nearest such spot. */
    private fun buildLabels(gatePx: Double) {
        // Clear only what the last call painted.
        for (k in 0 until touchedCount) {
            labels[touched[k]] = -1
            labelDist[touched[k]] = Float.MAX_VALUE
        }
        touchedCount = 0
        val g = gatePx / config.cellPx
        val gi = kotlin.math.ceil(g).toInt()
        for (i in 0 until nSpots) {
            val u = (sx[i] * fx + width / 2.0) / config.cellPx
            val v = (sy[i] * fy + height / 2.0) / config.cellPx
            val cu = u.toInt()
            val cv = v.toInt()
            for (dy in -gi..gi) {
                val y = cv + dy
                if (y < 0 || y >= lh) continue
                for (dx in -gi..gi) {
                    val x = cu + dx
                    if (x < 0 || x >= lw) continue
                    val ddx = x + 0.5 - u
                    val ddy = y + 0.5 - v
                    val d2 = (ddx * ddx + ddy * ddy).toFloat()
                    if (d2 > g * g) continue
                    val c = y * lw + x
                    if (labels[c] < 0) {
                        if (touchedCount == touched.size) touched = touched.copyOf(touched.size * 2)
                        touched[touchedCount++] = c
                    }
                    if (d2 < labelDist[c]) {
                        labelDist[c] = d2
                        labels[c] = i
                    }
                }
            }
        }
    }

    /** Spot index -> LED index (in [pts]) pairs: nearest projection within [gatePx]. */
    private fun match(pose: CamPose, gatePx: Double, unique: Boolean): Pair<IntArray, IntArray> {
        val n = pts.size
        val pu = DoubleArray(n)
        val pv = DoubleArray(n)
        val ok = BooleanArray(n)
        val cell = gatePx
        val gw = ((width + 2 * gatePx) / cell).toInt() + 1
        val gh = ((height + 2 * gatePx) / cell).toInt() + 1
        val head = IntArray(gw * gh) { -1 }
        val next = IntArray(n) { -1 }
        for (j in 0 until n) {
            val q = pose.project(pts[j]) ?: continue
            val u = q[0] * fx + width / 2.0
            val v = q[1] * fy + height / 2.0
            if (u < -gatePx || v < -gatePx || u >= width + gatePx || v >= height + gatePx) continue
            pu[j] = u
            pv[j] = v
            ok[j] = true
            val c = ((v + gatePx) / cell).toInt() * gw + ((u + gatePx) / cell).toInt()
            next[j] = head[c]
            head[c] = j
        }
        val bestSpot = IntArray(n) { -1 }
        val bestD = DoubleArray(n) { Double.MAX_VALUE }
        val si = ArrayList<Int>()
        val lj = ArrayList<Int>()
        val g2 = gatePx * gatePx
        for (i in 0 until nSpots) {
            val u = sx[i] * fx + width / 2.0
            val v = sy[i] * fy + height / 2.0
            val cx = ((u + gatePx) / cell).toInt()
            val cy = ((v + gatePx) / cell).toInt()
            var bj = -1
            var bd = g2
            for (yy in cy - 1..cy + 1) {
                if (yy < 0 || yy >= gh) continue
                for (xx in cx - 1..cx + 1) {
                    if (xx < 0 || xx >= gw) continue
                    var j = head[yy * gw + xx]
                    while (j >= 0) {
                        val du = pu[j] - u
                        val dv = pv[j] - v
                        val d2 = du * du + dv * dv
                        if (d2 < bd) {
                            bd = d2
                            bj = j
                        }
                        j = next[j]
                    }
                }
            }
            if (bj < 0) continue
            if (unique) {
                if (bd < bestD[bj]) {
                    bestD[bj] = bd
                    bestSpot[bj] = i
                }
            } else {
                si.add(i)
                lj.add(bj)
            }
        }
        if (unique) {
            for (j in 0 until n) {
                if (bestSpot[j] >= 0) {
                    si.add(bestSpot[j])
                    lj.add(j)
                }
            }
        }
        return si.toIntArray() to lj.toIntArray()
    }

    private fun refine(start: CamPose, gatesPx: DoubleArray): CamPose {
        var pose = start
        for (g in gatesPx) {
            val (si, lj) = match(pose, g, unique = g <= 8.0 * gateScale(pose.centre()))
            if (si.size < 6) return pose
            val obj = Array(si.size) { pts[lj[it]] }
            val img = DoubleArray(2 * si.size)
            for (k in si.indices) {
                img[2 * k] = sx[si[k]]
                img[2 * k + 1] = sy[si[k]]
            }
            pose = Pnp.refine(pose, obj, img, IntArray(si.size) { it }, huber = maxOf(2.0, g / 3) / fx)
        }
        return pose
    }

    /**
     * How much to widen the pixel gates for a camera at [eye]: the map is only good to about
     * [Config.mapErrM], which is more pixels the closer the camera is.
     */
    private fun gateScale(eye: DoubleArray): Double {
        val d = sqrt((eye[0] - centre[0]) * (eye[0] - centre[0]) + (eye[1] - centre[1]) * (eye[1] - centre[1]) + (eye[2] - centre[2]) * (eye[2] - centre[2]))
        return (fx * config.mapErrM / d.coerceAtLeast(0.3) / config.inlierPx).coerceIn(1.0, config.maxGateScale)
    }

    private fun evaluate(pose: CamPose): Eval {
        val gate = config.inlierPx * gateScale(pose.centre())
        val (si, lj) = match(pose, gate, unique = true)
        var s = 0.0
        for (k in si.indices) {
            val q = pose.project(pts[lj[k]]) ?: continue
            val du = (q[0] - sx[si[k]]) * fx
            val dv = (q[1] - sy[si[k]]) * fy
            s += du * du + dv * dv
        }
        val rms = if (si.isEmpty()) Double.MAX_VALUE else sqrt(s / si.size)
        // The tree's outline: the box around the projected lit LEDs, a little enlarged.
        var u0 = Double.MAX_VALUE
        var u1 = -Double.MAX_VALUE
        var v0 = Double.MAX_VALUE
        var v1 = -Double.MAX_VALUE
        for (p in pts) {
            val q = pose.project(p) ?: continue
            u0 = minOf(u0, q[0]); u1 = maxOf(u1, q[0])
            v0 = minOf(v0, q[1]); v1 = maxOf(v1, q[1])
        }
        val mu = 0.04 * (u1 - u0)
        val mv = 0.04 * (v1 - v0)
        var inTree = 0
        for (i in 0 until nSpots) {
            if (sx[i] in (u0 - mu)..(u1 + mu) && sy[i] in (v0 - mv)..(v1 + mv)) inTree++
        }
        // How many of those a wrong pose would match by chance: the projected LEDs' density in
        // the visible part of the outline times the gate's area.
        val hx = width / 2.0 / fx
        val hy = height / 2.0 / fy
        val bw = (minOf(u1 + mu, hx) - maxOf(u0 - mu, -hx)).coerceAtLeast(0.0) * fx
        val bh = (minOf(v1 + mv, hy) - maxOf(v0 - mv, -hy)).coerceAtLeast(0.0) * fy
        var inView = 0
        for (p in pts) {
            val q = pose.project(p) ?: continue
            if (kotlin.math.abs(q[0]) <= hx && kotlin.math.abs(q[1]) <= hy) inView++
        }
        val chance = if (bw * bh < 1.0) 0.0 else inTree * minOf(1.0, inView * PI * gate * gate / (bw * bh))
        val c = pose.centre()
        return Eval(si.size, inTree, rms, hypot(c[0], c[1]), c[2], chance, gate)
    }

    private fun dist(a: DoubleArray, b: DoubleArray) =
        sqrt((a[0] - b[0]) * (a[0] - b[0]) + (a[1] - b[1]) * (a[1] - b[1]) + (a[2] - b[2]) * (a[2] - b[2]))

    private fun ms(t0: Long) = (System.nanoTime() - t0) / 1e6

    internal companion object {
        val DEBUG = System.getenv("PL_DEBUG") != null
        val TILT = System.getenv("PL_TILT") != null

        /** Debug (replays): the true eye and heading [x, y, z, yawRad] of the next frame, or null. */
        @JvmStatic var debugTruth: DoubleArray? = null

        /** Debug: where the truth ranked among the last search's seeds and polished candidates (-1: absent). */
        @JvmStatic var debugRanks: IntArray? = null
        /** Debug: "az,d,h,yawDeg" of the true pose, to see what the Hough search makes of it. */
        val truth = System.getenv("PL_TRUTH")?.split(",")?.map { it.toDouble() }
        const val MAX_SAMPLE = 160

        fun median(v: DoubleArray): Double = pct(v.copyOf().also { it.sort() }, 0.5)

        /** [p]-quantile of sorted [v]. */
        fun pct(v: DoubleArray, p: Double): Double {
            if (v.isEmpty()) return 0.0
            val x = p * (v.size - 1)
            val i = x.toInt().coerceIn(0, v.size - 1)
            val j = minOf(i + 1, v.size - 1)
            return v[i] + (v[j] - v[i]) * (x - i)
        }

        fun wrap(a: Double): Double {
            var d = (a + PI) % (2 * PI)
            if (d < 0) d += 2 * PI
            return d - PI
        }
    }
}
