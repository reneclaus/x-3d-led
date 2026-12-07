package com.x3dled.core.scan

import com.x3dled.core.model.CameraIntrinsics
import com.x3dled.core.model.CameraPose
import com.x3dled.core.model.CodecConfig
import com.x3dled.core.model.GrayscaleFrame
import com.x3dled.core.model.LedCloud
import com.x3dled.core.model.LedPoint
import com.x3dled.core.model.LedStatus
import com.x3dled.core.model.RgbBuffer
import com.x3dled.core.model.ScanFrameMeta
import com.x3dled.core.model.ScanPhase
import com.x3dled.core.model.ScanSession
import com.x3dled.core.model.Vec3
import com.x3dled.core.model.WledEvent
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RescanGuidanceTest {
    private fun makePoseAt(x: Double, y: Double, z: Double): CameraPose =
        CameraPose(tx = x, ty = y, tz = z, qx = 0.0, qy = 0.0, qz = 0.0, qw = 1.0)

    private fun makeFrame(idx: Int, x: Double, y: Double, z: Double): ScanFrameMeta = ScanFrameMeta(
        frameIndex = idx,
        timestampMs = idx * 33.0,
        pose = makePoseAt(x, y, z),
        imagePath = "f_$idx.gray"
    )

    private fun makePartialCloud(): LedCloud {
        // 120 slots: 0..79 measured except missing gap 30..39; 80..99 interpolated/unseen near end;
        // 100..119 far trailing unseen past lastMeasured(79)+16 = 95.
        val pts =
            (0 until 120).map { i ->
                val th = i * 0.25 * PI
                val r = 0.5 * (1.0 - i / 140.0)
                val status =
                    when {
                        i in 30..39 -> LedStatus.INTERPOLATED
                        i < 80 -> LedStatus.MEASURED
                        i <= 90 -> LedStatus.INTERPOLATED
                        else -> LedStatus.UNSEEN
                    }
                LedPoint(
                    index = i,
                    x = r * cos(th),
                    y = r * sin(th),
                    z = i * 0.02,
                    status = status,
                    confidence = if (status == LedStatus.MEASURED) 0.9 else 0.3,
                    observationCount = if (status == LedStatus.MEASURED) 10 else 0,
                    reprojectionErrorPx = 0.5
                )
            }
        return LedCloud(treeId = "partial", ledCount = 120, leds = pts)
    }

    @Test
    fun selectAnchorsAndRescanMaskingSuppressesNonAnchorMeasuredLeds() {
        val cloud = makePartialCloud()
        val anchors = RescanGuidance.selectAnchors(cloud, maxAnchors = 24)
        assertEquals(24, anchors.size)
        assertTrue(anchors.all { cloud.leds[it].status == LedStatus.MEASURED })

        val tracker = LiveScanProgressTracker(ledCount = 120, baseCloud = cloud, maxAnchors = 24)
        val colors = tracker.snapshotRgbColors()
        val snap = tracker.snapshot()
        assertTrue(snap.isRescanMode)
        assertEquals(24, snap.anchorsTotalCount)
        // Missing expected = 30..39 (10) + 80..95 (16, up to lastMeasured=79 + 16) = 26
        assertEquals(26, snap.expectedMissingCount)

        for (i in 0 until 120) {
            when (tracker.roles[i]) {
                RescanLedRole.IGNORED -> {
                    assertEquals(0, colors[i])
                    assertEquals(LiveLedState.IGNORED, tracker.stateOf(i))
                }
                RescanLedRole.ANCHOR -> {
                    assertEquals(LiveLedState.ANCHOR_NEEDED.packedRgb, colors[i])
                }
                RescanLedRole.TARGET -> {
                    assertEquals(LiveLedState.TARGET_UNSEEN.packedRgb, colors[i])
                }
            }
        }
    }

    @Test
    fun trackerTransitionsTargetAndAnchorStatesAsCyclesAndBaselineGrow() {
        val cloud = makePartialCloud()
        val tracker = LiveScanProgressTracker(ledCount = 120, baseCloud = cloud, maxAnchors = 20)
        val anchorIndices = (0 until 120).filter { tracker.roles[it] == RescanLedRole.ANCHOR }
        val targetLed = 32

        val frames =
            mapOf(
                1 to makeFrame(1, 0.0, -2.0, 1.0),
                2 to makeFrame(2, 0.05, -2.0, 1.0),
                3 to makeFrame(3, 0.25, -2.0, 1.0),
                4 to makeFrame(4, 0.35, -1.9, 1.0),
                5 to makeFrame(5, 0.55, -1.8, 1.0)
            )

        // Cycle 0 from nearly same viewpoint (baseline < 0.18m) -> TARGET_PARTIAL
        tracker.ingestCycle(
            cycleIndex = 0,
            observations = listOf(
                LedObservation(targetLed, 1, 100.0, 100.0),
                LedObservation(targetLed, 2, 102.0, 100.0)
            ),
            framesByIndex = frames
        )
        assertEquals(LiveLedState.TARGET_PARTIAL, tracker.stateOf(targetLed))

        // Cycle 1 also near 0.05m -> stays PARTIAL because baseline < 0.18m
        tracker.ingestCycle(
            cycleIndex = 1,
            observations = listOf(
                LedObservation(targetLed, 1, 100.0, 100.0),
                LedObservation(targetLed, 2, 102.0, 100.0)
            ),
            framesByIndex = frames
        )
        assertEquals(LiveLedState.TARGET_PARTIAL, tracker.stateOf(targetLed))

        // Cycle 2 adds frame 3 at x=0.25m (baseline 0.25m >= 0.18m, 6 obs >= 4) -> TARGET_LOCKED
        tracker.ingestCycle(
            cycleIndex = 2,
            observations = listOf(
                LedObservation(targetLed, 3, 120.0, 100.0),
                LedObservation(targetLed, 4, 125.0, 100.0)
            ),
            framesByIndex = frames
        )
        assertEquals(LiveLedState.TARGET_LOCKED, tracker.stateOf(targetLed))
        assertEquals(1, tracker.snapshot().missingLockedCount)

        // Cycles 3 & 4 add wide baseline (>= 0.25m) and >= 8 obs -> TARGET_SATURATED
        tracker.ingestCycle(
            cycleIndex = 3,
            observations = listOf(
                LedObservation(targetLed, 4, 125.0, 100.0),
                LedObservation(targetLed, 5, 130.0, 100.0),
                LedObservation(targetLed, 1, 100.0, 100.0),
                LedObservation(targetLed, 3, 120.0, 100.0)
            ),
            framesByIndex = frames
        )
        assertEquals(LiveLedState.TARGET_SATURATED, tracker.stateOf(targetLed))

        // Locking fewer than 16 anchors keeps anchors at ANCHOR_NEEDED
        val obsFewAnchors =
            anchorIndices.take(10).flatMap { idx ->
                listOf(
                    LedObservation(idx, 1, 50.0, 50.0),
                    LedObservation(idx, 3, 60.0, 50.0)
                )
            }
        tracker.ingestCycle(4, obsFewAnchors, frames)
        tracker.ingestCycle(5, obsFewAnchors, frames)
        assertEquals(LiveLedState.ANCHOR_NEEDED, tracker.stateOf(anchorIndices.first()))

        // Locking 16+ anchors dims locked anchors to ANCHOR_LOCKED
        val obsManyAnchors =
            anchorIndices.take(18).flatMap { idx ->
                listOf(
                    LedObservation(idx, 1, 50.0, 50.0),
                    LedObservation(idx, 3, 60.0, 50.0)
                )
            }
        tracker.ingestCycle(6, obsManyAnchors, frames)
        tracker.ingestCycle(7, obsManyAnchors, frames)
        assertEquals(LiveLedState.ANCHOR_LOCKED, tracker.stateOf(anchorIndices.first()))
    }

    @Test
    fun renderEncodingPatternMasksZeroAndWritesExactPerLedRgb() {
        val colors = IntArray(12) { 0x000000 }
        // Group 0 indices are 0, 4, and 8. Slot 1 is ANCHOR_START (all group 0 LEDs ON).
        colors[0] = LiveLedState.TARGET_UNSEEN.packedRgb // 0xFF0000 (Red)
        colors[4] = 0x000000 // masked IGNORED
        colors[8] = LiveLedState.TARGET_PARTIAL.packedRgb // 0xE600FF (Purple)
        val buf = RgbBuffer(12)

        SparseEccCodec.renderEncodingPattern(
            slotInCycle = 1,
            activeGroup = 0,
            ledRgbColors = colors,
            outBuffer = buf
        )

        assertEquals(0xFF, buf.getRed(0))
        assertEquals(0x00, buf.getGreen(0))
        assertEquals(0x00, buf.getBlue(0))
        assertEquals(0, buf.getRed(4))
        assertEquals(0, buf.getGreen(4))
        assertEquals(0, buf.getBlue(4))
        assertEquals(0xE6, buf.getRed(8))
        assertEquals(0x00, buf.getGreen(8))
        assertEquals(0xFF, buf.getBlue(8))
    }

    @Test
    fun triangulatorPromotionAndSteadyGlowPaletteBehavior() {
        val cloud = makePartialCloud()
        val tracker = LiveScanProgressTracker(ledCount = 120, baseCloud = cloud, maxAnchors = 20)
        val intr = CameraIntrinsics(640, 480, 500.0, 500.0, 320.0, 240.0)
        val targetLed = 32 // 32 % 4 == 0 (group 0)
        val inactiveLed = 33 // 33 % 4 == 1 (inactive during group 0)
        val ledWorld = Vec3(0.0, 0.0, 2.0)

        val f1 = makeFrame(1, -0.25, 0.0, 0.0)
        val f2 = makeFrame(2, 0.0, 0.0, 0.0)
        val f3 = makeFrame(3, 0.25, 0.0, 0.0)
        val f4 = makeFrame(4, -0.20, 0.10, 0.0)
        val f5 = makeFrame(5, 0.20, 0.10, 0.0)
        val f6 = makeFrame(6, 0.0, -0.15, 0.0)
        val frames = listOf(f1, f2, f3, f4, f5, f6).associateBy { it.frameIndex }

        fun obsFor(frame: ScanFrameMeta): LedObservation {
            val px = frame.pose.projectWorldPoint(ledWorld, intr)!!
            return LedObservation(targetLed, frame.frameIndex, px.u, px.v)
        }

        // Cycle 0 with 3 triangulatable observations (>= 4.5 deg parallax) -> immediately TARGET_LOCKED
        tracker.ingestCycle(
            cycleIndex = 0,
            observations = listOf(obsFor(f1), obsFor(f2), obsFor(f3)),
            framesByIndex = frames,
            intrinsics = intr
        )
        assertEquals(LiveLedState.TARGET_LOCKED, tracker.stateOf(targetLed))

        // Cycle 1 reaches >= 6 inliers across >= 2 cycles -> TARGET_SATURATED (solid steady green)
        tracker.ingestCycle(
            cycleIndex = 1,
            observations = listOf(obsFor(f4), obsFor(f5), obsFor(f6)),
            framesByIndex = frames,
            intrinsics = intr
        )
        assertEquals(LiveLedState.TARGET_SATURATED, tracker.stateOf(targetLed))

        // Verify steady glow & solid green rendering across slot 0 (blank) and slot 1 (anchor start)
        val pal = tracker.snapshotColorPalette()
        val bufSlot0 = RgbBuffer(120)
        val bufSlot1 = RgbBuffer(120)
        SparseEccCodec.renderEncodingPattern(
            slotInCycle = 0,
            activeGroup = 0,
            activeRgbColors = pal.activeRgb,
            idleRgbColors = pal.idleRgb,
            steadyAlwaysMask = pal.steadyAlways,
            outBuffer = bufSlot0
        )
        SparseEccCodec.renderEncodingPattern(
            slotInCycle = 1,
            activeGroup = 0,
            activeRgbColors = pal.activeRgb,
            idleRgbColors = pal.idleRgb,
            steadyAlwaysMask = pal.steadyAlways,
            outBuffer = bufSlot1
        )

        // Saturated target 32 is genuinely dim solid green (0, 0x0A, 0) on BOTH slot 0 and slot 1
        assertEquals(0x0A, bufSlot0.getGreen(targetLed))
        assertEquals(0x0A, bufSlot1.getGreen(targetLed))
        // Inactive group unseen target 33 holds constant dim red (0x28, 0, 0) on both slots
        assertEquals(0x28, bufSlot0.getRed(inactiveLed))
        assertEquals(0x28, bufSlot1.getRed(inactiveLed))
        // Active group unseen target 36 is dark on slot 0 and bright red on slot 1
        assertEquals(0, bufSlot0.getRed(36))
        assertEquals(0xFF, bufSlot1.getRed(36))

        // Verify fresh scans (baseCloud = null) also use the Red -> Purple -> Green color guidance
        val freshTracker = LiveScanProgressTracker(ledCount = 40, baseCloud = null)
        assertEquals(40, freshTracker.snapshot().expectedMissingCount)
        assertEquals(0xFF0000, freshTracker.snapshotRgbColors()[0])
        freshTracker.ingestCycle(0, listOf(obsFor(f1)), frames, intrinsics = intr)
        assertEquals(LiveLedState.TARGET_PARTIAL, freshTracker.stateOf(targetLed))
        assertEquals(0xE600FF, freshTracker.snapshotRgbColors()[targetLed])
        freshTracker.ingestCycle(1, listOf(obsFor(f2), obsFor(f3)), frames, intrinsics = intr)
        assertEquals(LiveLedState.TARGET_LOCKED, freshTracker.stateOf(targetLed))
        assertEquals(0x008000, freshTracker.snapshotRgbColors()[targetLed])
    }

    @Test
    fun adaptiveGroupPackingCollapsesShufflesAndSeparatesNeighbors() {
        // 1. Full 600-LED scan starts at 4 groups, reshuffles across rotations, collapses 4 -> 2 -> 1
        val fullTracker = LiveScanProgressTracker(ledCount = 600, baseCloud = null)
        val rot0 = fullTracker.buildNextRotationCycles(rotationIndex = 0, maxPerCycle = 180)
        val rot1 = fullTracker.buildNextRotationCycles(rotationIndex = 1, maxPerCycle = 180)
        assertEquals(4, rot0.size)
        assertEquals(4, fullTracker.snapshot().activeGroupCount)
        assertEquals(600, rot0.sumOf { it.size })
        assertTrue(rot0.all { it.size <= 180 })
        // Adjacent LEDs shouldn't always stay in the exact same ordering/pairing across rotations
        assertNotEquals(rot0.first().toList(), rot1.first().toList())

        // Saturate 320 LEDs using heuristic fallback (intrinsics = null) -> 280 remain -> 2 groups
        val frames =
            mapOf(
                1 to makeFrame(1, 0.0, 0.0, 0.0),
                2 to makeFrame(2, 0.3, 0.0, 0.0)
            )
        val satObs =
            (0 until 320).flatMap { idx ->
                listOf(
                    LedObservation(idx, 1, 100.0, 100.0),
                    LedObservation(idx, 1, 100.0, 100.0),
                    LedObservation(idx, 2, 120.0, 100.0),
                    LedObservation(idx, 2, 120.0, 100.0)
                )
            }
        repeat(4) { c -> fullTracker.ingestCycle(c, satObs, frames) }
        val rotCollapsed2 = fullTracker.buildNextRotationCycles(2, maxPerCycle = 180)
        assertEquals(2, rotCollapsed2.size)
        assertEquals(280, rotCollapsed2.sumOf { it.size })

        // Saturate another 160 LEDs -> 120 remain <= 180 -> 1 group!
        val satMore =
            (320 until 480).flatMap { idx ->
                listOf(
                    LedObservation(idx, 1, 100.0, 100.0),
                    LedObservation(idx, 1, 100.0, 100.0),
                    LedObservation(idx, 2, 120.0, 100.0),
                    LedObservation(idx, 2, 120.0, 100.0)
                )
            }
        repeat(4) { c -> fullTracker.ingestCycle(c + 4, satMore, frames) }
        val rotCollapsed1 = fullTracker.buildNextRotationCycles(3, maxPerCycle = 180)
        assertEquals(1, rotCollapsed1.size)
        assertEquals(120, rotCollapsed1.first().size)

        // 2. Rescan greedy 3D spacing places neighboring missing LEDs in different groups
        val pts =
            (0 until 24).map { i ->
                val isNeighborTarget = i == 5 || i == 6
                val pos = if (isNeighborTarget) Vec3(0.1, 0.1, 0.5) else Vec3(i * 0.2, 0.0, 1.0)
                LedPoint(
                    index = i,
                    x = pos.x,
                    y = pos.y,
                    z = pos.z,
                    status = if (i < 16) LedStatus.INTERPOLATED else LedStatus.MEASURED,
                    confidence = 0.8,
                    observationCount = 8,
                    reprojectionErrorPx = 0.5
                )
            }
        val clusterCloud = LedCloud(treeId = "cluster", ledCount = 24, leds = pts)
        val rescanTracker =
            LiveScanProgressTracker(ledCount = 24, baseCloud = clusterCloud, maxAnchors = 8)
        val rescanCycles = rescanTracker.buildNextRotationCycles(0, maxPerCycle = 16)
        assertEquals(2, rescanCycles.size)
        val groupOf5 = rescanCycles.indexOfFirst { 5 in it }
        val groupOf6 = rescanCycles.indexOfFirst { 6 in it }
        assertTrue(
            "Expected neighbors 5 & 6 separated, got $groupOf5 & $groupOf6",
            groupOf5 != groupOf6
        )
    }

    @Test
    fun dynamicCycleLedMapRoundTripDecodesAndBlobDetectorScratchMatchesFresh() {
        val intr = CameraIntrinsics(320, 240, 300.0, 300.0, 160.0, 120.0)
        val dynamicLeds = intArrayOf(47, 155)
        val worldA = Vec3(-0.25, 0.0, 2.0)
        val worldB = Vec3(0.25, 0.0, 2.0)
        val activeColors = IntArray(200) { 0xFFFFFF }
        val idleColors = IntArray(200) { 0 }
        val steadyMask = BooleanArray(200)
        val ledBuf = RgbBuffer(200)

        val frames = ArrayList<ScanFrameMeta>()
        val events = ArrayList<WledEvent>()
        val imageMap = HashMap<String, GrayscaleFrame>()

        for (slot in 0 until 16) {
            SparseEccCodec.renderDynamicEncodingPattern(
                slotInCycle = slot,
                cycleLeds = dynamicLeds,
                activeRgbColors = activeColors,
                idleRgbColors = idleColors,
                steadyAlwaysMask = steadyMask,
                outBuffer = ledBuf
            )
            val pose = makePoseAt(-0.15 + slot * 0.02, 0.0, 0.0)
            val luma = ByteArray(intr.width * intr.height) { 12.toByte() }
            listOf(47 to worldA, 155 to worldB).forEach { (ledIdx, wPos) ->
                if (ledBuf.getRed(ledIdx) > 128) {
                    val px = pose.projectWorldPoint(wPos, intr)!!
                    val cx = (px.u + 0.5).toInt()
                    val cy = (px.v + 0.5).toInt()
                    for (dy in -1..1) {
                        for (dx in -1..1) {
                            val v = if (dx == 0 && dy == 0) 245 else 150
                            luma[(cy + dy) * intr.width + (cx + dx)] = v.toByte()
                        }
                    }
                }
            }
            val path = "dyn_$slot.gray"
            imageMap[path] = GrayscaleFrame(intr.width, intr.height, luma)
            events.add(
                WledEvent(slot * 100.0, slot, ScanPhase.ENCODING, groupIndex = 0, cycleIndex = 0)
            )
            frames.add(ScanFrameMeta(slot, slot * 100.0 + 50.0, pose, path))
        }

        // Verify reused scratch buffers in BlobDetector match fresh detection
        val testImg = imageMap["dyn_1.gray"]!!
        val bgZero = FloatArray(intr.width * intr.height)
        val blobsFresh = BlobDetector.detect(testImg, background = bgZero, minPeakAboveBg = 20.0)
        val fgScratch = FloatArray(intr.width * intr.height) { 999f }
        val smoothScratch = FloatArray(intr.width * intr.height) { 999f }
        val blobsReused =
            BlobDetector.detect(
                testImg,
                background = bgZero,
                minPeakAboveBg = 20.0,
                fgBuf = fgScratch,
                smoothBuf = smoothScratch
            )
        assertEquals(blobsFresh.size, blobsReused.size)
        for (k in blobsFresh.indices) {
            assertEquals(blobsFresh[k].u, blobsReused[k].u, 1e-6)
            assertEquals(blobsFresh[k].v, blobsReused[k].v, 1e-6)
        }

        val session =
            ScanSession(
                ledCount = 200,
                intrinsics = intr,
                codec = CodecConfig(slotDurationMs = 100),
                wledEvents = events,
                frames = frames,
                cycleLedMap = mapOf(0 to dynamicLeds.toList())
            )
        val obs =
            ShortWindowTracker.extractObservations(
                session = session,
                syncDelayMs = 0.0,
                frameLoader = { imageMap[it.imagePath] },
                fastLiveMode = true
            )
        val decodedIds = obs.map { it.ledIndex }.toSet()
        assertTrue("Expected dynamic LED 47 decoded, got $decodedIds", 47 in decodedIds)
        assertTrue("Expected dynamic LED 155 decoded, got $decodedIds", 155 in decodedIds)
    }
}
