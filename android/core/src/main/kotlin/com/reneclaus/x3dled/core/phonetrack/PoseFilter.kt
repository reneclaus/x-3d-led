package com.reneclaus.x3dled.core.phonetrack

import com.reneclaus.x3dled.core.anim.FlashlightAim
import com.reneclaus.x3dled.core.colorscan.CsMath
import kotlin.math.exp
import kotlin.math.sqrt

/**
 * Turns camera fixes and the rotation sensor into the phone's pose, at the sensor's rate: where
 * the phone is and which way it faces, in the tree frame, as of when the tree will show a frame
 * rendered now. The orientation is the sensor's reading (led a little by the gyro, for the time a
 * frame takes to reach the tree) turned by the fixes' correction (sensor world to tree). Each fix
 * sets a target for the correction and the position; both are eased in with a short time
 * constant, which hides the fixes' jitter without the pose being seen to slide. Thread-safe.
 *
 * Used by the phone tracker for every animation that follows the phone ([PhoneTracking]); the
 * flashlight's beam is the pose's view direction ([aim]).
 */
class PoseFilter(
    private val easeSec: Double = 0.06,
    /** A fix this far from the current position (a re-acquisition) is taken at once. */
    private val snapM: Double = 0.6,
    private val maxCarrySec: Double = 0.2
) {
    private var corr: DoubleArray? = null
    private var targetCorr: DoubleArray? = null
    private val eye = DoubleArray(3)
    private val targetEye = DoubleArray(3)
    private val vel = DoubleArray(3)
    private var fixNs = 0L
    private var lastNs = Long.MIN_VALUE

    @Synchronized
    fun reset() {
        corr = null
        targetCorr = null
        lastNs = Long.MIN_VALUE
    }

    val hasFix: Boolean
        @Synchronized get() = corr != null

    /**
     * A fix: the phone at [eyeAt] at [timeNs] (the frame's time) with the sensor-world-to-tree
     * correction [c], moving at [velocity] (m/s; null: still), which carries the position on
     * between fixes (for at most [maxCarrySec]).
     */
    @Synchronized
    fun onFix(eyeAt: DoubleArray, c: DoubleArray, timeNs: Long = 0L, velocity: DoubleArray? = null) {
        for (i in 0 until 3) vel[i] = velocity?.get(i) ?: 0.0
        fixNs = timeNs
        val cur = corr
        val far = cur == null ||
            sqrt((eyeAt[0] - eye[0]) * (eyeAt[0] - eye[0]) + (eyeAt[1] - eye[1]) * (eyeAt[1] - eye[1]) + (eyeAt[2] - eye[2]) * (eyeAt[2] - eye[2])) > snapM
        targetCorr = c.copyOf()
        for (i in 0 until 3) targetEye[i] = eyeAt[i]
        if (far) {
            corr = c.copyOf()
            for (i in 0 until 3) eye[i] = eyeAt[i]
        }
    }

    /**
     * The pose now: [rot] the latest sensor reading, [gyro] its rate (rad/s, device frame; null
     * for none) and [leadSec] how far ahead to look (the time a frame takes to reach the tree).
     * Null before the first fix.
     */
    @Synchronized
    fun pose(rot: DoubleArray, gyro: DoubleArray?, leadSec: Double, nowNs: Long): PhonePose? {
        val tc = targetCorr ?: return null
        var c = corr ?: return null
        val dt = if (lastNs == Long.MIN_VALUE) 0.0 else ((nowNs - lastNs) / 1e9).coerceIn(0.0, 0.5)
        lastNs = nowNs
        // The fix's position, carried along its velocity to when the tree shows this pose
        // ([leadSec] on), and by the easing's own lag (a ramp eased over easeSec trails it by
        // that long).
        val age = if (fixNs == 0L) 0.0 else ((nowNs - fixNs) / 1e9).coerceAtLeast(0.0)
        val carry = if (fixNs == 0L) 0.0 else age.coerceAtMost(maxCarrySec) + leadSec.coerceAtLeast(0.0) + easeSec
        val goal = DoubleArray(3) { targetEye[it] + vel[it] * carry }
        if (dt > 0) {
            val a = 1 - exp(-dt / easeSec)
            val w = Rot3.log(CsMath.mul3(tc, CsMath.transpose3(c)))
            c = CsMath.mul3(Rot3.exp(doubleArrayOf(w[0] * a, w[1] * a, w[2] * a)), c)
            corr = c
            for (i in 0 until 3) eye[i] += (goal[i] - eye[i]) * a
        }
        val r = if (gyro != null && leadSec > 0) lead(rot, gyro, leadSec) else rot
        // Still moving only while the fixes say so: the carry stops after maxCarrySec.
        val moving = age <= maxCarrySec
        return PhonePose(eye.copyOf(), CsMath.mul3(c, r), if (moving) vel.copyOf() else DoubleArray(3), nowNs, age)
    }

    /** The flashlight's beam now (see [pose]): from the phone along the back camera's axis. */
    fun aim(rot: DoubleArray, gyro: DoubleArray?, leadSec: Double, nowNs: Long): FlashlightAim? =
        pose(rot, gyro, leadSec, nowNs)?.toAim()

    companion object {
        /** [r] turned on by the device-frame rate [w] (rad/s) for [dt] s: r * exp([w]x dt). */
        fun lead(r: DoubleArray, w: DoubleArray, dt: Double): DoubleArray {
            val ax = w[0] * dt
            val ay = w[1] * dt
            val az = w[2] * dt
            val th = sqrt(ax * ax + ay * ay + az * az)
            if (th < 1e-9) return r.copyOf()
            val q = CsMath.rodrigues(doubleArrayOf(ax, ay, az))
            return CsMath.mul3(r, q)
        }
    }
}
