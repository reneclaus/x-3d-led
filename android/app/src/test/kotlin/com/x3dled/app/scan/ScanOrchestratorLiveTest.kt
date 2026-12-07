package com.x3dled.app.scan

import android.content.Context
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.x3dled.app.wled.WledRepository
import com.x3dled.core.model.CameraIntrinsics
import com.x3dled.core.model.CameraPose
import com.x3dled.core.model.GrayscaleFrame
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
}
