package com.x3dled.app.scan

import android.graphics.BitmapFactory
import com.x3dled.core.model.GrayscaleFrame
import com.x3dled.core.model.ScanFrameMeta
import com.x3dled.core.model.ScanSession
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Replays either a [DemoScanBundle] or a recorded disk `ScanSession` directory as a [FramePoseSource].
 */
class ReplayFramePoseSource(
    val bundle: DemoScanBundle,
    private val scope: CoroutineScope,
    private val frameIntervalMs: Long = 16L
) : FramePoseSource {
    private val _frames = MutableSharedFlow<CapturedFrame>(extraBufferCapacity = 32)
    override val frames: Flow<CapturedFrame> = _frames.asSharedFlow()

    private var job: Job? = null

    override suspend fun start() {
        stop()
        job =
            scope.launch(Dispatchers.Default) {
                _frames.subscriptionCount.first { it > 0 }
                for (meta in bundle.session.frames) {
                    if (!isActive) break
                    val img = bundle.framesByPath[meta.imagePath] ?: continue
                    _frames.emit(
                        CapturedFrame(
                            frameIndex = meta.frameIndex,
                            timestampMs = meta.timestampMs,
                            pose = meta.pose,
                            intrinsics = bundle.session.intrinsics,
                            image = img,
                            trackingHealth = TrackingHealth.TRACKING
                        )
                    )
                    if (frameIntervalMs > 0L) delay(frameIntervalMs)
                }
            }
    }

    override suspend fun stop() {
        job?.cancel()
        job = null
    }

    companion object {
        fun fromDirectory(
            sessionDir: File,
            scope: CoroutineScope,
            frameIntervalMs: Long = 16L
        ): ReplayFramePoseSource {
            val sessionJson = File(sessionDir, "session.json").readText()
            val session =
                ScanSession.jsonFormat.decodeFromString(ScanSession.serializer(), sessionJson)
            val framesMap = LinkedHashMap<String, GrayscaleFrame>(session.frames.size)
            for (meta: ScanFrameMeta in session.frames) {
                val imgFile = File(sessionDir, meta.imagePath)
                if (!imgFile.exists()) continue
                val bmp = BitmapFactory.decodeFile(imgFile.absolutePath) ?: continue
                val w = bmp.width
                val h = bmp.height
                val pixels = IntArray(w * h)
                bmp.getPixels(pixels, 0, w, 0, 0, w, h)
                val luma =
                    ByteArray(w * h) { i ->
                        val px = pixels[i]
                        val r = (px ushr 16) and 0xFF
                        val g = (px ushr 8) and 0xFF
                        val b = px and 0xFF
                        ((77 * r + 150 * g + 29 * b) ushr 8).toByte()
                    }
                bmp.recycle()
                framesMap[meta.imagePath] = GrayscaleFrame(w, h, luma)
            }
            return ReplayFramePoseSource(
                bundle = DemoScanBundle(session = session, framesByPath = framesMap),
                scope = scope,
                frameIntervalMs = frameIntervalMs
            )
        }
    }
}
