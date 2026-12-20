package com.reneclaus.x3dled.core.colorscan

import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class LiveMapperTest {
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

    /** LED [FALSE_LED] is consistently seen at the wrong place (a mislabeled track). */
    private val falsePoint = doubleArrayOf(tree[FALSE_LED][0] + 0.3, tree[FALSE_LED][1] - 0.2, tree[FALSE_LED][2] + 0.25)

    /**
     * A walk round the tree, 0.5 px noise, 25% of LEDs missing per view. With [darkAfter], from
     * that keyframe on only every 4th LED (anchors) and LEDs in [stillLit] are seen, as when
     * localized LEDs go dark.
     */
    private fun keyframes(
        count: Int = 150,
        darkAfter: Int = Int.MAX_VALUE,
        stillLit: Set<Int> = emptySet(),
        falseLed: Boolean = true,
        seed: Int = 5,
        /** Share of the anchors seen per view once dark (a real walk saw 13-50 LEDs per view). */
        darkSeen: Double = 1.0,
        /** Share of observations labeled with the wrong LED (false identifications). */
        mislabeled: Double = 0.0,
        /** Gives each keyframe an IMU orientation whose heading is this far (radians) from the truth's. */
        imuYaw: Double? = null
    ): List<LiveMapper.Keyframe> {
        val rnd = Random(seed)
        return List(count) { k ->
            val ang = Math.toRadians(300.0 * k / (count - 1))
            val eye = doubleArrayOf(2.3 * cos(ang), 2.3 * sin(ang), 1.1 + 0.3 * sin(3 * ang))
            val z = unit(doubleArrayOf(-eye[0], -eye[1], 0.9 - eye[2]))
            val x = unit(CsMath.cross(z, doubleArrayOf(0.0, 0.0, 1.0)))
            val y = CsMath.cross(z, x)
            val r = doubleArrayOf(x[0], x[1], x[2], y[0], y[1], y[2], z[0], z[1], z[2])
            val t = CsMath.mulVec3(r, eye).map { -it }
            val leds = ArrayList<Int>()
            val xn = ArrayList<Double>()
            for (i in 0 until n) {
                if (rnd.nextDouble() < 0.25) continue
                if (k >= darkAfter && i !in stillLit && (i % 4 != 0 || rnd.nextDouble() > darkSeen)) continue
                val src = if (rnd.nextDouble() < mislabeled) tree[rnd.nextInt(n)] else tree[i]
                val c = CsMath.mulVec3(r, if (falseLed && i == FALSE_LED) falsePoint else src)
                leds.add(i)
                xn.add((c[0] + t[0]) / (c[2] + t[2]) + rnd.nextDouble(-0.5, 0.5) / fx)
                xn.add((c[1] + t[1]) / (c[2] + t[2]) + rnd.nextDouble(-0.5, 0.5) / fx)
            }
            val imu = imuYaw?.let { yaw ->
                val rz = doubleArrayOf(cos(yaw), -sin(yaw), 0.0, sin(yaw), cos(yaw), 0.0, 0.0, 0.0, 1.0)
                CsMath.mul3(rz, CsMath.transpose3(r))
            }
            LiveMapper.Keyframe(k.toLong(), k * 100_000_000L, leds.toIntArray(), xn.toDoubleArray(), worldFromCamera = imu)
        }
    }

    @Test
    fun guideTurnsTheMapUprightAndFollowsTheCameraHeading() {
        val m = LiveMapper(n, fx, LiveMapper.Config(anchorStride = 0))
        val kfs = keyframes(count = 120, falseLed = false, imuYaw = 1.0)
        for (kf in kfs) {
            m.addKeyframe(kf)
            m.update(kf.timeNs)
        }
        val g = m.guide()!!
        // Upright and in meters: heights above the first LED in proportion to the truth's
        // (the scale is the default LED spacing, 11% more than this tree's).
        val placed = (0 until n).filter { g.measured[it] }
        assertTrue(placed.size >= 0.9 * n, "placed ${placed.size}")
        val ratio = placed.filter { tree[it][2] - tree[placed[0]][2] > 0.3 }
            .map { (g.z(it) - g.z(placed[0])) / (tree[it][2] - tree[placed[0]][2]) }.sorted()
        assertTrue(ratio[9 * ratio.size / 10] / ratio[ratio.size / 10] < 1.02, "height ratios ${ratio.first()}..${ratio.last()}")
        val scale = ratio[ratio.size / 2]
        assertTrue(scale in 0.9..1.2, "scale $scale")
        assertTrue(g.height in 1.3f..1.8f, "height ${g.height}")
        assertTrue(g.radius in 0.3f..0.7f, "radius ${g.radius}")
        // The last camera's view: each LED's offset to the viewer's right matches the truth's
        // (not mirrored, not turned), from the IMU heading alone.
        val kf = kfs.last()
        val az = g.viewAzimuth(kf.worldFromCamera)
        assertFalse(az.isNaN())
        val w = kf.worldFromCamera!!
        val f = CsMath.mulVec3(CsMath.transpose3(doubleArrayOf(cos(1.0), -sin(1.0), 0.0, sin(1.0), cos(1.0), 0.0, 0.0, 0.0, 1.0)), doubleArrayOf(w[2], w[5], w[8]))
        val fl = kotlin.math.hypot(f[0], f[1])
        fun rightTrue(i: Int) = (tree[i][0] * f[1] - tree[i][1] * f[0]) / fl
        fun rightGuide(i: Int) = (g.x(i) * sin(az) - g.y(i) * cos(az))
        val a = placed.first()
        val err = placed.map { kotlin.math.abs((rightGuide(it) - rightGuide(a)) - scale * (rightTrue(it) - rightTrue(a))) }.sorted()
        assertTrue(err[err.size / 2] < 0.02, "median right offset error ${err[err.size / 2]}")
    }

    @Test
    fun noGuideWithoutAnUpDirection() {
        val m = LiveMapper(n, fx, LiveMapper.Config(anchorStride = 0))
        for (kf in keyframes(count = 60, falseLed = false)) {
            m.addKeyframe(kf)
            m.update(kf.timeNs)
        }
        assertEquals(null, m.guide(), "no IMU and no tree map: up is unknown")
    }

    private fun unit(a: DoubleArray): DoubleArray {
        val l = CsMath.norm(a)
        return doubleArrayOf(a[0] / l, a[1] / l, a[2] / l)
    }

    @Test
    fun localizesLedsAsTheWalkGoesAndKeepsAnchorsLit() {
        val m = LiveMapper(n, fx, LiveMapper.Config(anchorStride = 4))
        val kfs = keyframes()
        var halfway = 0
        for ((k, kf) in kfs.withIndex()) {
            m.addKeyframe(kf)
            m.update(kf.timeNs)
            if (k == kfs.size / 2) halfway = m.localizedCount
        }
        assertTrue(m.registeredCount >= 140, "registered ${m.registeredCount}")
        assertTrue(halfway > 50, "localized by halfway: $halfway")
        assertTrue(m.localizedCount >= 180, "localized ${m.localizedCount}")
        assertFalse(m.localized[FALSE_LED], "a mislabeled LED far from its strand neighbors is not localized")
        // Localized positions are accurate: in meters (live scale) after a similarity fit to truth.
        val ids = (0 until n).filter { m.localized[it] }
        val errs = CsTestMath.alignedErrors(ids.map { m.point(it)!! }, ids.map { tree[it] })
        assertTrue(errs.sorted()[errs.size / 2] < 0.005, "median ${errs.sorted()[errs.size / 2]}")
        assertTrue(errs.max() < 0.03, "max ${errs.max()}")
        // Anchors stay lit; everything else localized goes dark.
        val mask = m.offMask()
        for (i in 0 until n) assertEquals(m.localized[i] && i % 4 != 0, mask[i], "LED $i")
        assertTrue(m.offSinceNs[4] == Long.MAX_VALUE)
        val states = m.driveStates()
        for (i in 0 until n) assertEquals(if (mask[i]) ColorCodePattern.OFF else ColorCodePattern.FULL, states[i], "LED $i")
    }

    @Test
    fun theLiveMapDecidesTheSameWhateverLedSpacingItIsGiven() {
        // Its thresholds are in LED spacings: the spacing (wrong by 5x here, as for a 1.7 cm strip
        // taken for the default string) only changes the meters the guide is shown in.
        // LED 101 only shows up as unidentified blobs, which the gate lists candidates for.
        val hidden = 101
        val kfs = keyframes(falseLed = false, imuYaw = 0.0).map { kf ->
            val i = kf.leds.indexOf(hidden)
            if (i < 0) return@map kf
            val keep = kf.leds.indices.filter { it != i }
            LiveMapper.Keyframe(
                kf.id, kf.timeNs, IntArray(keep.size) { kf.leds[keep[it]] }, DoubleArray(2 * keep.size) { kf.xn[2 * keep[it / 2] + it % 2] },
                intArrayOf(TRACK_BASE + kf.id.toInt() / 3), doubleArrayOf(kf.xn[2 * i], kf.xn[2 * i + 1]), kf.worldFromCamera
            )
        }
        fun run(spacingM: Double): Triple<List<Int>, List<List<Int>>, Float> {
            val m = LiveMapper(n, fx, LiveMapper.Config(anchorStride = 4, neighborSpacingM = spacingM))
            val lists = ArrayList<List<Int>>()
            for (kf in kfs) {
                m.addKeyframe(kf)
                m.update(kf.timeNs)
                val reqs = m.gateRequests()
                lists.addAll(reqs.map { it.candidates.toList() })
                m.addGateResults(reqs.filter { hidden in it.candidates }.map { LiveMapper.GateResult(it.keyframeId, hidden, it.x, it.y) })
            }
            return Triple((0 until n).filter { m.localized[it] }, lists, m.guide()!!.height)
        }
        val right = run(0.09)
        val wrong = run(0.45)
        assertTrue(right.first.size >= 180, "localized ${right.first.size}")
        assertTrue(hidden in right.first)
        assertTrue(right.second.size >= 10, "gate requests ${right.second.size}")
        assertEquals(right.first, wrong.first)
        assertEquals(right.second, wrong.second)
        assertEquals(5.0, (wrong.third / right.third).toDouble(), 1e-3)
    }

    @Test
    fun gateListsTheFewLedsThatCanBeAtAnUnidentifiedBlob() {
        // LED 101 is never identified by its code: it only shows up as unidentified blobs (short
        // tracks). Once the map has its strand neighbors, its blobs get short candidate lists
        // containing it, and the gated observations localize it.
        val hidden = 101
        val kfs = keyframes(falseLed = false).map { kf ->
            val i = kf.leds.indexOf(hidden)
            if (i < 0) return@map kf
            val keep = kf.leds.indices.filter { it != i }
            LiveMapper.Keyframe(
                kf.id, kf.timeNs, IntArray(keep.size) { kf.leds[keep[it]] }, DoubleArray(2 * keep.size) { kf.xn[2 * keep[it / 2] + it % 2] },
                intArrayOf(TRACK_BASE + kf.id.toInt() / 3), doubleArrayOf(kf.xn[2 * i], kf.xn[2 * i + 1])
            )
        }
        val m = LiveMapper(n, fx, LiveMapper.Config(anchorStride = 4))
        var requests = 0
        var withHidden = 0
        var maxCandidates = 0
        for (kf in kfs) {
            m.addKeyframe(kf)
            m.update(kf.timeNs)
            // once localized the LED is dark on the tree; here its blobs keep coming and get
            // lists of the anchors near where it projects
            val open = !m.localized[hidden]
            val reqs = m.gateRequests()
            for (q in reqs) {
                maxCandidates = maxOf(maxCandidates, q.candidates.size)
                if (!open) continue
                assertEquals(TRACK_BASE + q.keyframeId.toInt() / 3, q.trackId)
                requests++
                if (hidden in q.candidates) withHidden++
            }
            // as the session would answer: the track decodes as the hidden LED
            m.addGateResults(reqs.filter { hidden in it.candidates }.map { LiveMapper.GateResult(it.keyframeId, hidden, it.x, it.y) })
        }
        assertTrue(requests >= 10, "requests $requests")
        assertTrue(withHidden >= 0.95 * requests, "$withHidden of $requests lists hold the LED")
        assertTrue(maxCandidates <= 6)
        assertTrue(m.localized[hidden], "LED $hidden localized from gated observations")
        val p = m.point(hidden)!!
        val ids = (0 until n).filter { m.localized[it] && it != hidden }
        val errs = CsTestMath.alignedErrors(ids.map { m.point(it)!! } + listOf(p), ids.map { tree[it] } + listOf(tree[hidden]))
        assertTrue(errs.last() < 0.02, "hidden LED error ${errs.last()}")
    }

    @Test
    fun finalSolveSeededFromTheLiveMapMatchesAFullSolve() {
        val m = LiveMapper(n, fx)
        val kfs = keyframes()
        for (kf in kfs) {
            m.addKeyframe(kf)
            m.update(kf.timeNs)
        }
        val input = kfs.map { Triple(it.id, it.leds, it.xn) }
        val seeded = ColorScanSolve.solve(input, fx, seed = ColorScanSolve.Seed(m.poses(), m.points()))
        val full = ColorScanSolve.solve(input, fx)
        assertTrue(seeded.ok)
        val ids = (0 until n).filter { it in seeded.points && it in full.points && it != FALSE_LED }
        assertTrue(ids.size >= 195, "placed ${ids.size}")
        val errs = CsTestMath.alignedErrors(ids.map { seeded.points[it]!! }, ids.map { tree[it] })
        assertTrue(errs.max() < 0.02, "seeded max ${errs.max()}")
    }

    @Test
    fun finalSolveDropsLedsOutOfWireReachOfTheirNeighbors() {
        val input = keyframes().map { Triple(it.id, it.leds, it.xn) }
        val r = ColorScanSolve.solve(input, fx)
        assertFalse(FALSE_LED in r.points, "the mislabeled LED is not placed")
        assertTrue(FALSE_LED in r.strandOutliers)
        assertTrue(r.points.size >= 195, "placed ${r.points.size}")
    }

    @Test
    fun batchSolveHoldsWhenMostLedsGoDark() {
        // 400 keyframes (more than one bundle adjustment frees), all but some anchors dark after
        // 60, a few false labels. A subset adjustment that ignored the fixed keyframes' views
        // diverged on the real 2026-12-10 13:22 scan (HISTORY.md 6.30); this synthetic walk is
        // better conditioned and does not reproduce that, but guards the scenario.
        val kfs = keyframes(count = 400, darkAfter = 60, falseLed = false, darkSeen = 0.3, mislabeled = 0.02)
        val r = ColorScanSolve.solve(kfs.map { Triple(it.id, it.leds, it.xn) }, fx)
        assertTrue(r.ok)
        assertTrue(r.points.size >= 195, "placed ${r.points.size}")
        assertTrue(r.residualP50Px < 1.0, "residual ${r.residualP50Px}")
        val ids = r.points.keys.toList()
        val errs = CsTestMath.alignedErrors(ids.map { r.points[it]!! }, ids.map { tree[it] })
        assertTrue(errs.max() < 0.03, "max ${errs.max()}")
    }

    @Test
    fun rescanLiveMapStartsFromTheTreesMap() {
        // The tree's map (a similarity of the truth, as a stored tree frame would be) without
        // LEDs 60..69, which this walk should localize; the rest are dark except anchors.
        val need = (60 until 70).toSet()
        fun mapFrame(i: Int) = doubleArrayOf(0.5 * tree[i][1] + 1.0, -0.5 * tree[i][0], 0.5 * tree[i][2] - 0.3)
        val known = (0 until n).filter { it !in need }.associateWith { mapFrame(it) }
        val m = LiveMapper(n, fx, LiveMapper.Config(anchorStride = 4), prior = known.keys, priorPoints = known)
        assertEquals(n - need.size, m.localizedCount)
        val kfs = keyframes(count = 60, darkAfter = 0, stillLit = need, falseLed = false, seed = 9)
        m.addKeyframe(kfs[0])
        m.update(kfs[0].timeNs)
        assertEquals(1, m.registeredCount, "registered against the known points from the first keyframe")
        for (kf in kfs.drop(1)) {
            m.addKeyframe(kf)
            m.update(kf.timeNs)
        }
        assertTrue(m.registeredCount >= 55, "registered ${m.registeredCount}")
        assertTrue(need.count { m.localized[it] } >= 8, "localized ${need.filter { m.localized[it] }}")
        val ids = need.filter { m.localized[it] }
        // Placed in the tree map's own frame (no alignment): within 1 cm (0.5 map units per meter).
        val errs = ids.map { i -> CsMath.norm(DoubleArray(3) { m.point(i)!![it] - mapFrame(i)[it] }) / 0.5 }
        assertTrue(errs.max() < 0.01, "max ${errs.max()} m")
        // Points the walk did not see stay in the seed for the final solve.
        assertTrue(m.points().size >= n - need.size)
    }

    @Test
    fun resultWithoutResidualsStillWritesValidJson() {
        val r = ColorScanSolve.Result(
            ok = true, keyframes = 3, registered = 3, points = emptyMap(), poses = emptyMap(), ledStats = emptyMap(),
            residualP50Px = Double.NaN, residualP90Px = Double.NaN, seconds = 1.0
        )
        val text = kotlinx.serialization.json.Json.encodeToString(kotlinx.serialization.json.JsonObject.serializer(), r.toJson())
        assertTrue("\"residualP50Px\":null" in text, text)
    }

    @Test
    fun priorLedsAreDarkFromTheStartExceptAnchors() {
        val m = LiveMapper(12, fx, LiveMapper.Config(anchorStride = 3), prior = setOf(0, 1, 2, 7))
        assertEquals(4, m.localizedCount)
        assertEquals(listOf(1, 2, 7), (0 until 12).filter { m.ledOff(it) })
    }

    private companion object {
        const val FALSE_LED = 101
        const val TRACK_BASE = 9000
    }
}

/** Similarity alignment (Umeyama) of estimated points to the truth; per-point errors. */
internal object CsTestMath {
    fun alignedErrors(a: List<DoubleArray>, b: List<DoubleArray>): List<Double> {
        val n = a.size
        val ma = DoubleArray(3)
        val mb = DoubleArray(3)
        for (i in 0 until n) for (k in 0 until 3) {
            ma[k] += a[i][k] / n
            mb[k] += b[i][k] / n
        }
        val cov = DoubleArray(9)
        var va = 0.0
        for (i in 0 until n) {
            for (r in 0 until 3) for (c in 0 until 3) cov[r * 3 + c] += (b[i][r] - mb[r]) * (a[i][c] - ma[c]) / n
            for (k in 0 until 3) va += (a[i][k] - ma[k]) * (a[i][k] - ma[k]) / n
        }
        val (u, s, v) = CsMath.svd3(cov)
        val d = if (CsMath.det3(CsMath.mul3(u, CsMath.transpose3(v))) < 0) -1.0 else 1.0
        val dm = doubleArrayOf(1.0, 0.0, 0.0, 0.0, 1.0, 0.0, 0.0, 0.0, d)
        val r = CsMath.mul3(CsMath.mul3(u, dm), CsMath.transpose3(v))
        val scale = (s[0] + s[1] + d * s[2]) / va
        val ra = CsMath.mulVec3(r, ma)
        val t = DoubleArray(3) { mb[it] - scale * ra[it] }
        return (0 until n).map { i ->
            val p = CsMath.mulVec3(r, a[i])
            kotlin.math.sqrt((0 until 3).sumOf { k -> (scale * p[k] + t[k] - b[i][k]).let { it * it } })
        }
    }
}
