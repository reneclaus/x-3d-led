package com.x3dled.core.scan

import com.x3dled.core.model.CameraPose
import com.x3dled.core.model.Quaternion
import com.x3dled.core.model.ScanFrameMeta
import com.x3dled.core.model.ShortExposureFrameMeta
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.sin

/**
 * Short-exposure capture experiment (DECISIONS.md 6.19): gives each short-exposure frame a pose
 * interpolated between the tracked ARCore frames on either side of it.
 */
object ShortExposurePoses {
    /**
     * Returns [shortFrames] with [ShortExposureFrameMeta.pose] filled in. A frame is bracketed by
     * the nearest tracked ARCore frames before and after it, at most [maxBracketGapMs] apart; if
     * there is no bracket, a tracked frame within [maxNearestMs] is used as is.
     */
    fun attach(
        arFrames: List<ScanFrameMeta>,
        shortFrames: List<ShortExposureFrameMeta>,
        maxBracketGapMs: Double = 150.0,
        maxNearestMs: Double = 40.0
    ): List<ShortExposureFrameMeta> {
        val tracked = arFrames.filter { it.trackingValid }.sortedBy { it.timestampMs }
        if (tracked.isEmpty()) return shortFrames
        val times = DoubleArray(tracked.size) { tracked[it].timestampMs }
        return shortFrames.map { sf ->
            val t = sf.timestampMs
            val after = lowerBound(times, t)
            val before = after - 1
            if (before >= 0 && after < tracked.size) {
                val a = tracked[before]
                val b = tracked[after]
                val gap = b.timestampMs - a.timestampMs
                if (gap in 1e-6..maxBracketGapMs) {
                    val s = (t - a.timestampMs) / gap
                    return@map sf.copy(
                        pose = interpolate(a.pose, b.pose, s),
                        poseInterpolated = true
                    )
                }
            }
            val nearest =
                listOfNotNull(tracked.getOrNull(before), tracked.getOrNull(after))
                    .minByOrNull { abs(it.timestampMs - t) }
            if (nearest != null && abs(nearest.timestampMs - t) <= maxNearestMs) {
                sf.copy(pose = nearest.pose, poseInterpolated = false)
            } else {
                sf
            }
        }
    }

    /** Linear position and spherical-linear orientation interpolation, `s` in `[0, 1]`. */
    fun interpolate(a: CameraPose, b: CameraPose, s: Double): CameraPose {
        val qa = a.orientation()
        var qb = b.orientation()
        var dot = qa.qx * qb.qx + qa.qy * qb.qy + qa.qz * qb.qz + qa.qw * qb.qw
        if (dot < 0.0) {
            qb = Quaternion(-qb.qx, -qb.qy, -qb.qz, -qb.qw)
            dot = -dot
        }
        val (wa, wb) =
            if (dot > 0.9995) {
                (1.0 - s) to s
            } else {
                val theta = acos(dot.coerceIn(-1.0, 1.0))
                val st = sin(theta)
                sin((1.0 - s) * theta) / st to sin(s * theta) / st
            }
        val q =
            Quaternion(
                wa * qa.qx + wb * qb.qx,
                wa * qa.qy + wb * qb.qy,
                wa * qa.qz + wb * qb.qz,
                wa * qa.qw + wb * qb.qw
            ).normalized()
        return CameraPose(
            tx = a.tx + (b.tx - a.tx) * s,
            ty = a.ty + (b.ty - a.ty) * s,
            tz = a.tz + (b.tz - a.tz) * s,
            qx = q.qx,
            qy = q.qy,
            qz = q.qz,
            qw = q.qw
        )
    }

    /** First index whose time is >= [t]. */
    private fun lowerBound(times: DoubleArray, t: Double): Int {
        var lo = 0
        var hi = times.size
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (times[mid] < t) lo = mid + 1 else hi = mid
        }
        return lo
    }
}
