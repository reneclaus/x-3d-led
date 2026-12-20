package com.reneclaus.x3dled.core.colorscan

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ColorScanTest {
    @Test
    fun nullVectorAndSvd() {
        // rows orthogonal to (1, 2, 3)
        val a = doubleArrayOf(2.0, -1.0, 0.0, 3.0, 0.0, -1.0, 0.0, 3.0, -2.0)
        val v = CsMath.nullVector(a, 3, 3)
        val n = sqrt(14.0)
        val sign = if (v[0] < 0) -1.0 else 1.0
        assertEquals(1 / n, sign * v[0], 1e-9)
        assertEquals(2 / n, sign * v[1], 1e-9)
        assertEquals(3 / n, sign * v[2], 1e-9)
        val r = CsMath.rodrigues(doubleArrayOf(0.3, -0.2, 0.9))
        val noisy = DoubleArray(9) { r[it] * 1.7 + if (it == 4) 0.01 else 0.0 }
        val back = CsMath.orthonormalize(noisy)
        for (k in 0 until 9) assertEquals(r[k], back[k], 0.01)
        assertEquals(1.0, CsMath.det3(back), 1e-9)
    }

    @Test
    fun colorModelClassifiesFittedMeans() {
        val m = ColorModel()
        assertEquals(1, m.classify(0.7f, 0.15f, 0.15f))
        assertEquals(2, m.classify(0.17f, 0.51f, 0.32f))
        assertEquals(3, m.classify(0.1f, 0.1f, 0.8f))
    }

    @Test
    fun trackerKeepsIdsThroughShiftAndDropouts() {
        val rnd = Random(0)
        val bx = FloatArray(60) { 50f + rnd.nextFloat() * 950f }
        val by = FloatArray(60) { 50f + rnd.nextFloat() * 950f }
        val tr = BlobTracker(maxGap = 3)
        val owner = HashMap<Int, MutableSet<Int>>()
        for (f in 0 until 40) {
            val keep = (0 until 60).filter { (it + f) % 7 != 0 }
            val xs = FloatArray(keep.size) { bx[keep[it]] + 3f * f }
            val ys = FloatArray(keep.size) { by[keep[it]] - 1.5f * f }
            val ids = tr.update(xs, ys, keep.size)
            if (f == 5) {
                assertEquals(3f, tr.lastShiftX, 0.01f)
                assertEquals(-1.5f, tr.lastShiftY, 0.01f)
            }
            keep.forEachIndexed { i, p -> owner.getOrPut(p) { HashSet() }.add(ids[i]) }
        }
        assertTrue(owner.values.all { it.size == 1 })
    }

    @Test
    fun decoderIdentifiesTracksAndCalibratesLatency() {
        val leds = 300
        val rnd = Random(2)
        val dec = ColorCodeDecoder(leds, ColorCodeDecoder.Config(rowSkewFraction = 0.0))
        val stepNs = 33_333_333L
        val latency = 23_000_000L
        // WLED shows each step 23 ms after its send with a few ms of jitter (HISTORY.md 6.22)
        val shownAt = ArrayList<Long>()
        val fps = 59.94
        val tracked = IntArray(40) { it * 7 } // LED of track i
        val sym = ArrayList<ByteArray>()
        val ids = HashMap<Int, MutableList<Int>>()
        val t0 = 1_000_000_000L
        var nextStep = 0L
        val logp = DoubleArray(3 * tracked.size)
        for (f in 0 until 600) {
            val ft = t0 + (f * 1e9 / fps).toLong()
            while (t0 - 50_000_000L + nextStep * stepNs <= ft) {
                val s = ByteArray(leds) { (1 + rnd.nextInt(3)).toByte() }
                sym.add(s)
                val send = t0 - 50_000_000L + nextStep * stepNs
                shownAt.add(send + latency + ((rnd.nextDouble() - 0.5) * 4e6).toLong())
                dec.onStepSent(nextStep, send, s)
                nextStep++
            }
            // symbol on show at mid-exposure (1 ms)
            val shown = shownAt.indexOfLast { it <= ft + 500_000L }
            for ((i, led) in tracked.withIndex()) {
                val s = sym[shown.coerceIn(0, sym.size - 1)][led].toInt()
                for (c in 0 until 3) logp[3 * i + c] = if (c + 1 == s) ln(0.96) else ln(0.02)
                if (rnd.nextDouble() < 0.02) for (c in 0 until 3) logp[3 * i + c] = ln(1.0 / 3)
            }
            val out = dec.onFrame(ft, 1_000_000L, 0L, tracked.size, FloatArray(tracked.size), IntArray(tracked.size) { it }, logp)
            for (id in out) ids.getOrPut(id.trackId) { ArrayList() }.add(id.led)
        }
        assertEquals(23.0, dec.latencyMs, 4.01)
        assertTrue(dec.latencyLocked || dec.windowsAccepted > 0)
        assertTrue(ids.size >= 35, "identified ${ids.size} tracks")
        for ((t, l) in ids) assertTrue(l.all { it == tracked[t] }, "track $t -> $l")
    }

    @Test
    fun decoderIdentifiesGolayCodedTracksInElevenSteps() = golayTracks(31_000_000L)

    @Test
    fun decoderFindsLatenciesUpToAboutATenthOfASecond() {
        // A slow controller or link: the wider candidate grid finds it (DECISIONS.md S5).
        golayTracks(87_000_000L)
        golayTracks(113_000_000L)
    }

    private fun golayTracks(latency: Long) {
        val leds = 600
        val rnd = Random(6)
        val pattern = ColorCodePattern(leds, 1L, ColorLevels())
        val dec = ColorCodeDecoder(leds, ColorCodeDecoder.Config.forCode(pattern.scheme).copy(rowSkewFraction = 0.0))
        val stepNs = 33_333_333L
        val out = ByteArray(3 * leds)
        val sym = ArrayList<ByteArray>()
        val shownAt = ArrayList<Long>()
        val tracked = IntArray(60) { it * 10 + 3 }
        val ids = HashMap<Int, MutableList<Int>>()
        val t0 = 1_000_000_000L
        var nextStep = 0L
        val logp = DoubleArray(3 * tracked.size)
        for (f in 0 until 900) {
            val ft = t0 + (f * 1e9 / 59.94).toLong()
            while (t0 - 50_000_000L + nextStep * stepNs <= ft) {
                pattern.renderCode(nextStep, out)
                sym.add(pattern.symbols.copyOf())
                val send = t0 - 50_000_000L + nextStep * stepNs
                shownAt.add(send + latency + ((rnd.nextDouble() - 0.5) * 4e6).toLong())
                dec.onStepSent(nextStep, send, sym.last())
                nextStep++
            }
            // Before the first step shows, the tree is dark: no blobs.
            val shown = shownAt.indexOfLast { it <= ft + 500_000L }
            if (shown < 0) continue
            for ((i, led) in tracked.withIndex()) {
                val s = sym[shown][led].toInt()
                for (c in 0 until 3) logp[3 * i + c] = if (c + 1 == s) ln(0.96) else ln(0.02)
                if (rnd.nextDouble() < 0.03) for (c in 0 until 3) logp[3 * i + c] = ln(1.0 / 3)
            }
            for (id in dec.onFrame(ft, 1_000_000L, 0L, tracked.size, FloatArray(tracked.size), IntArray(tracked.size) { it }, logp)) {
                ids.getOrPut(id.trackId) { ArrayList() }.add(id.led)
            }
        }
        assertEquals(latency / 1e6, dec.latencyMs, 4.01)
        assertTrue(ids.size >= 57, "identified ${ids.size} tracks")
        for ((t, l) in ids) assertTrue(l.all { it == tracked[t] }, "track $t -> $l")
    }

    @Test
    fun decoderSkipsSteadyLights() {
        // A sun glint holds one color; LED 9's code is red throughout, so without the steady
        // filter the glint would be taken for LED 9 (HISTORY.md 6.31).
        val leds = 300
        val rnd = Random(3)
        val dec = ColorCodeDecoder(leds, ColorCodeDecoder.Config(rowSkewFraction = 0.0))
        val stepNs = 33_333_333L
        val latency = 23_000_000L
        val t0 = 1_000_000_000L
        val tracked = IntArray(20) { 20 + it * 11 }
        val glint = tracked.size
        val sym = ArrayList<ByteArray>()
        val ids = HashMap<Int, MutableList<Int>>()
        var nextStep = 0L
        val logp = DoubleArray(3 * (tracked.size + 1))
        for (f in 0 until 600) {
            val ft = t0 + (f * 1e9 / 59.94).toLong()
            while (t0 - 50_000_000L + nextStep * stepNs <= ft) {
                val s = ByteArray(leds) { if (it == 9) 1 else (1 + rnd.nextInt(3)).toByte() }
                sym.add(s)
                dec.onStepSent(nextStep, t0 - 50_000_000L + nextStep * stepNs, s)
                nextStep++
            }
            val shown = ((ft - t0 + 50_000_000L - latency) / stepNs).toInt().coerceIn(0, sym.size - 1)
            for (i in 0..tracked.size) {
                val s = if (i == glint) 1 else sym[shown][tracked[i]].toInt()
                for (c in 0 until 3) logp[3 * i + c] = if (c + 1 == s) ln(0.96) else ln(0.02)
            }
            val n = tracked.size + 1
            val out = dec.onFrame(ft, 1_000_000L, 0L, n, FloatArray(n), IntArray(n) { it }, logp)
            for (id in out) ids.getOrPut(id.trackId) { ArrayList() }.add(id.led)
        }
        assertTrue(glint !in ids, "glint identified as ${ids[glint]}")
        assertTrue(dec.windowsSteady > 0)
        assertTrue(ids.size >= 18, "identified ${ids.size} tracks")
        for ((t, l) in ids) assertTrue(l.all { it == tracked[t] }, "track $t -> $l")
    }

    @Test
    fun gatedDecodeIdentifiesShortTracksAmongFewCandidates() {
        // Tracks seen for ~10 steps, too few for a 16-step window: gated against a few
        // candidates, the right LED is found; with the true LED left out of the list, or for a
        // track that is no LED, nothing is.
        val leds = 300
        val rnd = Random(4)
        val dec = ColorCodeDecoder(leds, ColorCodeDecoder.Config(rowSkewFraction = 0.0))
        val stepNs = 33_333_333L
        val latency = 23_000_000L
        val t0 = 1_000_000_000L
        val sym = ArrayList<ByteArray>()
        var nextStep = 0L
        // track id -> (LED or -1 for random colors, first and last frame)
        val tracks = mapOf(1 to Triple(50, 100, 120), 2 to Triple(60, 100, 120), 3 to Triple(-1, 100, 120), 4 to Triple(80, 100, 108))
        for (f in 0 until 200) {
            val ft = t0 + (f * 1e9 / 59.94).toLong()
            while (t0 - 50_000_000L + nextStep * stepNs <= ft) {
                val s = ByteArray(leds) { (1 + rnd.nextInt(3)).toByte() }
                sym.add(s)
                dec.onStepSent(nextStep, t0 - 50_000_000L + nextStep * stepNs, s)
                nextStep++
            }
            val shown = ((ft - t0 + 50_000_000L - latency) / stepNs).toInt().coerceIn(0, sym.size - 1)
            val on = tracks.filter { (_, v) -> f in v.second..v.third }
            val ids = on.keys.toIntArray()
            val logp = DoubleArray(3 * ids.size)
            for ((i, id) in ids.withIndex()) {
                val led = tracks[id]!!.first
                val s = if (led >= 0) sym[shown][led].toInt() else 1 + rnd.nextInt(3)
                for (c in 0 until 3) logp[3 * i + c] = if (c + 1 == s) ln(0.96) else ln(0.02)
            }
            val out = dec.onFrame(ft, 1_000_000L, 0L, ids.size, FloatArray(ids.size), ids, logp)
            assertTrue(out.isEmpty(), "too short for a window: $out")
        }
        assertEquals(50, dec.decodeGated(1, intArrayOf(49, 50, 51, 52))?.led)
        assertEquals(null, dec.decodeGated(2, intArrayOf(61, 62)), "true LED outside the list")
        assertEquals(null, dec.decodeGated(3, intArrayOf(10, 11, 12)), "not an LED")
        assertEquals(null, dec.decodeGated(4, intArrayOf(80, 81)), "too few steps")
        assertEquals(null, dec.decodeGated(1, intArrayOf(49, 50, 51, 52)), "no new steps since the last attempt")
    }

    @Test
    fun endedTracksTooShortToGateAreDroppedAndTheRestKeptForGating() {
        // Sunlight: every frame brings glints seen for a frame or two (new tracks each time). Once
        // ended they are dropped after maxTrackIdleNs, while an LED's ~10-step track stays
        // available for gated decoding for gateRetainNs.
        val leds = 300
        val rnd = Random(6)
        val config = ColorCodeDecoder.Config(rowSkewFraction = 0.0, latencyCandidatesMs = doubleArrayOf(23.0))
        val dec = ColorCodeDecoder(leds, config)
        val stepNs = 33_333_333L
        val latency = 23_000_000L
        val t0 = 1_000_000_000L
        val sym = ArrayList<ByteArray>()
        var nextStep = 0L
        var glintId = 1000
        val frameNs = 1e9 / 59.94
        val frames = 150 + ((config.maxTrackIdleNs + 1_000_000_000L) / frameNs).toInt()
        for (f in 0 until frames) {
            val ft = t0 + (f * frameNs).toLong()
            while (t0 - 50_000_000L + nextStep * stepNs <= ft) {
                val s = ByteArray(leds) { (1 + rnd.nextInt(3)).toByte() }
                sym.add(s)
                dec.onStepSent(nextStep, t0 - 50_000_000L + nextStep * stepNs, s)
                nextStep++
            }
            val shown = ((ft - t0 + 50_000_000L - latency) / stepNs).toInt().coerceIn(0, sym.size - 1)
            val ids = ArrayList<Int>()
            if (f in 100..120) ids.add(1)
            if (f < 150) {
                if (f % 2 == 0) glintId += 3
                for (g in 0 until 3) ids.add(glintId + g)
            }
            val logp = DoubleArray(3 * ids.size)
            for ((i, id) in ids.withIndex()) {
                val s = if (id == 1) sym[shown][50].toInt() else 1 + rnd.nextInt(3)
                for (c in 0 until 3) logp[3 * i + c] = if (c + 1 == s) ln(0.96) else ln(0.02)
            }
            dec.onFrame(ft, 1_000_000L, 0L, ids.size, FloatArray(ids.size), ids.toIntArray(), logp)
        }
        assertTrue(glintId > 1000 + 3 * 70, "glint tracks were made")
        assertEquals(1, dec.trackCount, "only the LED's track is kept")
        assertEquals(50, dec.decodeGated(1, intArrayOf(49, 50, 51, 52))?.led)
    }

    /**
     * [onlyIn]: LED -> keyframes that see it (default all). [fake]: LED -> (keyframes, offset):
     * in those keyframes the LED's observation is of a point displaced by the offset (a
     * reflection or glow spot showing the same code).
     */
    private fun syntheticScene(
        config: ColorScanSfm.Config = ColorScanSfm.Config(),
        onlyIn: Map<Int, IntRange> = emptyMap(),
        fake: Map<Int, Pair<IntRange, DoubleArray>> = emptyMap()
    ): Pair<Array<DoubleArray>, ColorScanSfm> {
        val rnd = Random(5)
        val n = 200
        // A strand wound up a cone (about 9 cm between neighbors), with some depth jitter.
        val pts = ArrayList<DoubleArray>()
        var a = 0.0
        for (i in 0 until n) {
            val h = i / (n - 1.0)
            val r = 0.5 * (1 - h) + 0.05
            val rj = r * (0.85 + 0.15 * rnd.nextDouble())
            pts.add(doubleArrayOf(rj * cos(a), rj * sin(a), 0.2 + 1.5 * h))
            a += 0.09 / r
        }
        val fx = 1400.0
        val sfm = ColorScanSfm(fx, config)
        val center = doubleArrayOf(0.0, 0.0, 0.9)
        for (k in 0 until 120) {
            val ang = Math.toRadians(150.0 * k / 120)
            val eye = doubleArrayOf(2.3 * cos(ang), 2.3 * sin(ang), 1.1)
            val (r, t) = lookAt(eye, center)
            val leds = ArrayList<Int>()
            val xn = ArrayList<Double>()
            for (i in 0 until n) {
                if (rnd.nextDouble() < 0.25) continue
                if (onlyIn[i]?.contains(k) == false) continue
                val f = fake[i]?.takeIf { k in it.first }?.second
                val p = if (f != null) DoubleArray(3) { pts[i][it] + f[it] } else pts[i]
                val y = CsMath.mulVec3(r, p)
                val z = y[2] + t[2]
                leds.add(i)
                xn.add((y[0] + t[0]) / z + rnd.nextGaussian(0.3 / fx))
                xn.add((y[1] + t[1]) / z + rnd.nextGaussian(0.3 / fx))
            }
            sfm.addKeyframe(k.toLong(), leds.toIntArray(), xn.toDoubleArray())
        }
        return pts.toTypedArray() to sfm
    }

    @Test
    fun sfmRecoversSyntheticTree() {
        val (pts, sfm) = syntheticScene()
        assertTrue(sfm.solve())
        assertTrue(sfm.points.size > 180, "points ${sfm.points.size} poses ${sfm.poses.size} missing ${(0 until 200).filter { it !in sfm.points }}")
        val ids = sfm.points.keys.toList()
        val err = alignedErrors(ids.map { sfm.points[it]!! }, ids.map { pts[it] })
        val med = err.sorted()[err.size / 2]
        assertTrue(med < 0.005, "median error $med m")
        val res = sfm.residualsPx().sorted()
        assertTrue(res[res.size / 2] < 0.6, "median residual ${res[res.size / 2]} px")
    }

    @Test
    fun liveMapWaitsForRealParallaxWhenTheScanStartsByPanning() {
        // The first 30 keyframes turn the camera in place (image motion, no depth), then the
        // walk around the tree starts. A map started from two panned views never grows.
        fun run(minAngleDeg: Double): Int {
            val rnd = Random(9)
            val n = 200
            val pts = Array(n) { i ->
                val h = i / (n - 1.0)
                val r = 0.5 * (1 - h) + 0.05
                val a = 9.0 * i / n * 2 * Math.PI
                doubleArrayOf(r * cos(a), r * sin(a), 0.2 + 1.5 * h)
            }
            val fx = 1400.0
            val sfm = ColorScanSfm(fx, ColorScanSfm.Config(initMinRayAngleDeg = minAngleDeg))
            val eye0 = doubleArrayOf(2.3, 0.0, 1.1)
            for (k in 0 until 130) {
                val (eye, target) = if (k < 30) {
                    val pan = Math.toRadians(-8.0 + 16.0 * k / 29)
                    eye0 to doubleArrayOf(2.3 - cos(pan), sin(pan), 0.9)
                } else {
                    val ang = Math.toRadians(120.0 * (k - 30) / 100)
                    doubleArrayOf(2.3 * cos(ang), 2.3 * sin(ang), 1.1) to doubleArrayOf(0.0, 0.0, 0.9)
                }
                val (r, t) = lookAt(eye, target)
                val leds = ArrayList<Int>()
                val xn = ArrayList<Double>()
                for (i in 0 until n) {
                    if (rnd.nextDouble() < 0.25) continue
                    val y = CsMath.mulVec3(r, pts[i])
                    val z = y[2] + t[2]
                    val u = (y[0] + t[0]) / z
                    val v = (y[1] + t[1]) / z
                    if (abs(u) > 0.6 || abs(v) > 0.6) continue
                    leds.add(i)
                    xn.add(u + rnd.nextGaussian(0.3 / fx))
                    xn.add(v + rnd.nextGaussian(0.3 / fx))
                }
                sfm.addKeyframe(k.toLong(), leds.toIntArray(), xn.toDoubleArray())
                sfm.update()
            }
            return sfm.poses.size
        }
        val registered = run(ColorScanSfm.Config().initMinRayAngleDeg)
        assertTrue(registered > 120, "registered $registered of 130")
        // the scene does trip the old rule (any pair with image motion)
        val anyPair = run(0.0)
        assertTrue(anyPair < 60, "without the ray angle check: registered $anyPair of 130")
    }

    @Test
    fun strandAssistPlacesNarrowViewAndAmbiguousLeds() {
        // LED 100: seen only from keyframes 40-43 (about 4 degrees of the walk). LED 120: in
        // keyframes 0-65 a reflection 25 cm outside the tree shows its code (more views than the
        // real LED gets there), so neither position has the usual majority.
        val narrow = 100
        val split = 120
        val cfg = { assist: Boolean -> ColorScanSfm.Config(strandAssist = assist) }
        val (pts, plain) = syntheticScene(cfg(false), onlyIn = mapOf(narrow to 40..43))
        assertTrue(plain.solve())
        val (_, assisted) = syntheticScene(cfg(true), onlyIn = mapOf(narrow to 40..43))
        assertTrue(assisted.solve())
        assertTrue(narrow in assisted.points && narrow in assisted.strandAssisted, "narrow LED placed with assist")
        val ids = assisted.points.keys.filter { it != narrow }
        fun errOf(sfm: ColorScanSfm, led: Int): Double {
            val (r, s, t) = similarity(ids.map { sfm.points[it]!! }, ids.map { pts[it] })
            val x = sfm.points[led]!!
            val y = CsMath.mulVec3(r, x)
            return sqrt((0 until 3).sumOf { k -> (s * y[k] + t[k] - pts[led][k]).let { it * it } })
        }
        val eAssist = errOf(assisted, narrow)
        assertTrue(eAssist < 0.02, "assisted narrow-view error $eAssist m")
        if (narrow in plain.points) assertTrue(eAssist <= errOf(plain, narrow) + 1e-3, "assist must not be worse")

        // Reflection: radially outward from the tree axis by 25 cm.
        val p = pts[split]
        val rad = sqrt(p[0] * p[0] + p[1] * p[1])
        val off = doubleArrayOf(0.25 * p[0] / rad, 0.25 * p[1] / rad, 0.0)
        val (_, refl) = syntheticScene(cfg(true), fake = mapOf(split to (0..65 to off)))
        assertTrue(refl.solve())
        assertTrue(split in refl.points, "split LED placed")
        val idsR = refl.points.keys.filter { it != split }
        val (r, s, t) = similarity(idsR.map { refl.points[it]!! }, idsR.map { pts[it] })
        val y = CsMath.mulVec3(r, refl.points[split]!!)
        val e = sqrt((0 until 3).sumOf { k -> (s * y[k] + t[k] - p[k]).let { it * it } })
        assertTrue(e < 0.02, "split LED took the real position: error $e m")
    }

    @Test
    fun fillGapsInterpolatesInsideAndExtrapolatesAtTheEnds() {
        val m = HashMap<Int, com.reneclaus.x3dled.core.model.LedPoint>()
        for (i in listOf(2, 3, 4, 6, 7, 8)) {
            m[i] = com.reneclaus.x3dled.core.model.LedPoint(i, 0.1 * i, 0.0, 0.0, status = com.reneclaus.x3dled.core.model.LedStatus.MEASURED)
        }
        val pts = ColorScanTreeFrame.fillGaps(30, m)
        assertEquals(30, pts.size)
        assertEquals(com.reneclaus.x3dled.core.model.LedStatus.INTERPOLATED, pts[5].status)
        assertEquals(0.5, pts[5].x, 1e-9)
        assertEquals(0.0, pts[0].x, 1e-9)
        assertEquals(2.4, pts[24].x, 1e-9)
        assertEquals(com.reneclaus.x3dled.core.model.LedStatus.UNSEEN, pts[25].status)
    }

    @Test
    fun worldFromCameraMatchesGravity() {
        val q = doubleArrayOf(0.3, -0.5, 0.2)
        val w = sqrt(1 - q.sumOf { it * it })
        val rv = floatArrayOf(q[0].toFloat(), q[1].toFloat(), q[2].toFloat(), w.toFloat())
        for (so in intArrayOf(90, 270)) {
            val m = ColorScanTreeFrame.worldFromCamera(rv, so)
            val up = ColorScanTreeFrame.gravityUpCamera(rv, so)
            // world z (up) expressed in camera coordinates is the third row of world <- camera
            for (k in 0 until 3) assertEquals(up[k], m[6 + k], 1e-5, "orientation $so component $k")
            assertEquals(1.0, CsMath.det3(m), 1e-5)
        }
    }

    @Test
    fun treeFrameRecoversUpAndScale() {
        val (pts, sfm2) = syntheticScene()
        assertTrue(sfm2.solve())
        val solved = ColorScanSolve.Result(
            true, sfm2.keyframeCount, sfm2.poses.size, HashMap(sfm2.points), HashMap(sfm2.poses), sfm2.ledStats(),
            0.0, 0.0, 0.0
        )
        val d = (0 until pts.size - 1).map { i ->
            sqrt((0 until 3).sumOf { k -> (pts[i + 1][k] - pts[i][k]).let { it * it } })
        }.sorted()
        // Synthetic cameras: image y points down, so the phone's up is -y.
        val al = ColorScanTreeFrame.align(solved, doubleArrayOf(0.0, -1.0, 0.0), d[d.size / 2])
        assertEquals("path-plane", al.upMethod)
        val ids = solved.points.keys.toList()
        val moved = ids.map { al.apply(solved.points[it]!!) }
        val (r, scale) = umeyama(moved, ids.map { pts[it] })
        // r maps tree frame to truth: it must keep z vertical (only a turn about z remains).
        assertTrue(r[8] > cos(Math.toRadians(2.0)), "z tilt acos(${r[8]})")
        assertTrue(abs(scale - 1.0) < 0.15, "scale $scale")
        val cloud = ColorScanTreeFrame.toLedCloud(solved, al, pts.size, "t")
        assertEquals(pts.size, cloud.ledCount)
        assertTrue(cloud.measuredCount > 150, "measured ${cloud.measuredCount}")
    }

    /** Similarity (r row-major, s, t) taking [a] onto [b] in least squares. */
    private fun similarity(a: List<DoubleArray>, b: List<DoubleArray>): Triple<DoubleArray, Double, DoubleArray> {
        val (r, s) = umeyama(a, b)
        val ma = DoubleArray(3) { k -> a.sumOf { it[k] } / a.size }
        val mb = DoubleArray(3) { k -> b.sumOf { it[k] } / b.size }
        val rm = CsMath.mulVec3(r, ma)
        return Triple(r, s, DoubleArray(3) { mb[it] - s * rm[it] })
    }

    private fun Random.nextGaussian(sigma: Double): Double {
        val u = nextDouble().coerceAtLeast(1e-12)
        val v = nextDouble()
        return sigma * sqrt(-2 * ln(u)) * cos(6.283185307 * v)
    }

    private fun lookAt(eye: DoubleArray, target: DoubleArray): Pair<DoubleArray, DoubleArray> {
        val z = norm(doubleArrayOf(target[0] - eye[0], target[1] - eye[1], target[2] - eye[2]))
        val x = norm(CsMath.cross(z, doubleArrayOf(0.0, 0.0, 1.0)))
        val y = CsMath.cross(z, x)
        val r = doubleArrayOf(x[0], x[1], x[2], y[0], y[1], y[2], z[0], z[1], z[2])
        val re = CsMath.mulVec3(r, eye)
        return r to doubleArrayOf(-re[0], -re[1], -re[2])
    }

    private fun norm(a: DoubleArray): DoubleArray {
        val n = CsMath.norm(a)
        return doubleArrayOf(a[0] / n, a[1] / n, a[2] / n)
    }

    /** Umeyama similarity from a to b: (rotation row-major, scale). */
    private fun umeyama(a: List<DoubleArray>, b: List<DoubleArray>): Pair<DoubleArray, Double> {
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
        return CsMath.mul3(CsMath.mul3(u, dm), CsMath.transpose3(v)) to (s[0] + s[1] + d * s[2]) / va
    }

    /** Umeyama similarity from a to b; returns per-point residuals in b's units. */
    private fun alignedErrors(a: List<DoubleArray>, b: List<DoubleArray>): List<Double> {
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
            sqrt((0 until 3).sumOf { k -> (scale * p[k] + t[k] - b[i][k]).let { it * it } })
        }.also { require(abs(scale) > 0) }
    }

    @Test
    fun blobLayoutUsesHaloColorAndFallsBackWhenSaturated() {
        val fields = TakeIo.BLOB_FIELDS
        val layout = ColorScanSession.BlobLayout(fields)
        assertTrue(layout.hasHalo)
        val data = FloatArray(2 * layout.stride)
        fun set(blob: Int, name: String, v: Float) { data[blob * layout.stride + fields.indexOf(name)] = v }
        for (b in 0..1) {
            set(b, "u", 100f + b)
            set(b, "v", 50f)
            set(b, "r", 200f)
            set(b, "g", 10f)
            set(b, "b", 20f)
        }
        set(0, "hr", 5f)
        set(0, "hg", 6f)
        set(0, "hb", 7f) // blob 1 has no unsaturated halo pixels
        val f = layout.toFrame(1L, 2L, 3L, data, 2, ColorScanSession.Intrinsics(1.0, 1.0, 0.0, 0.0))
        assertEquals(5f, f.r[0])
        assertEquals(7f, f.b[0])
        assertEquals(200f, f.r[1])
        assertEquals(101f, f.u[1])
    }

    @Test
    fun intrinsicsFromActiveArrayCropsAndReordersDistortion() {
        val k = ColorScanSession.Intrinsics.fromActiveArray(
            3700.0, 3700.0, 2312.0, 1736.0, 4624.0, 3472.0, 1920, 1080,
            doubleArrayOf(0.1, 0.2, 0.3, 0.4, 0.5)
        )
        val s = 1920.0 / 4624.0
        assertEquals(3700.0 * s, k.fx, 1e-9)
        assertEquals(960.0, k.cx, 1e-9)
        assertEquals(540.0, k.cy, 1e-6)
        assertEquals(listOf(0.1, 0.2, 0.4, 0.5, 0.3), k.dist.toList())
    }

    @Test
    fun coverageHintsInterpolateBetweenStrandNeighbors() {
        val session = ColorScanSession(20)
        // Identified in this frame: LEDs 4 and 6 (5 missing), and 10, 11 (12 extrapolated).
        val u = floatArrayOf(100f, 140f, 300f, 320f)
        val v = floatArrayOf(50f, 50f, 200f, 200f)
        val one = FloatArray(4) { 1f }
        val f = ColorScanSession.Frame(0L, 0L, 0L, 4, u, v, one, one, one, ColorScanSession.Intrinsics(1.0, 1.0, 0.0, 0.0))
        val h = session.coverageHints(f, intArrayOf(4, 6, 10, 11))
        val byPos = (0 until h.size / 3).map { Triple(h[3 * it], h[3 * it + 1], h[3 * it + 2]) }
        assertTrue(byPos.any { abs(it.first - 120f) < 1e-3 && abs(it.second - 50f) < 1e-3 }, "LED 5 hint: $byPos")
        assertTrue(byPos.any { abs(it.first - 340f) < 1e-3 && abs(it.second - 200f) < 1e-3 }, "LED 12 hint: $byPos")
        assertTrue(byPos.none { abs(it.first - 100f) < 1e-3 && abs(it.second - 50f) < 1e-3 }, "no hint on a visible LED")
    }

    @Test
    fun aBreakInTheFramesEndsEveryTrack() {
        // A paused scan: the same blobs a frame later keep their tracks, two seconds later not.
        val session = ColorScanSession(20)
        val k = ColorScanSession.Intrinsics(1000.0, 1000.0, 500.0, 500.0)
        fun frame(t: Long): ColorScanSession.Frame {
            val n = 12
            return ColorScanSession.Frame(
                t, 1_000_000L, 0L, n,
                FloatArray(n) { 100f + 50f * it }, FloatArray(n) { 200f + 30f * (it % 3) },
                FloatArray(n) { 1f }, FloatArray(n) { 0.2f }, FloatArray(n) { 0.2f }, k
            )
        }
        val a = session.onFrame(frame(0L)).trackIds
        val b = session.onFrame(frame(16_666_667L)).trackIds
        val c = session.onFrame(frame(2_016_666_667L)).trackIds
        assertTrue(a.contentEquals(b), "same tracks a frame later")
        assertTrue(c.none { it in a }, "new tracks after the break: ${c.toList()} vs ${a.toList()}")
    }
}
