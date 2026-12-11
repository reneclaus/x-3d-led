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
    private val config: Config = Config()
) {
    data class Config(
        /** The tree shows a frame this long after it was sent (the window searched for lit LEDs). */
        val minDelaySec: Double = 0.03,
        val maxDelaySec: Double = 0.5,
        /** Track from the last fix while it is younger than this. */
        val priorMaxAgeSec: Double = 1.5,
        /** A fix further than this from the current position needs a second, agreeing one. */
        val jumpM: Double = 0.5,
        val agreeM: Double = 0.3,
        /** Weight of a new fix in the smoothed position. */
        val blend: Double = 0.5
    )

    val ledCount = cloud.ledCount
    private val localizer = PassiveLocalizer(cloud, CameraGeometry(camera), fullWidth, fullHeight, scorer = scorer)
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

    var lastSpots: Spots = Spots.NONE
        private set

    /** What [process] found, and whether it moved the smoothed position. */
    class Step(val outcome: PassiveLocalizer.Outcome, val accepted: Boolean)

    /**
     * @param img the downsampled brightness image (`w * h` bytes, [step] buffer pixels per pixel).
     * @param lit which LEDs were lit between two times (System.nanoTime), or null if unknown.
     */
    fun process(
        img: ByteArray,
        w: Int,
        h: Int,
        timeNs: Long,
        rot: DoubleArray,
        lit: (Long, Long) -> BooleanArray?
    ): Step {
        if (floats.size < w * h) floats = FloatArray(w * h)
        for (i in 0 until w * h) floats[i] = (img[i].toInt() and 0xFF).toFloat()
        val spots = finder.find(floats, w, h, step)
        lastSpots = spots
        val mask = lit(timeNs - (config.maxDelaySec * 1e9).toLong(), timeNs - (config.minDelaySec * 1e9).toLong())
        val prior =
            lastRaw?.takeIf { (timeNs - lastFixNs) / 1e9 < config.priorMaxAgeSec }
                ?.let { PassiveLocalizer.Prior(it.eye, it.yawRad) }
        val out = localizer.locate(spots, rot, mask, prior)
        val fix = out.fix ?: return Step(out, false)
        val cur = eye
        val far = cur != null && dist(cur, fix.eye) > config.jumpM && (timeNs - lastFixNs) / 1e9 < config.priorMaxAgeSec
        if (far) {
            val p = pending
            pending = fix
            if (p == null || dist(p.eye, fix.eye) > config.agreeM) return Step(out, false)
        }
        pending = null
        if (cur == null || far || (timeNs - lastFixNs) / 1e9 >= config.priorMaxAgeSec) {
            eye = fix.eye.copyOf()
            yawRad = fix.yawRad
        } else {
            val b = config.blend
            eye = DoubleArray(3) { cur[it] + (fix.eye[it] - cur[it]) * b }
            yawRad = atan2(
                (1 - b) * sin(yawRad) + b * sin(fix.yawRad),
                (1 - b) * cos(yawRad) + b * cos(fix.yawRad)
            )
        }
        lastRaw = fix
        lastFixNs = timeNs
        return Step(out, true)
    }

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

    private fun dist(a: DoubleArray, b: DoubleArray) =
        sqrt((a[0] - b[0]) * (a[0] - b[0]) + (a[1] - b[1]) * (a[1] - b[1]) + (a[2] - b[2]) * (a[2] - b[2]))
}
