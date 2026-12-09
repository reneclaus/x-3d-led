package com.x3dled.app.scan

import android.content.Context
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.x3dled.app.wled.WledRepository
import com.x3dled.core.model.CameraIntrinsics
import com.x3dled.core.model.CameraPose
import com.x3dled.core.model.GrayscaleFrame
import com.x3dled.core.model.ScanSession
import com.x3dled.core.recon.ReconstructionStage
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [35])
class ScanOrchestratorLiveTest {
    private class FakeLiveFrameSource(
        private val scope: CoroutineScope,
        private val targetFrames: Int = 20
    ) : FramePoseSource {
        private val _frames = MutableSharedFlow<CapturedFrame>(extraBufferCapacity = 32)
        override val frames: Flow<CapturedFrame> = _frames.asSharedFlow()
        private var emitJob: Job? = null

        override suspend fun start() {
            val intr = CameraIntrinsics(64, 48, 50.0, 50.0, 32.0, 24.0)
            emitJob =
                scope.launch(Dispatchers.Default) {
                    for (i in 0 until targetFrames) {
                        if (!isActive) break
                        val luma = ByteArray(intr.width * intr.height) { 12.toByte() }
                        _frames.tryEmit(
                            CapturedFrame(
                                frameIndex = i,
                                timestampMs = i * 33.0,
                                pose = CameraPose.IDENTITY,
                                intrinsics = intr,
                                image = GrayscaleFrame(intr.width, intr.height, luma)
                            )
                        )
                        delay(5L)
                    }
                }
        }

        override suspend fun stop() {
            emitJob?.cancel()
            emitJob = null
        }
    }

    @Test
    fun liveRecordingExportsPngsOffMainThreadAndWritesSessionJson() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val repo = WledRepository()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val orchestrator = ScanOrchestrator(ctx, repo, scope)
        val source = FakeLiveFrameSource(scope, targetFrames = 20)

        try {
            runBlocking {
                repo.connectDemo(32).getOrThrow()
                orchestrator.startLiveScan(source = source, recordRawSession = true)

                val deadline = System.currentTimeMillis() + 5_000L
                while (orchestrator.diagnostics.value.frameCount < 18 &&
                    System.currentTimeMillis() < deadline
                ) {
                    org.robolectric.shadows.ShadowLooper.idleMainLooper()
                    delay(15L)
                }
                assertTrue(
                    "Expected >= 18 captured frames, got ${orchestrator.diagnostics.value.frameCount}",
                    orchestrator.diagnostics.value.frameCount >= 18
                )

                var savingOffMainCount = 0
                var savingOnMainCount = 0
                val mainThread = Looper.getMainLooper().thread
                assertTrue(Thread.currentThread() === mainThread)

                val res =
                    orchestrator.stopAndReconstruct { stage, _ ->
                        if (stage == ReconstructionStage.SAVING_RECORDING) {
                            if (Thread.currentThread() === mainThread) {
                                savingOnMainCount++
                            } else {
                                savingOffMainCount++
                            }
                        }
                    }
                assertTrue(
                    "Expected reconstruction result, err=${res.exceptionOrNull()}",
                    res.isSuccess
                )
                assertTrue("Expected SAVING_RECORDING stage to run", savingOffMainCount > 0)
                assertEquals(
                    "Recording PNG export must never run on the main thread",
                    0,
                    savingOnMainCount
                )

                val recordedPath = orchestrator.lastRecordedDir()
                assertNotNull(recordedPath)
                val dir = File(recordedPath!!)
                assertTrue(File(dir, "session.json").exists())
                val pngCount =
                    File(dir, "frames")
                        .listFiles { f -> f.name.endsWith(".png") }
                        ?.size
                        ?: 0
                assertTrue("Expected >= 18 PNGs exported, got $pngCount", pngCount >= 18)
            }
        } finally {
            orchestrator.releaseResources()
            runBlocking { repo.disconnect() }
            scope.cancel()
        }
    }

    /** Emits blank frames in real time plus a few short-exposure frames between them. */
    private class FakeExperimentSource(
        private val scope: CoroutineScope,
        private val sessionStartMonoNs: () -> Long
    ) : FramePoseSource {
        private val _frames = MutableSharedFlow<CapturedFrame>(extraBufferCapacity = 32)
        override val frames: Flow<CapturedFrame> = _frames.asSharedFlow()
        private val shortFlow = MutableSharedFlow<ShortExposureCapture>(replay = 3)
        override val shortExposureFrames: Flow<ShortExposureCapture> = shortFlow.asSharedFlow()
        override val usesSharedCamera: Boolean = true
        private var emitJob: Job? = null

        override suspend fun start() {
            val intr = CameraIntrinsics(64, 48, 50.0, 50.0, 32.0, 24.0)
            fun image() = GrayscaleFrame(intr.width, intr.height, ByteArray(64 * 48) { 12 })
            emitJob =
                scope.launch(Dispatchers.Default) {
                    var i = 0
                    while (isActive) {
                        val nowMs = (System.nanoTime() - sessionStartMonoNs()) / 1e6
                        _frames.tryEmit(
                            CapturedFrame(
                                frameIndex = i,
                                timestampMs = nowMs,
                                pose = CameraPose(i * 0.01, 0.0, 0.0, 0.0, 0.0, 0.0, 1.0),
                                intrinsics = intr,
                                image = image(),
                                exposureTimeNs = 16_000_000L,
                                sensitivityIso = 400
                            )
                        )
                        if (i in 3..5) {
                            shortFlow.tryEmit(
                                ShortExposureCapture(
                                    timestampMs = nowMs + 16.5,
                                    sensorTimestampNs = i * 33_000_000L,
                                    image = image(),
                                    burstId = 0,
                                    burstIndex = i - 3,
                                    evStops = 2.0,
                                    requestedExposureTimeNs = 4_000_000L,
                                    requestedSensitivityIso = 400,
                                    referenceExposureTimeNs = 16_000_000L,
                                    referenceSensitivityIso = 400,
                                    exposureTimeNs = 4_000_000L,
                                    sensitivityIso = 400,
                                    frameDurationNs = 33_333_333L
                                )
                            )
                        }
                        i++
                        delay(33L)
                    }
                }
        }

        override suspend fun stop() {
            emitJob?.cancel()
            emitJob = null
        }
    }

    @Test
    fun experimentsRecordBrightnessCalibrationAndShortExposureFrames() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val repo = WledRepository()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val orchestrator = ScanOrchestrator(ctx, repo, scope)
        val source = FakeExperimentSource(scope, orchestrator.sessionStartMonoNsProvider)

        try {
            runBlocking {
                repo.connectDemo(32).getOrThrow()
                orchestrator.startLiveScan(
                    source = source,
                    recordRawSession = true,
                    experiments =
                    ScanExperimentOptions(brightnessCalibration = true, shortExposureCapture = true)
                )

                // Wait for the calibration to start and finish (status message reports it).
                var sawCalibration = false
                val deadline = System.currentTimeMillis() + 20_000L
                while (System.currentTimeMillis() < deadline) {
                    org.robolectric.shadows.ShadowLooper.idleMainLooper()
                    val calibrating =
                        orchestrator.diagnostics.value.statusMessage.contains("LED brightness")
                    if (calibrating) sawCalibration = true
                    if (sawCalibration && !calibrating) break
                    delay(20L)
                }
                assertTrue("Brightness calibration never reported progress", sawCalibration)

                val res = orchestrator.stopAndReconstruct { _, _ -> }
                assertTrue("Reconstruction failed: ${res.exceptionOrNull()}", res.isSuccess)

                val dir = File(orchestrator.lastRecordedDir()!!)
                val session =
                    ScanSession.jsonFormat.decodeFromString(
                        ScanSession.serializer(),
                        File(dir, "session.json").readText()
                    )
                val exp = session.experiments
                assertNotNull(exp)
                assertTrue(
                    exp!!.sharedCamera && exp.brightnessCalibration && exp.shortExposureCapture
                )

                val cal = session.brightnessCalibration
                assertNotNull(cal)
                // Blank frames show no LEDs: one inconclusive step per color class and density.
                assertEquals(8, cal!!.steps.size)
                assertTrue(cal.steps.all { it.outcome == "NO_DATA" })
                assertEquals(setOf("WHITE", "ORANGE", "MAGENTA", "GREEN"), cal.levels.keys)
                assertTrue(cal.levels.values.all { it == 1.0 })
                assertTrue(cal.steps.any { it.medianExposureTimeNs == 16_000_000L })

                assertTrue(session.frames.all { it.exposureTimeNs == 16_000_000L })
                assertEquals(3, session.shortExposureFrames.size)
                for (sf in session.shortExposureFrames) {
                    assertTrue(sf.imagePath.startsWith("short_frames/"))
                    assertTrue(File(dir, sf.imagePath).exists())
                    assertTrue(sf.poseInterpolated)
                    assertFalse(sf.pose == null)
                }
            }
        } finally {
            orchestrator.releaseResources()
            runBlocking { repo.disconnect() }
            scope.cancel()
        }
    }
}
