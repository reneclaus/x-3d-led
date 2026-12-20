package com.reneclaus.x3dled.core.phonetrack

import com.reneclaus.x3dled.core.anim.FlashlightAim

/**
 * Where the phone is and which way it faces, in the tree frame (meters, z up), as of when the tree
 * will show a frame rendered now: the phone tracker leads it by the tree's measured latency, so an
 * animation that draws from it lines up with the phone when its frame appears.
 *
 * [deviceToTree] turns device axes into tree axes (row-major 3x3: tree = M · device). Android's
 * device frame has x to the right of the screen, y to its top and z out of the screen, so the
 * back camera looks along -z.
 */
class PhonePose(
    val eye: DoubleArray,
    val deviceToTree: DoubleArray,
    /** m/s, from the camera fixes; zero once they have stopped. */
    val velocity: DoubleArray,
    /** System.nanoTime when this pose was worked out. */
    val timeNs: Long,
    /** Seconds since the camera last placed the phone (the orientation still follows the sensor). */
    val fixAgeSec: Double
) {
    /** The back camera's axis: where the phone points (unit). */
    val viewDir: DoubleArray
        get() = doubleArrayOf(-deviceToTree[2], -deviceToTree[5], -deviceToTree[8])

    /** The top of the screen's direction (unit). */
    val upDir: DoubleArray
        get() = doubleArrayOf(deviceToTree[1], deviceToTree[4], deviceToTree[7])

    /** The right of the screen's direction (unit). */
    val rightDir: DoubleArray
        get() = doubleArrayOf(deviceToTree[0], deviceToTree[3], deviceToTree[6])

    /** The position [dtSec] after [timeNs], carried along [velocity]. */
    fun eyeAfter(dtSec: Double): DoubleArray = DoubleArray(3) { eye[it] + velocity[it] * dtSec }

    fun toAim(): FlashlightAim {
        val d = viewDir
        return FlashlightAim(eye[0], eye[1], eye[2], d[0], d[1], d[2])
    }
}

/** What an animation's [TrackingVisibility] needs to know about the tracker. */
data class TrackingSignal(
    val running: Boolean,
    /** Changes each time the tracker starts. */
    val session: Int,
    /** System.nanoTime of the last camera fix; [Long.MIN_VALUE] for none this session. */
    val lastFixNs: Long
) {
    companion object {
        val OFF = TrackingSignal(false, 0, Long.MIN_VALUE)
    }
}

/**
 * The live phone pose, shared between the app's phone tracker (which writes it) and any animation
 * that follows the phone (which reads it while rendering; see [com.reneclaus.x3dled.core.anim.LedAnimation.usesPhonePose]).
 * One tracker runs at a time. Thread-safe: each field is replaced whole.
 */
object PhoneTracking {
    enum class State {
        /** No tracker running (the 3D view alone, or an animation that does not follow the phone). */
        OFF,

        /** Running, but it has not placed the phone yet. */
        SEARCHING,

        /** A camera fix within [TRACKING_SEC]. */
        TRACKING,

        /** The tree is out of view or lost: the last position holds and the orientation follows the sensor. */
        HOLDING
    }

    /** The phone's pose, led to when the tree shows a frame rendered now; null until the first fix. */
    @Volatile var pose: PhonePose? = null
        private set

    @Volatile private var signal: TrackingSignal = TrackingSignal.OFF

    /**
     * How far the tree's glow has been raised to help the camera find it, 0..1: the highest level
     * an animation's [TrackingVisibility] applied lately. The tracker shows it in its status.
     */
    @Volatile var findLevel: Double = 0.0
        private set

    @Volatile private var findLevelNs = 0L

    val running: Boolean
        get() = signal.running

    fun signal(): TrackingSignal = signal

    fun state(nowNs: Long = System.nanoTime()): State {
        val s = signal
        return when {
            !s.running -> State.OFF
            pose == null -> State.SEARCHING
            s.lastFixNs != Long.MIN_VALUE && nowNs - s.lastFixNs < (TRACKING_SEC * 1e9).toLong() -> State.TRACKING
            else -> State.HOLDING
        }
    }

    /** The tracker starts: no pose yet. */
    @Synchronized
    fun begin() {
        pose = null
        findLevel = 0.0
        signal = TrackingSignal(true, signal.session + 1, Long.MIN_VALUE)
    }

    /** The tracker stops. */
    @Synchronized
    fun end() {
        pose = null
        findLevel = 0.0
        signal = TrackingSignal(false, signal.session, Long.MIN_VALUE)
    }

    /** The tracker's latest pose (at sensor rate). Ignored while no tracker runs. */
    fun publish(p: PhonePose) {
        if (signal.running) pose = p
    }

    /** The camera placed the phone at [nowNs]. */
    @Synchronized
    fun onFix(nowNs: Long) {
        val s = signal
        if (s.running) signal = s.copy(lastFixNs = nowNs)
    }

    /** An animation's visibility helper raised the glow to [level] at [nowNs]. */
    fun reportFind(level: Double, nowNs: Long) {
        // Several helpers may report (the tree's frame and the 3D view's): keep the highest
        // recent one.
        if (level >= findLevel || nowNs - findLevelNs > 200_000_000L) {
            findLevel = level
            findLevelNs = nowNs
        }
    }

    /** A fix this recent counts as tracking. */
    const val TRACKING_SEC = 0.5
}
