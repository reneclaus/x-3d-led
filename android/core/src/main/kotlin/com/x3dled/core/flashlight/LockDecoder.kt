package com.x3dled.core.flashlight

import com.x3dled.core.model.LedCloud
import com.x3dled.core.model.LedStatus
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.cos

/** The phone's pose from a lock: [eye] is where it is in the tree frame. */
class LockResult(
    val pose: CamPose,
    val eye: DoubleArray,
    val spots: Int,
    val matched: Int,
    val rmsPx: Double,
    val latencySec: Double,
    /**
     * How far the rotation sensor's frame is turned about the vertical from the tree's: a gyro
     * direction `g` is `Rz(yawRad) g` in the tree frame. Null without a sensor.
     */
    val yawRad: Double? = null
) {
    override fun toString() =
        "LockResult(eye=${eye.joinToString(prefix = "[", postfix = "]") { "%.2f".format(it) }}, " +
            "spots=$spots, matched=$matched, rms=${"%.2f".format(rmsPx)} px, " +
            "latency=${"%.0f".format(latencySec * 1000)} ms)"
}

/**
 * Reads a [LockSweep] from camera frames and solves where the phone is.
 *
 * Frames arrive with their time since the lock began and, when available, the rotation sensor's
 * reading, which stabilises the image against hand shake (rotation only; the phone is metres from
 * the tree, so a few centimetres of drift hardly show). Per pixel and pass it keeps when the
 * brightness peaked. [solve] then:
 * 1. finds the lit spots (local maxima of the peak brightness) and reads each one's azimuth and
 *    height from its peak times, correcting the strip-to-camera delay from the forward/back pairs;
 * 2. matches each spot to the LED with that azimuth and height, and runs PnP in RANSAC on the
 *    matches;
 * 3. refines by projecting all LEDs, re-matching spots to the nearest projection, and repeating.
 */
class LockDecoder(
    private val cloud: LedCloud,
    private val geometry: CameraGeometry,
    private val width: Int,
    private val height: Int,
    private val config: Config = Config()
) {
    data class Config(
        val step: Int = 2,
        /** Weakest peak (brightness levels over the dark baseline) that counts as a spot. */
        val minPeak: Float = 10f,
        /** A spot must be at least this share of the strong peaks. */
        val relPeak: Float = 0.12f,
        val matchAzimuthRad: Double = 14.0 * PI / 180,
        val matchHeight: Double = 0.14,
        val ransacPx: Double = 12.0,
        val minInliers: Int = 14,
        val seed: Int = 1
    )

    private val step = config.step
    private val gw = width / step
    private val gh = height / step
    private val n = gw * gh
    private val tanX = geometry.camera.tanHalfX
    private val tanY = geometry.camera.tanHalfY
    private val focalPx = width / 2.0 / tanX

    private val baseline = FloatArray(n)
    private var baselineCount = 0
    private val small = FloatArray(n)
    private val warped = FloatArray(n)
    private var refRot: DoubleArray? = null
    private var refDir: DoubleArray? = null
    private val passes = Array(LockSweep.PASSES) { PassPeaks(n) }

    /** Frames taken in the lock's lead-in, passes, and the number that were stabilised. */
    var frames = 0
        private set

    private class PassPeaks(n: Int) {
        val best = FloatArray(n)
        val before = FloatArray(n)
        val after = FloatArray(n)
        val prev = FloatArray(n)
        val bestFrame = IntArray(n) { -1 }
        val times = ArrayList<Double>()

        fun add(t: Double, diff: FloatArray) {
            val f = times.size
            times.add(t)
            for (i in diff.indices) {
                val v = diff[i]
                if (bestFrame[i] == f - 1) after[i] = v
                if (v > best[i]) {
                    best[i] = v
                    bestFrame[i] = f
                    before[i] = prev[i]
                    after[i] = 0f
                }
                prev[i] = v
            }
        }

        /** The time pixel [i] peaked, refined between frames with a parabola through its neighbours. */
        fun peakTime(i: Int): Double {
            val f = bestFrame[i]
            val t0 = times[f]
            val a = before[i].toDouble()
            val b = best[i].toDouble()
            val c = after[i].toDouble()
            val den = a - 2 * b + c
            if (den >= -1e-9 || f == 0 || f == times.size - 1) return t0
            val d = (0.5 * (a - c) / den).coerceIn(-0.5, 0.5)
            return if (d > 0) t0 + d * (times[f + 1] - t0) else t0 + d * (t0 - times[f - 1])
        }
    }

    /**
     * Adds one frame: [luma] is the image buffer's Y plane, [t] the seconds since the lock began,
     * [rot] the rotation sensor's reading then (device to world, row-major), if there is one.
     */
    fun addFrame(t: Double, luma: ByteArray, rowStride: Int, rot: DoubleArray?) {
        downsample(luma, rowStride)
        val cur = stabilise(rot)
        frames++
        if (t < LockSweep.LEAD_SEC) {
            baselineCount++
            val k = 1f / baselineCount
            for (i in 0 until n) baseline[i] += (cur[i] - baseline[i]) * k
            return
        }
        val pass = LockSweep.windowOf(t)
        if (pass < 0 || baselineCount == 0) return
        val diff = warped
        for (i in 0 until n) diff[i] = max(0f, cur[i] - baseline[i])
        passes[pass].add(t, diff)
    }

    private fun downsample(luma: ByteArray, rowStride: Int) {
        val inv = 1f / (step * step)
        for (gy in 0 until gh) {
            for (gx in 0 until gw) {
                var s = 0
                for (dy in 0 until step) {
                    val row = (gy * step + dy) * rowStride + gx * step
                    for (dx in 0 until step) s += luma[row + dx].toInt() and 0xFF
                }
                small[gy * gw + gx] = s * inv
            }
        }
    }

    /** [small] resampled into the first frame's orientation (or as is without a sensor). */
    private fun stabilise(rot: DoubleArray?): FloatArray {
        if (rot == null) return small.copyOf()
        val ref = refRot
        if (ref == null) {
            refRot = rot.copyOf()
            val dirs = DoubleArray(3 * n)
            for (gy in 0 until gh) {
                for (gx in 0 until gw) {
                    val nx = (gx + 0.5) / gw - 0.5
                    val ny = (gy + 0.5) / gh - 0.5
                    val w = geometry.toWorld(rot, geometry.ax(nx), geometry.ay(ny))
                    val o = 3 * (gy * gw + gx)
                    dirs[o] = w[0]
                    dirs[o + 1] = w[1]
                    dirs[o + 2] = w[2]
                }
            }
            refDir = dirs
            return small.copyOf()
        }
        val dirs = refDir!!
        val out = FloatArray(n)
        val ab = DoubleArray(2)
        for (i in 0 until n) {
            if (!geometry.fromWorldInto(rot, dirs[3 * i], dirs[3 * i + 1], dirs[3 * i + 2], ab)) continue
            val sx = (ab[0] / (2 * tanX) + 0.5) * gw
            val sy = (ab[1] / (2 * tanY) + 0.5) * gh
            val ix = sx.toInt()
            val iy = sy.toInt()
            if (sx < 0 || sy < 0 || ix >= gw || iy >= gh) continue
            out[i] = small[iy * gw + ix]
        }
        return out
    }

    private class Spot(val x: Double, val y: Double, val strength: Float) {
        val time = DoubleArray(LockSweep.PASSES) { Double.NaN }
        var azimuth = Double.NaN
        var z = Double.NaN
    }

    /** Solves the phone's pose from what has been added; null when the sweep was not readable. */
    fun solve(): LockResult? {
        val spots = findSpots()
        if (spots.size < config.minInliers) return null
        val zMax = LockSweep.treeHeight(cloud)
        val latency = readAngles(spots, zMax)
        val leds = cloud.leds.filter { it.status != LedStatus.UNSEEN }
        if (leds.size < config.minInliers) return null
        val pts = Array(leds.size) { doubleArrayOf(leds[it].x, leds[it].y, leds[it].z) }

        // Identify spots by their azimuth and height, then PnP in RANSAC.
        val objList = ArrayList<DoubleArray>()
        val imgList = ArrayList<Double>()
        for (s in spots) {
            if (s.azimuth.isNaN() || s.z.isNaN()) continue
            var bestJ = -1
            var bestCost = Double.MAX_VALUE
            for (j in leds.indices) {
                val r = hypot(leds[j].x, leds[j].y)
                if (r < LockSweep.MIN_RADIUS) continue
                val da = angleDiff(LockSweep.azimuth(leds[j].x, leds[j].y), s.azimuth)
                val dz = leds[j].z - s.z
                if (abs(da) > config.matchAzimuthRad || abs(dz) > config.matchHeight) continue
                val cost = hypot(r.coerceAtLeast(0.1) * da, dz)
                if (cost < bestCost) {
                    bestCost = cost
                    bestJ = j
                }
            }
            if (bestJ < 0) continue
            objList.add(pts[bestJ])
            imgList.add(geometry.ax(s.x / width - 0.5))
            imgList.add(geometry.ay(s.y / height - 0.5))
        }
        if (objList.size < config.minInliers) return null
        val first =
            Pnp.solve(
                objList.toTypedArray(),
                imgList.toDoubleArray(),
                thr = config.ransacPx / focalPx,
                seed = config.seed,
                minInliers = config.minInliers
            ) ?: return null

        // Refine: project every LED, match spots to the nearest, solve again.
        val spotImg = DoubleArray(2 * spots.size)
        for ((i, s) in spots.withIndex()) {
            spotImg[2 * i] = geometry.ax(s.x / width - 0.5)
            spotImg[2 * i + 1] = geometry.ay(s.y / height - 0.5)
        }
        var pose = first.pose
        var matched = first.inliers.size
        var rms = first.rmsNorm * focalPx
        for (gatePx in doubleArrayOf(8.0, 5.0, 3.5, 3.0, 3.0)) {
            val obj = ArrayList<DoubleArray>()
            val img = ArrayList<Double>()
            val owner = HashMap<Int, Pair<Int, Double>>()
            val proj = Array(leds.size) { pose.project(pts[it]) }
            val gate = gatePx / focalPx
            for (i in spots.indices) {
                var bj = -1
                var bd = gate
                for (j in leds.indices) {
                    val q = proj[j] ?: continue
                    val d = hypot(q[0] - spotImg[2 * i], q[1] - spotImg[2 * i + 1])
                    if (d < bd) {
                        bd = d
                        bj = j
                    }
                }
                if (bj < 0) continue
                val prev = owner[bj]
                if (prev == null || bd < prev.second) owner[bj] = i to bd
            }
            for ((j, v) in owner) {
                obj.add(pts[j])
                img.add(spotImg[2 * v.first])
                img.add(spotImg[2 * v.first + 1])
            }
            if (obj.size < config.minInliers) break
            val oa = obj.toTypedArray()
            val ia = img.toDoubleArray()
            val all = IntArray(oa.size) { it }
            pose = Pnp.refine(pose, oa, ia, all, huber = 2.0 / focalPx)
            matched = obj.size
            rms = Pnp.rms(pose, oa, ia, all) * focalPx
        }
        if (matched < config.minInliers || rms > 4.0) return null
        return LockResult(pose, pose.centre(), spots.size, matched, rms, latency, yawOf(pose))
    }

    /** The turn about the vertical that carries the sensor's world frame onto the tree's. */
    private fun yawOf(pose: CamPose): Double? {
        val rot = refRot ?: return null
        var sc = 0.0
        var ss = 0.0
        for (fx in doubleArrayOf(-0.4, 0.0, 0.4)) {
            for (fy in doubleArrayOf(-0.4, 0.0, 0.4)) {
                val ax = fx * tanX
                val ay = fy * tanY
                val g = geometry.toWorld(rot, ax, ay)
                // The same ray in the tree frame: R^T (ax, ay, 1).
                val tx = pose.r[0] * ax + pose.r[3] * ay + pose.r[6]
                val ty = pose.r[1] * ax + pose.r[4] * ay + pose.r[7]
                val tz = pose.r[2] * ax + pose.r[5] * ay + pose.r[8]
                val l = kotlin.math.sqrt(tx * tx + ty * ty + tz * tz)
                sc += (tx / l) * g[0] + (ty / l) * g[1]
                ss += (ty / l) * g[0] - (tx / l) * g[1]
            }
        }
        return kotlin.math.atan2(ss, sc)
    }

    private fun findSpots(): List<Spot> {
        val comb = FloatArray(n)
        for (p in passes) for (i in 0 until n) comb[i] = max(comb[i], p.best[i])
        val sorted = comb.filter { it > 0f }.sorted()
        if (sorted.size < 10) return emptyList()
        val top = sorted[((sorted.size - 1) * 0.995).toInt()]
        val thr = max(config.minPeak, config.relPeak * top)
        val out = ArrayList<Spot>()
        for (gy in 2 until gh - 2) {
            for (gx in 2 until gw - 2) {
                val i = gy * gw + gx
                val v = comb[i]
                if (v < thr) continue
                var isMax = true
                loop@ for (dy in -2..2) {
                    for (dx in -2..2) {
                        if (dx == 0 && dy == 0) continue
                        val w = comb[(gy + dy) * gw + gx + dx]
                        if (w > v || (w == v && (dy < 0 || (dy == 0 && dx < 0)))) {
                            isMax = false
                            break@loop
                        }
                    }
                }
                if (!isMax) continue
                var sw = 0.0
                var sx = 0.0
                var sy = 0.0
                for (dy in -2..2) {
                    for (dx in -2..2) {
                        val w = (comb[(gy + dy) * gw + gx + dx] - thr * 0.5f).toDouble()
                        if (w <= 0) continue
                        sw += w
                        sx += w * (gx + dx + 0.5)
                        sy += w * (gy + dy + 0.5)
                    }
                }
                val spot = Spot(sx / sw * step, sy / sw * step, v)
                // Each pass's peak time at the brightest pixel around the spot.
                for ((k, p) in passes.withIndex()) {
                    var bi = -1
                    var bv = thr * 0.5f
                    for (dy in -1..1) {
                        for (dx in -1..1) {
                            val j = (gy + dy) * gw + gx + dx
                            if (p.best[j] > bv && p.bestFrame[j] >= 0) {
                                bv = p.best[j]
                                bi = j
                            }
                        }
                    }
                    if (bi >= 0) spot.time[k] = p.peakTime(bi)
                }
                out.add(spot)
            }
        }
        return out
    }

    /** Fills each spot's azimuth and height from its peak times; returns the strip-camera delay. */
    private fun readAngles(spots: List<Spot>, zMax: Double): Double {
        val span = zMax + 2 * LockSweep.Z_HALF
        val vz = span / LockSweep.PASS_SEC
        val w = LockSweep.OMEGA
        val lags = ArrayList<Double>()
        for (s in spots) {
            val cw = s.time[LockSweep.AZ_CW]
            val ccw = s.time[LockSweep.AZ_CCW]
            if (!cw.isNaN() && !ccw.isNaN()) {
                val d = angleDiff(azAt(LockSweep.AZ_CW, cw), azAt(LockSweep.AZ_CCW, ccw))
                lags.add(d / (2 * w))
            }
            val up = s.time[LockSweep.Z_UP]
            val dn = s.time[LockSweep.Z_DOWN]
            if (!up.isNaN() && !dn.isNaN()) {
                lags.add((zAt(LockSweep.Z_UP, up, zMax) - zAt(LockSweep.Z_DOWN, dn, zMax)) / (2 * vz))
            }
        }
        val lag = if (lags.size >= 5) lags.sorted()[lags.size / 2].coerceIn(-0.35, 0.35) else 0.0
        for (s in spots) {
            val az = ArrayList<Double>()
            val zs = ArrayList<Double>()
            for (pass in 0 until LockSweep.PASSES) {
                val t = s.time[pass]
                if (t.isNaN()) continue
                // The LED lit [lag] before the camera saw it.
                if (pass <= LockSweep.AZ_CCW) az.add(azAt(pass, t - lag)) else zs.add(zAt(pass, t - lag, zMax))
            }
            if (az.isNotEmpty()) {
                var sx = 0.0
                var sy = 0.0
                for (a in az) {
                    sx += cos(a)
                    sy += sin(a)
                }
                s.azimuth = LockSweep.azimuth(sx, sy)
            }
            if (zs.isNotEmpty()) s.z = zs.average()
        }
        return lag
    }

    private fun azAt(pass: Int, t: Double): Double {
        val u = (t - LockSweep.passStart(pass)) / LockSweep.PASS_SEC
        val a = LockSweep.beamAzimuth(pass, u)
        return ((a % (2 * PI)) + 2 * PI) % (2 * PI)
    }

    private fun zAt(pass: Int, t: Double, zMax: Double): Double =
        LockSweep.beamHeight(pass, (t - LockSweep.passStart(pass)) / LockSweep.PASS_SEC, zMax)

    private fun angleDiff(a: Double, b: Double): Double {
        var d = a - b
        d = ((d + PI) % (2 * PI) + 2 * PI) % (2 * PI) - PI
        return d
    }
}
