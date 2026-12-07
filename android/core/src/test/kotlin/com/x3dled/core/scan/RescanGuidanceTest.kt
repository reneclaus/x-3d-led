package com.x3dled.core.scan

import com.x3dled.core.model.CameraPose
import com.x3dled.core.model.LedCloud
import com.x3dled.core.model.LedPoint
import com.x3dled.core.model.LedStatus
import com.x3dled.core.model.RgbBuffer
import com.x3dled.core.model.ScanFrameMeta
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import org.junit.Assert.assertEquals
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
}
