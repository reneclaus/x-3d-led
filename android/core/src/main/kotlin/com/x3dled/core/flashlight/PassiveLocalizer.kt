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
 * 1. Search: for every azimuth around the tree (every [Config.azStepDeg]) it sets the distance
 *    from how tall the spots stand, the height from where they sit vertically, and the heading
 *    from where they sit horizontally, then tries a few distances around that. Each hypothesis is
 *    scored by how many spots have a lit LED projecting near them ([PoseScorer], GPU-friendly).
 * 2. The best few (one per azimuth neighbourhood) are refined: match each spot to the nearest
 *    projected LED with a shrinking gate, Gauss-Newton the pose, repeat.
 * 3. The winner must explain enough of the spots that fall on the tree, clearly more than the
 *    best pose somewhere else does.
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
        val polishAzDeg: Double = 1.0,
        val polishDistFrac: Double = 0.03,
        val polishHeightM: Double = 0.05,
        val polishYawDeg: Double = 0.4,
        val refineGatesPx: DoubleArray = doubleArrayOf(8.0, 5.0, 4.0, 4.0),
        val inlierPx: Double = 4.0,
        val minInliers: Int = 12,
        /** Of the spots inside the solved tree's outline, the share the pose must explain. */
        val minInlierShare: Double = 0.5,
        /** The best pose more than [distinctM] away may have at most this share of the winner's inliers. */
        val maxRunnerUpShare: Double = 0.8,
        val distinctM: Double = 0.6,
        val maxRmsPx: Double = 3.0,
        val minDist: Double = 0.8,
        val maxDist: Double = 8.0
    )

    /** The last fix, for tracking. */
    class Prior(val eye: DoubleArray, val yawRad: Double)

    class Fix(
        val pose: CamPose,
        val eye: DoubleArray,
        /** A sensor-frame direction g is `Rz(yawRad) g` in the tree frame (as [LockResult.yawRad]). */
        val yawRad: Double,
        val inliers: Int,
        val rmsPx: Double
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
        val reason: String
    ) {
        override fun toString() =
            "Outcome(${fix ?: reason}, spots=$spots, lit=$litLeds, inl=$inliers/$inTree, runnerUp=$runnerUp, " +
                "rms=${"%.2f".format(rmsPx)}, tracked=$tracked, searched=$searched, hyp=$hypotheses, " +
                "ms=${"%.0f".format(ms)} (score ${"%.0f".format(scoreMs)}))"
    }

    private val mapped = cloud.leds.indices.filter { cloud.leds[it].status != LedStatus.UNSEEN }.toIntArray()
    private val allPts = Array(mapped.size) { k -> cloud.leds[mapped[k]].let { doubleArrayOf(it.x, it.y, it.z) } }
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
     */
    fun locate(spots: Spots, rot: DoubleArray, lit: BooleanArray? = null, prior: Prior? = null): Outcome {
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
        val m = geometry.axes(rot)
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
         * second at half the steps and a tighter gate); returns the best of each seed's grid.
         */
        fun polish(seeds: List<Hyp>): List<Pair<Hyp, Int>> {
            if (seeds.isEmpty()) return emptyList()
            var cur = seeds
            var best = IntArray(seeds.size)
            for ((round, gate) in config.polishGatesPx.withIndex()) {
                val f = 1.0 / (1 shl round)
                val grid = ArrayList<Hyp>()
                for (sd in cur) {
                    for (da in -1..1) for (dd in -3..3) for (dh in -2..2) for (dy in -2..2) {
                        val a = da * config.polishAzDeg * f * PI / 180
                        grid.add(
                            Hyp(
                                sd.az + a,
                                sd.d * (1 + dd * config.polishDistFrac * f),
                                sd.h + dh * config.polishHeightM * f,
                                sd.yaw + a + dy * config.polishYawDeg * f * PI / 180
                            )
                        )
                    }
                }
                val sc = score(grid, gate)
                val per = grid.size / cur.size
                val pick = cur.indices.map { k -> k * per + (0 until per).maxByOrNull { sc[k * per + it] }!! }
                cur = pick.map { grid[it] }
                best = IntArray(pick.size) { sc[pick[it]] }
            }
            return cur.indices.map { cur[it] to best[it] }
        }

        class Cand(val pose: CamPose, val ev: Eval)
        fun finish(h: Hyp): Cand {
            val pose = refine(h.pose(m), config.refineGatesPx)
            return Cand(pose, evaluate(pose))
        }

        if (prior != null) {
            val e = prior.eye
            val seed = Hyp(atan2(e[1], e[0]), hypot(e[0], e[1]), e[2], prior.yawRad)
            val c = finish(polish(listOf(seed)).first().first)
            if (accepts(c.ev, runnerUp = 0)) {
                return Outcome(
                    Fix(c.pose, c.pose.centre(), yawOf(m, c.pose), c.ev.inliers, c.ev.rmsPx),
                    nSpots, pts.size, c.ev.inliers, c.ev.inTree, 0, c.ev.rmsPx, true, false, nHyp,
                    ms(t0), scoreNs / 1e6, "tracked"
                )
            }
        }

        val tH = System.nanoTime()
        val hyps = hypotheses(m)
        if (DEBUG) println("  hypotheses: ${ms(tH)} ms")
        val scores = score(hyps, config.scoreGatePx)

        // The best few, at most one per azimuth neighbourhood.
        val order = hyps.indices.sortedByDescending { scores[it] }
        val picked = ArrayList<Int>()
        for (k in order) {
            if (picked.size >= config.topK || scores[k] < 3) break
            val near = picked.any { q -> kotlin.math.abs(wrap(hyps[q].az - hyps[k].az)) <= config.nmsDeg * PI / 180 }
            if (!near) picked.add(k)
        }
        val tP = System.nanoTime()
        val polished = polish(picked.map { hyps[it] }).sortedByDescending { it.second }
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
        val best =
            cands.maxWithOrNull(compareBy<Cand> { it.ev.inliers }.thenByDescending { it.ev.rmsPx })
                ?: return Outcome(null, nSpots, pts.size, 0, 0, 0, 0.0, prior != null, true, nHyp, ms(t0), scoreNs / 1e6, "no candidate")
        val eye = best.pose.centre()
        val runnerUp =
            maxOf(
                cands.filter { c -> dist(c.pose.centre(), eye) > config.distinctM }.maxOfOrNull { it.ev.inliers } ?: 0,
                polished.drop(config.refineK).filter { (h, _) -> dist(h.eye(), eye) > config.distinctM }.maxOfOrNull { it.second } ?: 0
            )
        val ok = accepts(best.ev, runnerUp)
        val fix = if (ok) Fix(best.pose, eye, yawOf(m, best.pose), best.ev.inliers, best.ev.rmsPx) else null
        return Outcome(
            fix, nSpots, pts.size, best.ev.inliers, best.ev.inTree, runnerUp, best.ev.rmsPx,
            prior != null, true, nHyp, ms(t0), scoreNs / 1e6, if (ok) "found" else rejectReason(best.ev, runnerUp)
        )
    }

    /** A candidate: the eye at azimuth [az], distance [d] from the trunk, height [h]; heading offset [yaw]. */
    private inner class Hyp(val az: Double, val d: Double, val h: Double, val yaw: Double) {
        fun eye() = doubleArrayOf(d * cos(az), d * sin(az), h)

        fun pose(m: DoubleArray) = poseFrom(m, yaw, eye())
    }

    private fun intrinsics() =
        floatArrayOf(
            (fx / config.cellPx).toFloat(),
            (fy / config.cellPx).toFloat(),
            (width / 2.0 / config.cellPx).toFloat(),
            (height / 2.0 / config.cellPx).toFloat()
        )

    private class Eval(val inliers: Int, val inTree: Int, val rmsPx: Double, val eyeDist: Double)

    private fun accepts(ev: Eval, runnerUp: Int): Boolean =
        ev.inliers >= config.minInliers &&
            ev.inliers >= config.minInlierShare * ev.inTree &&
            runnerUp <= config.maxRunnerUpShare * ev.inliers &&
            ev.rmsPx <= config.maxRmsPx &&
            ev.eyeDist in config.minDist..config.maxDist

    private fun rejectReason(ev: Eval, runnerUp: Int): String =
        when {
            ev.inliers < config.minInliers -> "too few matches"
            ev.inliers < config.minInlierShare * ev.inTree -> "explains too few spots"
            runnerUp > config.maxRunnerUpShare * ev.inliers -> "ambiguous"
            ev.rmsPx > config.maxRmsPx -> "loose fit"
            else -> "implausible distance"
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
    private fun packPose(m: DoubleArray, hy: Hyp, out: FloatArray, o: Int) {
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
            val (si, lj) = match(pose, g, unique = g <= 8.0)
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

    private fun evaluate(pose: CamPose): Eval {
        val (si, lj) = match(pose, config.inlierPx, unique = true)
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
        val c = pose.centre()
        return Eval(si.size, inTree, rms, hypot(c[0], c[1]))
    }

    private fun dist(a: DoubleArray, b: DoubleArray) =
        sqrt((a[0] - b[0]) * (a[0] - b[0]) + (a[1] - b[1]) * (a[1] - b[1]) + (a[2] - b[2]) * (a[2] - b[2]))

    private fun ms(t0: Long) = (System.nanoTime() - t0) / 1e6

    private companion object {
        val DEBUG = System.getenv("PL_DEBUG") != null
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
