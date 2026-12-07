package com.x3dled.app.scan

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.x3dled.core.model.CameraIntrinsics
import com.x3dled.core.model.CameraPose
import com.x3dled.core.model.GrayscaleFrame
import com.x3dled.core.scan.BlobDetector
import kotlin.math.abs
import kotlin.math.hypot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Verifies [GlBlobExtractor] OpenGL ES 3.1 compute shader parity against CPU [BlobDetector] on a
 * real GLES 3.1 runtime (designed for an isolated Android Emulator AVD or test device).
 */
@RunWith(AndroidJUnit4::class)
class GlBlobExtractorInstrumentedTest {
    @Test
    fun gpuBlobExtractorMatchesCpuBlobDetectorOn640x480Frames() {
        val gpu = GlBlobExtractor.tryCreate()
        assertNotNull("Expected GLES 3.1 compute GlBlobExtractor to initialize", gpu)
        try {
            val w = 640
            val h = 480
            val intr = CameraIntrinsics(w, h, 476.0, 475.0, 320.0, 240.0)
            val currBytes = ByteArray(w * h) { 14.toByte() }
            val blankBytes = ByteArray(w * h) { 14.toByte() }

            val centers =
                listOf(
                    45 to 52,
                    120 to 90,
                    210 to 140,
                    315 to 110,
                    440 to 80,
                    560 to 150,
                    85 to 270,
                    195 to 310,
                    330 to 260,
                    475 to 290,
                    590 to 380,
                    260 to 420
                )
            for ((cx, cy) in centers) {
                for (dy in -1..1) {
                    for (dx in -1..1) {
                        val intensity =
                            when {
                                dx == 0 && dy == 0 -> 240
                                dx == 1 && dy == 0 -> 180
                                else -> 140
                            }
                        currBytes[(cy + dy) * w + (cx + dx)] = intensity.toByte()
                    }
                }
            }

            val currFrame = GrayscaleFrame(w, h, currBytes)
            val blankFrame = GrayscaleFrame(w, h, blankBytes)

            val gpuBlobs =
                gpu!!.detect(
                    frame = currFrame,
                    pose = CameraPose.IDENTITY,
                    blankFrame = blankFrame,
                    blankPose = CameraPose.IDENTITY,
                    intrinsics = intr,
                    depthMeters = 2.0,
                    minPeakAboveBg = 20.0,
                    maxBlobs = 280
                )
            val cpuBlobs =
                BlobDetector.detect(
                    frame = currFrame,
                    background = FloatArray(w * h) { 14f },
                    minPeakAboveBg = 20.0,
                    maxBlobs = 280
                )

            assertEquals(centers.size, cpuBlobs.size)
            assertEquals(cpuBlobs.size, gpuBlobs.size)

            for (cpuBlob in cpuBlobs) {
                val match =
                    gpuBlobs.minByOrNull { hypot(it.u - cpuBlob.u, it.v - cpuBlob.v) }
                assertNotNull(match)
                val distPx = hypot(match!!.u - cpuBlob.u, match.v - cpuBlob.v)
                assertTrue(
                    "Expected GPU blob within 0.15px of CPU (${cpuBlob.u}, ${cpuBlob.v}), " +
                        "got dist=$distPx",
                    distPx < 0.15
                )
                assertTrue(
                    "Expected peak intensity match, cpu=${cpuBlob.peakIntensity} gpu=${match.peakIntensity}",
                    abs(match.peakIntensity - cpuBlob.peakIntensity) < 2.0
                )
            }

            val localBgBlobs =
                gpu.detect(
                    frame = currFrame,
                    pose = CameraPose.IDENTITY,
                    blankFrame = null,
                    blankPose = null,
                    intrinsics = intr,
                    depthMeters = 2.0,
                    minPeakAboveBg = 20.0,
                    maxBlobs = 280
                )
            assertEquals(centers.size, localBgBlobs.size)
        } finally {
            gpu?.close()
        }
    }
}
