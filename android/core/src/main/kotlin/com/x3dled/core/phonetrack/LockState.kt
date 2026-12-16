package com.x3dled.core.phonetrack

import com.x3dled.core.model.LedCloud
import com.x3dled.core.model.RgbBuffer

/**
 * Whether the lock sweep is playing, shared by every animation that can be locked to the phone
 * (the projection and the animations that follow the phone). While it plays those animations show [renderSweep] instead
 * of their own picture; the phone-side tracker reads [elapsedSec] to line camera frames up with it.
 */
object LockState {
    @Volatile private var startNs = 0L

    val isLocking: Boolean
        get() = startNs != 0L

    /** Starts the sweep; returns the clock reading ([System.nanoTime]) it began at. */
    fun begin(nowNs: Long = System.nanoTime()): Long {
        startNs = nowNs
        return nowNs
    }

    fun end() {
        startNs = 0L
    }

    /** Seconds since [begin] while a lock is running, else null. */
    fun elapsedSec(nowNs: Long = System.nanoTime()): Double? =
        startNs.takeIf { it != 0L }?.let { (nowNs - it) / 1e9 }

    /** Draws the sweep for the running lock into [out]; false when no lock is running. */
    fun renderSweep(cloud: LedCloud, out: RgbBuffer): Boolean {
        val t = elapsedSec() ?: return false
        val n = minOf(cloud.leds.size, out.ledCount)
        val zMax = LockSweep.treeHeight(cloud)
        for (i in 0 until n) {
            // Full power whatever the brightness setting: the camera has to see it.
            val v = (255 * LockSweep.intensity(cloud, i, t, zMax)).toInt()
            out.setLed(i, v, v, v)
        }
        return true
    }
}
