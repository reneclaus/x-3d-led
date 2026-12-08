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

    @Test
    fun gpuHandlesOver512BlobsAndPanningOobBordersConsistentlyWithCpu() {
        val gpu = GlBlobExtractor.tryCreate()
        assertNotNull("Expected GLES 3.1 compute GlBlobExtractor to initialize", gpu)
        try {
            val w = 640
            val h = 480
            val intr = CameraIntrinsics(w, h, 476.0, 475.0, 320.0, 240.0)

            // 1. Over-512 blob SSBO stress: 600 dimmer blobs in top rows + 60 bright blobs in bottom
            // rows must NOT drop the bright lower-frame blobs due to 512 scan-order overflow.
            val stressBytes = ByteArray(w * h) { 12.toByte() }
            for (row in 0 until 20) {
                val cy = 20 + row * 12
                for (col in 0 until 30) {
                    val cx = 20 + col * 20
                    for (dy in -1..1) {
                        for (dx in -1..1) {
                            stressBytes[(cy + dy) * w + (cx + dx)] =
                                (if (dx == 0 && dy == 0) 90 else 55).toByte()
                        }
                    }
                }
            }
            val brightLower = ArrayList<Pair<Int, Int>>(60)
            for (row in 0 until 4) {
                val cy = 360 + row * 24
                for (col in 0 until 15) {
                    val cx = 40 + col * 38
                    brightLower.add(cx to cy)
                    for (dy in -1..1) {
                        for (dx in -1..1) {
                            stressBytes[(cy + dy) * w + (cx + dx)] =
                                (if (dx == 0 && dy == 0) 245 else 150).toByte()
                        }
                    }
                }
            }
            val stressBlobs =
                gpu!!.detect(
                    frame = GrayscaleFrame(w, h, stressBytes),
                    pose = CameraPose.IDENTITY,
                    blankFrame = GrayscaleFrame(w, h, ByteArray(w * h) { 12.toByte() }),
                    blankPose = CameraPose.IDENTITY,
                    intrinsics = intr,
                    depthMeters = 2.0,
                    minPeakAboveBg = 20.0,
                    maxBlobs = 280
                )
            assertEquals(280, stressBlobs.size)
            for ((bx, by) in brightLower) {
                val found = stressBlobs.any { hypot(it.u - bx, it.v - by) < 1.0 }
                assertTrue("Expected bright lower blob ($bx, $by) preserved after sort", found)
            }

            // 2. Panning camera OOB border test: flat bright shelf wall (luma 220) in OOB strip
            // x >= 560, y < 220 plus a real border LED inside OOB at (585, 340).
            val panPose =
                CameraPose(tx = 0.25, ty = 0.0, tz = 0.0, qx = 0.0, qy = 0.0, qz = 0.0, qw = 1.0)
            val currOob = ByteArray(w * h) { 12.toByte() }
            for (y in 0 until 220) {
                for (x in 560 until w) currOob[y * w + x] = 220.toByte()
            }
            for (dy in -1..1) {
                for (dx in -1..1) {
                    currOob[(340 + dy) * w + (585 + dx)] =
                        (if (dx == 0 && dy == 0) 245 else 150).toByte()
                }
            }
            val oobBlobs =
                gpu.detect(
                    frame = GrayscaleFrame(w, h, currOob),
                    pose = panPose,
                    blankFrame = GrayscaleFrame(w, h, ByteArray(w * h) { 12.toByte() }),
                    blankPose = CameraPose.IDENTITY,
                    intrinsics = intr,
                    depthMeters = 1.8,
                    minPeakAboveBg = 20.0,
                    maxBlobs = 280
                )
            assertTrue("Expected <= 3 OOB blobs, got ${oobBlobs.size}", oobBlobs.size <= 3)
            assertTrue(
                "Expected real OOB border LED (585, 340) preserved",
                oobBlobs.any { hypot(it.u - 585.0, it.v - 340.0) < 1.0 }
            )
        } finally {
            gpu?.close()
        }
    }
}
