package com.reneclaus.x3dled.app.bench

import com.reneclaus.x3dled.app.playback.GlPoseScorer
import com.reneclaus.x3dled.core.colorscan.CsMath
import com.reneclaus.x3dled.core.model.LedCloud
import com.reneclaus.x3dled.core.model.LedPoint
import com.reneclaus.x3dled.core.model.LedStatus
import com.reneclaus.x3dled.core.phonetrack.CamPose
import com.reneclaus.x3dled.core.phonetrack.CameraGeometry
import com.reneclaus.x3dled.core.phonetrack.CameraModel
import com.reneclaus.x3dled.core.phonetrack.CpuPoseScorer
import com.reneclaus.x3dled.core.phonetrack.HybridPoseScorer
import com.reneclaus.x3dled.core.phonetrack.PassiveLocalizer
import com.reneclaus.x3dled.core.phonetrack.PoseScorer
import com.reneclaus.x3dled.core.phonetrack.Spots
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import kotlin.random.Random

/**
 * Times the passive localizer's search on the phone with the CPU and GPU pose scorers. Debug
 * builds only; run without installing:
 * `adb push app-debug.apk /data/local/tmp/ && adb shell CLASSPATH=/data/local/tmp/app-debug.apk app_process / com.reneclaus.x3dled.app.bench.PoseScorerBench`
 */
object PoseScorerBench {
    @JvmStatic
    fun main(args: Array<String>) {
        val reps = args.firstOrNull()?.toInt() ?: 8
        val rnd = Random(1)
        val n = 600
        val leds = (0 until n).map { i ->
            val z = rnd.nextDouble(0.05, 1.8)
            val r = (0.55 * (1 - z / 1.85)) * kotlin.math.sqrt(rnd.nextDouble(0.3, 1.0))
            val a = rnd.nextDouble(0.0, 2 * PI)
            LedPoint(i, r * cos(a), r * sin(a), z, status = LedStatus.MEASURED)
        }
        val cloud = LedCloud(treeId = "bench", ledCount = n, leds = leds)
        val cam = CameraModel(0.61, 0.4575, 90)
        val w = 1280
        val h = 960
        val eye = doubleArrayOf(1.1, -2.8, 1.3)
        val pose = lookAt(eye, doubleArrayOf(0.05, 0.0, 0.9))
        val rot = CsMath.mul3(CsMath.rodrigues(doubleArrayOf(0.0, 0.0, -0.7)), sensorRot(pose))
        val xs = ArrayList<Float>()
        val ys = ArrayList<Float>()
        val toCam = doubleArrayOf(eye[0], eye[1]).let { val l = hypot(it[0], it[1]); doubleArrayOf(it[0] / l, it[1] / l) }
        for (led in leds) {
            val q = pose.project(doubleArrayOf(led.x, led.y, led.z)) ?: continue
            val u = (q[0] / (2 * cam.tanHalfX) + 0.5) * w
            val v = (q[1] / (2 * cam.tanHalfY) + 0.5) * h
            val behind = -(led.x * toCam[0] + led.y * toCam[1])
            if (rnd.nextDouble() > (0.85 - 1.6 * behind.coerceAtLeast(0.0)).coerceIn(0.15, 0.85)) continue
            if (xs.indices.any { hypot(xs[it] - u, ys[it] - v) < 5.0 }) continue
            xs.add(u.toFloat())
            ys.add(v.toFloat())
        }
        val spots = Spots(xs.size, xs.toFloatArray(), ys.toFloatArray(), FloatArray(xs.size) { 100f })
        println("bench: ${spots.count} spots, $n LEDs, cores=${Runtime.getRuntime().availableProcessors()}")

        // The scorer alone: a 640x480 label map, 18600 poses.
        for (make in listOf<() -> PoseScorer?>({ GlPoseScorer.create() }, { CpuPoseScorer(1) }, { CpuPoseScorer(4) })) {
            val s = make() ?: continue
            val lw = 640
            val lh = 480
            val labels = IntArray(lw * lh) { if (rnd.nextInt(4) == 0) rnd.nextInt(350) else -1 }
            val ledF = FloatArray(3 * n) { k -> leds[k / 3].let { if (k % 3 == 0) it.x.toFloat() else if (k % 3 == 1) it.y.toFloat() else it.z.toFloat() } }
            val poses = FloatArray(12 * 18600)
            for (k in 0 until 18600) {
                val p = lookAt(doubleArrayOf(3 * cos(k * 0.001), 3 * sin(k * 0.001), 1.2), doubleArrayOf(0.0, 0.0, 0.9))
                for (j in 0 until 9) poses[12 * k + j] = p.r[j].toFloat()
                for (j in 0 until 3) poses[12 * k + 9 + j] = p.t[j].toFloat()
            }
            val outS = IntArray(18600)
            val intr = floatArrayOf(525f, 525f, 320f, 240f)
            repeat(3) {
                val t0 = System.nanoTime()
                s.setScene(ledF, n, labels, lw, lh, 350, intr)
                val t1 = System.nanoTime()
                s.score(poses, 18600, outS)
                val t2 = System.nanoTime()
                println("%-8s setScene %5.1f ms, score %5.1f ms (sum %d)".format(s.name, (t1 - t0) / 1e6, (t2 - t1) / 1e6, outS.sum()))
            }
            s.close()
        }

        val scorers = ArrayList<() -> PoseScorer?>()
        scorers.add { GlPoseScorer.create()?.let { HybridPoseScorer(it, CpuPoseScorer(1)) } }
        scorers.add { CpuPoseScorer(1) }
        scorers.add { GlPoseScorer.create() }
        scorers.add { CpuPoseScorer(4) }
        scorers.add { GlPoseScorer.create()?.let { HybridPoseScorer(it, CpuPoseScorer(1)) } }
        scorers.add { CpuPoseScorer(1) }
        for (make in scorers) {
            val s = make() ?: run { println("scorer unavailable"); null } ?: continue
            val loc = PassiveLocalizer(cloud, CameraGeometry(cam), w, h, scorer = s)
            loc.locate(spots, rot) // warm up (JIT, shader)
            var total = 0.0
            var score = 0.0
            var last: PassiveLocalizer.Outcome? = null
            repeat(reps) {
                val o = loc.locate(spots, rot)
                total += o.ms
                score += o.scoreMs
                last = o
            }
            val o = last!!
            val err = o.fix?.eye?.let { e -> hypot(hypot(e[0] - eye[0], e[1] - eye[1]), e[2] - eye[2]) }
            println(
                "%-8s search %6.1f ms (scoring %6.1f ms, %d poses)  err=%s inliers=%d/%d".format(
                    s.name, total / reps, score / reps, o.hypotheses, err?.let { "%.3f m".format(it) } ?: "none", o.inliers, o.spots
                )
            )
            // Tracking from a fix.
            val prior = PassiveLocalizer.Prior(eye, 0.7)
            var tt = 0.0
            repeat(reps) { tt += loc.locate(spots, rot, null, prior).ms }
            println("%-8s track  %6.1f ms".format(s.name, tt / reps))
            s.close()
        }
    }

    private fun lookAt(c: DoubleArray, target: DoubleArray): CamPose {
        val f = norm(doubleArrayOf(target[0] - c[0], target[1] - c[1], target[2] - c[2]))
        val right = norm(CsMath.cross(f, doubleArrayOf(0.0, 0.0, 1.0)))
        val down = CsMath.cross(f, right)
        val r = doubleArrayOf(right[0], right[1], right[2], down[0], down[1], down[2], f[0], f[1], f[2])
        val rc = CsMath.mulVec3(r, c)
        return CamPose(r, doubleArrayOf(-rc[0], -rc[1], -rc[2]))
    }

    private fun norm(v: DoubleArray): DoubleArray {
        val l = CsMath.norm(v)
        return doubleArrayOf(v[0] / l, v[1] / l, v[2] / l)
    }

    /** Device-to-world rotation for a camera pose with a sensor mounted at 90 degrees. */
    private fun sensorRot(p: CamPose): DoubleArray {
        val right = doubleArrayOf(p.r[0], p.r[1], p.r[2])
        val down = doubleArrayOf(p.r[3], p.r[4], p.r[5])
        val fwd = doubleArrayOf(p.r[6], p.r[7], p.r[8])
        val devRight = doubleArrayOf(-down[0], -down[1], -down[2])
        val up = doubleArrayOf(-right[0], -right[1], -right[2])
        val out = doubleArrayOf(-fwd[0], -fwd[1], -fwd[2])
        return doubleArrayOf(devRight[0], up[0], out[0], devRight[1], up[1], out[1], devRight[2], up[2], out[2])
    }
}
