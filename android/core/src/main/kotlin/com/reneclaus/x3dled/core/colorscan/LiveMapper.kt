package com.reneclaus.x3dled.core.colorscan

/**
 * Real-time 3D localization during a scan (DECISIONS.md S8, ALGORITHM_SCAN.md 7): keyframes from a
 * [ColorScanSession] go, once their LED labels have settled, into an incremental [ColorScanSfm]
 * that registers them as they come. Each LED is *localized* once its point is well supported:
 * enough agreeing views over a wide enough angle and a small 3D uncertainty.
 *
 * Localized LEDs are no longer needed on the tree except as tracking features, so [ledOff] marks
 * all of them off except every [Config.anchorStride]-th LED along the strand (the anchors), which
 * stay lit so that later keyframes can still be registered.
 *
 * Not thread-safe: [takeKeyframes] reads the session (its thread), [addKeyframe] and [update]
 * may run on another thread when the caller hands keyframes over.
 */
class LiveMapper(
    val ledCount: Int,
    private val fxPixels: Double,
    private val config: Config = Config(),
    /** Added to session keyframe ids (rescans: the take's [ScanKeyframes.TAKE_ID_STRIDE] base). */
    private val idBase: Long = 0L,
    /** LEDs already localized by earlier scans (a rescan): off from the start unless anchors. */
    private val prior: Set<Int> = emptySet(),
    /**
     * Their positions (a rescan: the tree's map in any similarity frame): new keyframes register
     * against them from the start instead of the map being built from the new walk alone, where
     * most LEDs are dark.
     */
    priorPoints: Map<Int, DoubleArray> = emptyMap()
) {
    data class Config(
        /** A keyframe joins the map this long after capture, when its tracks have been decoded. */
        val labelLagNs: Long = 1_000_000_000L,
        val minInliers: Int = 8,
        val minSpreadDeg: Double = 15.0,
        /**
         * RMS 3D uncertainty for an LED to count as localized, in LED spacings (the median
         * distance between strand neighbors, the map's own unit): 0.11 is 1 cm on a 9.3 cm string.
         */
        val maxSigmaSpacings: Double = 0.11,
        /** Every n-th LED stays lit after it is localized (tracking anchors); 0 keeps all LEDs lit. */
        val anchorStride: Int = 4,
        /**
         * The string's LED spacing, only to show the guide ([guide]) in meters; nothing the live
         * map decides depends on it, so a wrong value does not matter (DECISIONS.md S15).
         */
        val neighborSpacingM: Double = ColorScanTreeFrame.DEFAULT_NEIGHBOR_SPACING_M,
        val sfm: ColorScanSfm.Config = ColorScanSfm.Config(),
        /** Geometry-gated decoding ([gateRequests], DECISIONS.md S6). */
        val gate: Boolean = true,
        /** A blob gets a candidate list only when at most this many LEDs can be there. */
        val gateMaxCandidates: Int = 6,
        /** A lit localized LED is a candidate for blobs within this distance of its projection. */
        val gateAnchorPx: Double = 15.0,
        /** An unlocalized LED's region: placed strand neighbors within this many steps... */
        val gateReach: Int = 8,
        /** ...and within this many LED spacings per step of them, plus [gateSlackSpacings] spacings. */
        val gateStepSlack: Double = 1.25,
        val gateSlackSpacings: Double = 0.32
    )

    /**
     * A keyframe's labeled LEDs, and the blobs not identified when it was taken ([free] track
     * ids, [freeXn] undistorted normalized coordinates) for geometry-gated decoding.
     */
    class Keyframe(
        val id: Long,
        val timeNs: Long,
        val leds: IntArray,
        val xn: DoubleArray,
        val free: IntArray = IntArray(0),
        val freeXn: DoubleArray = DoubleArray(0),
        /** Camera -> world rotation from the IMU (row-major, world z up), if known. */
        val worldFromCamera: DoubleArray? = null
    )

    /** A blob of a registered keyframe and the LEDs that can be there. */
    class GateRequest(val keyframeId: Long, val trackId: Int, val x: Double, val y: Double, val candidates: IntArray)

    /** A gated (or late) identification to add to the map: [led] seen at (x, y) in the keyframe. */
    class GateResult(val keyframeId: Long, val led: Int, val x: Double, val y: Double)

    private val sfm = ColorScanSfm(fxPixels, config.sfm).also { it.seedKnownPoints(priorPoints) }

    /** A rescan's map starts in the tree's own frame (z up). */
    private val priorFrame = priorPoints.size >= 8

    // IMU orientation of the keyframes that had one, in the order they were added.
    private val orientation = HashMap<Long, DoubleArray>()
    private val oriented = ArrayList<Long>()
    private var taken = 0

    /** LEDs localized so far (never reset). */
    val localized = BooleanArray(ledCount)

    /** When each LED was turned off (ns, the scan's clock), or [Long.MAX_VALUE] while lit. */
    val offSinceNs = LongArray(ledCount) { Long.MAX_VALUE }

    var localizedCount = 0
        private set

    init {
        for (led in prior) {
            if (led !in 0 until ledCount) continue
            localized[led] = true
            localizedCount++
            if (!isAnchor(led)) offSinceNs[led] = Long.MIN_VALUE
        }
    }

    /** Which LEDs should be dark now ([ledOff] for every LED). */
    fun offMask(): BooleanArray = BooleanArray(ledCount) { ledOff(it) }

    /**
     * Drive state per LED for [ColorCodePattern.renderCode]: localized LEDs off except anchors,
     * the rest at full level.
     */
    fun driveStates(): ByteArray = ByteArray(ledCount) { if (ledOff(it)) ColorCodePattern.OFF else ColorCodePattern.FULL }

    /**
     * One LED spacing in SfM units: the median distance between placed strand neighbors (NaN
     * until there are enough). The live map's thresholds are in spacings, so it needs no scale.
     */
    var spacingUnits = Double.NaN
        private set

    /** Meters per SfM unit, from [Config.neighborSpacingM] (NaN until [spacingUnits] is known); for display only. */
    val metersPerUnit: Double get() = config.neighborSpacingM / spacingUnits

    val keyframeCount: Int get() = sfm.keyframeCount
    val registeredCount: Int get() = sfm.registeredCount
    val pointCount: Int get() = sfm.points.size

    /** Capture time of the newest keyframe in the map. */
    var latestKeyframeNs = 0L
        private set

    fun isAnchor(led: Int) = config.anchorStride <= 0 || led % config.anchorStride == 0

    /** True when [led] should be dark on the tree from now on. */
    fun ledOff(led: Int) = localized[led] && !isAnchor(led)

    /**
     * Keyframes of [session] captured at least [Config.labelLagNs] before [nowNs] that have not
     * been taken yet, resolved with the labels known now. Call on the session's thread.
     */
    fun takeKeyframes(session: ColorScanSession, nowNs: Long): List<Keyframe> {
        val out = ArrayList<Keyframe>()
        while (taken < session.keyframeCount && session.keyframeTimeNs(taken) <= nowNs - config.labelLagNs) {
            val t = session.keyframeTimeNs(taken)
            session.resolveKeyframe(taken)?.let { (id, leds, xn) ->
                val (free, freeXn) = if (config.gate) session.unlabeledBlobs(taken) else IntArray(0) to DoubleArray(0)
                out.add(Keyframe(idBase + id, t, leds, xn, free, freeXn, session.keyframeWorldFromCamera(taken)))
            }
            taken++
        }
        return out
    }

    fun addKeyframe(kf: Keyframe) {
        sfm.addKeyframe(kf.id, kf.leds, kf.xn)
        kf.worldFromCamera?.let {
            orientation[kf.id] = it
            oriented.add(kf.id)
        }
        latestKeyframeNs = maxOf(latestKeyframeNs, kf.timeNs)
        if (kf.free.isNotEmpty()) {
            gatePending.addLast(kf)
            while (gatePending.size > GATE_PENDING_MAX) gatePending.removeFirst()
        }
    }

    // ------------------------------------------------------------ geometry-gated decoding (DECISIONS.md S6)

    /** Keyframes with unidentified blobs, waiting for their pose. */
    private val gatePending = ArrayDeque<Keyframe>()

    /** Blobs given a candidate list, and gated observations added to the map. */
    var gateRequestsMade = 0L
        private set
    var gateObservations = 0L
        private set

    /**
     * For the unidentified blobs of keyframes registered since the last call: the LEDs that can
     * be there, when they are few ([Config.gateMaxCandidates]). Candidates are the lit localized
     * LEDs (anchors) projecting within [Config.gateAnchorPx] of the blob, and the LEDs not yet
     * localized whose possible region the blob's ray passes through: within wire reach of the
     * nearest placed strand neighbor on either side. An LED with no placed neighbor within
     * [Config.gateReach] steps can be anywhere, so it is a candidate for every blob; with more of
     * those than the limit, no blob gets a list. LEDs the keyframe already has are left out.
     */
    fun gateRequests(): List<GateRequest> {
        val out = ArrayList<GateRequest>()
        // the decoder keeps an unidentified track's steps for a few seconds only
        while (gatePending.isNotEmpty() && gatePending.first().timeNs < latestKeyframeNs - GATE_MAX_AGE_NS) gatePending.removeFirst()
        if (gatePending.isEmpty() || spacingUnits.isNaN()) return out
        val spacing = spacingUnits
        val slack = config.gateSlackSpacings * spacingUnits
        val anywhere = ArrayList<Int>()
        // per unlocalized LED: up to two balls (center, radius) its position must lie in
        val regions = ArrayList<Pair<Int, List<Pair<DoubleArray, Double>>>>()
        for (i in 0 until ledCount) {
            if (localized[i]) continue
            val balls = ArrayList<Pair<DoubleArray, Double>>()
            for (dir in intArrayOf(-1, 1)) {
                for (k in 1..config.gateReach) {
                    val j = i + dir * k
                    if (j !in 0 until ledCount) break
                    if (!localized[j]) continue
                    val p = sfm.points[j] ?: continue
                    balls.add(p to config.gateStepSlack * spacing * k + slack)
                    break
                }
            }
            if (balls.isEmpty()) anywhere.add(i) else regions.add(i to balls)
        }
        if (anywhere.size > config.gateMaxCandidates) return out
        val ready = gatePending.filter { sfm.poses.containsKey(it.id) }
        if (ready.isEmpty()) return out
        gatePending.removeAll(ready.toSet())
        val lit = (0 until ledCount).filter { localized[it] && !ledOff(it) }.mapNotNull { l -> sfm.points[l]?.let { l to it } }
        val anchorR = config.gateAnchorPx / fxPixels
        for (kf in ready) {
            val pose = sfm.poses[kf.id] ?: continue
            val r = pose.r
            val c = pose.center()
            val has = kf.leds.toHashSet()
            // lit localized LEDs projected into this keyframe
            val proj = ArrayList<Triple<Int, Double, Double>>()
            for ((l, x) in lit) {
                if (l in has) continue
                val z = r[6] * x[0] + r[7] * x[1] + r[8] * x[2] + pose.t[2]
                if (z <= 1e-9) continue
                proj.add(Triple(l, (r[0] * x[0] + r[1] * x[1] + r[2] * x[2] + pose.t[0]) / z, (r[3] * x[0] + r[4] * x[1] + r[5] * x[2] + pose.t[1]) / z))
            }
            for (b in kf.free.indices) {
                val bx = kf.freeXn[2 * b]
                val by = kf.freeXn[2 * b + 1]
                val cand = ArrayList<Int>()
                for (l in anywhere) if (l !in has) cand.add(l)
                for ((l, px, py) in proj) if ((px - bx) * (px - bx) + (py - by) * (py - by) <= anchorR * anchorR) cand.add(l)
                if (cand.size > config.gateMaxCandidates) continue
                // ray from the camera center through the blob, world frame (R^T [x, y, 1])
                val d = doubleArrayOf(r[0] * bx + r[3] * by + r[6], r[1] * bx + r[4] * by + r[7], r[2] * bx + r[5] * by + r[8])
                val dn = CsMath.norm(d)
                for (k in 0 until 3) d[k] /= dn
                for ((l, balls) in regions) {
                    if (l in has) continue
                    var lo = 0.0
                    var hi = Double.POSITIVE_INFINITY
                    for ((p, rad) in balls) {
                        val q = doubleArrayOf(p[0] - c[0], p[1] - c[1], p[2] - c[2])
                        val t0 = q[0] * d[0] + q[1] * d[1] + q[2] * d[2]
                        val d2 = q[0] * q[0] + q[1] * q[1] + q[2] * q[2] - t0 * t0
                        if (d2 > rad * rad) {
                            hi = -1.0
                            break
                        }
                        val h = kotlin.math.sqrt(rad * rad - d2)
                        lo = maxOf(lo, t0 - h)
                        hi = minOf(hi, t0 + h)
                    }
                    if (lo <= hi) cand.add(l)
                    if (cand.size > config.gateMaxCandidates) break
                }
                if (cand.isEmpty() || cand.size > config.gateMaxCandidates) continue
                out.add(GateRequest(kf.id, kf.free[b], bx, by, cand.toIntArray()))
            }
        }
        gateRequestsMade += out.size
        return out
    }

    /** Adds gated identifications to the map (taken into account at the next [update]). */
    fun addGateResults(results: List<GateResult>) {
        for (g in results) {
            sfm.addObservations(g.keyframeId, intArrayOf(g.led), doubleArrayOf(g.x, g.y))
            gateObservations++
        }
    }

    /**
     * One incremental SfM step; LEDs that become localized are turned off at [nowNs] unless
     * anchors. Returns the newly localized LEDs.
     */
    fun update(nowNs: Long): List<Int> {
        val changed = sfm.update()
        val out = ArrayList<Int>()
        if (changed.isEmpty()) return out
        val unit = sfm.medianNeighborDistance()
        if (!unit.isNaN()) spacingUnits = unit
        if (spacingUnits.isNaN()) return out
        // Candidates: LEDs with new views or moved points, and the strand neighbors of those
        // (a neighbor becoming well placed can confirm an LED that had no new views).
        val cand = HashSet<Int>()
        for (led in changed) for (d in -STRAND_REACH..STRAND_REACH) if (led + d in 0 until ledCount) cand.add(led + d)
        val good = HashMap<Int, Boolean>()
        fun isGood(led: Int) = good.getOrPut(led) { (led in prior && sfm.points.containsKey(led)) || wellPlaced(led) }
        for (led in cand.sorted()) {
            if (localized[led] || !isGood(led) || !strandConsistent(led, ::isGood)) continue
            localized[led] = true
            localizedCount++
            out.add(led)
            if (!isAnchor(led)) offSinceNs[led] = nowNs
        }
        return out
    }

    fun point(led: Int): DoubleArray? = sfm.points[led]?.copyOf()

    /** Enough agreeing views over a wide enough angle, and a small 3D uncertainty. */
    private fun wellPlaced(led: Int): Boolean {
        val q = sfm.ledQuality(led) ?: return false
        return q.inliers >= config.minInliers &&
            q.inliers >= 0.6 * q.views &&
            q.spreadDeg >= config.minSpreadDeg &&
            q.sigma <= config.maxSigmaSpacings * spacingUnits
    }

    /**
     * Some well-placed LED within [STRAND_REACH] along the strand is no further than the wire
     * allows ([STRAND_SLACK] spacings per step). A track
     * consistently mislabeled as this LED can pass the view checks; it is very unlikely to land
     * next to its strand neighbors.
     */
    private fun strandConsistent(led: Int, good: (Int) -> Boolean): Boolean {
        val x = sfm.points[led] ?: return false
        for (d in -STRAND_REACH..STRAND_REACH) {
            val j = led + d
            if (d == 0 || j !in 0 until ledCount || !good(j)) continue
            val y = sfm.points[j] ?: continue
            val dist = CsMath.norm(doubleArrayOf(x[0] - y[0], x[1] - y[1], x[2] - y[2]))
            if (dist <= STRAND_SLACK * spacingUnits * kotlin.math.abs(d)) return true
        }
        return false
    }

    private companion object {
        const val STRAND_REACH = 2
        const val STRAND_SLACK = 1.4
        const val GATE_PENDING_MAX = 200
        const val GATE_MAX_AGE_NS = 5_000_000_000L
    }

    /**
     * A seed for the final solve when the live map is a sound start: at least half of the
     * keyframes handed over registered. A weak map (e.g. a rescan where most LEDs are dark from
     * the start) would otherwise steer the whole solve (2026-12-10: 30 LEDs instead of 595).
     */
    fun seedOrNull(): ColorScanSolve.Seed? =
        if (registeredCount >= 20 && registeredCount >= 0.5 * keyframeCount) ColorScanSolve.Seed(poses(), points()) else null

    /** LEDs a solve started from this map should place at least; fewer means it went wrong. */
    val expectedPoints: Int get() = (0.95 * localizedCount).toInt()

    /**
     * The map for the scan page's guide views ([ScanGuide]): [points] turned so that up (gravity
     * at the registered keyframes, or z for a rescan before any) is z, scaled to meters once the
     * scale is known. Null until there is an up and a point.
     */
    fun guide(): ScanGuide? {
        val g = DoubleArray(3)
        var n = 0
        val views = ArrayList<ScanGuide.View>()
        for (id in oriented) {
            val p = sfm.poses[id] ?: continue
            val w = orientation[id]!!
            val u = CsMath.mulVec3(CsMath.transpose3(p.r), doubleArrayOf(w[6], w[7], w[8]))
            for (k in 0 until 3) g[k] += u[k]
            n++
            views.add(ScanGuide.View(p.r, w))
        }
        val up = when {
            n >= 3 -> g
            priorFrame -> doubleArrayOf(0.0, 0.0, 1.0)
            else -> return null
        }
        return ScanGuide.build(ledCount, points(), up, metersPerUnit, views)
    }

    /** The live map's poses and points, to seed the final solve. */
    fun poses(): Map<Long, ColorScanSfm.Pose> = HashMap(sfm.poses)

    /**
     * Points most of whose views agree with them (a poorly supported live point would stick),
     * and a rescan's known points that this walk did not see (dark LEDs: still the tree's map).
     */
    fun points(): Map<Int, DoubleArray> = sfm.points.filter { (led, _) ->
        val q = sfm.ledQuality(led)
        if (led in prior && (q == null || q.views < 3)) {
            true
        } else {
            q != null && q.inliers >= 3 && q.inliers >= 0.6 * q.views
        }
    }.mapValues { it.value.copyOf() }
}
