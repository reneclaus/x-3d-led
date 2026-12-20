package com.reneclaus.x3dled.core.colorscan

import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt
import kotlin.random.Random

/**
 * Incremental structure from motion with known correspondences (decoded LED ids), the Kotlin
 * counterpart of `sim/colorscan/sfm.py`.
 *
 * Keyframes hold identified LEDs in undistorted normalized camera coordinates. [solve]:
 * 1. Initial pair: 8-point essential matrix in RANSAC; the pair maximizing inliers x median
 *    triangulation angle (capped at 8 deg) wins.
 * 2. Until nothing registers: PnP (DLT in RANSAC, then Gauss-Newton) for keyframes with >= 8
 *    known LEDs, accepted with >= max(8, 50%) inliers; triangulate LEDs seen by >= 2 registered
 *    keyframes (random view pairs with angle >= [Config.minTriAngleDeg], keeping the point most
 *    views agree with within triPx); bundle-adjust when the registered set grows by 30%.
 * 3. Final bundle adjustment, drop LEDs with median residual > finalPx and single observations
 *    > 2 x finalPx, adjust again.
 * 4. [Config.strandAssist]: re-place narrow-view and split-view LEDs with a prior from their
 *    strand neighbors (DECISIONS.md S7).
 *
 * Convention: x_cam = R X + t. Scale and frame are arbitrary (first keyframe of the initial pair
 * at the origin, its baseline to the second = 1). Not thread-safe.
 */
class ColorScanSfm(private val fx: Double, private val config: Config = Config()) {
    data class Config(
        val minKeyframeLeds: Int = 12,
        val initMinCommon: Int = 30,
        val initMaxKeyframeGap: Int = 60,
        val initCandidates: Int = 400,
        /**
         * Least median ray angle at the initial pair's points. A pair related mostly by rotation
         * passes the image-parallax check but fixes no depth: a map started from it never grows.
         */
        val initMinRayAngleDeg: Double = 0.2,
        val ransacIterations: Int = 200,
        val pnpPx: Double = 4.0,
        val triPx: Double = 4.0,
        val minTriAngleDeg: Double = 2.0,
        /** Random pairs tried when the widest pair does not explain every observation. */
        val triRansacPairs: Int = 40,
        val minTriInliers: Int = 3,
        /** Share of an LED's observations that must agree on its position. */
        val minTriInlierShare: Double = 0.5,
        val finalPx: Double = 3.0,
        val huberPx: Double = 4.0,
        val baIterations: Int = 15,
        val maxBaKeyframes: Int = 150,
        /** Place weakly triangulated / ambiguous LEDs with the help of their strand neighbors. */
        val strandAssist: Boolean = true,
        /** An LED whose views span less than this is depth-uncertain (strand-assisted). */
        val strandGoodAngleDeg: Double = 8.0,
        /** Most distance between consecutive LEDs, in median neighbor spacings. */
        val strandMaxLink: Double = 1.25,
        /** Strand prediction's standard deviation, in median neighbor spacings (per sqrt(gap)). */
        val strandSigma: Double = 0.3,
        /** Free keyframes and stopping tolerance for the adjustments while registering. */
        val maxIncrementalBaKeyframes: Int = 80,
        val incrementalBaTolerance: Double = 1e-4,
        val seed: Int = 0,
        // Live (incremental) use, see [update].
        val liveInitMinKeyframes: Int = 20,
        val liveInitRetryKeyframes: Int = 10,
        val liveInitCandidates: Int = 120,
        val liveRetries: Int = 3,
        val liveWindow: Int = 15,
        val liveFixedKeyframes: Int = 30,
        val liveLocalBaEvery: Int = 5,
        val liveGlobalBaEvery: Int = 150,
        val liveGlobalBaKeyframes: Int = 60,
        val liveBaIterations: Int = 5,
        val livePixelSigma: Double = 1.0
    )

    class Keyframe(val id: Long, val leds: IntArray, val xn: DoubleArray) {
        val index = HashMap<Int, Int>(leds.size * 2).also { m -> leds.forEachIndexed { i, l -> m[l] = i } }
    }

    class Pose(val r: DoubleArray, val t: DoubleArray) {
        /** Camera center in world coordinates. */
        fun center(): DoubleArray {
            val c = CsMath.mulVec3(CsMath.transpose3(r), t)
            return doubleArrayOf(-c[0], -c[1], -c[2])
        }
    }

    private val px = 1.0 / fx
    private val keyframes = ArrayList<Keyframe>()
    private val byId = HashMap<Long, Keyframe>()
    val poses = HashMap<Long, Pose>()
    val points = HashMap<Int, DoubleArray>()
    private var originId = -1L
    private val rnd = Random(config.seed)

    val keyframeCount: Int get() = keyframes.size

    fun addKeyframe(id: Long, leds: IntArray, xn: DoubleArray) {
        require(xn.size == 2 * leds.size)
        if (leds.size < config.minKeyframeLeds || byId.containsKey(id)) return
        val kf = Keyframe(id, leds, xn)
        keyframes.add(kf)
        byId[id] = kf
    }

    /**
     * Starts from an earlier solution of (some of) these keyframes, e.g. the live map: poses of
     * keyframes that are present and the points. [solve] then skips initialization.
     */
    fun seed(seedPoses: Map<Long, Pose>, seedPoints: Map<Int, DoubleArray>) {
        for ((id, p) in seedPoses) if (byId.containsKey(id)) poses[id] = Pose(p.r.copyOf(), p.t.copyOf())
        for ((led, x) in seedPoints) points[led] = x.copyOf()
        originId = poses.keys.minOrNull() ?: -1L
    }

    /** Runs initialization (if needed), registration and adjustment until nothing changes. */
    fun solve(finalAdjust: Boolean = true): Boolean {
        if (poses.isEmpty() && !initialize()) return false
        register()
        if (finalAdjust) {
            finalBundle()
            if (config.strandAssist) strandAssist()
            dropStrandOutliers()
        }
        return true
    }

    /**
     * Removes LEDs that cannot be where they are: at least two strand neighbors within 2 steps
     * are placed, yet none is within wire reach (1.4 median spacings per step). Such a point
     * comes from a consistently mislabeled track (2026-12-10: LEDs 320 and 529, 60-98 cm from
     * all neighbors); without it the LED is interpolated and asked for again.
     */
    private fun dropStrandOutliers() {
        val u = medianNeighborDistance()
        if (u.isNaN()) return
        val drop = points.keys.filter { led ->
            val x = points[led]!!
            var placed = 0
            var near = false
            for (d in -2..2) {
                val y = points[led + d] ?: continue
                if (d == 0) continue
                placed++
                if (CsMath.norm(sub(x, y)) <= 1.4 * u * kotlin.math.abs(d)) near = true
            }
            placed >= 2 && !near
        }
        for (led in drop) {
            points.remove(led)
            strandAssisted.remove(led)
        }
        strandOutliers.addAll(drop)
    }

    /** LEDs removed by [dropStrandOutliers]. */
    val strandOutliers = HashSet<Int>()

    /** LEDs placed (or moved) by [strandAssist] rather than by triangulation alone. */
    val strandAssisted = HashSet<Int>()

    fun residualsPx(): DoubleArray {
        val r = ArrayList<Double>()
        for ((id, p) in poses) {
            val kf = byId[id]!!
            for (i in kf.leds.indices) {
                val x = points[kf.leds[i]] ?: continue
                r.add(reprojErr(p, x, kf.xn[2 * i], kf.xn[2 * i + 1]) * fx)
            }
        }
        return r.toDoubleArray()
    }

    /** Per LED: registered keyframes observing it and its median reprojection error (px). */
    fun ledStats(): Map<Int, Pair<Int, Double>> {
        val per = HashMap<Int, ArrayList<Double>>()
        for ((id, p) in poses) {
            val kf = byId[id]!!
            for (i in kf.leds.indices) {
                val x = points[kf.leds[i]] ?: continue
                per.getOrPut(kf.leds[i]) { ArrayList() }.add(reprojErr(p, x, kf.xn[2 * i], kf.xn[2 * i + 1]) * fx)
            }
        }
        return per.mapValues { (_, e) -> e.size to e.sorted()[e.size / 2] }
    }

    // ------------------------------------------------------------------ live (incremental) use

    /** LEDs with observations added to registered keyframes by [addObservations] since the last [update]. */
    private val lateObs = HashSet<Int>()

    /**
     * Live use: observations found later for a keyframe already added (an LED identified by
     * geometry-gated decoding after the keyframe went into the map). LEDs it already has are
     * ignored.
     */
    fun addObservations(id: Long, leds: IntArray, xn: DoubleArray) {
        require(xn.size == 2 * leds.size)
        val kf = byId[id] ?: return
        val add = leds.indices.filter { !kf.index.containsKey(leds[it]) }.distinctBy { leds[it] }
        if (add.isEmpty()) return
        val nk = Keyframe(
            id,
            kf.leds + IntArray(add.size) { leds[add[it]] },
            kf.xn + DoubleArray(2 * add.size) { xn[2 * add[it / 2] + it % 2] }
        )
        keyframes[keyframes.indexOf(kf)] = nk
        byId[id] = nk
        if (id in indexed) {
            for (k in add) {
                ledObs.getOrPut(leds[k]) { ArrayList() }.add(id)
                lateObs.add(leds[k])
            }
        }
    }

    /** Registered keyframes observing each LED (indexed as keyframes register; live use). */
    private val ledObs = HashMap<Int, ArrayList<Long>>()
    private val indexed = HashSet<Long>()
    private val failures = HashMap<Long, Int>()
    private var nextPending = 0
    private var registeredSinceLocalBa = 0
    private var registeredSinceGlobalBa = 0
    private var lastInitTry = 0

    /** Views an LED had when it was last triangulated (live use: redone as the views double). */
    private val triangulatedViews = HashMap<Int, Int>()

    private var knownPoints = false

    /**
     * Live use: LED positions already known (a rescan: the tree's map, any similarity frame).
     * New keyframes are registered against them by PnP from the first one, without an initial
     * pair; a known point is re-triangulated from new views only once it has 32 of them.
     */
    fun seedKnownPoints(known: Map<Int, DoubleArray>) {
        if (known.size < 8) return
        for ((led, x) in known) {
            points[led] = x.copyOf()
            triangulatedViews[led] = 16
        }
        knownPoints = true
    }

    /** Per LED (live use): views agreeing with its point, and its 3D uncertainty in SfM units. */
    class LedQuality(val views: Int, val inliers: Int, val spreadDeg: Double, val sigma: Double)

    /**
     * One live step on the keyframes added so far (time order): initialize once there is enough
     * parallax, register new keyframes by PnP seeded with their neighbor's pose, triangulate
     * LEDs with new views, and adjust a window of recent keyframes against a fixed surrounding
     * (every [Config.liveLocalBaEvery] registrations) or a spread of all keyframes (every
     * [Config.liveGlobalBaEvery]). Returns the LEDs whose views or position changed.
     */
    fun update(): Set<Int> {
        val changed = HashSet<Int>()
        if (poses.isEmpty() && knownPoints) {
            // Known points (a rescan) that no keyframe could be registered against: the tree
            // was moved or reshaped. Fall back to building the map from scratch.
            if (keyframes.size >= KNOWN_POINTS_GIVE_UP) {
                knownPoints = false
                points.clear()
                triangulatedViews.clear()
            }
        } else if (poses.isEmpty()) {
            if (keyframes.size < config.liveInitMinKeyframes || keyframes.size - lastInitTry < config.liveInitRetryKeyframes) return changed
            lastInitTry = keyframes.size
            if (!initialize(config.liveInitCandidates)) return changed
        }
        val newly = ArrayList<Long>()
        for (id in poses.keys) if (indexed.add(id)) newly.add(id)
        // Register pending keyframes in time order.
        var i = nextPending
        while (i < keyframes.size) {
            val kf = keyframes[i]
            i++
            if (poses.containsKey(kf.id)) continue
            val known = kf.leds.count { points.containsKey(it) }
            val pose = if (known >= 8) pnp(kf) else null
            if (pose != null) {
                poses[kf.id] = pose
                // registered against known points: the first such pose fixes the gauge
                if (originId < 0) originId = kf.id
                indexed.add(kf.id)
                newly.add(kf.id)
            } else {
                failures[kf.id] = (failures[kf.id] ?: 0) + 1
            }
        }
        // Keep retrying recent failures only (older ones wait for the final solve).
        nextPending = keyframes.indices.firstOrNull { k ->
            val id = keyframes[k].id
            !poses.containsKey(id) && (failures[id] ?: 0) < config.liveRetries
        } ?: keyframes.size
        if (newly.isEmpty() && lateObs.isEmpty()) return changed
        val toTriangulate = HashSet<Int>()
        for (led in lateObs) {
            changed.add(led)
            val n = ledObs[led]?.size ?: 0
            if (!points.containsKey(led) || n >= 2 * (triangulatedViews[led] ?: 0)) toTriangulate.add(led)
        }
        lateObs.clear()
        for (id in newly) {
            val kf = byId[id]!!
            for (led in kf.leds) {
                val lst = ledObs.getOrPut(led) { ArrayList() }
                lst.add(id)
                changed.add(led)
                if (!points.containsKey(led) || lst.size >= 2 * (triangulatedViews[led] ?: 0)) toTriangulate.add(led)
            }
        }
        // New LEDs, and (robustly, from all views) those whose views doubled since: an early
        // point from a few views can be wrong and would otherwise only be refined locally.
        for (led in toTriangulate) {
            val lst = ledObs[led]!!
            if (lst.size < 2) continue
            val x = triangulateRobust(lst.map { byId[it]!! to byId[it]!!.index[led]!! }) ?: continue
            points[led] = x
            triangulatedViews[led] = lst.size
        }
        registeredSinceLocalBa += newly.size
        registeredSinceGlobalBa += newly.size
        if (registeredSinceGlobalBa >= config.liveGlobalBaEvery) {
            registeredSinceGlobalBa = 0
            registeredSinceLocalBa = 0
            bundleAdjust(allObservations(), config.liveGlobalBaKeyframes, 1e-3, iterations = config.liveBaIterations)
            changed.addAll(points.keys)
        } else if (registeredSinceLocalBa >= config.liveLocalBaEvery) {
            registeredSinceLocalBa = 0
            changed.addAll(localBundle())
        }
        return changed
    }

    /** Adjusts the most recent registered keyframes and their LEDs against a fixed spread of the rest. */
    private fun localBundle(): Set<Int> {
        val reg = poses.keys.sorted()
        if (reg.size < 3) return emptySet()
        val window = reg.takeLast(config.liveWindow)
        val rest = reg.dropLast(config.liveWindow)
        val fixed =
            if (rest.size <= config.liveFixedKeyframes) {
                rest
            } else {
                List(config.liveFixedKeyframes) { rest[(it.toLong() * rest.size / config.liveFixedKeyframes).toInt()] }
            }
        val pts = HashSet<Int>()
        for (id in window) for (led in byId[id]!!.leds) if (points.containsKey(led)) pts.add(led)
        val obs = ArrayList<Obs>()
        for (id in window + fixed) {
            val kf = byId[id]!!
            for ((k, led) in kf.leds.withIndex()) if (led in pts) obs.add(Obs(id, led, kf.xn[2 * k], kf.xn[2 * k + 1]))
        }
        bundleAdjust(obs, tolerance = 1e-3, free = window, iterations = config.liveBaIterations)
        return pts
    }

    /**
     * Quality of an LED's current point from all its registered views (live use): views within
     * [Config.triPx], the widest angle between those views' rays, and the RMS 3D uncertainty
     * (SfM units) for [Config.livePixelSigma] image noise, poses taken as exact.
     */
    fun ledQuality(led: Int): LedQuality? {
        val x = points[led] ?: return null
        val lst = ledObs[led] ?: return null
        val thr = config.triPx * px
        val h = DoubleArray(9)
        var inl = 0
        val dirs = ArrayList<DoubleArray>()
        for (id in lst) {
            val p = poses[id] ?: continue
            val kf = byId[id]!!
            val k = kf.index[led] ?: continue
            val r = p.r
            val y0 = r[0] * x[0] + r[1] * x[1] + r[2] * x[2] + p.t[0]
            val y1 = r[3] * x[0] + r[4] * x[1] + r[5] * x[2] + p.t[1]
            val y2 = r[6] * x[0] + r[7] * x[1] + r[8] * x[2] + p.t[2]
            if (y2 <= 1e-9) continue
            val iz = 1.0 / y2
            val ex = y0 * iz - kf.xn[2 * k]
            val ey = y1 * iz - kf.xn[2 * k + 1]
            if (ex * ex + ey * ey > thr * thr) continue
            inl++
            val a02 = -y0 * iz * iz
            val a12 = -y1 * iz * iz
            val j = DoubleArray(6)
            for (c in 0 until 3) {
                j[c] = iz * r[c] + a02 * r[6 + c]
                j[3 + c] = iz * r[3 + c] + a12 * r[6 + c]
            }
            for (a in 0 until 3) for (b in 0 until 3) h[3 * a + b] += j[a] * j[b] + j[3 + a] * j[3 + b]
            if (dirs.size < 40 || inl % max(1, lst.size / 40) == 0) {
                val c = p.center()
                val d = sub(c, x)
                val n = CsMath.norm(d)
                dirs.add(doubleArrayOf(d[0] / n, d[1] / n, d[2] / n))
            }
        }
        var minDot = 1.0
        for (a in dirs.indices) for (b in a + 1 until dirs.size) {
            minDot = min(minDot, dirs[a][0] * dirs[b][0] + dirs[a][1] * dirs[b][1] + dirs[a][2] * dirs[b][2])
        }
        val spread = if (dirs.size < 2) 0.0 else Math.toDegrees(acos(minDot.coerceIn(-1.0, 1.0)))
        val cov = DoubleArray(9)
        val sigma =
            if (inl >= 2 && invert3Into(h, cov, 0)) {
                config.livePixelSigma * px * sqrt(max(0.0, cov[0] + cov[4] + cov[8]))
            } else {
                Double.POSITIVE_INFINITY
            }
        return LedQuality(lst.size, inl, spread, sigma)
    }

    /** Median distance between consecutive LEDs (SfM units), or NaN with too few pairs. */
    fun medianNeighborDistance(): Double {
        val d = points.keys.mapNotNull { i -> points[i + 1]?.let { CsMath.norm(sub(points[i]!!, it)) } }
        return if (d.size < 10) Double.NaN else median(d.toDoubleArray())
    }

    val registeredCount: Int get() = poses.size

    // ------------------------------------------------------------------ initialization

    private fun initialize(maxCandidates: Int = config.initCandidates): Boolean {
        val kfs = keyframes.sortedBy { it.id }
        val cands = ArrayList<Pair<Int, Int>>()
        for (i in kfs.indices) {
            var j = i + 1
            while (j < min(kfs.size, i + 1 + config.initMaxKeyframeGap)) {
                if (kfs[j].id - kfs[i].id < 1_000_000L) cands.add(i to j)
                j += 3
            }
        }
        cands.shuffle(rnd)
        var best: InitResult? = null
        for ((ia, ib) in cands.take(maxCandidates)) {
            val r = tryPair(kfs[ia], kfs[ib]) ?: continue
            if (best == null || r.score > best.score) best = r
        }
        val b = best ?: return false
        originId = b.a.id
        poses[b.a.id] = Pose(doubleArrayOf(1.0, 0.0, 0.0, 0.0, 1.0, 0.0, 0.0, 0.0, 1.0), DoubleArray(3))
        poses[b.b.id] = Pose(b.r, b.t)
        for ((led, x) in b.points) points[led] = x
        return true
    }

    private class InitResult(
        val a: Keyframe,
        val b: Keyframe,
        val r: DoubleArray,
        val t: DoubleArray,
        val points: Map<Int, DoubleArray>,
        val score: Double
    )

    private fun tryPair(a: Keyframe, b: Keyframe): InitResult? {
        val common = a.leds.filter { b.index.containsKey(it) }
        if (common.size < config.initMinCommon) return null
        val n = common.size
        val p1 = DoubleArray(2 * n)
        val p2 = DoubleArray(2 * n)
        val par = DoubleArray(n)
        for ((k, led) in common.withIndex()) {
            val i = a.index[led]!!
            val j = b.index[led]!!
            p1[2 * k] = a.xn[2 * i]
            p1[2 * k + 1] = a.xn[2 * i + 1]
            p2[2 * k] = b.xn[2 * j]
            p2[2 * k + 1] = b.xn[2 * j + 1]
            par[k] = sqrt(sq(p1[2 * k] - p2[2 * k]) + sq(p1[2 * k + 1] - p2[2 * k + 1]))
        }
        if (median(par) < 0.03) return null
        val thr = sq(1.5 * px)
        var bestE: DoubleArray? = null
        var bestIn = 0
        val idx = IntArray(8)
        repeat(config.ransacIterations) {
            sample(n, idx)
            val e = essential(p1, p2, idx) ?: return@repeat
            val cnt = (0 until n).count { sampson(e, p1, p2, it) < thr }
            if (cnt > bestIn) {
                bestIn = cnt
                bestE = e
            }
        }
        var e = bestE ?: return null
        var inl = (0 until n).filter { sampson(e, p1, p2, it) < thr }.toIntArray()
        if (inl.size < 25) return null
        e = essential(p1, p2, inl) ?: e
        inl = (0 until n).filter { sampson(e, p1, p2, it) < thr }.toIntArray()
        val pose = recoverPose(e, p1, p2, inl) ?: return null
        val (r, t, good) = pose
        if (good.size < 25) return null
        val pts = HashMap<Int, DoubleArray>()
        val angles = DoubleArray(good.size)
        val c2 = Pose(r, t).center()
        for ((k, gi) in good.withIndex()) {
            val x = triangulate(IDENTITY_POSE, Pose(r, t), p1[2 * gi], p1[2 * gi + 1], p2[2 * gi], p2[2 * gi + 1])
            pts[common[gi]] = x
            angles[k] = rayAngleDeg(DoubleArray(3), c2, x)
        }
        val ang = median(angles)
        if (ang < config.initMinRayAngleDeg) return null
        return InitResult(a, b, r, t, pts, good.size * min(ang, 8.0))
    }

    private fun sample(n: Int, out: IntArray) {
        var k = 0
        while (k < out.size) {
            val v = rnd.nextInt(n)
            var dup = false
            for (j in 0 until k) if (out[j] == v) dup = true
            if (!dup) out[k++] = v
        }
    }

    /** Linear 8-point essential matrix from the given correspondences, projected to (1, 1, 0). */
    private fun essential(p1: DoubleArray, p2: DoubleArray, idx: IntArray): DoubleArray? {
        if (idx.size < 8) return null
        val a = DoubleArray(idx.size * 9)
        for ((r, i) in idx.withIndex()) {
            val x1 = p1[2 * i]
            val y1 = p1[2 * i + 1]
            val x2 = p2[2 * i]
            val y2 = p2[2 * i + 1]
            val o = r * 9
            a[o] = x2 * x1
            a[o + 1] = x2 * y1
            a[o + 2] = x2
            a[o + 3] = y2 * x1
            a[o + 4] = y2 * y1
            a[o + 5] = y2
            a[o + 6] = x1
            a[o + 7] = y1
            a[o + 8] = 1.0
        }
        val e = CsMath.nullVector(a, idx.size, 9)
        val (u, _, v) = CsMath.svd3(e)
        val d = doubleArrayOf(1.0, 0.0, 0.0, 0.0, 1.0, 0.0, 0.0, 0.0, 0.0)
        return CsMath.mul3(CsMath.mul3(u, d), CsMath.transpose3(v))
    }

    private fun sampson(e: DoubleArray, p1: DoubleArray, p2: DoubleArray, i: Int): Double {
        val x1 = doubleArrayOf(p1[2 * i], p1[2 * i + 1], 1.0)
        val x2 = doubleArrayOf(p2[2 * i], p2[2 * i + 1], 1.0)
        val ex1 = CsMath.mulVec3(e, x1)
        val etx2 = CsMath.mulVec3(CsMath.transpose3(e), x2)
        val num = x2[0] * ex1[0] + x2[1] * ex1[1] + x2[2] * ex1[2]
        val den = sq(ex1[0]) + sq(ex1[1]) + sq(etx2[0]) + sq(etx2[1])
        return num * num / max(den, 1e-30)
    }

    private fun recoverPose(
        e: DoubleArray,
        p1: DoubleArray,
        p2: DoubleArray,
        inl: IntArray
    ): Triple<DoubleArray, DoubleArray, IntArray>? {
        var (u, _, v) = CsMath.svd3(e)
        if (CsMath.det3(u) < 0) u = DoubleArray(9) { -u[it] }
        if (CsMath.det3(v) < 0) v = DoubleArray(9) { -v[it] }
        val w = doubleArrayOf(0.0, -1.0, 0.0, 1.0, 0.0, 0.0, 0.0, 0.0, 1.0)
        val vt = CsMath.transpose3(v)
        val r1 = CsMath.mul3(CsMath.mul3(u, w), vt)
        val r2 = CsMath.mul3(CsMath.mul3(u, CsMath.transpose3(w)), vt)
        val tu = doubleArrayOf(u[2], u[5], u[8])
        var best: Triple<DoubleArray, DoubleArray, IntArray>? = null
        for (r in listOf(r1, r2)) {
            for (sgn in listOf(1.0, -1.0)) {
                val t = doubleArrayOf(sgn * tu[0], sgn * tu[1], sgn * tu[2])
                val pose = Pose(r, t)
                val good = inl.filter {
                    val x = triangulate(IDENTITY_POSE, pose, p1[2 * it], p1[2 * it + 1], p2[2 * it], p2[2 * it + 1])
                    x[2] > 0 && depth(pose, x) > 0
                }.toIntArray()
                if (best == null || good.size > best.third.size) best = Triple(r, t, good)
            }
        }
        return best
    }

    // ------------------------------------------------------------------ registration

    private fun register() {
        var lastBa = poses.size
        triangulateNew()
        while (true) {
            var reg = 0
            val pending = keyframes.filter { !poses.containsKey(it.id) }
                .map { kf -> kf to kf.leds.count { points.containsKey(it) } }
                .sortedByDescending { it.second }
            for ((kf, known) in pending) {
                if (known < 8) break
                val pose = pnp(kf) ?: continue
                poses[kf.id] = pose
                reg++
                if (reg % 10 == 0) triangulateNew()
            }
            triangulateNew()
            if (poses.size > 1.3 * lastBa) {
                bundleAdjust(allObservations(), config.maxIncrementalBaKeyframes, config.incrementalBaTolerance)
                lastBa = poses.size
            }
            if (reg == 0) break
        }
    }

    private fun pnp(kf: Keyframe): Pose? {
        val m = kf.leds.indices.filter { points.containsKey(kf.leds[it]) }
        if (m.size < 8) return null
        val obj = Array(m.size) { points[kf.leds[m[it]]]!! }
        val img = DoubleArray(2 * m.size) { kf.xn[2 * m[it / 2] + it % 2] }
        val thr = config.pnpPx * px
        var best: Pose? = null
        var bestIn = 0
        val idx = IntArray(6)
        // seed with the nearest registered keyframe in time
        nearestRegistered(kf.id)?.let { seed ->
            val p = refinePose(seed, obj, img, IntArray(m.size) { it })
            val c = countInliers(p, obj, img, thr)
            if (c > bestIn) {
                bestIn = c
                best = p
            }
        }
        // a neighboring keyframe's pose that already explains most points needs no RANSAC
        if (bestIn < 0.8 * m.size) repeat(config.ransacIterations) {
            sample(m.size, idx)
            val p = dltPose(obj, img, idx) ?: return@repeat
            val c = countInliers(p, obj, img, thr)
            if (c > bestIn) {
                bestIn = c
                best = p
            }
        }
        var p = best ?: return null
        repeat(2) {
            val inl = (0 until m.size).filter { reprojErr(p, obj[it], img[2 * it], img[2 * it + 1]) < thr }.toIntArray()
            if (inl.size < 6) return null
            p = refinePose(p, obj, img, inl)
        }
        val n = countInliers(p, obj, img, thr)
        return if (n >= max(8.0, 0.5 * m.size)) p else null
    }

    private fun nearestRegistered(id: Long): Pose? {
        var best: Long? = null
        for (k in poses.keys) {
            if (abs(k - id) >= 1_000_000L) continue
            if (best == null || abs(k - id) < abs(best - id)) best = k
        }
        return best?.let { poses[it] }
    }

    private fun countInliers(p: Pose, obj: Array<DoubleArray>, img: DoubleArray, thr: Double) =
        obj.indices.count { reprojErr(p, obj[it], img[2 * it], img[2 * it + 1]) < thr }

    /** DLT camera from >= 6 points (object points centered and scaled for conditioning). */
    private fun dltPose(obj: Array<DoubleArray>, img: DoubleArray, idx: IntArray): Pose? {
        val c = DoubleArray(3)
        for (i in idx) for (k in 0 until 3) c[k] += obj[i][k] / idx.size
        var s = 0.0
        for (i in idx) s += sq(obj[i][0] - c[0]) + sq(obj[i][1] - c[1]) + sq(obj[i][2] - c[2])
        s = sqrt(s / idx.size).coerceAtLeast(1e-9)
        val a = DoubleArray(idx.size * 2 * 12)
        for ((r, i) in idx.withIndex()) {
            val X = (obj[i][0] - c[0]) / s
            val Y = (obj[i][1] - c[1]) / s
            val Z = (obj[i][2] - c[2]) / s
            val x = img[2 * i]
            val y = img[2 * i + 1]
            val o1 = (2 * r) * 12
            val o2 = (2 * r + 1) * 12
            a[o1] = X; a[o1 + 1] = Y; a[o1 + 2] = Z; a[o1 + 3] = 1.0
            a[o1 + 8] = -x * X; a[o1 + 9] = -x * Y; a[o1 + 10] = -x * Z; a[o1 + 11] = -x
            a[o2 + 4] = X; a[o2 + 5] = Y; a[o2 + 6] = Z; a[o2 + 7] = 1.0
            a[o2 + 8] = -y * X; a[o2 + 9] = -y * Y; a[o2 + 10] = -y * Z; a[o2 + 11] = -y
        }
        val p = CsMath.nullVector(a, idx.size * 2, 12)
        val mm = doubleArrayOf(p[0], p[1], p[2], p[4], p[5], p[6], p[8], p[9], p[10])
        val sign = if (CsMath.det3(mm) < 0) -1.0 else 1.0
        for (k in 0 until 9) mm[k] *= sign
        val r = CsMath.orthonormalize(mm)
        val t = solveTranslation(r, obj, img, idx) ?: return null
        return Pose(r, t)
    }

    /** Least-squares t for fixed R from x cross (R X + t) = 0. */
    private fun solveTranslation(r: DoubleArray, obj: Array<DoubleArray>, img: DoubleArray, idx: IntArray): DoubleArray? {
        val ata = DoubleArray(9)
        val atb = DoubleArray(3)
        for (i in idx) {
            val rx = CsMath.mulVec3(r, obj[i])
            val x = img[2 * i]
            val y = img[2 * i + 1]
            // rows: [1, 0, -x] t = x * rx_z - rx_x ; [0, 1, -y] t = y * rx_z - rx_y
            val rows = arrayOf(doubleArrayOf(1.0, 0.0, -x), doubleArrayOf(0.0, 1.0, -y))
            val rhs = doubleArrayOf(x * rx[2] - rx[0], y * rx[2] - rx[1])
            for (q in 0 until 2) {
                for (a in 0 until 3) {
                    atb[a] += rows[q][a] * rhs[q]
                    for (b in 0 until 3) ata[a * 3 + b] += rows[q][a] * rows[q][b]
                }
            }
        }
        return if (CsMath.choleskySolve(ata, atb, 3)) atb else null
    }

    /** Gauss-Newton (Huber) on a pose with left rotation perturbation. */
    private fun refinePose(p0: Pose, obj: Array<DoubleArray>, img: DoubleArray, use: IntArray): Pose {
        var r = p0.r.copyOf()
        val t = p0.t.copyOf()
        val huber = config.huberPx * px
        repeat(10) {
            val h = DoubleArray(36)
            val g = DoubleArray(6)
            for (i in use) {
                val rx = CsMath.mulVec3(r, obj[i])
                val y = doubleArrayOf(rx[0] + t[0], rx[1] + t[1], rx[2] + t[2])
                if (y[2] <= 1e-9) continue
                val iz = 1.0 / y[2]
                val ex = y[0] * iz - img[2 * i]
                val ey = y[1] * iz - img[2 * i + 1]
                val en = sqrt(ex * ex + ey * ey)
                val wgt = if (en <= huber) 1.0 else huber / en
                val jp = DoubleArray(12)
                fillPoseJacobian(rx, y, jp)
                accumulate(h, g, jp, ex, ey, wgt, 6)
            }
            for (k in 0 until 6) h[k * 6 + k] *= 1.0 + 1e-6
            if (!CsMath.choleskySolve(h, g, 6)) return Pose(r, t)
            r = CsMath.mul3(CsMath.rodrigues(doubleArrayOf(-g[0], -g[1], -g[2])), r)
            t[0] -= g[3]
            t[1] -= g[4]
            t[2] -= g[5]
            if (abs(g[0]) + abs(g[1]) + abs(g[2]) < 1e-9 && abs(g[3]) + abs(g[4]) + abs(g[5]) < 1e-9) {
                return Pose(r, t)
            }
        }
        return Pose(r, t)
    }

    // ------------------------------------------------------------------ triangulation

    private fun triangulateNew() {
        val seen = HashMap<Int, ArrayList<Pair<Keyframe, Int>>>()
        for (id in poses.keys) {
            val kf = byId[id]!!
            for ((i, led) in kf.leds.withIndex()) {
                if (!points.containsKey(led)) seen.getOrPut(led) { ArrayList() }.add(kf to i)
            }
        }
        for ((led, lst) in seen) {
            if (lst.size < 2) continue
            val x = triangulateRobust(lst) ?: continue
            points[led] = x
        }
    }

    /**
     * Triangulates one LED from its observations: the widest-baseline pair first, then random
     * pairs (RANSAC) so that a minority of wrong observations (a mislabeled track, glow on a
     * branch) cannot veto an LED that most views agree on. Accepts the point with the most
     * inliers when they are at least [Config.minTriInliers] and a [Config.minTriInlierShare].
     */
    private fun triangulateRobust(lst: List<Pair<Keyframe, Int>>): DoubleArray? {
        val n = lst.size
        val cs = lst.map { poses[it.first.id]!!.center() }
        val ps = lst.map { poses[it.first.id]!! }
        val thr = config.triPx * px
        fun tri(i: Int, j: Int): DoubleArray? {
            val (ka, ia) = lst[i]
            val (kb, ib) = lst[j]
            val x = triangulate(ps[i], ps[j], ka.xn[2 * ia], ka.xn[2 * ia + 1], kb.xn[2 * ib], kb.xn[2 * ib + 1])
            return if (rayAngleDeg(cs[i], cs[j], x) < config.minTriAngleDeg) null else x
        }
        fun inliers(x: DoubleArray): Int {
            var c = 0
            for (k in 0 until n) {
                val p = ps[k]
                if (depth(p, x) <= 0) continue
                val o = lst[k]
                if (reprojErr(p, x, o.first.xn[2 * o.second], o.first.xn[2 * o.second + 1]) <= thr) c++
            }
            return c
        }
        var bi = 0
        var bj = 1
        var bd = -1.0
        for (i in 0 until n) for (j in i + 1 until n) {
            val d = sq(cs[i][0] - cs[j][0]) + sq(cs[i][1] - cs[j][1]) + sq(cs[i][2] - cs[j][2])
            if (d > bd) {
                bd = d
                bi = i
                bj = j
            }
        }
        var best: DoubleArray? = tri(bi, bj)
        var bestIn = best?.let { inliers(it) } ?: 0
        if (bestIn < n && n >= 3) {
            repeat(min(config.triRansacPairs, n * (n - 1) / 2)) {
                val i = rnd.nextInt(n)
                var j = rnd.nextInt(n - 1)
                if (j >= i) j++
                val x = tri(i, j) ?: return@repeat
                val c = inliers(x)
                if (c > bestIn) {
                    bestIn = c
                    best = x
                }
            }
        }
        val x = best ?: return null
        val need = max(2.0, max(config.minTriInliers.toDouble().coerceAtMost(n.toDouble()), config.minTriInlierShare * n))
        return if (bestIn >= need) x else null
    }

    private fun triangulate(pa: Pose, pb: Pose, xa: Double, ya: Double, xb: Double, yb: Double): DoubleArray {
        val a = DoubleArray(16)
        fun rows(p: Pose, x: Double, y: Double, o: Int) {
            for (k in 0 until 3) {
                a[o + k] = x * p.r[6 + k] - p.r[k]
                a[o + 4 + k] = y * p.r[6 + k] - p.r[3 + k]
            }
            a[o + 3] = x * p.t[2] - p.t[0]
            a[o + 7] = y * p.t[2] - p.t[1]
        }
        rows(pa, xa, ya, 0)
        rows(pb, xb, yb, 8)
        val v = CsMath.nullVector(a, 4, 4)
        val w = if (abs(v[3]) < 1e-15) 1e-15 else v[3]
        return doubleArrayOf(v[0] / w, v[1] / w, v[2] / w)
    }

    // ------------------------------------------------------------------ strand assist

    private class View(val pose: Pose, val x: Double, val y: Double)

    /**
     * Uses the wire between consecutive LEDs (at most [Config.strandMaxLink] median spacings
     * apart, except at the joins between strings) to place LEDs the views alone cannot:
     * - An LED seen only from a narrow range of directions (< [Config.strandGoodAngleDeg]) is
     *   well fixed across its rays but not along them. Its position is re-estimated from its rays
     *   plus a Gaussian prior at the position interpolated from well-placed neighbors, which also
     *   places LEDs seen from a single direction.
     * - An LED whose views split into several consistent positions (a reflection, a glow spot or
     *   a mislabeled track also shows its code), so that it was left out or took a position
     *   that fits neither neighbor, takes the position that fits between its neighbors, when
     *   one does and it is clearly better supported than the rest.
     * Scan 2026-12-10 (HISTORY.md 6.25): 7-10 more LEDs placed per take, worst error 6 -> 3 cm.
     */
    private fun strandAssist() {
        val views = HashMap<Int, ArrayList<View>>()
        for ((id, p) in poses) {
            val kf = byId[id]!!
            for ((i, led) in kf.leds.withIndex()) views.getOrPut(led) { ArrayList() }.add(View(p, kf.xn[2 * i], kf.xn[2 * i + 1]))
        }
        val links = points.keys.filter { points.containsKey(it + 1) }.map { CsMath.norm(sub(points[it]!!, points[it + 1]!!)) }
        if (links.size < 10) return
        val sp = median(links.toDoubleArray())
        val thr = config.triPx * px
        fun inliers(led: Int, x: DoubleArray) = views[led].orEmpty().filter { reprojErr(it.pose, x, it.x, it.y) < thr }
        val good = HashSet<Int>()
        for ((led, x) in points) if (spreadDeg(inliers(led, x), x) >= config.strandGoodAngleDeg) good.add(led)
        val placed = HashMap(points)
        fun predict(i: Int): Pair<DoubleArray, Int>? {
            val a = (1..3).map { i - it }.firstOrNull { it in good } ?: return null
            val b = (1..3).map { i + it }.firstOrNull { it in good } ?: return null
            val pa = placed[a]!!
            val pb = placed[b]!!
            if (CsMath.norm(sub(pa, pb)) > (b - a) * config.strandMaxLink * sp) return null // a join
            val t = (i - a).toDouble() / (b - a)
            return DoubleArray(3) { pa[it] + t * (pb[it] - pa[it]) } to (b - a)
        }
        fun links(i: Int, x: DoubleArray) =
            intArrayOf(i - 1, i + 1).count { it in good && CsMath.norm(sub(placed[it]!!, x)) <= config.strandMaxLink * sp }
        for (led in views.keys.sorted()) {
            val vs = views[led]!!
            val pred = predict(led)
            val current = points[led]
            // A well-triangulated LED that fits neither neighbor may have taken a reflection's
            // position (its views split, the wrong side had the majority).
            val misfit = led in good && pred != null && links(led, current!!) == 0
            if (led in good && !misfit) continue
            if ((current == null || misfit) && vs.size >= config.minTriInliers && pred != null) {
                val cs = clusters(vs).filter { spreadDeg(it.second, it.first) >= config.strandGoodAngleDeg }
                    .sortedWith(compareByDescending<Pair<DoubleArray, List<View>>> { links(led, it.first) }.thenByDescending { it.second.size })
                if (cs.isNotEmpty()) {
                    val top = cs[0]
                    val l0 = links(led, top.first)
                    val clear = cs.size == 1 || l0 > links(led, cs[1].first) || top.second.size >= 1.5 * cs[1].second.size
                    if (clear && l0 > 0 && (current == null || l0 > links(led, current))) {
                        points[led] = top.first
                        strandAssisted.add(led)
                        continue
                    }
                }
            }
            if (led in good) continue
            val (p, gap) = pred ?: continue
            val use = points[led]?.let { inliers(led, it) }
                ?: vs.filter { v -> depth(v.pose, p).let { z -> z > 0 && reprojErr(v.pose, p, v.x, v.y) < 0.5 * sp / z + thr } }
            if (use.isEmpty()) continue
            points[led] = fuse(use, p, points[led] ?: p, config.strandSigma * sp * sqrt(gap.toDouble()))
            strandAssisted.add(led)
        }
    }

    /** Largest angle (deg) between the rays from [x] to the cameras of [vs] (at most 60 sampled). */
    private fun spreadDeg(vs: List<View>, x: DoubleArray): Double {
        if (vs.size < 2) return 0.0
        val step = max(1, vs.size / 60)
        val d = vs.indices.step(step).map { k ->
            val c = vs[k].pose.center()
            val v = sub(c, x)
            val n = CsMath.norm(v)
            doubleArrayOf(v[0] / n, v[1] / n, v[2] / n)
        }
        var minDot = 1.0
        for (i in d.indices) for (j in i + 1 until d.size) {
            minDot = min(minDot, d[i][0] * d[j][0] + d[i][1] * d[j][1] + d[i][2] * d[j][2])
        }
        return Math.toDegrees(acos(minDot.coerceIn(-1.0, 1.0)))
    }

    /** Up to three consistent positions among [vs], most supported first (sequential RANSAC). */
    private fun clusters(vs: List<View>): List<Pair<DoubleArray, List<View>>> {
        val out = ArrayList<Pair<DoubleArray, List<View>>>()
        var rest = vs
        val thr = config.triPx * px
        repeat(3) {
            val n = rest.size
            if (n < config.minTriInliers) return out
            var best: DoubleArray? = null
            var bestIn = 0
            repeat(min(200, n * (n - 1) / 2)) {
                val i = rnd.nextInt(n)
                var j = rnd.nextInt(n - 1)
                if (j >= i) j++
                val x = triangulate(rest[i].pose, rest[j].pose, rest[i].x, rest[i].y, rest[j].x, rest[j].y)
                val c = rest.count { reprojErr(it.pose, x, it.x, it.y) < thr }
                if (c > bestIn) {
                    bestIn = c
                    best = x
                }
            }
            val b = best ?: return out
            if (bestIn < config.minTriInliers) return out
            val ins = rest.filter { reprojErr(it.pose, b, it.x, it.y) < thr }
            out.add(triangulateAll(ins) to ins)
            rest = rest.filter { reprojErr(it.pose, b, it.x, it.y) >= thr }
        }
        return out
    }

    private fun triangulateAll(vs: List<View>): DoubleArray {
        val a = DoubleArray(8 * vs.size)
        for ((k, v) in vs.withIndex()) {
            val p = v.pose
            val o = 8 * k
            for (c in 0 until 3) {
                a[o + c] = v.x * p.r[6 + c] - p.r[c]
                a[o + 4 + c] = v.y * p.r[6 + c] - p.r[3 + c]
            }
            a[o + 3] = v.x * p.t[2] - p.t[0]
            a[o + 7] = v.y * p.t[2] - p.t[1]
        }
        val h = CsMath.nullVector(a, 2 * vs.size, 4)
        val w = if (abs(h[3]) < 1e-15) 1e-15 else h[3]
        return doubleArrayOf(h[0] / w, h[1] / w, h[2] / w)
    }

    /** Gauss-Newton on the reprojection errors of [vs] (unit weight per pixel) plus a prior at [p]. */
    private fun fuse(vs: List<View>, p: DoubleArray, x0: DoubleArray, sigma: Double): DoubleArray {
        var x = x0.copyOf()
        val wObs = 1.0 / (px * px)
        val wPrior = 1.0 / (sigma * sigma)
        repeat(10) {
            val h = DoubleArray(9)
            val g = DoubleArray(3)
            for (v in vs) {
                val rx = CsMath.mulVec3(v.pose.r, x)
                val y = doubleArrayOf(rx[0] + v.pose.t[0], rx[1] + v.pose.t[1], rx[2] + v.pose.t[2])
                if (y[2] <= 1e-9) continue
                val iz = 1.0 / y[2]
                val ex = y[0] * iz - v.x
                val ey = y[1] * iz - v.y
                val j = DoubleArray(6)
                for (k in 0 until 3) {
                    j[k] = iz * v.pose.r[k] - y[0] * iz * iz * v.pose.r[6 + k]
                    j[3 + k] = iz * v.pose.r[3 + k] - y[1] * iz * iz * v.pose.r[6 + k]
                }
                for (a in 0 until 3) {
                    g[a] += wObs * (j[a] * ex + j[3 + a] * ey)
                    for (b in 0 until 3) h[3 * a + b] += wObs * (j[a] * j[b] + j[3 + a] * j[3 + b])
                }
            }
            for (a in 0 until 3) {
                g[a] += wPrior * (x[a] - p[a])
                h[4 * a] += wPrior
            }
            val inv = CsMath.invert3(h) ?: return x
            val dx = CsMath.mulVec3(inv, g)
            x = doubleArrayOf(x[0] - dx[0], x[1] - dx[1], x[2] - dx[2])
            if (CsMath.norm(dx) < 1e-9 * (1 + CsMath.norm(x))) return x
        }
        return x
    }

    private fun sub(a: DoubleArray, b: DoubleArray) = doubleArrayOf(a[0] - b[0], a[1] - b[1], a[2] - b[2])

    // ------------------------------------------------------------------ bundle adjustment

    private class Obs(val kf: Long, val led: Int, val x: Double, val y: Double)

    private fun allObservations(): List<Obs> {
        val out = ArrayList<Obs>()
        for (id in poses.keys) {
            val kf = byId[id]!!
            for ((i, led) in kf.leds.withIndex()) {
                if (points.containsKey(led)) out.add(Obs(id, led, kf.xn[2 * i], kf.xn[2 * i + 1]))
            }
        }
        return out
    }

    private fun finalBundle() {
        if (poses.size < 3) return
        bundleAdjust(allObservations())
        val perLed = HashMap<Int, ArrayList<Double>>()
        for (o in allObservations()) {
            perLed.getOrPut(o.led) { ArrayList() }.add(reprojErr(poses[o.kf]!!, points[o.led]!!, o.x, o.y))
        }
        // Keep an LED when most of its observations agree (outlier views are dropped below).
        for ((led, es) in perLed) {
            val ok = es.count { it < 2 * config.finalPx * px }
            if (ok < min(es.size, config.minTriInliers) || ok < config.minTriInlierShare * es.size) points.remove(led)
        }
        val kept = allObservations().filter {
            reprojErr(poses[it.kf]!!, points[it.led]!!, it.x, it.y) < 2 * config.finalPx * px
        }
        bundleAdjust(kept)
        // keyframes left out of the adjustment (cap) follow by PnP against the adjusted points
        for (kf in keyframes) {
            if (!poses.containsKey(kf.id)) continue
            val m = kf.leds.indices.filter { points.containsKey(kf.leds[it]) }
            if (m.size < 6) continue
            val obj = Array(m.size) { points[kf.leds[m[it]]]!! }
            val img = DoubleArray(2 * m.size) { kf.xn[2 * m[it / 2] + it % 2] }
            poses[kf.id] = refinePose(poses[kf.id]!!, obj, img, IntArray(m.size) { it })
        }
    }

    /**
     * Levenberg-Marquardt with the Schur complement on points, Huber weights by IRLS. The free
     * keyframes are [free] when given, otherwise at most [maxKeyframes] evenly spread ones; the
     * origin pose is always fixed. Observations from keyframes that are not free still constrain
     * the points. Allocation-free inner loops: this runs every few keyframes during a live scan.
     */
    private fun bundleAdjust(
        obsIn: List<Obs>,
        maxKeyframes: Int = config.maxBaKeyframes,
        tolerance: Double = 1e-6,
        free: Collection<Long>? = null,
        iterations: Int = config.baIterations
    ) {
        val freeKf =
            (
                free?.toList()?.sorted() ?: run {
                    val allKf = obsIn.map { it.kf }.distinct().sorted()
                    if (allKf.size <= maxKeyframes) {
                        allKf
                    } else {
                        val step = allKf.size.toDouble() / maxKeyframes
                        (0 until maxKeyframes).map { allKf[(it * step).toInt()] }
                    }
                }
                ).filter { it != originId && poses.containsKey(it) }
        val kIdx = HashMap<Long, Int>(freeKf.size * 2).also { m -> freeKf.forEachIndexed { i, k -> m[k] = i } }
        // Observations from keyframes that are not free stay in as fixed constraints: without them
        // a point seen by few free keyframes drifts away from its other views, and with a single
        // fixed camera the scale is free (2026-12-10 scan with LEDs going dark: BA diverged).
        val obs = obsIn
        val nc = freeKf.size
        val no = obs.size
        if (nc == 0 || no == 0) return
        // Flatten: per observation its pose slot (-1 fixed), point slot and Hpl block.
        val leds = ArrayList<Int>()
        val lIdx = HashMap<Int, Int>()
        val oc = IntArray(no)
        val ol = IntArray(no)
        val ox = DoubleArray(no)
        val oy = DoubleArray(no)
        val oPose = arrayOfNulls<Pose>(no)
        val blockOf = HashMap<Long, Int>()
        val ob = IntArray(no)
        for ((k, o) in obs.withIndex()) {
            oc[k] = kIdx[o.kf] ?: -1
            ol[k] = lIdx.getOrPut(o.led) { leds.add(o.led); leds.size - 1 }
            ox[k] = o.x
            oy[k] = o.y
            oPose[k] = poses[o.kf]
            ob[k] = if (oc[k] < 0) -1 else blockOf.getOrPut(oc[k].toLong() shl 32 or ol[k].toLong()) { blockOf.size }
        }
        val np = leds.size
        val nb = blockOf.size
        // Blocks grouped by point for the Schur complement.
        val blockCam = IntArray(nb)
        val blockPt = IntArray(nb)
        for ((key, b) in blockOf) {
            blockCam[b] = (key shr 32).toInt()
            blockPt[b] = (key and 0xffffffffL).toInt()
        }
        val ptStart = IntArray(np + 1)
        for (b in 0 until nb) ptStart[blockPt[b] + 1]++
        for (l in 0 until np) ptStart[l + 1] += ptStart[l]
        val ptBlocks = IntArray(nb)
        run {
            val fill = ptStart.copyOf()
            for (b in 0 until nb) ptBlocks[fill[blockPt[b]]++] = b
        }
        val px3 = DoubleArray(3 * np)
        for ((l, led) in leds.withIndex()) points[led]!!.copyInto(px3, 3 * l)
        val camR = Array(nc) { poses[freeKf[it]]!!.r.copyOf() }
        val camT = Array(nc) { poses[freeKf[it]]!!.t.copyOf() }
        fun poseR(k: Int) = if (oc[k] >= 0) camR[oc[k]] else oPose[k]!!.r
        fun poseT(k: Int) = if (oc[k] >= 0) camT[oc[k]] else oPose[k]!!.t

        val huber = config.huberPx * px
        fun cost(pts: DoubleArray, rs: Array<DoubleArray>, ts: Array<DoubleArray>): Double {
            var c = 0.0
            for (k in 0 until no) {
                val r = if (oc[k] >= 0) rs[oc[k]] else oPose[k]!!.r
                val t = if (oc[k] >= 0) ts[oc[k]] else oPose[k]!!.t
                val l = 3 * ol[k]
                val x = pts[l]
                val y = pts[l + 1]
                val z = pts[l + 2]
                val zc = r[6] * x + r[7] * y + r[8] * z + t[2]
                val e =
                    if (zc <= 1e-9) {
                        1.0
                    } else {
                        val ex = (r[0] * x + r[1] * y + r[2] * z + t[0]) / zc - ox[k]
                        val ey = (r[3] * x + r[4] * y + r[5] * z + t[1]) / zc - oy[k]
                        sqrt(ex * ex + ey * ey)
                    }
                c += if (e <= huber) 0.5 * e * e else huber * (e - 0.5 * huber)
            }
            return c
        }

        val hpp = DoubleArray(36 * nc)
        val gp = DoubleArray(6 * nc)
        val hll = DoubleArray(9 * np)
        val gl = DoubleArray(3 * np)
        val hpl = DoubleArray(18 * nb)
        val jl = DoubleArray(6)
        val jp = DoubleArray(12)
        val rx = DoubleArray(3)
        val yv = DoubleArray(3)
        val n6 = 6 * nc
        val sMat = DoubleArray(n6 * n6)
        val rhs = DoubleArray(n6)
        val hllInv = DoubleArray(9 * np)
        val wv = DoubleArray(18 * nb)
        val dl = DoubleArray(3 * np)
        val m3 = DoubleArray(9)
        var lambda = 1e-3
        var cost = cost(px3, camR, camT)
        repeat(iterations) {
            hpp.fill(0.0)
            gp.fill(0.0)
            hll.fill(0.0)
            gl.fill(0.0)
            hpl.fill(0.0)
            for (k in 0 until no) {
                val r = poseR(k)
                val t = poseT(k)
                val l = ol[k]
                val x0 = px3[3 * l]
                val x1 = px3[3 * l + 1]
                val x2 = px3[3 * l + 2]
                rx[0] = r[0] * x0 + r[1] * x1 + r[2] * x2
                rx[1] = r[3] * x0 + r[4] * x1 + r[5] * x2
                rx[2] = r[6] * x0 + r[7] * x1 + r[8] * x2
                yv[0] = rx[0] + t[0]
                yv[1] = rx[1] + t[1]
                yv[2] = rx[2] + t[2]
                if (yv[2] <= 1e-9) continue
                val iz = 1.0 / yv[2]
                val ex = yv[0] * iz - ox[k]
                val ey = yv[1] * iz - oy[k]
                val en = sqrt(ex * ex + ey * ey)
                val w = if (en <= huber) 1.0 else huber / en
                val a02 = -yv[0] * iz * iz
                val a12 = -yv[1] * iz * iz
                for (c in 0 until 3) {
                    jl[c] = iz * r[c] + a02 * r[6 + c]
                    jl[3 + c] = iz * r[3 + c] + a12 * r[6 + c]
                }
                accumulateBlock(hll, 9 * l, gl, 3 * l, jl, 3, ex, ey, w)
                val ci = oc[k]
                if (ci < 0) continue
                fillPoseJacobian(rx, yv, jp)
                accumulateBlock(hpp, 36 * ci, gp, 6 * ci, jp, 6, ex, ey, w)
                val bo = 18 * ob[k]
                for (a in 0 until 6) {
                    val pa = jp[a]
                    val pb = jp[6 + a]
                    for (c in 0 until 3) hpl[bo + a * 3 + c] += w * (pa * jl[c] + pb * jl[3 + c])
                }
            }
            // try steps with increasing damping
            var accepted = false
            var tries = 0
            while (!accepted && tries < 6) {
                tries++
                // Reduced camera system S dp = rhs.
                sMat.fill(0.0)
                gp.copyInto(rhs)
                for (c in 0 until nc) for (a in 0 until 6) for (b in 0 until 6) {
                    sMat[(6 * c + a) * n6 + 6 * c + b] = hpp[36 * c + a * 6 + b]
                }
                for (i in 0 until n6) sMat[i * n6 + i] = sMat[i * n6 + i] * (1 + lambda) + 1e-12
                var singular = false
                for (l in 0 until np) {
                    for (q in 0 until 9) m3[q] = hll[9 * l + q]
                    for (q in 0 until 3) m3[q * 3 + q] = m3[q * 3 + q] * (1 + lambda) + 1e-12
                    if (!invert3Into(m3, hllInv, 9 * l)) {
                        singular = true
                        break
                    }
                }
                if (singular) {
                    lambda *= 10
                    continue
                }
                for (l in 0 until np) {
                    val io = 9 * l
                    val g0 = gl[3 * l]
                    val g1 = gl[3 * l + 1]
                    val g2 = gl[3 * l + 2]
                    for (q in ptStart[l] until ptStart[l + 1]) {
                        val b = ptBlocks[q]
                        val bo = 18 * b
                        val ci = blockCam[b]
                        // W = Hpl * Hll^-1 (6x3)
                        for (a in 0 until 6) for (j in 0 until 3) {
                            wv[bo + a * 3 + j] =
                                hpl[bo + a * 3] * hllInv[io + j] + hpl[bo + a * 3 + 1] * hllInv[io + 3 + j] +
                                hpl[bo + a * 3 + 2] * hllInv[io + 6 + j]
                        }
                        for (a in 0 until 6) {
                            rhs[6 * ci + a] -= wv[bo + a * 3] * g0 + wv[bo + a * 3 + 1] * g1 + wv[bo + a * 3 + 2] * g2
                        }
                    }
                    for (q1 in ptStart[l] until ptStart[l + 1]) {
                        val b1 = ptBlocks[q1]
                        val w1 = 18 * b1
                        val ci = blockCam[b1]
                        for (q2 in ptStart[l] until ptStart[l + 1]) {
                            val b2 = ptBlocks[q2]
                            val h2 = 18 * b2
                            val cj = blockCam[b2]
                            for (a in 0 until 6) {
                                val row = (6 * ci + a) * n6 + 6 * cj
                                val wa0 = wv[w1 + a * 3]
                                val wa1 = wv[w1 + a * 3 + 1]
                                val wa2 = wv[w1 + a * 3 + 2]
                                for (c in 0 until 6) {
                                    sMat[row + c] -= wa0 * hpl[h2 + c * 3] + wa1 * hpl[h2 + c * 3 + 1] + wa2 * hpl[h2 + c * 3 + 2]
                                }
                            }
                        }
                    }
                }
                if (!CsMath.choleskySolve(sMat, rhs, n6)) {
                    lambda *= 10
                    continue
                }
                val dp = rhs
                for (l in 0 until np) {
                    var g0 = gl[3 * l]
                    var g1 = gl[3 * l + 1]
                    var g2 = gl[3 * l + 2]
                    for (q in ptStart[l] until ptStart[l + 1]) {
                        val b = ptBlocks[q]
                        val bo = 18 * b
                        val c6 = 6 * blockCam[b]
                        for (a in 0 until 6) {
                            val d = dp[c6 + a]
                            g0 -= hpl[bo + a * 3] * d
                            g1 -= hpl[bo + a * 3 + 1] * d
                            g2 -= hpl[bo + a * 3 + 2] * d
                        }
                    }
                    val io = 9 * l
                    dl[3 * l] = hllInv[io] * g0 + hllInv[io + 1] * g1 + hllInv[io + 2] * g2
                    dl[3 * l + 1] = hllInv[io + 3] * g0 + hllInv[io + 4] * g1 + hllInv[io + 5] * g2
                    dl[3 * l + 2] = hllInv[io + 6] * g0 + hllInv[io + 7] * g1 + hllInv[io + 8] * g2
                }
                val newR = Array(nc) { ci ->
                    CsMath.mul3(CsMath.rodrigues(doubleArrayOf(-dp[6 * ci], -dp[6 * ci + 1], -dp[6 * ci + 2])), camR[ci])
                }
                val newT = Array(nc) { ci ->
                    doubleArrayOf(camT[ci][0] - dp[6 * ci + 3], camT[ci][1] - dp[6 * ci + 4], camT[ci][2] - dp[6 * ci + 5])
                }
                val newP = DoubleArray(3 * np) { px3[it] - dl[it] }
                val newCost = cost(newP, newR, newT)
                if (newCost < cost) {
                    accepted = true
                    lambda = max(lambda / 3, 1e-9)
                    val rel = (cost - newCost) / cost
                    cost = newCost
                    for (ci in 0 until nc) {
                        camR[ci] = newR[ci]
                        camT[ci] = newT[ci]
                    }
                    newP.copyInto(px3)
                    if (rel < tolerance) {
                        writeBack(freeKf, camR, camT, leds, px3)
                        return
                    }
                } else {
                    lambda *= 10
                }
            }
            if (!accepted) {
                writeBack(freeKf, camR, camT, leds, px3)
                return
            }
        }
        writeBack(freeKf, camR, camT, leds, px3)
    }

    private fun writeBack(freeKf: List<Long>, camR: Array<DoubleArray>, camT: Array<DoubleArray>, leds: List<Int>, px3: DoubleArray) {
        for ((ci, k) in freeKf.withIndex()) poses[k] = Pose(camR[ci], camT[ci])
        for ((l, led) in leds.withIndex()) points[led] = doubleArrayOf(px3[3 * l], px3[3 * l + 1], px3[3 * l + 2])
    }

    /** 3x3 inverse of [m] into [out] at [o] (cofactors); false when singular. */
    private fun invert3Into(m: DoubleArray, out: DoubleArray, o: Int): Boolean {
        val c0 = m[4] * m[8] - m[5] * m[7]
        val c1 = m[5] * m[6] - m[3] * m[8]
        val c2 = m[3] * m[7] - m[4] * m[6]
        val det = m[0] * c0 + m[1] * c1 + m[2] * c2
        if (abs(det) < 1e-300 || det.isNaN()) return false
        val id = 1.0 / det
        out[o] = c0 * id
        out[o + 1] = (m[2] * m[7] - m[1] * m[8]) * id
        out[o + 2] = (m[1] * m[5] - m[2] * m[4]) * id
        out[o + 3] = c1 * id
        out[o + 4] = (m[0] * m[8] - m[2] * m[6]) * id
        out[o + 5] = (m[2] * m[3] - m[0] * m[5]) * id
        out[o + 6] = c2 * id
        out[o + 7] = (m[1] * m[6] - m[0] * m[7]) * id
        out[o + 8] = (m[0] * m[4] - m[1] * m[3]) * id
        return true
    }

    // ------------------------------------------------------------------ helpers

    /** d proj / d [delta_rot (left), t] for Y = R X + t with rx = R X (2 x 6, rows x then y). */
    private fun fillPoseJacobian(rx: DoubleArray, y: DoubleArray, jp: DoubleArray) {
        val iz = 1.0 / y[2]
        val a00 = iz
        val a02 = -y[0] * iz * iz
        val a11 = iz
        val a12 = -y[1] * iz * iz
        // dY/d delta = -[rx]x
        val m = doubleArrayOf(0.0, rx[2], -rx[1], -rx[2], 0.0, rx[0], rx[1], -rx[0], 0.0)
        for (k in 0 until 3) {
            jp[k] = a00 * m[k] + a02 * m[6 + k]
            jp[6 + k] = a11 * m[3 + k] + a12 * m[6 + k]
        }
        jp[3] = a00
        jp[4] = 0.0
        jp[5] = a02
        jp[9] = 0.0
        jp[10] = a11
        jp[11] = a12
    }

    private fun accumulate(h: DoubleArray, g: DoubleArray, j: DoubleArray, ex: Double, ey: Double, w: Double, n: Int) =
        accumulateBlock(h, 0, g, 0, j, n, ex, ey, w)

    private fun accumulateBlock(
        h: DoubleArray,
        ho: Int,
        g: DoubleArray,
        go: Int,
        j: DoubleArray,
        n: Int,
        ex: Double,
        ey: Double,
        w: Double
    ) {
        for (a in 0 until n) {
            g[go + a] += w * (j[a] * ex + j[n + a] * ey)
            for (b in 0 until n) h[ho + a * n + b] += w * (j[a] * j[b] + j[n + a] * j[n + b])
        }
    }

    private fun depth(p: Pose, x: DoubleArray) = p.r[6] * x[0] + p.r[7] * x[1] + p.r[8] * x[2] + p.t[2]

    private fun reprojErr(p: Pose, x: DoubleArray, u: Double, v: Double): Double {
        val rx = CsMath.mulVec3(p.r, x)
        val z = rx[2] + p.t[2]
        if (z <= 1e-9) return Double.MAX_VALUE
        return sqrt(sq((rx[0] + p.t[0]) / z - u) + sq((rx[1] + p.t[1]) / z - v))
    }

    private fun rayAngleDeg(c1: DoubleArray, c2: DoubleArray, x: DoubleArray): Double {
        val a = doubleArrayOf(x[0] - c1[0], x[1] - c1[1], x[2] - c1[2])
        val b = doubleArrayOf(x[0] - c2[0], x[1] - c2[1], x[2] - c2[2])
        val c = (a[0] * b[0] + a[1] * b[1] + a[2] * b[2]) / (CsMath.norm(a) * CsMath.norm(b) + 1e-12)
        return Math.toDegrees(acos(c.coerceIn(-1.0, 1.0)))
    }

    private companion object {
        /** Keyframes without a single registration before known points are given up (live use). */
        const val KNOWN_POINTS_GIVE_UP = 100

        val IDENTITY_POSE = Pose(doubleArrayOf(1.0, 0.0, 0.0, 0.0, 1.0, 0.0, 0.0, 0.0, 1.0), DoubleArray(3))

        fun sq(x: Double) = x * x

        fun median(a: DoubleArray): Double {
            if (a.isEmpty()) return 0.0
            val s = a.sortedArray()
            val m = s.size / 2
            return if (s.size % 2 == 1) s[m] else 0.5 * (s[m - 1] + s[m])
        }
    }
}
