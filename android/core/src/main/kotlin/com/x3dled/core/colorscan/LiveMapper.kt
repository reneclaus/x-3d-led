package com.x3dled.core.colorscan

/**
 * Real-time 3D localisation during a scan (DECISIONS.md 6.28): keyframes from a
 * [ColorScanSession] go, once their LED labels have settled, into an incremental [ColorScanSfm]
 * that registers them as they come. Each LED is *localised* once its point is well supported:
 * enough agreeing views over a wide enough angle and a small 3D uncertainty.
 *
 * Localised LEDs are no longer needed on the tree except as tracking features, so [ledOff] marks
 * all of them off except every [Config.anchorStride]-th LED along the strand (the anchors), which
 * stay lit so that later keyframes can still be registered.
 *
 * Not thread-safe: [takeKeyframes] reads the session (its thread), [addKeyframe] and [update]
 * may run on another thread when the caller hands keyframes over.
 */
class LiveMapper(
    val ledCount: Int,
    fxPixels: Double,
    private val config: Config = Config(),
    /** Added to session keyframe ids (rescans: the take's [ScanKeyframes.TAKE_ID_STRIDE] base). */
    private val idBase: Long = 0L,
    /** LEDs already localised by earlier scans (a rescan): off from the start unless anchors. */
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
        /** RMS 3D uncertainty for an LED to count as localised. */
        val maxSigmaM: Double = 0.01,
        /** Every n-th LED stays lit after it is localised (tracking anchors); 0 keeps all LEDs lit. */
        val anchorStride: Int = 4,
        val neighbourSpacingM: Double = ColorScanTreeFrame.DEFAULT_NEIGHBOUR_SPACING_M,
        val sfm: ColorScanSfm.Config = ColorScanSfm.Config()
    )

    class Keyframe(val id: Long, val timeNs: Long, val leds: IntArray, val xn: DoubleArray)

    private val sfm = ColorScanSfm(fxPixels, config.sfm).also { it.seedKnownPoints(priorPoints) }
    private var taken = 0

    /** LEDs localised so far (never reset). */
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
     * Drive state per LED for [ColorCodePattern.renderCode]: localised LEDs off, localised anchors
     * dimmed, the rest (still to be localised) at full level.
     */
    fun driveStates(): ByteArray = ByteArray(ledCount) {
        when {
            !localized[it] -> ColorCodePattern.FULL
            isAnchor(it) -> ColorCodePattern.DIM
            else -> ColorCodePattern.OFF
        }
    }

    /** Metres per SfM unit, from the LED spacing (NaN until enough neighbours are placed). */
    var metresPerUnit = Double.NaN
        private set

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
            session.resolveKeyframe(taken)?.let { (id, leds, xn) -> out.add(Keyframe(idBase + id, t, leds, xn)) }
            taken++
        }
        return out
    }

    fun addKeyframe(kf: Keyframe) {
        sfm.addKeyframe(kf.id, kf.leds, kf.xn)
        latestKeyframeNs = maxOf(latestKeyframeNs, kf.timeNs)
    }

    /**
     * One incremental SfM step; LEDs that become localised are turned off at [nowNs] unless
     * anchors. Returns the newly localised LEDs.
     */
    fun update(nowNs: Long): List<Int> {
        val changed = sfm.update()
        val out = ArrayList<Int>()
        if (changed.isEmpty()) return out
        val unit = sfm.medianNeighbourDistance()
        if (!unit.isNaN()) metresPerUnit = config.neighbourSpacingM / unit
        if (metresPerUnit.isNaN()) return out
        // Candidates: LEDs with new views or moved points, and the strand neighbours of those
        // (a neighbour becoming well placed can confirm an LED that had no new views).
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
            q.sigma * metresPerUnit <= config.maxSigmaM
    }

    /**
     * Some well-placed LED within [STRAND_REACH] along the strand is no further than the wire
     * allows ([Config.neighbourSpacingM] per step, with slack for the scale estimate). A track
     * consistently mislabelled as this LED can pass the view checks; it is very unlikely to land
     * next to its strand neighbours.
     */
    private fun strandConsistent(led: Int, good: (Int) -> Boolean): Boolean {
        val x = sfm.points[led] ?: return false
        for (d in -STRAND_REACH..STRAND_REACH) {
            val j = led + d
            if (d == 0 || j !in 0 until ledCount || !good(j)) continue
            val y = sfm.points[j] ?: continue
            val dist = CsMath.norm(doubleArrayOf(x[0] - y[0], x[1] - y[1], x[2] - y[2])) * metresPerUnit
            if (dist <= STRAND_SLACK * config.neighbourSpacingM * kotlin.math.abs(d)) return true
        }
        return false
    }

    private companion object {
        const val STRAND_REACH = 2
        const val STRAND_SLACK = 1.4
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
