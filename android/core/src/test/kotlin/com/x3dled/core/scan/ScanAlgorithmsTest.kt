package com.x3dled.core.scan

import com.x3dled.core.model.CameraPose
import com.x3dled.core.model.ScanFrameMeta
import com.x3dled.core.model.ScanPhase
import com.x3dled.core.model.WledEvent
import kotlin.math.abs
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ScanAlgorithmsTest {
    @Test
    fun `sparse ecc codebook matches python golden vectors and has d_min 4`() {
        assertEquals(0x1555, SparseEccCodec.encode13x8(0))
        assertEquals(24, SparseEccCodec.CALIBRATION_PREAMBLE.size)
        assertTrue(SparseEccCodec.ledSlotState(0, slotInCycle = 1, activeGroup = 0))
        assertTrue(!SparseEccCodec.ledSlotState(1, slotInCycle = 1, activeGroup = 0))

        var minD = 99
        val seen = HashSet<Int>()
        for (i in 0 until 256) {
            val cw = SparseEccCodec.CODEBOOK_13_8[i]
            assertTrue(cw != 0 && cw != 0x1FFF)
            assertTrue(seen.add(cw))
            for (j in i + 1 until 256) {
                val d = Integer.bitCount(cw xor SparseEccCodec.CODEBOOK_13_8[j])
                if (d < minD) minD = d
            }
        }
        assertEquals(4, minD)

        // 1-bit error correction & 2-bit error rejection
        val cw42 = SparseEccCodec.encode13x8(42)
        for (b in 0 until 13) {
            val dec1 = SparseEccCodec.decode13x8(cw42 xor (1 shl b))
            assertEquals(42, dec1.localIndex)
            assertEquals(1, dec1.hammingDistance)
        }
        val dec2 = SparseEccCodec.decode13x8(cw42 xor (1 shl 0) xor (1 shl 5))
        assertNull(dec2.localIndex)
    }

    @Test
    fun `sync latency calibrator recovers delays from 0 to 300 ms`() {
        val events =
            SparseEccCodec.CALIBRATION_PREAMBLE.indices.map { slot ->
                WledEvent(
                    sentTimestampMs = 1000.0 + slot * 75.0,
                    slotIndex = slot,
                    phase = ScanPhase.CALIBRATION
                )
            }

        for (trueDelay in listOf(0.0, 55.0, 120.0, 220.0, 310.0)) {
            val frames = ArrayList<ScanFrameMeta>()
            for (k in 0 until 75) {
                val tCam = 1000.0 + k * 33.333
                val tLed = tCam - trueDelay
                val slot = ((tLed - 1000.0) / 75.0).toInt()
                val on =
                    if (tLed >= 1000.0 && slot in SparseEccCodec.CALIBRATION_PREAMBLE.indices) {
                        SparseEccCodec.CALIBRATION_PREAMBLE[slot]
                    } else {
                        0
                    }
                frames.add(
                    ScanFrameMeta(
                        frameIndex = k,
                        timestampMs = tCam,
                        pose = CameraPose.IDENTITY,
                        imagePath = "frames/$k.png",
                        meanLuma = 8.0 + on * 22.0
                    )
                )
            }
            val result = SyncLatencyCalibrator.calibrate(events, frames)
            assertNotNull(result)
            assertTrue(
                abs(result.estimatedDelayMs - trueDelay) <= 10.0,
                "Expected ~$trueDelay ms, got ${result.estimatedDelayMs} ms"
            )
            assertTrue(result.confidence > 0.6)
        }
    }
}
