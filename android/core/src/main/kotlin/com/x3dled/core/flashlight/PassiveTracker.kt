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
        val blend: Double = 0.7,
        val yawBlend: Double = 0.5,
        /**
         * The rotation sensor's heading drifts only slowly, so once found it narrows later searches
         * ([PassiveLocalizer.locate]'s yawHint); every this many failed searches one runs without it,
         * in case the first fix was wrong.
         */
        val openSearchEvery: Int = 4,
        /** A fix whose heading is further than this from the current one needs a second, agreeing one. */
        val yawJumpDeg: Double = 15.0,
        /**
         * The sensor's tilt error ([PassiveLocalizer.Fix.tilt]) changes slowly (walking throws it
         * off by a few degrees): each fix moves the correction this far towards its own, the
         * correction fades with this time constant after the last fix, and it is capped.
         */
        val tiltBlend: Double = 0.7,
        val tiltFadeSec: Double = 3.0,
        val maxTiltDeg: Double = 8.0,
        /** When a frame finds nothing, it is tried again with the sensor's pitch this far off. */
        val pitchTriesDeg: DoubleArray = doubleArrayOf(3.0, -3.0),
        /** Whether the full search also takes the pitches in turn (one per frame). */
        val searchPitchCycle: Boolean = true,
        /**
         * More tries find more wrong poses by chance: a fix from a retry, or from the search near
         * the last fix, must explain this share of the spots in the tree.
         */
        val retryInlierShare: Double = 0.3,
        /** An LED at least this bright (any channel) counts as lit. */
        val litLevel: Int = 6,
        /** LEDs at least this share of the brightest are "bright" (when at least [minBright]). */
        val brightShare: Double = 0.5,
        val minBright: Int = 30,
        /** ...and only when they are at least this many times as bright as the other lit LEDs (median). */
        val minBrightRatio: Double = 8.0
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
    private var searchTurn = 0
    private var lastSearchNs = Long.MIN_VALUE / 2

    private val tiltRaw = DoubleArray(3)

    /** The correction to the sensor's tilt now (see [PassiveLocalizer.Fix.tilt]); fades without fixes. */
    fun tiltAt(timeNs: Long): DoubleArray {
        val f = kotlin.math.exp(-((timeNs - lastFixNs) / 1e9).coerceAtLeast(0.0) / config.tiltFadeSec)
        return DoubleArray(3) { tiltRaw[it] * f }
    }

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
        return processSpots(spots, timeNs, rot, levels(timeNs - (config.maxDelaySec * 1e9).toLong(), timeNs - (config.minDelaySec * 1e9).toLong()))
    }

    /**
     * [process] for spots found elsewhere (buffer pixels of the camera this tracker was made for,
     * strongest first), with [lv] each LED's brightest channel while the frame was taken (null:
     * unknown).
     */
    fun processSpots(spots: Spots, timeNs: Long, rot: DoubleArray, lv: IntArray?): Step {
        lastSpots = spots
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
                // A brightened glow (while finding the tree) is seen as well as the beam.
                val rest = IntArray(nl - nb.coerceAtMost(nl)).also { r ->
                    var j = 0
                    for (k in l.indices) if (mask[k] && !b[k] && j < r.size) r[j++] = l[k]
                }
                rest.sort()
                val glow = if (rest.isEmpty()) 0 else rest[rest.size / 2]
                b.takeIf { nb >= config.minBright && nb <= 0.8 * nl && top >= config.minBrightRatio * glow }
            }
        val age = (timeNs - lastFixNs) / 1e9
        val raw = lastRaw
        val prior = raw?.takeIf { age < config.priorMaxAgeSec }?.let { PassiveLocalizer.Prior(it.eye, it.yawRad) }
        // Near the last fix, but with the session's heading (smoothed; the raw one is noisier).
        val near = raw?.takeIf { age < config.nearMaxAgeSec }?.let { PassiveLocalizer.Prior(it.eye, yawRad) }
        val open = (failedSearches + 1) % config.openSearchEvery == 0
        val hint = if (eye != null && !open) yawRad else null
        val tol = localizerTolDeg
        val canSearch = (timeNs - lastSearchNs) / 1e9 >= config.searchGapSec
        val tilt = if (eye != null) tiltAt(timeNs) else null
        // Walking throws the sensor's pitch off by a few degrees, which no search survives, so
        // the pitch is also tried a few degrees off: inline for tracking and the search near the
        // last fix (cheap), one pitch per frame in turn for the full search.
        val pitches = doubleArrayOf(0.0) + config.pitchTriesDeg
        fun tiltFor(k: Int) = if (k == 0) tilt else withPitch(rot, tilt, pitches[k])
        fun ok(o: PassiveLocalizer.Outcome, k: Int) =
            o.fix != null && (k == 0 && (o.reason == "found" || o.reason == "tracked") || o.inliers >= config.retryInlierShare * o.inTree)
        var out: PassiveLocalizer.Outcome? = null
        if (near != null) {
            for (k in pitches.indices) {
                if (k > 0 && spots.count < MIN_RETRY_SPOTS) break
                val o = localizer.locate(spots, rot, mask, prior, hint, bright, tol, near, false, tiltFor(k))
                if (ok(o, k)) {
                    out = o
                    break
                }
                if (out == null) out = o.withoutFix(o.reason)
            }
        }
        if (out?.fix == null && canSearch) {
            val k = if (spots.count < MIN_RETRY_SPOTS || !config.searchPitchCycle) 0 else searchTurn++ % pitches.size
            val o = localizer.locate(spots, rot, mask, null, hint, bright, tol, null, true, tiltFor(k))
            out = if (ok(o, k)) o else if (o.fix != null) o.withoutFix("weak retry") else o
        }
        if (out == null) out = localizer.locate(spots, rot, mask, null, hint, bright, tol, null, false, tilt)
        if (out.searched) lastSearchNs = timeNs
        val fix = out.fix
        if (fix == null) {
            if (out.searched) failedSearches++
            return Step(out, false)
        }
        failedSearches = 0
        val cur = eye
        val jumpDeg = config.yawJumpDeg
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
        run {
            val cur0 = tiltAt(timeNs)
            val b = config.tiltBlend
            val next = DoubleArray(3) { cur0[it] + (fix.tilt[it] - cur0[it]) * b }
            val mag = sqrt(next[0] * next[0] + next[1] * next[1])
            val cap = Math.toRadians(config.maxTiltDeg)
            val k = if (mag > cap) cap / mag else 1.0
            for (i in 0 until 3) tiltRaw[i] = next[i] * k
        }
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

    private companion object {
        /** Frames with fewer spots are not retried at other pitches. */
        const val MIN_RETRY_SPOTS = 30
    }

    private fun angle(a: Double) = atan2(sin(a), cos(a))


    /** [tilt] plus a pitch of [deg] about the horizontal axis across the camera's view. */
    private fun withPitch(rot: DoubleArray, tilt: DoubleArray?, deg: Double): DoubleArray {
        // The back camera looks along -z of the device frame.
        val wx = -rot[2]
        val wy = -rot[5]
        val l = sqrt(wx * wx + wy * wy).coerceAtLeast(1e-9)
        val a = Math.toRadians(deg)
        val t = tilt ?: DoubleArray(3)
        return doubleArrayOf(t[0] + a * wy / l, t[1] - a * wx / l, t[2])
    }

    private fun dist(a: DoubleArray, b: DoubleArray) =
        sqrt((a[0] - b[0]) * (a[0] - b[0]) + (a[1] - b[1]) * (a[1] - b[1]) + (a[2] - b[2]) * (a[2] - b[2]))
}
