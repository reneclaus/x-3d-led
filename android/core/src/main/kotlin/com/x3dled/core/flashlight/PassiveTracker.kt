package com.x3dled.core.flashlight

import com.x3dled.core.model.LedCloud
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Keeps the phone located from a stream of camera frames, the same on the phone and in replays:
 * finds the spots in each downsampled frame, asks [PassiveLocalizer] where the phone is (tracking
 * from the last fix while it is fresh), and smooths the fixes into [eye] and [yawRad]. A fix far
 * from the current position is only taken once a second frame agrees, so one wrong answer cannot
 * throw the beam across the room.
 */
class PassiveTracker(
    cloud: LedCloud,
    camera: CameraModel,
    private val fullWidth: Int,
    private val fullHeight: Int,
    private val step: Int,
    scorer: PoseScorer = CpuPoseScorer(),
    private val config: Config = Config(),
    localizerConfig: PassiveLocalizer.Config = PassiveLocalizer.Config()
) {
    data class Config(
        /** The tree shows a frame this long after it was sent (the window searched for lit LEDs). */
        val minDelaySec: Double = 0.03,
        val maxDelaySec: Double = 0.5,
        /** Track from the last fix while it is younger than this. */
        val priorMaxAgeSec: Double = 1.5,
        /** Search near the last fix (before the full search) while it is younger than this. */
        val nearMaxAgeSec: Double = 4.0,
        /** At most one full search this often; frames in between only track and search near the last fix. */
        val searchGapSec: Double = 0.0,
        /** A fix further than this from the current position needs a second, agreeing one. */
        val jumpM: Double = 0.5,
        val agreeM: Double = 0.3,
        /** Weight of a new fix in the smoothed position, and in the smoothed heading. */
        val blend: Double = 0.5,
        val yawBlend: Double = 0.25,
        /**
         * The rotation sensor's heading drifts only slowly, so once found it narrows later searches
         * ([PassiveLocalizer.locate]'s yawHint); every this many failed searches one runs without it,
         * in case the first fix was wrong.
         */
        val openSearchEvery: Int = 4,
        /** A fix whose heading is further than this from the current one needs a second, agreeing one. */
        val yawJumpDeg: Double = 15.0,
        /**
         * The heading barely drifts (the gyro), so once this many fixes agree on it to within
         * [settledYawDeg] searches only look that close to it, and a fix further off needs a
         * second, agreeing one.
         */
        val settledFixes: Int = 3,
        val settledYawDeg: Double = 6.0,
        /** An LED at least this bright (any channel) counts as lit. */
        val litLevel: Int = 6,
        /** LEDs at least this share of the brightest are "bright" (when at least [minBright]). */
        val brightShare: Double = 0.5,
        val minBright: Int = 30
    )

    val ledCount = cloud.ledCount
    private val localizer = PassiveLocalizer(cloud, CameraGeometry(camera), fullWidth, fullHeight, localizerConfig, scorer)
    private val finder = SpotFinder()
    private var floats = FloatArray(0)

    var scorer: PoseScorer
        get() = localizer.scorer
        set(v) {
            localizer.scorer = v
        }

    /** Smoothed position (tree frame) and sensor-to-tree heading; null before the first fix. */
    var eye: DoubleArray? = null
        private set
    var yawRad: Double = 0.0
        private set
    var lastFixNs = 0L
        private set
    private var lastRaw: PassiveLocalizer.Fix? = null
    private var pending: PassiveLocalizer.Fix? = null
    private var failedSearches = 0
    private var lastSearchNs = Long.MIN_VALUE / 2
    /** Fixes in a row that agree with the heading (see [Config.settledFixes]). */
    private var yawSupport = 0

    /** Whether the heading is settled (searches only look close to it). */
    val headingSettled: Boolean get() = yawSupport >= config.settledFixes

    var lastSpots: Spots = Spots.NONE
        private set

    /** What [process] found, and whether it moved the smoothed position. */
    class Step(val outcome: PassiveLocalizer.Outcome, val accepted: Boolean)

    /**
     * @param img the downsampled brightness image (`w * h` bytes, [step] buffer pixels per pixel).
     * @param levels each LED's brightest channel (0..255) between two times (System.nanoTime), or
     *   null if unknown.
     */
    fun process(
        img: ByteArray,
        w: Int,
        h: Int,
        timeNs: Long,
        rot: DoubleArray,
        levels: (Long, Long) -> IntArray?
    ): Step {
        if (floats.size < w * h) floats = FloatArray(w * h)
        for (i in 0 until w * h) floats[i] = (img[i].toInt() and 0xFF).toFloat()
        val spots = finder.find(floats, w, h, step)
        lastSpots = spots
        val lv = levels(timeNs - (config.maxDelaySec * 1e9).toLong(), timeNs - (config.minDelaySec * 1e9).toLong())
        val mask = lv?.let { l -> BooleanArray(l.size) { l[it] >= config.litLevel } }
        // When a few LEDs are much brighter than the rest (the beam over a dim glow), those are
        // what the camera sees best: they alone vote in the search.
        val bright =
            lv?.let { l ->
                val top = l.maxOrNull() ?: 0
                val cut = maxOf(config.litLevel, (top * config.brightShare).toInt())
                val b = BooleanArray(l.size) { l[it] >= cut }
                val nb = b.count { it }
                val nl = mask!!.count { it }
                b.takeIf { nb >= config.minBright && nb <= 0.8 * nl }
            }
        val age = (timeNs - lastFixNs) / 1e9
        val raw = lastRaw
        val prior = raw?.takeIf { age < config.priorMaxAgeSec }?.let { PassiveLocalizer.Prior(it.eye, it.yawRad) }
        // Near the last fix, but with the session's heading (smoothed; the raw one is noisier).
        val near = raw?.takeIf { age < config.nearMaxAgeSec }?.let { PassiveLocalizer.Prior(it.eye, yawRad) }
        val open = (failedSearches + 1) % config.openSearchEvery == 0
        val hint = if (eye != null && !open) yawRad else null
        val tol = if (headingSettled) config.settledYawDeg else localizerTolDeg
        val canSearch = (timeNs - lastSearchNs) / 1e9 >= config.searchGapSec
        val out = localizer.locate(spots, rot, mask, prior, hint, bright, tol, near, canSearch)
        if (out.searched) lastSearchNs = timeNs
        val fix = out.fix
        if (fix == null) {
            if (out.searched) failedSearches++
            return Step(out, false)
        }
        failedSearches = 0
        val cur = eye
        val jumpDeg = if (headingSettled) config.settledYawDeg else config.yawJumpDeg
        val yawOff = kotlin.math.abs(angle(fix.yawRad - yawRad))
        val yawJump = cur != null && yawOff > Math.toRadians(jumpDeg)
        val far = cur != null && (yawJump || (dist(cur, fix.eye) > config.jumpM && age < config.priorMaxAgeSec))
        if (far) {
            val p = pending
            pending = fix
            if (p == null || dist(p.eye, fix.eye) > config.agreeM || kotlin.math.abs(angle(p.yawRad - fix.yawRad)) > Math.toRadians(jumpDeg)) {
                return Step(out, false)
            }
        }
        pending = null
        yawSupport = if (cur != null && !yawJump && yawOff <= Math.toRadians(config.settledYawDeg)) yawSupport + 1 else 1
        if (cur == null || far || age >= config.priorMaxAgeSec) {
            eye = fix.eye.copyOf()
            if (cur == null || yawJump) yawRad = fix.yawRad else blendYaw(fix.yawRad)
        } else {
            val b = config.blend
            eye = DoubleArray(3) { cur[it] + (fix.eye[it] - cur[it]) * b }
            blendYaw(fix.yawRad)
        }
        lastRaw = fix
        lastFixNs = timeNs
        return Step(out, true)
    }

    /** Stops the localizer's worker threads. */
    fun close() = localizer.close()

    /** One `outcomes.csv` line (see [FlashlightRecording.OUTCOME_HEADER]) for a [Step]. */
    fun csv(s: Step, exposureUs: Int): String {
        val o = s.outcome
        val e = eye
        val res = if (s.accepted) "fix" else if (o.fix != null) "held" else o.reason
        return listOf(
            o.spots, o.litLeds, o.inliers, o.inTree, o.runnerUp, "%.2f".format(o.rmsPx),
            o.tracked, o.searched, o.hypotheses, "%.1f".format(o.ms), "%.1f".format(o.scoreMs), res,
            e?.get(0)?.let { "%.3f".format(it) } ?: "", e?.get(1)?.let { "%.3f".format(it) } ?: "",
            e?.get(2)?.let { "%.3f".format(it) } ?: "", if (e != null) "%.2f".format(Math.toDegrees(yawRad)) else "",
            exposureUs
        ).joinToString(",")
    }

    private val localizerTolDeg = localizerConfig.yawHintTolDeg

    private fun blendYaw(y: Double) {
        val b = config.yawBlend
        yawRad = atan2((1 - b) * sin(yawRad) + b * sin(y), (1 - b) * cos(yawRad) + b * cos(y))
    }

    private fun angle(a: Double) = atan2(sin(a), cos(a))

    private fun dist(a: DoubleArray, b: DoubleArray) =
        sqrt((a[0] - b[0]) * (a[0] - b[0]) + (a[1] - b[1]) * (a[1] - b[1]) + (a[2] - b[2]) * (a[2] - b[2]))
}
