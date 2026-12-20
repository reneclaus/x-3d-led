package com.reneclaus.x3dled.core.phonetrack

import com.reneclaus.x3dled.core.colorscan.CsMath
import com.reneclaus.x3dled.core.model.LedCloud
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Synthetic camera views of the real Dec 10 tree map (600 LEDs). */
class PassiveLocalizerTest {
    private val w = 1280
    private val h = 960
    private val cam0 = CameraModel(0.61, 0.4575, 0)
    private val cam90 = CameraModel(0.61, 0.4575, 90)

    internal val cloud: LedCloud by lazy {
        val text = javaClass.getResource("/phonetrack/tree-dec10.json")!!.readText()
        LedCloud.jsonFormat.decodeFromString(LedCloud.serializer(), text)
    }

    class Scene(val pose: CamPose, val eye: DoubleArray, val rot: DoubleArray, val yaw: Double)

    /** A camera at a random place around the tree, roughly aimed at it, slightly rolled. */
    internal fun scene(rnd: Random, cam: CameraModel, gyroYaw: Double = rnd.nextDouble(-PI, PI)): Scene {
        val az = rnd.nextDouble(0.0, 2 * PI)
        val d = rnd.nextDouble(2.2, 4.0)
        val eye = doubleArrayOf(d * cos(az), d * sin(az), rnd.nextDouble(0.9, 1.6))
        val target = doubleArrayOf(rnd.nextDouble(-0.15, 0.15), rnd.nextDouble(-0.15, 0.15), 0.9 + rnd.nextDouble(-0.15, 0.15))
        val look = lookAt(eye, target)
        val roll = CsMath.rodrigues(doubleArrayOf(0.0, 0.0, rnd.nextDouble(-0.15, 0.15)))
        val r = CsMath.mul3(roll, look.r)
        val pose = withCenter(r, eye)
        val gyro = CsMath.mul3(CsMath.rodrigues(doubleArrayOf(0.0, 0.0, -gyroYaw)), sensorRot(pose, cam.sensorOrientation))
        return Scene(pose, eye, gyro, gyroYaw)
    }

    /**
     * What the spot finder would report: lit LEDs in view, the far side of the tree mostly hidden
     * by branches, spots closer than 5 px merged, 1.5 px noise, and a few stray lights.
     */
    private fun spots(s: Scene, cam: CameraModel, lit: BooleanArray?, rnd: Random, clutter: Double = 0.05): Spots {
        val xs = ArrayList<Float>()
        val ys = ArrayList<Float>()
        val toCam = doubleArrayOf(s.eye[0], s.eye[1]).let { val l = hypot(it[0], it[1]); doubleArrayOf(it[0] / l, it[1] / l) }
        for ((i, led) in cloud.leds.withIndex()) {
            if (lit != null && !lit[i]) continue
            val q = s.pose.project(doubleArrayOf(led.x, led.y, led.z)) ?: continue
            val u = (q[0] / (2 * cam.tanHalfX) + 0.5) * w
            val v = (q[1] / (2 * cam.tanHalfY) + 0.5) * h
            if (u < 0 || v < 0 || u >= w || v >= h) continue
            val behind = -(led.x * toCam[0] + led.y * toCam[1])
            val pVis = (0.85 - 1.6 * behind.coerceAtLeast(0.0)).coerceIn(0.15, 0.85)
            if (rnd.nextDouble() > pVis) continue
            if (xs.indices.any { hypot(xs[it] - u, ys[it] - v) < 5.0 }) continue
            xs.add((u + rnd.nextGaussian() * 1.5).toFloat())
            ys.add((v + rnd.nextGaussian() * 1.5).toFloat())
        }
        repeat((clutter * xs.size).toInt() + 2) {
            xs.add(rnd.nextDouble(0.25 * w, 0.75 * w).toFloat())
            ys.add(rnd.nextDouble(0.1 * h, 0.9 * h).toFloat())
        }
        return Spots(xs.size, xs.toFloatArray(), ys.toFloatArray(), FloatArray(xs.size) { 100f })
    }

    private fun Random.nextGaussian(): Double {
        val u = nextDouble(1e-12, 1.0)
        val v = nextDouble()
        return sqrt(-2 * kotlin.math.ln(u)) * cos(2 * PI * v)
    }

    private fun randomLit(rnd: Random, frac: Double) = BooleanArray(cloud.ledCount) { rnd.nextDouble() < frac }

    private fun err(a: DoubleArray, b: DoubleArray) =
        sqrt((a[0] - b[0]) * (a[0] - b[0]) + (a[1] - b[1]) * (a[1] - b[1]) + (a[2] - b[2]) * (a[2] - b[2]))

    private fun angErr(a: Double, b: Double) = kotlin.math.abs(atan2(sin(a - b), cos(a - b)))

    /** Runs [trials] random views; returns how many were found within 15 cm, and checks none is confidently wrong. */
    internal fun trials(cam: CameraModel, frac: Double, trials: Int, seed: Int): Int {
        val rnd = Random(seed)
        val loc = PassiveLocalizer(cloud, CameraGeometry(cam), w, h)
        var good = 0
        repeat(trials) {
            val s = scene(rnd, cam)
            val lit = if (frac >= 1.0) null else randomLit(rnd, frac)
            val sp = spots(s, cam, lit, rnd)
            val out = loc.locate(sp, s.rot, lit)
            println("frac=$frac eye=${s.eye.joinToString { "%.2f".format(it) }} -> $out")
            val fix = out.fix ?: return@repeat
            val e = err(fix.eye, s.eye)
            assertTrue("confidently wrong by %.2f m".format(e), e < 0.3)
            assertTrue(angErr(fix.yawRad, s.yaw) < 0.05)
            if (e < 0.15) good++
        }
        return good
    }

    @Test
    fun findsThePhoneWithEveryLedLit() {
        assertTrue(trials(cam0, 1.0, 6, seed = 1) >= 4)
    }

    @Test
    fun findsThePhoneFromAFewLitLeds() {
        assertTrue(trials(cam0, 0.1, 6, seed = 2) >= 4)
    }

    @Test
    fun sidewaysSensorWorksToo() {
        assertTrue(trials(cam90, 0.3, 4, seed = 3) >= 3)
    }

    @Test
    fun tracksFromTheLastFixAfterThePhoneTurns() {
        val rnd = Random(7)
        val loc = PassiveLocalizer(cloud, CameraGeometry(cam0), w, h)
        val s = scene(rnd, cam0)
        // The phone turned a little and moved 5 cm since the last fix.
        val turn = CsMath.rodrigues(doubleArrayOf(0.02, -0.06, 0.03))
        val eye2 = doubleArrayOf(s.eye[0] + 0.03, s.eye[1] - 0.04, s.eye[2])
        val pose2 = withCenter(CsMath.mul3(turn, s.pose.r), eye2)
        val rot2 = CsMath.mul3(CsMath.rodrigues(doubleArrayOf(0.0, 0.0, -s.yaw)), sensorRot(pose2, 0))
        val s2 = Scene(pose2, eye2, rot2, s.yaw)
        val out = loc.locate(spots(s2, cam0, null, rnd), s2.rot, null, PassiveLocalizer.Prior(s.eye, s.yaw))
        println(out)
        assertTrue(out.tracked)
        assertTrue(!out.searched)
        assertNotNull(out.fix)
        assertTrue(err(out.fix!!.eye, eye2) < 0.1)
    }

    @Test
    fun measuresTheSensorsTiltError() {
        val rnd = Random(11)
        val loc = PassiveLocalizer(cloud, CameraGeometry(cam0), w, h)
        val s = scene(rnd, cam0)
        // The sensor's gravity is off by about 3 degrees (walking): its reading is E * rot, and
        // the correction C = E^T, as a rotation vector.
        val c = doubleArrayOf(0.03, -0.04, 0.0)
        val sensor = CsMath.mul3(CsMath.rodrigues(doubleArrayOf(-c[0], -c[1], -c[2])), s.rot)
        // Searched from a partly corrected tilt (as the last fixes left it), the fix measures the rest.
        val out = loc.locate(spots(s, cam0, null, rnd), sensor, tilt = doubleArrayOf(c[0] * 0.7, c[1] * 0.7, 0.0))
        println(out)
        val fix = out.fix!!
        assertEquals(c[0], fix.tilt[0], 0.006)
        assertEquals(c[1], fix.tilt[1], 0.006)
        assertTrue(err(fix.eye, s.eye) < 0.1)
    }

    @Test
    fun findsThePhoneCloseUpWithTheSensorsTiltOff() {
        // 1.5 m from the trunk, the tree filling the view, the sensor's gravity 2 degrees off
        // (walking) and nothing yet known about it.
        val rnd = Random(12)
        val loc = PassiveLocalizer(cloud, CameraGeometry(cam0), w, h)
        var found = 0
        for (k in 0 until 4) {
            val az = rnd.nextDouble(0.0, 2 * PI)
            val eye = doubleArrayOf(1.5 * cos(az), 1.5 * sin(az), 1.1)
            val pose = lookAt(eye, doubleArrayOf(0.0, 0.0, 0.85))
            val yaw = rnd.nextDouble(-PI, PI)
            val rot = CsMath.mul3(CsMath.rodrigues(doubleArrayOf(0.0, 0.0, -yaw)), sensorRot(pose, cam0.sensorOrientation))
            val t = rnd.nextDouble(0.0, 2 * PI)
            val sensor = CsMath.mul3(CsMath.rodrigues(doubleArrayOf(0.035 * cos(t), 0.035 * sin(t), 0.0)), rot)
            // Spots come strongest first: in no particular order across the tree.
            val sp0 = spots(Scene(pose, eye, rot, yaw), cam0, null, rnd)
            val order = (0 until sp0.count).shuffled(rnd)
            val sp = Spots(sp0.count, FloatArray(sp0.count) { sp0.x[order[it]] }, FloatArray(sp0.count) { sp0.y[order[it]] }, FloatArray(sp0.count) { 100f })
            val out = loc.locate(sp, sensor)
            println("close up: $out")
            val fix = out.fix ?: continue
            assertTrue(err(fix.eye, eye) < 0.15)
            found++
        }
        assertTrue(found >= 3)
    }

    @Test
    fun noTreeGivesNoFix() {
        val rnd = Random(9)
        val loc = PassiveLocalizer(cloud, CameraGeometry(cam0), w, h)
        val s = scene(rnd, cam0)
        // Random lights (a window, a TV) and no tree.
        val n = 150
        val sp = Spots(n, FloatArray(n) { rnd.nextFloat() * w }, FloatArray(n) { rnd.nextFloat() * h }, FloatArray(n) { 50f })
        val out = loc.locate(sp, s.rot, null)
        println(out)
        assertNull(out.fix)
    }

    @Test
    fun spotFinderFeedsTheLocalizerFromARenderedFrame() {
        val rnd = Random(4)
        val s = scene(rnd, cam0)
        val luma = renderLuma(cloud, s, cam0, w, h, rnd)
        val small = SpotFinder.downsample(luma, w, h, w, 2)
        val sp = SpotFinder().find(small, w / 2, h / 2, 2)
        println("spots: ${sp.count}")
        val dists = (0 until sp.count).map { i ->
            cloud.leds.mapNotNull { led ->
                val q = s.pose.project(doubleArrayOf(led.x, led.y, led.z)) ?: return@mapNotNull null
                hypot((q[0] / (2 * cam0.tanHalfX) + 0.5) * w - sp.x[i], (q[1] / (2 * cam0.tanHalfY) + 0.5) * h - sp.y[i])
            }.minOrNull() ?: 99.0
        }.sorted()
        // Spots sit on LEDs (merged neighbors land between them).
        assertTrue(dists[dists.size / 2] < 0.5)
        assertTrue(sp.count > 150)
        val out = PassiveLocalizer(cloud, CameraGeometry(cam0), w, h).locate(sp, s.rot, null)
        println(out)
        assertNotNull(out.fix)
        assertTrue(err(out.fix!!.eye, s.eye) < 0.15)
    }

    @Test
    fun cameraAxesMatchToWorld() {
        val rnd = Random(5)
        for (cam in listOf(cam0, cam90, CameraModel(0.6, 0.45, 180), CameraModel(0.6, 0.45, 270))) {
            val s = scene(rnd, cam)
            val g = CameraGeometry(cam)
            val m = g.axes(s.rot)
            val ax = 0.2
            val ay = -0.1
            val w1 = g.toWorld(s.rot, ax, ay)
            val v = doubleArrayOf(m[0] * ax + m[1] * ay + m[2], m[3] * ax + m[4] * ay + m[5], m[6] * ax + m[7] * ay + m[8])
            val l = CsMath.norm(v)
            for (k in 0 until 3) assertEquals(w1[k], v[k] / l, 1e-9)
        }
    }

    companion object {
        /** A full-resolution camera frame of the lit tree: blurred LED spots, far side mostly hidden. */
        fun renderLuma(cloud: LedCloud, s: Scene, cam: CameraModel, w: Int, h: Int, rnd: Random, lit: BooleanArray? = null): ByteArray {
            val toCam = doubleArrayOf(s.eye[0], s.eye[1]).let { val l = hypot(it[0], it[1]); doubleArrayOf(it[0] / l, it[1] / l) }
            val img = FloatArray(w * h) { 12f + rnd.nextFloat() * 4f }
            for ((i, led) in cloud.leds.withIndex()) {
                if (lit != null && !lit[i]) continue
                val q = s.pose.project(doubleArrayOf(led.x, led.y, led.z)) ?: continue
                val px = (q[0] / (2 * cam.tanHalfX) + 0.5) * w
                val py = (q[1] / (2 * cam.tanHalfY) + 0.5) * h
                val behind = -(led.x * toCam[0] + led.y * toCam[1])
                val pVis = (0.85 - 1.6 * behind.coerceAtLeast(0.0)).coerceIn(0.15, 0.85)
                if (rnd.nextDouble() > pVis) continue
                val amp = 60f + rnd.nextFloat() * 120f
                for (dy in -4..4) for (dx in -4..4) {
                    val x = px.toInt() + dx
                    val y = py.toInt() + dy
                    if (x < 0 || y < 0 || x >= w || y >= h) continue
                    val d2 = (x + 0.5 - px) * (x + 0.5 - px) + (y + 0.5 - py) * (y + 0.5 - py)
                    img[y * w + x] += amp * exp(-d2 / (2 * 1.6 * 1.6)).toFloat()
                }
            }
            return ByteArray(w * h) { img[it].coerceIn(0f, 255f).toInt().toByte() }
        }

        fun lookAt(c: DoubleArray, target: DoubleArray): CamPose {
            val f = norm(doubleArrayOf(target[0] - c[0], target[1] - c[1], target[2] - c[2]))
            val right = norm(CsMath.cross(f, doubleArrayOf(0.0, 0.0, 1.0)))
            val down = CsMath.cross(f, right)
            val r = doubleArrayOf(right[0], right[1], right[2], down[0], down[1], down[2], f[0], f[1], f[2])
            return withCenter(r, c)
        }

        fun withCenter(r: DoubleArray, c: DoubleArray): CamPose {
            val rc = CsMath.mulVec3(r, c)
            return CamPose(r, doubleArrayOf(-rc[0], -rc[1], -rc[2]))
        }

        fun norm(v: DoubleArray): DoubleArray {
            val l = CsMath.norm(v)
            return doubleArrayOf(v[0] / l, v[1] / l, v[2] / l)
        }

        /** The sensor's device-to-world rotation for a camera pose and buffer orientation. */
        fun sensorRot(p: CamPose, orientation: Int): DoubleArray {
            val right = doubleArrayOf(p.r[0], p.r[1], p.r[2])
            val down = doubleArrayOf(p.r[3], p.r[4], p.r[5])
            val fwd = doubleArrayOf(p.r[6], p.r[7], p.r[8])
            // Inverse of CameraGeometry's buffer (ax, ay) -> device (right, down) mapping.
            val (devRight, devDown) =
                when (orientation) {
                    90 -> neg(down) to right
                    180 -> neg(right) to neg(down)
                    270 -> down to neg(right)
                    else -> right to down
                }
            val up = neg(devDown)
            val out = neg(fwd)
            return doubleArrayOf(
                devRight[0], up[0], out[0],
                devRight[1], up[1], out[1],
                devRight[2], up[2], out[2]
            )
        }

        private fun neg(v: DoubleArray) = doubleArrayOf(-v[0], -v[1], -v[2])
    }
}

/** Many more random views; run with PL_STRESS=1 when tuning the localizer. */
class PassiveLocalizerStress {
    @Test
    fun stress() {
        if (System.getenv("PL_STRESS") == null) return
        val t = PassiveLocalizerTest()
        for (frac in listOf(1.0, 0.3, 0.05)) {
            val good = t.trials(CameraModel(0.61, 0.4575, 90), frac, 25, 100 + (frac * 100).toInt())
            println("STRESS frac=$frac good=$good/25")
        }
    }
}
