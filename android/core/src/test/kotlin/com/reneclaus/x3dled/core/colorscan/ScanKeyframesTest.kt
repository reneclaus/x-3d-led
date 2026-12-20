package com.reneclaus.x3dled.core.colorscan

import com.reneclaus.x3dled.core.model.LedStatus
import java.io.File
import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ScanKeyframesTest {
    private val n = 200
    private val fx = 1400.0

    /** A strand wound up a cone, about 9 cm between neighbors. */
    private val tree: List<DoubleArray> =
        run {
            val rnd = Random(3)
            var a = 0.0
            List(n) { i ->
                val h = i / (n - 1.0)
                val r = (0.5 * (1 - h) + 0.05) * (0.85 + 0.15 * rnd.nextDouble())
                doubleArrayOf(r * cos(a), r * sin(a), 0.2 + 1.5 * h).also { a += 0.09 / (0.5 * (1 - h) + 0.05) }
            }
        }

    /** One walk over [fromDeg]..[toDeg]; [hidden] LEDs are never seen. Returns keyframes and gravity. */
    private fun take(
        fromDeg: Double,
        toDeg: Double,
        hidden: Set<Int>,
        seed: Int
    ): Pair<List<Triple<Long, IntArray, DoubleArray>>, Map<Long, DoubleArray>> {
        val rnd = Random(seed)
        val kfs = ArrayList<Triple<Long, IntArray, DoubleArray>>()
        val gravity = HashMap<Long, DoubleArray>()
        for (k in 0 until 80) {
            val ang = Math.toRadians(fromDeg + (toDeg - fromDeg) * k / 79)
            val eye = doubleArrayOf(2.3 * cos(ang), 2.3 * sin(ang), 1.1)
            val z = unit(doubleArrayOf(-eye[0], -eye[1], 0.9 - eye[2]))
            val x = unit(CsMath.cross(z, doubleArrayOf(0.0, 0.0, 1.0)))
            val y = CsMath.cross(z, x)
            val r = doubleArrayOf(x[0], x[1], x[2], y[0], y[1], y[2], z[0], z[1], z[2])
            val t = CsMath.mulVec3(r, eye).map { -it }
            val leds = ArrayList<Int>()
            val xn = ArrayList<Double>()
            for (i in 0 until n) {
                if (i in hidden || rnd.nextDouble() < 0.25) continue
                val c = CsMath.mulVec3(r, tree[i])
                leds.add(i)
                xn.add((c[0] + t[0]) / (c[2] + t[2]))
                xn.add((c[1] + t[1]) / (c[2] + t[2]))
            }
            kfs.add(Triple(k.toLong(), leds.toIntArray(), xn.toDoubleArray()))
            gravity[k.toLong()] = CsMath.mulVec3(r, doubleArrayOf(0.0, 0.0, 1.0))
        }
        return kfs to gravity
    }

    private fun unit(a: DoubleArray): DoubleArray {
        val l = CsMath.norm(a)
        return doubleArrayOf(a[0] / l, a[1] / l, a[2] / l)
    }

    @Test
    fun rescanPlacesLedsTheFirstScanMissed() {
        val hidden = (150 until 158).toSet()
        val (a, ga) = take(0.0, 110.0, hidden, seed = 1)
        val first = ScanKeyframes.firstTake(n, 90, a, ga, fx)
        val s1 = TreeSolve.solve(first)
        assertTrue(s1.result.ok)
        assertTrue(hidden.all { it in s1.keyframes.needViews }, "need views ${s1.keyframes.needViews}")
        assertTrue(hidden.none { it in s1.result.points })

        // Store and reload, as between the scan and the rescan.
        val f = File.createTempFile("tree", ".kfs")
        try {
            s1.keyframes.write(f)
            val loaded = ScanKeyframes.read(f)
            assertEquals(s1.keyframes.needViews, loaded.needViews)
            assertEquals(first.keyframes.size, loaded.keyframes.size)
            assertEquals(1, loaded.takes)
            val k = loaded.keyframes[7]
            assertArrayEquals(first.keyframes[7].leds, k.leds)
            assertArrayEquals(first.keyframes[7].xn, k.xn, 1e-6)
            assertArrayEquals(first.keyframes[7].gravityUpCam, k.gravityUpCam, 1e-6)

            val (b, gb) = take(60.0, 170.0, emptySet(), seed = 2)
            val both = loaded.plusTake(b, gb, fx)
            assertEquals(2, both.takes)
            assertEquals(ScanKeyframes.TAKE_ID_STRIDE + 5, both.keyframes[first.keyframes.size + 5].id)
            val s2 = TreeSolve.solve(both)
            assertTrue(hidden.all { it in s2.result.points }, "missing ${(0 until n).filter { it !in s2.result.points }}")
            assertTrue(s2.keyframes.needViews.size < s1.keyframes.needViews.size)
            val cloud = s2.cloud!!
            assertEquals(n, cloud.leds.count { it.status == LedStatus.MEASURED })
            // Gravity up and LED-spacing scale: the tree stands about 1.5 m tall.
            val zs = cloud.leds.map { it.z }
            assertTrue((zs.max() - zs.min()) in 1.3..1.8, "height ${zs.max() - zs.min()}")
        } finally {
            f.delete()
        }
    }

    @Test
    fun earlierTakesAreThinnedToTheBudget() {
        val (a, ga) = take(0.0, 110.0, emptySet(), seed = 1)
        var kfs = ScanKeyframes.firstTake(n, 90, a, ga, fx)
        repeat(3) { kfs = kfs.plusTake(a, ga, fx, maxKeyframes = 200) }
        assertEquals(4, kfs.takes)
        assertEquals(200, kfs.keyframes.size)
        // The newest take is kept whole; ids stay unique.
        assertEquals(80, kfs.keyframes.count { it.id / ScanKeyframes.TAKE_ID_STRIDE == 3L })
        assertEquals(kfs.keyframes.size, kfs.keyframes.map { it.id }.toSet().size)
    }

    @Test
    fun priorCapturedLedsCountAsCapturedFromTheStart() {
        val s = ColorScanSession(10, ColorScanSession.Config(priorCaptured = setOf(1, 2, 3)))
        assertEquals(ColorScanSession.CAPTURED, s.coverage(2))
        assertEquals(ColorScanSession.UNSEEN, s.coverage(4))
        assertArrayEquals(intArrayOf(7, 0, 3), s.coverageCounts())
    }
}
