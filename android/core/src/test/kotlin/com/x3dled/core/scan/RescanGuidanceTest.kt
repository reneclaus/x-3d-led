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
        // Farthest-point anchors plus the gap brackets (29 and 40 around 30..39, 79 before 80..)
        val brackets = RescanGuidance.selectGapBrackets(cloud)
        assertEquals(setOf(29, 40, 79), brackets)
        assertEquals((anchors + brackets).size, snap.anchorsTotalCount)
        for (b in brackets) assertEquals(RescanLedRole.ANCHOR, tracker.roles[b])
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

        // Locking 16+ anchors dims locked anchors to ANCHOR_LOCKED, but persistent anchors stay active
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
        val activeAfterLock = tracker.buildNextRotationCycles(0).flatMap { it.toList() }.toSet()
        assertTrue(
            "Expected persistent rescan anchors to stay active after locking",
            anchorIndices.any { it in activeAfterLock }
        )
    }

    @Test
    fun renderEncodingPatternMasksZeroAndWritesExactPerLedRgb() {
        val colors = IntArray(12) { 0x000000 }
        // Group 0 indices are 0, 4, and 8. Slot 1 is ANCHOR_START (all group 0 LEDs ON).
        colors[0] = LiveLedState.TARGET_UNSEEN.packedRgb // 0xFF7018 (Red-orange flash)
        colors[4] = 0x000000 // masked IGNORED
        colors[8] = LiveLedState.TARGET_PARTIAL.packedRgb // 0xFF55FF (Magenta flash)
        val buf = RgbBuffer(12)

        SparseEccCodec.renderEncodingPattern(
            slotInCycle = 1,
            activeGroup = 0,
            ledRgbColors = colors,
            outBuffer = buf
        )

        assertEquals(0xFF, buf.getRed(0))
        assertEquals(0x70, buf.getGreen(0))
        assertEquals(0x18, buf.getBlue(0))
        assertEquals(0, buf.getRed(4))
        assertEquals(0, buf.getGreen(4))
        assertEquals(0, buf.getBlue(4))
        assertEquals(0xFF, buf.getRed(8))
        assertEquals(0x55, buf.getGreen(8))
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

        // Cycle 0 alone triangulates (>= 4.5 deg parallax), but a single cycle's track may carry the
        // wrong ID, so the LED stays TARGET_PARTIAL until a second cycle agrees.
        tracker.ingestCycle(
            cycleIndex = 0,
            observations = listOf(obsFor(f1), obsFor(f2), obsFor(f3)),
            framesByIndex = frames,
            intrinsics = intr
        )
        assertEquals(LiveLedState.TARGET_PARTIAL, tracker.stateOf(targetLed))

        // Cycle 1 reaches >= 5 inliers & >= 6.5 deg across >= 2 cycles -> TARGET_SATURATED (OFF)
        tracker.ingestCycle(
            cycleIndex = 1,
            observations = listOf(obsFor(f4), obsFor(f5), obsFor(f6)),
            framesByIndex = frames,
            intrinsics = intr
        )
        assertEquals(LiveLedState.TARGET_SATURATED, tracker.stateOf(targetLed))

        // Verify steady glow & saturated shutoff across slot 0 (blank) and slot 1 (anchor start)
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

        // Saturated target 32 in rescan mode is completely OFF (0, 0, 0) on BOTH slot 0 and slot 1
        assertEquals(0, bufSlot0.getRed(targetLed))
        assertEquals(0, bufSlot0.getGreen(targetLed))
        assertEquals(0, bufSlot0.getBlue(targetLed))
        assertEquals(0, bufSlot1.getRed(targetLed))
        assertEquals(0, bufSlot1.getGreen(targetLed))
        assertEquals(0, bufSlot1.getBlue(targetLed))
        // Inactive group unseen target 33 stays dark on both slots (no idle status glow)
        assertEquals(0, bufSlot0.getRed(inactiveLed))
        assertEquals(0, bufSlot1.getRed(inactiveLed))
        // Active group unseen target 36 is dark on slot 0 and high-luma red-orange flash on slot 1
        assertEquals(0, bufSlot0.getRed(36))
        assertEquals(0xFF, bufSlot1.getRed(36))
        assertEquals(0x70, bufSlot1.getGreen(36))
        assertEquals(0x18, bufSlot1.getBlue(36))

        // Verify fresh scans (baseCloud = null) also use the Red -> Purple -> Green color guidance
        val freshTracker = LiveScanProgressTracker(ledCount = 40, baseCloud = null)
        assertEquals(40, freshTracker.snapshot().expectedMissingCount)
        assertEquals(0xFF7018, freshTracker.snapshotRgbColors()[0])
        freshTracker.ingestCycle(0, listOf(obsFor(f1)), frames, intrinsics = intr)
        assertEquals(LiveLedState.TARGET_PARTIAL, freshTracker.stateOf(targetLed))
        assertEquals(0xFF55FF, freshTracker.snapshotRgbColors()[targetLed])
        freshTracker.ingestCycle(1, listOf(obsFor(f2), obsFor(f3)), frames, intrinsics = intr)
        assertEquals(LiveLedState.TARGET_LOCKED, freshTracker.stateOf(targetLed))
        assertEquals(
            LiveLedState.TARGET_LOCKED.packedRgb,
            freshTracker.snapshotRgbColors()[targetLed]
        )

        // Two cycles that each triangulate but disagree (the second track is another LED decoded
        // with this ID) never confirm the LED.
        val wrongWorld = Vec3(0.4, 0.3, 2.6)
        fun wrongObs(frame: ScanFrameMeta): LedObservation {
            val px = frame.pose.projectWorldPoint(wrongWorld, intr)!!
            return LedObservation(targetLed, frame.frameIndex, px.u, px.v)
        }
        val conflictTracker = LiveScanProgressTracker(ledCount = 40, baseCloud = null)
        conflictTracker.ingestCycle(0, listOf(obsFor(f1), obsFor(f2), obsFor(f3)), frames, intr)
        conflictTracker.ingestCycle(1, listOf(wrongObs(f4), wrongObs(f5), wrongObs(f6)), frames, intr)
        assertEquals(LiveLedState.TARGET_PARTIAL, conflictTracker.stateOf(targetLed))
        assertEquals(0, conflictTracker.snapshot().totalLockedLeds)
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

        // Default maxPerCycle = 240 packs 600 LEDs into 3 groups (<= 240 each)
        val rot240 = fullTracker.buildNextRotationCycles(rotationIndex = 4)
        assertEquals(3, rot240.size)
        assertTrue(rot240.all { it.size <= 240 })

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

    @Test
    fun freshScanDriftAnchorsAreSpatiallySpacedAndOtherSaturatedLedsTurnOff() {
        val tracker = LiveScanProgressTracker(ledCount = 40, baseCloud = null)
        val intr = CameraIntrinsics(640, 480, 500.0, 500.0, 320.0, 240.0)
        // Camera positions spanning >= 0.45m (> 12 deg parallax at z = 2.0m) across 8 frames
        val frameList =
            listOf(
                makeFrame(1, -0.24, 0.0, 0.0),
                makeFrame(2, -0.16, 0.06, 0.0),
                makeFrame(3, -0.08, -0.06, 0.0),
                makeFrame(4, 0.0, 0.08, 0.0),
                makeFrame(5, 0.08, -0.08, 0.0),
                makeFrame(6, 0.16, 0.06, 0.0),
                makeFrame(7, 0.24, 0.0, 0.0),
                makeFrame(8, 0.0, -0.14, 0.0)
            )
        val frames = frameList.associateBy { it.frameIndex }

        fun obsForLed(
            ledIdx: Int,
            worldPos: Vec3,
            subFrames: List<ScanFrameMeta>
        ): List<LedObservation> = subFrames.map { f ->
            val px = f.pose.projectWorldPoint(worldPos, intr)!!
            LedObservation(ledIdx, f.frameIndex, px.u, px.v)
        }

        val world0 = Vec3(0.0, 0.0, 2.0)
        val world1Close = Vec3(0.05, 0.0, 2.0) // 0.05m from world0 (< 0.25m)
        val world2Far = Vec3(0.40, 0.0, 2.0) // 0.40m from world0 (>= 0.25m)

        // A single cycle leaves LED 0 at TARGET_PARTIAL (stays active), never immediate shutoff
        tracker.ingestCycle(0, obsForLed(0, world0, frameList), frames, intrinsics = intr)
        assertEquals(LiveLedState.TARGET_PARTIAL, tracker.stateOf(0))

        // Second consistent cycle verifies multi-cycle inliers -> promotes LED 0 to DRIFT_ANCHOR
        tracker.ingestCycle(1, obsForLed(0, world0, frameList.take(4)), frames, intrinsics = intr)
        assertEquals(LiveLedState.DRIFT_ANCHOR, tracker.stateOf(0))

        // Conflicting 3D positions across cycles must NOT falsely saturate LED 5
        tracker.ingestCycle(
            10,
            obsForLed(5, Vec3(0.0, 0.0, 2.0), frameList.take(4)),
            frames,
            intrinsics = intr
        )
        tracker.ingestCycle(
            11,
            obsForLed(5, Vec3(1.2, 0.8, 3.0), frameList.drop(4)),
            frames,
            intrinsics = intr
        )
        assertNotEquals(LiveLedState.TARGET_SATURATED, tracker.stateOf(5))

        // Low-weight noisy decodes (Hamming-1 / erasure, weight < 0.85) are ignored live
        tracker.ingestCycle(
            12,
            listOf(LedObservation(6, 1, 100.0, 100.0, weight = 0.65)),
            frames,
            intrinsics = intr
        )
        assertEquals(LiveLedState.TARGET_UNSEEN, tracker.stateOf(6))

        // LED 1 is close (< 0.25m) to drift anchor 0, so saturation turns it completely OFF
        tracker.ingestCycle(
            1,
            obsForLed(1, world1Close, frameList.take(3)),
            frames,
            intrinsics = intr
        )
        tracker.ingestCycle(
            2,
            obsForLed(1, world1Close, frameList.drop(3)),
            frames,
            intrinsics = intr
        )
        assertEquals(LiveLedState.TARGET_SATURATED, tracker.stateOf(1))
        assertEquals(0x000000, tracker.snapshotRgbColors()[1])

        // LED 2 is >= 0.25m away from drift anchor 0, so it becomes a spaced DRIFT_ANCHOR
        tracker.ingestCycle(
            3,
            obsForLed(2, world2Far, frameList.take(4)),
            frames,
            intrinsics = intr
        )
        tracker.ingestCycle(
            4,
            obsForLed(2, world2Far, frameList.drop(4)),
            frames,
            intrinsics = intr
        )
        assertEquals(LiveLedState.DRIFT_ANCHOR, tracker.stateOf(2))

        // Saturated LED 1 is dropped from active cycles while drift anchors 0, 2 & unverified 5 stay
        val activeNext = tracker.buildNextRotationCycles(0).flatMap { it.toList() }.toSet()
        assertTrue(0 in activeNext)
        assertTrue(2 in activeNext)
        assertTrue(5 in activeNext)
        assertTrue(1 !in activeNext)

        // LED 5's two cycles each triangulate but disagree, so it is never confirmed and stays
        // TARGET_PARTIAL. totalLockedLeds: drift anchors 0 & 2 and saturated 1.
        assertEquals(LiveLedState.TARGET_PARTIAL, tracker.stateOf(5))
        assertEquals(3, tracker.snapshot().totalLockedLeds)
    }

    @Test
    fun warpBackgroundOobRing75SuppressesBrightWallWithoutErasingBorderLed() {
        val w = 160
        val h = 120
        val intr = CameraIntrinsics(w, h, 200.0, 200.0, 80.0, 60.0)
        // Camera pans horizontally (+0.15m X at depth 1.5m -> +20px shift), so right strip
        // x >= 140 of slots 1..15 is out-of-bounds of the slot-0 blank frame.
        // Slot 1..15 have a bright flat wall (luma=220) entering OOB (x >= 135, y < 55) PLUS
        // real LED 0 sitting inside that OOB margin at x ~ 142, y ~ 90.
        val images = HashMap<String, GrayscaleFrame>()
        val events = ArrayList<WledEvent>()
        val frames = ArrayList<ScanFrameMeta>()
        val ledBuf = RgbBuffer(12)
        val blankPose =
            CameraPose(tx = 0.0, ty = 0.0, tz = 0.0, qx = 0.0, qy = 0.0, qz = 0.0, qw = 1.0)
        val scanPose =
            CameraPose(tx = 0.15, ty = 0.0, tz = 0.0, qx = 0.0, qy = 0.0, qz = 0.0, qw = 1.0)
        val worldLed = Vec3(0.615, 0.225, 1.5) // projects into OOB x ~ 142, y ~ 90 in scanPose
        for (slot in 0 until 16) {
            SparseEccCodec.renderEncodingPattern(slot, activeGroup = 0, outBuffer = ledBuf)
            val pose = if (slot == 0) blankPose else scanPose
            val arr = ByteArray(w * h) { 12.toByte() }
            if (slot != 0) {
                for (y in 0 until 55) {
                    for (x in 135 until w) arr[y * w + x] = 220.toByte()
                }
                if (ledBuf.getRed(0) > 128) {
                    val px = pose.projectWorldPoint(worldLed, intr)!!
                    val cx = (px.u + 0.5).toInt()
                    val cy = (px.v + 0.5).toInt()
                    for (dy in -1..1) {
                        for (dx in -1..1) {
                            val v = if (dx == 0 && dy == 0) 245 else 150
                            arr[(cy + dy) * w + (cx + dx)] = v.toByte()
                        }
                    }
                }
            }
            val path = "oob_$slot.gray"
            images[path] = GrayscaleFrame(w, h, arr)
            events.add(
                WledEvent(slot * 100.0, slot, ScanPhase.ENCODING, groupIndex = 0, cycleIndex = 0)
            )
            frames.add(ScanFrameMeta(slot, slot * 100.0 + 50.0, pose, path))
        }
        val session =
            ScanSession(
                ledCount = 12,
                intrinsics = intr,
                codec = CodecConfig(slotDurationMs = 100),
                wledEvents = events,
                frames = frames
            )
        val ext =
            ShortWindowTracker.extractWithCache(
                session = session,
                syncDelayMs = 0.0,
                frameLoader = { images[it.imagePath] },
                approxTreeDepthMeters = 1.5,
                fastLiveMode = true
            )
        val maxBlobs = ext.cycles.first().blobsByFrame.values.maxOf { it.size }
        assertTrue("Expected <= 3 blobs with OOB ring75, got $maxBlobs", maxBlobs <= 3)
        assertTrue(0 in ext.observations.map { it.ledIndex })
    }

    @Test
    fun closedLoopLiveTrackerPreventsPrematureShutoffWithBrightWallAndReflections() {
        val ledCount = 16
        val intr = CameraIntrinsics(160, 120, 200.0, 200.0, 80.0, 60.0)
        // True 3D LEDs arranged along a gentle arc in front of the camera
        val trueWorld =
            Array(ledCount) { i ->
                Vec3(-0.32 + i * 0.045, (i % 3 - 1) * 0.08, 1.8 + (i % 2) * 0.06)
            }
        // Mirror distractor position (wrong depth/offset) flashing LED 4's exact code on rotation 0
        val wrongMirrorWorld = Vec3(0.42, 0.30, 2.4)

        val tracker = LiveScanProgressTracker(ledCount = ledCount, baseCloud = null)
        val ledBuf = RgbBuffer(ledCount)
        val poses =
            listOf(
                CameraPose(tx = -0.35, ty = 0.0, tz = 0.0, qx = 0.0, qy = 0.0, qz = 0.0, qw = 1.0),
                CameraPose(tx = 0.0, ty = -0.05, tz = 0.0, qx = 0.0, qy = 0.0, qz = 0.0, qw = 1.0),
                CameraPose(tx = 0.35, ty = 0.05, tz = 0.0, qx = 0.0, qy = 0.0, qz = 0.0, qw = 1.0)
            )
        var cycleIdx = 0
        for (rot in 0 until 4) {
            val cycles = tracker.buildNextRotationCycles(rot, maxPerCycle = 240)
            for (cycleLeds in cycles) {
                val pal = tracker.snapshotColorPalette()
                val images = HashMap<String, GrayscaleFrame>()
                val events = ArrayList<WledEvent>()
                val frames = ArrayList<ScanFrameMeta>()
                val pose = poses[rot % poses.size]
                for (slot in 0 until 16) {
                    SparseEccCodec.renderDynamicEncodingPattern(
                        slotInCycle = slot,
                        cycleLeds = cycleLeds,
                        activeRgbColors = pal.activeRgb,
                        idleRgbColors = pal.idleRgb,
                        steadyAlwaysMask = pal.steadyAlways,
                        outBuffer = ledBuf
                    )
                    // Include panning on non-blank slots + bright wall strip on x >= 132
                    val slotPose =
                        if (slot == 0) {
                            pose
                        } else {
                            pose.copy(tx = pose.tx + 0.04)
                        }
                    val arr = ByteArray(intr.width * intr.height) { 12.toByte() }
                    for (y in 0 until 60) {
                        val startX = if (slot == 0) 138 else 132
                        for (x in startX until intr.width) arr[y * intr.width + x] = 215.toByte()
                    }
                    for (idx in 0 until ledCount) {
                        val r = ledBuf.getRed(idx)
                        val g = ledBuf.getGreen(idx)
                        val b = ledBuf.getBlue(idx)
                        val yLuma = ((77 * r + 150 * g + 29 * b) ushr 8).coerceIn(0, 255)
                        if (yLuma < 8) continue
                        val px = slotPose.projectWorldPoint(trueWorld[idx], intr) ?: continue
                        val cx = (px.u + 0.5).toInt()
                        val cy = (px.v + 0.5).toInt()
                        if (cx in 2 until intr.width - 2 && cy in 2 until intr.height - 2) {
                            val peak = minOf(255, 12 + yLuma)
                            val wing = minOf(255, 12 + (yLuma * 2) / 3)
                            for (dy in -1..1) {
                                for (dx in -1..1) {
                                    arr[(cy + dy) * intr.width + (cx + dx)] =
                                        (if (dx == 0 && dy == 0) peak else wing).toByte()
                                }
                            }
                        }
                        // Inject false coded reflection of LED 10 at wrong 3D spot in rot 0 only
                        if (rot == 0 && idx == 10 && slot != 0 && yLuma > 80) {
                            val rpx = slotPose.projectWorldPoint(wrongMirrorWorld, intr)
                            if (rpx != null) {
                                val rx = (rpx.u + 0.5).toInt()
                                val ry = (rpx.v + 0.5).toInt()
                                if (rx in 2 until intr.width - 2 && ry in 2 until intr.height - 2) {
                                    for (dy in -1..1) {
                                        for (dx in -1..1) {
                                            arr[(ry + dy) * intr.width + (rx + dx)] =
                                                (if (dx == 0 && dy == 0) 240 else 150).toByte()
                                        }
                                    }
                                }
                            }
                        }
                    }
                    val fIdx = cycleIdx * 16 + slot
                    val path = "cl_${rot}_${cycleIdx}_$slot.gray"
                    images[path] = GrayscaleFrame(intr.width, intr.height, arr)
                    events.add(
                        WledEvent(
                            sentTimestampMs = slot * 100.0,
                            slotIndex = slot,
                            phase = ScanPhase.ENCODING,
                            groupIndex = 0,
                            cycleIndex = cycleIdx
                        )
                    )
                    frames.add(ScanFrameMeta(fIdx, slot * 100.0 + 50.0, slotPose, path))
                }
                val session =
                    ScanSession(
                        ledCount = ledCount,
                        intrinsics = intr,
                        codec = CodecConfig(slotDurationMs = 100),
                        wledEvents = events,
                        frames = frames,
                        cycleLedMap = mapOf(cycleIdx to cycleLeds.toList())
                    )
                val obs =
                    ShortWindowTracker.extractObservations(
                        session = session,
                        syncDelayMs = 0.0,
                        frameLoader = { images[it.imagePath] },
                        approxTreeDepthMeters = 1.85,
                        fastLiveMode = true
                    )
                val byFrame = frames.associateBy { it.frameIndex }
                tracker.ingestCycle(cycleIdx, obs, byFrame, intrinsics = intr)
                cycleIdx++
            }
        }
        val finalSnap = tracker.snapshot()
        // At least 14/16 LEDs should lock & saturate cleanly across rotations without stalling
        assertTrue(
            "Expected >= 14/16 locked LEDs in closed-loop bright wall test, got " +
                "${finalSnap.totalLockedLeds}/$ledCount",
            finalSnap.totalLockedLeds >= 14
        )
        // LED 10 (attacked by a mirror ghost on rotation 0) must still recover to locked/saturated
        val st10 = tracker.stateOf(10)
        assertTrue(
            "Expected LED 10 to recover as LOCKED/SATURATED/DRIFT_ANCHOR, got $st10",
            st10 == LiveLedState.TARGET_LOCKED ||
                st10 == LiveLedState.TARGET_SATURATED ||
                st10 == LiveLedState.DRIFT_ANCHOR
        )
    }

    @Test
    fun gapBracketsCoverEveryInterpolatedRunIncludingStripEnds() {
        fun cloudWithMeasured(n: Int, measured: Set<Int>): LedCloud = LedCloud(
            treeId = "brackets",
            ledCount = n,
            leds =
            (0 until n).map { i ->
                LedPoint(
                    index = i,
                    x = 0.0,
                    y = 0.0,
                    z = i * 0.05,
                    status = if (i in measured) LedStatus.MEASURED else LedStatus.INTERPOLATED
                )
            }
        )
        // Runs: 0..1 (strip start), 4, 7..11, 13 (shares bracket 12 with 7..11), 18..19 (end)
        val measured = setOf(2, 3, 5, 6, 12, 14, 15, 16, 17)
        val brackets = RescanGuidance.selectGapBrackets(cloudWithMeasured(20, measured))
        assertEquals(setOf(2, 3, 5, 6, 12, 14, 17), brackets)
        assertTrue(
            RescanGuidance.selectGapBrackets(cloudWithMeasured(10, (0 until 10).toSet())).isEmpty()
        )
        assertTrue(RescanGuidance.selectGapBrackets(cloudWithMeasured(10, emptySet())).isEmpty())
    }

    @Test
    fun gapBracketsStayLitUntilSaturatedNotMerelyLocalizable() {
        val cloud = makePartialCloud()
        val tracker = LiveScanProgressTracker(ledCount = 120, baseCloud = cloud, maxAnchors = 24)
        val intr = CameraIntrinsics(640, 480, 500.0, 500.0, 320.0, 240.0)
        val frameList =
            listOf(
                makeFrame(1, -0.24, 0.0, 0.0),
                makeFrame(2, -0.16, 0.06, 0.0),
                makeFrame(3, -0.08, -0.06, 0.0),
                makeFrame(4, 0.0, 0.08, 0.0),
                makeFrame(5, 0.08, -0.08, 0.0),
                makeFrame(6, 0.16, 0.06, 0.0),
                makeFrame(7, 0.24, 0.0, 0.0),
                makeFrame(8, 0.0, -0.14, 0.0)
            )
        val frames = frameList.associateBy { it.frameIndex }
        fun obs(led: Int, world: Vec3, sub: List<ScanFrameMeta>): List<LedObservation> =
            sub.map { f ->
                val px = f.pose.projectWorldPoint(world, intr)!!
                LedObservation(led, f.frameIndex, px.u, px.v)
            }
        val bracket = 40
        val world = Vec3(0.1, 0.05, 2.0)

        // One cycle: localizable but not saturated -> still lit as a reference.
        tracker.ingestCycle(0, obs(bracket, world, frameList), frames, intrinsics = intr)
        assertEquals(LiveLedState.ANCHOR_NEEDED, tracker.stateOf(bracket))
        assertTrue(bracket in tracker.buildNextRotationCycles(1).flatMap { it.toList() })

        // Second consistent cycle saturates it: locked individually and dropped from rotation
        // (no 16-anchor quorum needed), unless it is also a persistent anchor.
        tracker.ingestCycle(1, obs(bracket, world, frameList.take(4)), frames, intrinsics = intr)
        assertEquals(LiveLedState.ANCHOR_LOCKED, tracker.stateOf(bracket))
        val persistent = RescanGuidance.selectAnchors(cloud, 24)
        if (bracket !in persistent) {
            assertTrue(bracket !in tracker.buildNextRotationCycles(2).flatMap { it.toList() })
        }
    }
}
