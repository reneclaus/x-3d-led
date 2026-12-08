package com.x3dled.core.scan

import com.x3dled.core.model.CameraIntrinsics
import com.x3dled.core.model.CameraPose
import com.x3dled.core.model.CodecConfig
import com.x3dled.core.model.GrayscaleFrame
import com.x3dled.core.model.RgbBuffer
import com.x3dled.core.model.ScanFrameMeta
import com.x3dled.core.model.ScanPhase
import com.x3dled.core.model.ScanSession
import com.x3dled.core.model.Vec3
import com.x3dled.core.model.WledEvent
import java.io.File
import java.util.IdentityHashMap
import javax.imageio.ImageIO
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.sin
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Proves the optimized [ShortWindowTracker] (spatial blob grid, allocation-free epipolar pairing,
 * memoized blob samples, exact squared-radius tests, parallel cycles) is bit-identical to the frozen
 * [ReferenceShortWindowTracker] under [DecoderTuning.LEGACY].
 *
 * Set `X3DLED_SIM_SESSIONS=<dir>` (a directory of `<profile>/session/session.json` produced by
 * `sim/camera_sim.py`) to additionally compare on full simulator sessions and print decode timings.
 */
class ShortWindowTrackerParityTest {
    @Test
    fun `optimized tracker matches reference on synthetic static-group scan`() {
        val scene = SyntheticScene(seed = 11, dynamicCycles = false)
        for (fast in listOf(false, true)) {
            assertParity(scene.session, scene::load, fastLiveMode = fast, label = "static fast=$fast")
        }
    }

    @Test
    fun `optimized tracker matches reference on synthetic dynamic-packing scan`() {
        val scene = SyntheticScene(seed = 23, dynamicCycles = true)
        for (fast in listOf(false, true)) {
            assertParity(scene.session, scene::load, fastLiveMode = fast, label = "dynamic fast=$fast")
        }
    }

    @Test
    fun `default claim resolution makes blobs exclusive and keeps live mode on legacy path`() {
        val scene = SyntheticScene(seed = 23, dynamicCycles = true)
        val legacyLive =
            ShortWindowTracker.extractWithCache(
                scene.session, 0.0, scene::load, 2.0,
                fastLiveMode = true, tuning = DecoderTuning.LEGACY, parallelism = 1
            )
        val defaultLive =
            ShortWindowTracker.extractWithCache(
                scene.session, 0.0, scene::load, 2.0,
                fastLiveMode = true, tuning = DecoderTuning.DEFAULT, parallelism = 1
            )
        assertSameObservations(legacyLive.observations, defaultLive.observations, "live DEFAULT")

        val full =
            ShortWindowTracker.extractWithCache(
                scene.session, 0.0, scene::load, 2.0,
                tuning = DecoderTuning.DEFAULT, parallelism = 1
            )
        val fullParallel =
            ShortWindowTracker.extractWithCache(
                scene.session, 0.0, scene::load, 2.0,
                tuning = DecoderTuning.DEFAULT, parallelism = 3
            )
        assertSameObservations(full.observations, fullParallel.observations, "full DEFAULT p=3")
        assertTrue(full.observations.size > 50, "DEFAULT decoded too little (${full.observations.size})")
        val ledsPerBlob =
            full.observations.groupBy { Triple(it.frameIndex, it.u, it.v) }.mapValues { e ->
                e.value.map { it.ledIndex }.toSet()
            }
        val shared = ledsPerBlob.filterValues { it.size > 1 }
        assertTrue(shared.isEmpty(), "blobs claimed by several LEDs: ${shared.entries.take(5)}")
        val perLedFrame = full.observations.groupBy { it.ledIndex to it.frameIndex }
        assertTrue(perLedFrame.values.all { it.size == 1 }, "duplicate (led, frame) observation")
    }

    @Test
    fun `optimized tracker matches reference on simulator sessions when configured`() {
        val root = System.getenv("X3DLED_SIM_SESSIONS")?.let(::File) ?: return
        val sessionDirs =
            root.listFiles()
                .orEmpty()
                .map { File(it, "session") }
                .filter { File(it, "session.json").exists() }
                .sortedBy { it.parentFile.name }
        assertTrue(sessionDirs.isNotEmpty(), "No sessions found under $root")
        for (dir in sessionDirs) {
            val session =
                ScanSession.jsonFormat.decodeFromString(
                    ScanSession.serializer(),
                    File(dir, "session.json").readText()
                )
            val cache = HashMap<String, GrayscaleFrame?>()
            val loader: (ScanFrameMeta) -> GrayscaleFrame? = { meta ->
                synchronized(cache) {
                    cache.getOrPut(meta.imagePath) {
                        File(dir, meta.imagePath).takeIf { it.exists() }?.let(::loadGrayscalePng)
                    }
                }
            }
            val syncDelay =
                SyncLatencyCalibrator.calibrate(
                    events = session.wledEvents,
                    frames = session.frames,
                    slotDurationMs = session.codec.calibrationSlotDurationMs,
                    frameLoader = loader
                ).estimatedDelayMs

            // CPU detection path (both implementations detect blobs themselves).
            val refCpu =
                ReferenceShortWindowTracker.extractWithCache(session, syncDelay, loader, 2.15)
            val optCpu =
                ShortWindowTracker.extractWithCache(
                    session,
                    syncDelay,
                    loader,
                    2.15,
                    tuning = DecoderTuning.LEGACY,
                    parallelism = 4
                )
            assertSameObservations(refCpu.observations, optCpu.observations, dir.parentFile.name)

            // Decode-only timing with precomputed blobs (stands in for the on-device GPU path).
            val extractor = memoExtractor(refCpu.cycles.flatMap { it.blobsByFrame.entries }, session, loader)
            fun timeIt(block: () -> List<LedObservation>): Pair<Double, List<LedObservation>> {
                var best = Double.MAX_VALUE
                var out: List<LedObservation> = emptyList()
                repeat(2) {
                    val t0 = System.nanoTime()
                    out = block()
                    best = minOf(best, (System.nanoTime() - t0) / 1e6)
                }
                return best to out
            }
            for (fast in listOf(false, true)) {
                val (tRef, ref) =
                    timeIt {
                        ReferenceShortWindowTracker.extractWithCache(
                            session, syncDelay, loader, 2.15,
                            fastLiveMode = fast, blobExtractor = extractor
                        ).observations
                    }
                val (tOpt1, opt1) =
                    timeIt {
                        ShortWindowTracker.extractWithCache(
                            session, syncDelay, loader, 2.15,
                            fastLiveMode = fast, blobExtractor = extractor,
                            tuning = DecoderTuning.LEGACY, parallelism = 1
                        ).observations
                    }
                val (tOptN, optN) =
                    timeIt {
                        ShortWindowTracker.extractWithCache(
                            session, syncDelay, loader, 2.15,
                            fastLiveMode = fast, blobExtractor = extractor,
                            tuning = DecoderTuning.LEGACY, parallelism = 4
                        ).observations
                    }
                val label = "${dir.parentFile.name} fast=$fast"
                assertSameObservations(ref, opt1, "$label p=1")
                assertSameObservations(ref, optN, "$label p=4")
                println(
                    "PARITY %-34s obs=%5d  decode ref=%7.0f ms  opt=%6.0f ms (%.1fx)  opt4=%6.0f ms (%.1fx)"
                        .format(label, ref.size, tRef, tOpt1, tRef / tOpt1, tOptN, tRef / tOptN)
                )
            }
        }
    }

    private fun assertParity(
        session: ScanSession,
        loader: (ScanFrameMeta) -> GrayscaleFrame?,
        fastLiveMode: Boolean,
        label: String
    ) {
        val ref =
            ReferenceShortWindowTracker.extractWithCache(
                session, 0.0, loader, 2.0, fastLiveMode = fastLiveMode
            )
        assertTrue(ref.observations.size > 50, "$label: synthetic scene too weak (${ref.observations.size} obs)")
        for (parallelism in listOf(1, 3)) {
            val opt =
                ShortWindowTracker.extractWithCache(
                    session, 0.0, loader, 2.0,
                    fastLiveMode = fastLiveMode,
                    tuning = DecoderTuning.LEGACY,
                    parallelism = parallelism
                )
            assertSameObservations(ref.observations, opt.observations, "$label p=$parallelism")
            assertEquals(ref.cycles.size, opt.cycles.size, "$label cycle count")
            for ((rc, oc) in ref.cycles.zip(opt.cycles)) {
                assertEquals(rc.cycleIndex, oc.cycleIndex)
                assertEquals(rc.groupIndex, oc.groupIndex)
                assertEquals(rc.blankFrame, oc.blankFrame)
                assertEquals(rc.blobsByFrame, oc.blobsByFrame, "$label blobs cycle ${rc.cycleIndex}")
                assertEquals(rc.cycleLeds?.toList(), oc.cycleLeds?.toList())
                assertEquals(
                    rc.orderedFrames.map { it.frameMeta.frameIndex to it.slotInCycle },
                    oc.orderedFrames.map { it.frameMeta.frameIndex to it.slotInCycle }
                )
            }
        }
    }

    private fun assertSameObservations(
        expected: List<LedObservation>,
        actual: List<LedObservation>,
        label: String
    ) {
        assertEquals(expected.size, actual.size, "$label: observation count")
        for (i in expected.indices) {
            // Data-class equality: exact Double comparison on u, v and weight.
            assertEquals(expected[i], actual[i], "$label: observation #$i")
        }
    }

    /** Returns precomputed blobs keyed by frame-buffer identity (loader caches frames). */
    private fun memoExtractor(
        blobsByFrameIndex: List<Map.Entry<Int, List<DetectedBlob>>>,
        session: ScanSession,
        loader: (ScanFrameMeta) -> GrayscaleFrame?
    ): FrameBlobExtractor {
        val byIdx = blobsByFrameIndex.associate { it.key to it.value }
        val byLuma = IdentityHashMap<ByteArray, List<DetectedBlob>>()
        for (meta in session.frames) {
            val blobs = byIdx[meta.frameIndex] ?: continue
            val img = loader(meta) ?: continue
            byLuma[img.luma] = blobs
        }
        return FrameBlobExtractor { frame, _, _, _, _, _, _, _ -> byLuma[frame.luma].orEmpty() }
    }

    private fun loadGrayscalePng(file: File): GrayscaleFrame {
        val buffered = ImageIO.read(file) ?: error("Failed to decode ${file.absolutePath}")
        val w = buffered.width
        val h = buffered.height
        val luma = ByteArray(w * h)
        val raster = buffered.raster
        if (buffered.type == java.awt.image.BufferedImage.TYPE_BYTE_GRAY && raster.numBands == 1) {
            val data = (raster.dataBuffer as java.awt.image.DataBufferByte).data
            data.copyInto(luma, endIndex = minOf(data.size, luma.size))
        } else {
            val rgb = buffered.getRGB(0, 0, w, h, null, 0, w)
            for (idx in rgb.indices) {
                val px = rgb[idx]
                val r = (px ushr 16) and 0xFF
                val g = (px ushr 8) and 0xFF
                val b = px and 0xFF
                luma[idx] = ((77 * r + 150 * g + 29 * b) ushr 8).toByte()
            }
        }
        return GrayscaleFrame(w, h, luma)
    }

    /**
     * Deterministic synthetic walk-around: helical tree of LEDs, orbiting camera with shake,
     * ~3 frames per slot (some in guard bands), per-frame occlusion, read noise, glints, and a
     * bright static wall so blank-frame warping and the out-of-bounds fallback are exercised.
     */
    private class SyntheticScene(seed: Int, dynamicCycles: Boolean) {
        val intr = CameraIntrinsics(320, 240, 260.0, 260.0, 160.0, 120.0)
        private val ledCount = 160
        private val images = HashMap<String, GrayscaleFrame>()
        val session: ScanSession

        fun load(meta: ScanFrameMeta): GrayscaleFrame? = images[meta.imagePath]

        init {
            var rng = seed.toLong() * 0x9E3779B97F4A7C15uL.toLong() + 1
            fun rand(): Double {
                rng = rng * 6364136223846793005L + 1442695040888963407L
                return ((rng ushr 11).toDouble() / (1L shl 53).toDouble())
            }
            val leds =
                Array(ledCount) { i ->
                    val t = i / ledCount.toDouble()
                    val z = 0.1 + 1.3 * t
                    val r = 0.55 * (1.0 - t) + 0.05
                    val a = t * 2.0 * PI * 7.0
                    Vec3(r * cos(a), r * sin(a), z)
                }
            val slotMs = 100.0
            val cycleCount = 6
            val events = ArrayList<WledEvent>()
            val cycleLedMap = LinkedHashMap<Int, List<Int>>()
            for (c in 0 until cycleCount) {
                if (dynamicCycles) {
                    // Shuffled packing: 2 groups of 80 LEDs per rotation
                    val order = (0 until ledCount).sortedBy { ((it * 7919 + c * 104729) % 1009) }
                    cycleLedMap[c] = order.filterIndexed { k, _ -> k % 2 == c % 2 }
                }
                for (s in 0 until 16) {
                    events.add(
                        WledEvent(
                            sentTimestampMs = 1000.0 + (c * 16 + s) * slotMs,
                            slotIndex = s,
                            phase = ScanPhase.ENCODING,
                            groupIndex = c % 4,
                            cycleIndex = c
                        )
                    )
                }
            }
            val totalMs = cycleCount * 16 * slotMs
            val frameDt = 1000.0 / 30.0
            val frames = ArrayList<ScanFrameMeta>()
            val buf = RgbBuffer(ledCount)
            var fIdx = 0
            var t = 1000.0 + 7.0
            while (t < 1000.0 + totalMs) {
                val slotGlobal = ((t - 1000.0) / slotMs).toInt()
                val cycle = slotGlobal / 16
                val slot = slotGlobal % 16
                val ang = 0.9 * (t - 1000.0) / totalMs * 2.0 * PI
                val eye = Vec3(2.0 * cos(ang), 2.0 * sin(ang), 1.05 + 0.03 * sin(t / 170.0))
                val target =
                    Vec3(0.04 * sin(t / 90.0), 0.04 * cos(t / 110.0), 0.75 + 0.03 * sin(t / 70.0))
                val pose = CameraPose.lookAt(eye, target)
                if (dynamicCycles) {
                    SparseEccCodec.renderDynamicEncodingPattern(
                        slotInCycle = slot,
                        cycleLeds = cycleLedMap.getValue(cycle).toIntArray(),
                        activeRgbColors = IntArray(ledCount) { 0xFFFFFF },
                        idleRgbColors = IntArray(ledCount),
                        steadyAlwaysMask = BooleanArray(ledCount),
                        outBuffer = buf
                    )
                } else {
                    SparseEccCodec.renderEncodingPattern(
                        slotInCycle = slot,
                        activeGroup = cycle % 4,
                        outBuffer = buf
                    )
                }
                val w = intr.width
                val h = intr.height
                val img = FloatArray(w * h)
                for (i in img.indices) img[i] = 10f + (rand() * 5.0).toFloat()
                // Bright wall: world-fixed vertical band behind the tree (projected per pose)
                for (k in 0 until 40) {
                    val wp = Vec3(-1.6 + k * 0.08, -1.8, 0.3 + (k % 5) * 0.25)
                    val px = pose.projectWorldPoint(wp, intr) ?: continue
                    val cx = px.u.toInt()
                    val cy = px.v.toInt()
                    for (dy in -6..6) for (dx in -6..6) {
                        val x = cx + dx
                        val y = cy + dy
                        if (x in 0 until w && y in 0 until h) img[y * w + x] = 200f
                    }
                }
                for (i in 0 until ledCount) {
                    if (buf.getRed(i) == 0) continue
                    val occluded = ((i * 31 + (fIdx / 9) * 17 + seed) % 100) < 22
                    if (occluded) continue
                    val p = pose.projectWorldPoint(leds[i], intr) ?: continue
                    val peak = 150.0 + (i % 5) * 30.0
                    splat(img, w, h, p.u, p.v, peak)
                }
                // Glints
                for (g in 0 until 4) {
                    splat(img, w, h, rand() * w, rand() * h, 60.0 + rand() * 120.0)
                }
                val luma = ByteArray(w * h) { img[it].toInt().coerceIn(0, 255).toByte() }
                val path = "syn_$fIdx"
                images[path] = GrayscaleFrame(w, h, luma)
                frames.add(ScanFrameMeta(fIdx, t, pose, path, trackingValid = fIdx % 53 != 7))
                fIdx++
                t += frameDt + (rand() - 0.5) * 4.0
            }
            session =
                ScanSession(
                    ledCount = ledCount,
                    intrinsics = intr,
                    codec = CodecConfig(slotDurationMs = slotMs.toInt()),
                    wledEvents = events,
                    frames = frames,
                    cycleLedMap = cycleLedMap
                )
        }

        private fun splat(img: FloatArray, w: Int, h: Int, u: Double, v: Double, peak: Double) {
            val cx = u.toInt()
            val cy = v.toInt()
            for (dy in -3..3) for (dx in -3..3) {
                val x = cx + dx
                val y = cy + dy
                if (x !in 0 until w || y !in 0 until h) continue
                val ddx = x - u
                val ddy = y - v
                img[y * w + x] += (peak * exp(-(ddx * ddx + ddy * ddy) / (2.0 * 1.3 * 1.3))).toFloat()
            }
        }
    }
}
