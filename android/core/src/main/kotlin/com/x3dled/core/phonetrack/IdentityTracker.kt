package com.x3dled.core.phonetrack

import com.x3dled.core.colorscan.BlobTracker
import com.x3dled.core.colorscan.CsMath
import com.x3dled.core.flashlight.CamPose
import com.x3dled.core.flashlight.CameraGeometry
import com.x3dled.core.flashlight.CameraModel
import com.x3dled.core.flashlight.Pnp
import com.x3dled.core.flashlight.TreeCone
import com.x3dled.core.model.LedCloud
import com.x3dled.core.model.LedStatus
import kotlin.math.PI
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.sqrt

/**
 * Tracks the phone frame by frame once it has been found, without searching: the pose is
 * predicted from the last fix and the rotation sensor (the camera's orientation is the sensor's
 * turned by a correction [corr] the fixes measure, which takes in the sensor's heading offset and
 * its tilt error), the lit LEDs are projected, spots are paired with them, and the pose is refined
 * from the pairs (Gauss-Newton, all six degrees of freedom).
 *
 * Spots keep their LED from frame to frame ([BlobTracker] tracks, the scan's frame-to-frame
 * tracker): a spot that was LED 312 stays LED 312 while that LED projects anywhere near it, so a
 * prediction that is off by more than the LEDs' spacing cannot swap neighbours. New spots pair
 * with the nearest projected LED only when that is clearly the nearest (and, once the
 * [ColourGate] has learnt the camera's colours, the right colour).
 *
 * A fix must explain enough of the spots on the tree, clearly more than chance, and stay close to
 * the prediction (orientation within [Config.maxRotDeg], position within a jump that grows with
 * the time since the last fix). After [Config.lostFrames] frames without one (or
 * [Config.lostSec]) the tracker is [lost]; the caller then searches ([TrackingEngine]) and
 * hands the result to [adopt].
 */
class IdentityTracker(cloud: LedCloud, sensorOrientation: Int, private val config: Config = Config()) {
    data class Config(
        /** Inlier gate (radians): a floor for detection and lens error, plus the map's error over the distance. */
        val baseRad: Double = 0.0015,
        val mapErrM: Double = 0.006,
        /** The prediction's extra uncertainty: position (m, plus per second since the last fix) and orientation. */
        val predPosM: Double = 0.01,
        val predPosPerSec: Double = 0.8,
        val predRotRad: Double = 0.004,
        val maxPredRad: Double = 0.08,
        /** A new spot pairs with its nearest LED only if the next nearest is this many times as far. */
        val distinctRatio: Double = 1.6,
        val minInliers: Int = 10,
        /** Of the spots inside the tree's outline, the share a fix must explain. */
        val minShare: Double = 0.15,
        /** Inliers must exceed this many times what a wrong pose matches by chance (plus [minInliers]). */
        val overChance: Double = 2.0,
        val maxRotDeg: Double = 4.0,
        /** Most position change from the prediction: this plus [maxSpeed] times the time since the last fix. */
        val maxJumpM: Double = 0.15,
        val maxSpeed: Double = 2.0,
        val velBlend: Double = 0.3,
        val maxVel: Double = 2.0,
        val lostFrames: Int = 5,
        val lostSec: Double = 0.3,
        val minDist: Double = 0.1,
        val coneMarginM: Double = 0.05,
        val maxDist: Double = 8.0,
        /** An LED at least this bright (any channel) counts as lit. */
        val litLevel: Int = 6,
        /** How long an LED's image residual (mostly the map's error) predicts where it shows. */
        val residualSec: Double = 0.5,
        val residualBlend: Double = 0.5,
        /** Correct for the rolling shutter (rows exposed at different times while the phone moves). */
        val rollingShutter: Boolean = true
    )

    /** One frame's result. */
    class Result(
        val accepted: Boolean,
        val reason: String,
        val pose: CamPose?,
        val eye: DoubleArray?,
        /** Sensor world to tree: the camera's axes in the tree frame are `corr * axes(rot)`. */
        val corr: DoubleArray?,
        val inliers: Int,
        val inTree: Int,
        val chance: Double,
        val carried: Int,
        val rmsPx: Double,
        /** Matched spots (frame indices) and their LEDs (cloud indices). */
        val spots: IntArray,
        val leds: IntArray
    )

    private val geometry = CameraGeometry(CameraModel(1.0, 1.0, sensorOrientation))
    private val ids: IntArray = cloud.leds.indices.filter { cloud.leds[it].status != LedStatus.UNSEEN }.toIntArray()
    private val pos: Array<DoubleArray> = Array(cloud.leds.size) { cloud.leds[it].let { l -> doubleArrayOf(l.x, l.y, l.z) } }
    private val cone = TreeCone(ids.map { pos[it] }.toTypedArray())
    private val centre = DoubleArray(3) { a -> ids.sumOf { pos[it][a] } / ids.size.coerceAtLeast(1) }
    val ledCount = cloud.ledCount

    private val blobs = BlobTracker(rTight = 6f, rCoarse = 60f, maxGap = 3)
    private val trackLed = HashMap<Int, Int>()
    private val trackSeen = HashMap<Int, Int>()
    private val ledTrack = IntArray(cloud.leds.size) { -1 }
    private var frameNo = 0

    /** Sensor world to tree frame; null until the first fix. */
    var corr: DoubleArray? = null
        private set
    var eye: DoubleArray? = null
        private set
    private val vel = DoubleArray(3)

    /** The phone's velocity from recent fixes (m/s, tree frame). */
    val velocity: DoubleArray get() = vel.copyOf()
    var lastFixNs = 0L
        private set
    private var failures = 0

    // The phone's turn rate (tree frame, rad/s) from consecutive sensor readings.
    private var prevRot: DoubleArray? = null
    private var prevRotNs = 0L
    private val omega = DoubleArray(3)

    // Each LED's recent image residual (observed minus projected, normalised units) and when.
    private val resX = DoubleArray(cloud.leds.size)
    private val resY = DoubleArray(cloud.leds.size)
    private val resNs = LongArray(cloud.leds.size)

    val hasPose: Boolean get() = corr != null

    /** Too long without a fix: the caller should search. */
    val lost: Boolean get() = corr == null || failures >= config.lostFrames

    /** Starts tracking from a pose found by a search on a frame taken with sensor reading [rot]. */
    fun adopt(pose: CamPose, rot: DoubleArray, timeNs: Long) {
        val m = geometry.axes(rot)
        corr = CsMath.mul3(CsMath.transpose3(pose.r), CsMath.transpose3(m))
        eye = pose.centre()
        vel.fill(0.0)
        lastFixNs = timeNs
        failures = 0
        trackLed.clear()
        trackSeen.clear()
        ledTrack.fill(-1)
    }

    /**
     * Starts tracking from a known position [eye] and sensor-to-tree turn [corr] (a lock), as
     * if a search had found the camera pose they give for a frame with sensor reading [rot].
     */
    fun adopt(eye: DoubleArray, corr: DoubleArray, rot: DoubleArray, timeNs: Long) {
        val r = CsMath.transpose3(CsMath.mul3(corr, geometry.axes(rot)))
        val t = CsMath.mulVec3(r, eye)
        adopt(CamPose(r, doubleArrayOf(-t[0], -t[1], -t[2])), rot, timeNs)
    }

    /** The camera pose predicted for a frame at [timeNs] with sensor reading [rot]; null before a fix. */
    fun predict(rot: DoubleArray, timeNs: Long): CamPose? {
        val c = corr ?: return null
        val e = eye ?: return null
        val dt = ((timeNs - lastFixNs) / 1e9).coerceIn(0.0, 0.15)
        val ep = DoubleArray(3) { e[it] + vel[it] * dt }
        val rcw = CsMath.mul3(c, geometry.axes(rot))
        val r = CsMath.transpose3(rcw)
        val t = CsMath.mulVec3(r, ep).let { doubleArrayOf(-it[0], -it[1], -it[2]) }
        return CamPose(r, t)
    }

    /**
     * Tracks one frame. [lit] says what the tree showed (null: every mapped LED lit, no colours);
     * [gate] filters pairings by colour.
     */
    fun track(f: SpotFrame, lit: LitInfo?, gate: ColourGate?): Result {
        frameNo++
        val tids = blobs.update(f.px, f.py, f.n)
        for (i in 0 until f.n) trackSeen[tids[i]] = frameNo
        if (trackSeen.size > 4000) prune()
        updateTurnRate(f)
        val pose0 = predict(f.rot, f.timeNs) ?: return fail("no pose", f)
        val e0 = pose0.centre()
        val d0 = dist(e0, centre).coerceAtLeast(0.3)
        val inlierRad = config.baseRad + config.mapErrM / d0
        val dtFix = ((f.timeNs - lastFixNs) / 1e9).coerceAtLeast(0.0)
        val predRad = minOf(
            config.maxPredRad,
            inlierRad + (config.predPosM + config.predPosPerSec * minOf(dtFix, 0.3)) / d0 + config.predRotRad
        )

        // The lit LEDs in view.
        val litIds = ids.filter { lit == null || lit.lit(it, config.litLevel) }.toIntArray()
        if (litIds.size < config.minInliers) return fail("too few lit LEDs", f)
        val hx = f.width / 2.0 / f.fxPx * 1.05
        val hy = f.height / 2.0 / f.fxPx * 1.05

        // Rolling shutter: each lit LED's image velocity (normalised units/s) under the predicted
        // motion; a spot exposed dt from mid-frame shows its LED moved by velocity * dt.
        val skewS = if (config.rollingShutter) f.rollingSkewNs / 1e9 else 0.0
        val flowX = DoubleArray(litIds.size)
        val flowY = DoubleArray(litIds.size)
        if (skewS > 0) imageVelocities(pose0, litIds, flowX, flowY)
        val ledToK = IntArray(pos.size) { -1 }
        for ((k, led) in litIds.withIndex()) ledToK[led] = k
        fun rowDt(py: Double) = (py / f.height.coerceAtLeast(1) - 0.5) * skewS
        // A spot's position moved back to mid-frame for LED k.
        fun obsX(i: Int, k: Int) = f.x[i] - flowX[k] * rowDt(f.py[i].toDouble())
        fun obsY(i: Int, k: Int) = f.y[i] - flowY[k] * rowDt(f.py[i].toDouble())
        val resMaxNs = (config.residualSec * 1e9).toLong()

        /**
         * Where the lit LEDs should show for pose [p]: projected, moved to their row's exposure
         * time, and by their recent residual (the map's error is the same from frame to frame).
         */
        fun project(p: CamPose): Proj {
            val pr = Proj(litIds.size)
            for ((k, led) in litIds.withIndex()) {
                val q = p.project(pos[led]) ?: continue
                if (kotlin.math.abs(q[0]) > hx || kotlin.math.abs(q[1]) > hy) continue
                var x = q[0]
                var y = q[1]
                if (skewS > 0) {
                    val dt = rowDt(f.height / 2.0 + f.fxPx * y)
                    x += flowX[k] * dt
                    y += flowY[k] * dt
                }
                if (resNs[led] != 0L && f.timeNs - resNs[led] <= resMaxNs) {
                    x += resX[led]
                    y += resY[led]
                }
                pr.add(k, x, y)
            }
            return pr
        }

        // The colour gate filters pairings unless it turns out to reject nearly all of them.
        var colourOn = gate != null

        fun colourOk(i: Int, led: Int): Boolean {
            if (!colourOn || gate == null || lit == null || lit.ambiguous[led]) return true
            val o = 3 * led
            return gate.compatible(
                lit.rgb[o].toInt() and 0xFF, lit.rgb[o + 1].toInt() and 0xFF, lit.rgb[o + 2].toInt() and 0xFF,
                f.r[i], f.g[i], f.b[i], f.peak[i]
            )
        }

        /**
         * Pairs spots with projected LEDs within [gate] (radians), one spot per LED (the nearest).
         * With [carriedFirst], spots whose track has an LED take it if it projects within the gate;
         * with [distinct], other spots pair only with a clearly nearest LED.
         */
        fun pair(pr: Proj, gate: Double, carriedFirst: Boolean, distinct: Boolean): Pairs {
            val grid = PointGrid(pr.x, pr.y, pr.n, gate)
            val bestSpot = IntArray(litIds.size) { -1 }
            val bestD = DoubleArray(litIds.size) { Double.MAX_VALUE }
            val carried = BooleanArray(litIds.size)
            val slot = IntArray(litIds.size) { -1 }
            for (j in 0 until pr.n) slot[pr.k[j]] = j
            for (i in 0 until f.n) {
                if (carriedFirst) {
                    val led = trackLed[tids[i]]
                    val k = led?.let { ledToK[it] }?.takeIf { it >= 0 }
                    val j = k?.let { slot[it] } ?: -1
                    if (j >= 0) {
                        val d = hypot(pr.x[j] - f.x[i], pr.y[j] - f.y[i])
                        if (d <= gate && (!carried[k!!] || d < bestD[k])) {
                            bestSpot[k!!] = i
                            bestD[k] = d
                            carried[k] = true
                            continue
                        }
                    }
                }
                val (j1, d1, d2) = grid.nearestTwo(f.x[i], f.y[i], gate)
                if (j1 < 0) continue
                if (distinct && d2 < config.distinctRatio * d1) continue
                val k = pr.k[j1]
                if (carried[k]) continue
                if (!colourOk(i, litIds[k])) continue
                if (d1 < bestD[k]) {
                    bestD[k] = d1
                    bestSpot[k] = i
                }
            }
            val si = ArrayList<Int>()
            val lk = ArrayList<Int>()
            var nc = 0
            for (k in litIds.indices) {
                if (bestSpot[k] >= 0) {
                    si.add(bestSpot[k])
                    lk.add(litIds[k])
                    if (carried[k]) nc++
                }
            }
            return Pairs(si.toIntArray(), lk.toIntArray(), nc)
        }

        fun refine(p: CamPose, pairs: Pairs, huber: Double): CamPose {
            val obj = Array(pairs.n) { pos[pairs.leds[it]] }
            val img = DoubleArray(2 * pairs.n)
            for (k in 0 until pairs.n) {
                val kk = ledToK[pairs.leds[k]]
                img[2 * k] = obsX(pairs.spots[k], kk)
                img[2 * k + 1] = obsY(pairs.spots[k], kk)
            }
            return Pnp.refine(p, obj, img, IntArray(pairs.n) { it }, huber)
        }

        val pr0 = project(pose0)
        if (pr0.n < config.minInliers) return fail("tree out of view", f)
        // An uncertain prediction (after a search, a fast turn or a step) is mostly a shift of the
        // whole picture: find it by a vote, unless enough spots still carry their LED.
        var gate0 = predRad
        val carriedNow = (0 until f.n).count { trackLed.containsKey(tids[it]) }
        if (predRad > 2.5 * inlierRad && carriedNow < 2 * config.minInliers) {
            val sh = shiftVote(f, pr0, predRad, inlierRad)
            if (sh != null) {
                for (j in 0 until pr0.n) {
                    pr0.x[j] -= sh[0]
                    pr0.y[j] -= sh[1]
                }
                gate0 = minOf(predRad, 3 * inlierRad)
            }
        }
        var pairs = pair(pr0, gate0, carriedFirst = true, distinct = true)
        if (pairs.n < 6 && colourOn) {
            // A gate that has learned the wrong colours (the camera's white balance moved, or
            // the picture's colours changed) must not stop tracking: pair by position alone.
            colourOn = false
            pairs = pair(pr0, gate0, carriedFirst = true, distinct = true)
        }
        val pairs0 = pairs.n
        val carried0 = pairs.carried
        if (pairs.n < 6) return fail("too few pairs", f)
        var pose = refine(pose0, pairs, maxOf(inlierRad, predRad / 3))
        // Carried identities keep priority after refining too: a spot's own history is better
        // evidence than which LED happens to project nearest when the map is a few millimetres
        // off (tried: nearest-only gave 25% fewer fixes in the simulator, no fewer gross errors).
        pairs = pair(project(pose), maxOf(inlierRad * 2, minOf(predRad, inlierRad * 3)), carriedFirst = true, distinct = false)
        if (pairs.n < 6) return fail("too few pairs", f)
        pose = refine(pose, pairs, inlierRad)
        val pr = project(pose)
        pairs = pair(pr, inlierRad, carriedFirst = true, distinct = false)
        if (pairs.n >= 6) pose = refine(pose, pairs, inlierRad)

        // Evaluate: residuals, the tree's outline, chance.
        var s2 = 0.0
        var inl = 0
        val keepS = ArrayList<Int>()
        val keepL = ArrayList<Int>()
        for (k in 0 until pairs.n) {
            val q = pose.project(pos[pairs.leds[k]]) ?: continue
            val kk = ledToK[pairs.leds[k]]
            val dx = q[0] - obsX(pairs.spots[k], kk)
            val dy = q[1] - obsY(pairs.spots[k], kk)
            val d2 = dx * dx + dy * dy
            if (d2 <= inlierRad * inlierRad) {
                s2 += d2
                inl++
                keepS.add(pairs.spots[k])
                keepL.add(pairs.leds[k])
            }
        }
        var u0 = Double.MAX_VALUE
        var u1 = -Double.MAX_VALUE
        var v0 = Double.MAX_VALUE
        var v1 = -Double.MAX_VALUE
        for (j in 0 until pr.n) {
            u0 = minOf(u0, pr.x[j]); u1 = maxOf(u1, pr.x[j])
            v0 = minOf(v0, pr.y[j]); v1 = maxOf(v1, pr.y[j])
        }
        val mu = 0.04 * (u1 - u0)
        val mv = 0.04 * (v1 - v0)
        var inTree = 0
        for (i in 0 until f.n) if (f.x[i] in (u0 - mu)..(u1 + mu) && f.y[i] in (v0 - mv)..(v1 + mv)) inTree++
        val area = ((minOf(u1 + mu, hx) - maxOf(u0 - mu, -hx)).coerceAtLeast(0.0)) * ((minOf(v1 + mv, hy) - maxOf(v0 - mv, -hy)).coerceAtLeast(0.0))
        val chance = if (area <= 1e-9) 0.0 else inTree * minOf(1.0, pr.n * PI * inlierRad * inlierRad / area)
        val rms = if (inl > 0) sqrt(s2 / inl) * f.fxPx else Double.MAX_VALUE
        val eyeNew = pose.centre()
        val rotDeg = Math.toDegrees(Rot3.angle(pose.r, pose0.r))
        val jump = dist(eyeNew, e0)
        val horiz = hypot(eyeNew[0], eyeNew[1])
        val minD = maxOf(config.minDist, cone.radiusAt(eyeNew[2]) - config.coneMarginM)
        val reason =
            when {
                inl < config.minInliers -> "too few matches"
                inl < config.minShare * inTree -> "explains too few spots"
                inl < config.overChance * chance + config.minInliers -> "no better than chance"
                rotDeg > config.maxRotDeg -> "turned away from the prediction"
                jump > config.maxJumpM + config.maxSpeed * minOf(dtFix, 0.5) -> "jumped from the prediction"
                horiz < minD || horiz > config.maxDist -> "implausible distance"
                else -> null
            }
        if (DEBUG) println(
            "track: dtFix=%.3f pred=%.1fpx inl=%.1fpx pairs0=%d carried=%d inl=%d/%d chance=%.1f rot=%.2f° jump=%.3f m %s".format(
                dtFix, predRad * f.fxPx, inlierRad * f.fxPx, pairs0, carried0, inl, inTree, chance, rotDeg, jump, reason ?: "ok"
            )
        )
        if (reason != null) return fail(reason, f, inl, inTree, chance)

        // Accepted: carry the identities, update the correction and the motion.
        var carriedInl = 0
        for (k in keepS.indices) {
            val tid = tids[keepS[k]]
            val led = keepL[k]
            if (trackLed[tid] == led) carriedInl++
            val old = ledTrack[led]
            if (old >= 0 && old != tid) trackLed.remove(old)
            trackLed[tid]?.let { prev -> if (prev != led && ledTrack[prev] == tid) ledTrack[prev] = -1 }
            trackLed[tid] = led
            ledTrack[led] = tid
        }
        // Tracks that were paired but are not inliers now lose their LED.
        val inSet = HashSet<Int>(keepS)
        for (i in 0 until f.n) {
            if (i in inSet) continue
            val led = trackLed.remove(tids[i]) ?: continue
            if (ledTrack[led] == tids[i]) ledTrack[led] = -1
        }
        for (k in keepS.indices) {
            val led = keepL[k]
            val q = pose.project(pos[led]) ?: continue
            val kk = ledToK[led]
            val rx = obsX(keepS[k], kk) - q[0]
            val ry = obsY(keepS[k], kk) - q[1]
            if (resNs[led] != 0L && f.timeNs - resNs[led] <= resMaxNs) {
                resX[led] += (rx - resX[led]) * config.residualBlend
                resY[led] += (ry - resY[led]) * config.residualBlend
            } else {
                resX[led] = rx
                resY[led] = ry
            }
            resNs[led] = f.timeNs
        }
        val m = geometry.axes(f.rot)
        corr = CsMath.mul3(CsMath.transpose3(pose.r), CsMath.transpose3(m))
        val prevEye = eye
        if (prevEye != null && dtFix in 0.005..0.15) {
            for (a in 0 until 3) {
                val v = (eyeNew[a] - prevEye[a]) / dtFix
                vel[a] = (vel[a] + (v - vel[a]) * config.velBlend).coerceIn(-config.maxVel, config.maxVel)
            }
        } else {
            vel.fill(0.0)
        }
        eye = eyeNew
        lastFixNs = f.timeNs
        failures = 0
        return Result(
            true, "tracked", pose, eyeNew, corr, inl, inTree, chance, carriedInl, rms,
            keepS.toIntArray(), keepL.toIntArray()
        )
    }

    /** The turn rate from this and the last frame's sensor readings, in the tree frame. */
    private fun updateTurnRate(f: SpotFrame) {
        val pr = prevRot
        val c = corr
        val dt = (f.timeNs - prevRotNs) / 1e9
        if (pr != null && c != null && dt in 0.002..0.1) {
            val w = Rot3.log(CsMath.mul3(f.rot, CsMath.transpose3(pr)))
            val wt = CsMath.mulVec3(c, w)
            for (a in 0 until 3) omega[a] = wt[a] / dt
        } else {
            omega.fill(0.0)
        }
        prevRot = f.rot
        prevRotNs = f.timeNs
    }

    /** The pose [dt] seconds from [p], turning at [omega] and moving at [vel]. */
    private fun poseAt(p: CamPose, dt: Double): CamPose {
        val r = CsMath.mul3(p.r, Rot3.exp(doubleArrayOf(-omega[0] * dt, -omega[1] * dt, -omega[2] * dt)))
        val e = p.centre()
        val ed = doubleArrayOf(e[0] + vel[0] * dt, e[1] + vel[1] * dt, e[2] + vel[2] * dt)
        val t = CsMath.mulVec3(r, ed)
        return CamPose(r, doubleArrayOf(-t[0], -t[1], -t[2]))
    }

    /** Each LED's image velocity (normalised units per second) at pose [p] under the current motion. */
    private fun imageVelocities(p: CamPose, leds: IntArray, vx: DoubleArray, vy: DoubleArray) {
        val h = 0.005
        val a = poseAt(p, -h)
        val b = poseAt(p, h)
        for ((k, led) in leds.withIndex()) {
            val qa = a.project(pos[led]) ?: continue
            val qb = b.project(pos[led]) ?: continue
            vx[k] = (qb[0] - qa[0]) / (2 * h)
            vy[k] = (qb[1] - qa[1]) / (2 * h)
        }
    }

    /**
     * The shift (normalised units, prediction minus spot) most spot-LED pairs within [range]
     * agree on, to within [bin]; null without a clear one.
     */
    private fun shiftVote(f: SpotFrame, pr: Proj, range: Double, bin: Double): DoubleArray? {
        val nb = 2 * kotlin.math.ceil(range / bin).toInt() + 1
        val c0 = nb / 2
        val hist = IntArray(nb * nb)
        val grid = PointGrid(pr.x, pr.y, pr.n, range)
        val ns = minOf(f.n, 250)
        for (i in 0 until ns) {
            grid.forEachWithin(f.x[i], f.y[i], range) { j ->
                val bx = c0 + Math.round((pr.x[j] - f.x[i]) / bin).toInt()
                val by = c0 + Math.round((pr.y[j] - f.y[i]) / bin).toInt()
                if (bx in 0 until nb && by in 0 until nb) hist[by * nb + bx]++
            }
        }
        var best = -1
        var bestV = 0
        for (by in 1 until nb - 1) for (bx in 1 until nb - 1) {
            var v = 0
            for (oy in -1..1) for (ox in -1..1) v += hist[(by + oy) * nb + bx + ox]
            if (v > bestV) {
                bestV = v
                best = by * nb + bx
            }
        }
        if (best < 0 || bestV < config.minInliers) return null
        // Centre of mass of the best 3x3.
        var sx = 0.0
        var sy = 0.0
        var sw = 0.0
        val bx0 = best % nb
        val by0 = best / nb
        for (oy in -1..1) for (ox in -1..1) {
            val w = hist[(by0 + oy) * nb + bx0 + ox].toDouble()
            sx += w * (bx0 + ox - c0)
            sy += w * (by0 + oy - c0)
            sw += w
        }
        return doubleArrayOf(sx / sw * bin, sy / sw * bin)
    }

    private fun fail(reason: String, f: SpotFrame, inl: Int = 0, inTree: Int = 0, chance: Double = 0.0): Result {
        if (corr != null) {
            failures++
            if ((f.timeNs - lastFixNs) / 1e9 > config.lostSec) failures = maxOf(failures, config.lostFrames)
            // A held position should not keep drifting along an old velocity.
            vel.fill(0.0)
        }
        return Result(false, reason, null, null, null, inl, inTree, chance, 0, 0.0, IntArray(0), IntArray(0))
    }

    private fun prune() {
        val cut = frameNo - 30
        val it = trackSeen.entries.iterator()
        while (it.hasNext()) {
            val e = it.next()
            if (e.value < cut) {
                it.remove()
                trackLed.remove(e.key)?.let { led -> if (ledTrack[led] == e.key) ledTrack[led] = -1 }
            }
        }
    }

    private class Proj(cap: Int) {
        val k = IntArray(cap)
        val x = DoubleArray(cap)
        val y = DoubleArray(cap)
        var n = 0

        fun add(kk: Int, xx: Double, yy: Double) {
            k[n] = kk
            x[n] = xx
            y[n] = yy
            n++
        }
    }

    private class Pairs(val spots: IntArray, val leds: IntArray, val carried: Int) {
        val n get() = spots.size
    }

    private fun dist(a: DoubleArray, b: DoubleArray) =
        sqrt((a[0] - b[0]) * (a[0] - b[0]) + (a[1] - b[1]) * (a[1] - b[1]) + (a[2] - b[2]) * (a[2] - b[2]))

    private companion object {
        val DEBUG = System.getenv("F2_DEBUG") != null
    }
}

/** Uniform grid over points for radius-limited nearest-neighbour queries. */
internal class PointGrid(@PublishedApi internal val xs: DoubleArray, @PublishedApi internal val ys: DoubleArray, n: Int, @PublishedApi internal val cell: Double) {
    @PublishedApi internal val map = HashMap<Long, IntArray>()

    init {
        val lists = HashMap<Long, ArrayList<Int>>()
        for (i in 0 until n) lists.getOrPut(key(c(xs[i]), c(ys[i]))) { ArrayList(2) }.add(i)
        for ((k, v) in lists) map[k] = v.toIntArray()
    }

    @PublishedApi internal fun c(v: Double) = floor(v / cell).toInt()

    @PublishedApi internal fun key(a: Int, b: Int) = (a.toLong() shl 32) xor (b.toLong() and 0xffffffffL)

    /** Calls [fn] with each point within [r] of ([x], [y]). */
    inline fun forEachWithin(x: Double, y: Double, r: Double, fn: (Int) -> Unit) {
        val gx = c(x)
        val gy = c(y)
        val reach = kotlin.math.ceil(r / cell).toInt()
        for (ox in -reach..reach) for (oy in -reach..reach) {
            val l = map[key(gx + ox, gy + oy)] ?: continue
            for (j in l) if (hypot(xs[j] - x, ys[j] - y) <= r) fn(j)
        }
    }

    /** The nearest point within [r] (index, distance) and the second nearest's distance (or +inf). */
    fun nearestTwo(x: Double, y: Double, r: Double): Triple<Int, Double, Double> {
        val gx = c(x)
        val gy = c(y)
        val reach = kotlin.math.ceil(r / cell).toInt()
        var best = -1
        var d1 = Double.MAX_VALUE
        var d2 = Double.MAX_VALUE
        for (ox in -reach..reach) for (oy in -reach..reach) {
            val l = map[key(gx + ox, gy + oy)] ?: continue
            for (j in l) {
                val d = hypot(xs[j] - x, ys[j] - y)
                if (d < d1) {
                    d2 = d1
                    d1 = d
                    best = j
                } else if (d < d2) {
                    d2 = d
                }
            }
        }
        if (d1 > r) return Triple(-1, d1, d2)
        return Triple(best, d1, d2)
    }
}
