package com.x3dled.app.scan

import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.os.Build
import android.os.Process
import android.util.Log
import com.x3dled.core.colorscan.ColorScanSession
import com.x3dled.core.colorscan.ColorScanTreeFrame
import com.x3dled.core.colorscan.ScanKeyframes
import com.x3dled.core.colorscan.TakeIo
import com.x3dled.core.colorscan.TreeSolve
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs

/**
 * Live colour scan for one take (DECISIONS.md 6.22-6.25): LED steps from [ScanLedDriver] and GPU
 * blobs from [ScanGlPipeline] go, in arrival order, to one worker thread that runs the
 * [ColorScanSession] (tracker, colour model, code decoder, keyframes). Steps are posted as they
 * are sent and a frame only reaches the worker ~2 frames after exposure, so every step a frame
 * can show is already known. [solve] runs the SfM on the keyframes once the take has stopped.
 */
class LiveColorScan(
    ledCount: Int,
    characteristics: CameraCharacteristics,
    private val streamW: Int,
    private val streamH: Int,
    /** Video frame rate, for the image-speed readout. */
    private val fps: Double,
    /** A rescan: the tree's earlier keyframes, solved together with this take's. */
    private val previous: ScanKeyframes? = null
) {
    /** Numbers for the HUD; replaced after every frame. */
    data class Snapshot(
        val identified: Int = 0,
        val ledCount: Int = 0,
        val latencyMs: Double = 0.0,
        val latencyLocked: Boolean = false,
        val keyframes: Int = 0,
        val speedPxPerSec: Double = 0.0,
        val backlog: Int = 0,
        val frames: Long = 0,
        /** Latest frame's identified blobs as (u, v) pairs in sensor pixels. */
        val identifiedUv: FloatArray = FloatArray(0),
        /** LEDs with enough views for 3D, identified but too few views, never identified. */
        val captured: Int = 0,
        val weak: Int = 0,
        val unseen: Int = 0,
        /** Where not-yet-captured LEDs should be in the latest frame: (u, v, radius) triples. */
        val hints: FloatArray = FloatArray(0),
        val error: String? = null
    )

    private class FrameMeta(
        val tNs: Long,
        val exposureNs: Long,
        val skewNs: Long,
        val intr: FloatArray?
    )

    private val session =
        ColorScanSession(
            ledCount,
            ColorScanSession.Config(
                priorCaptured = previous?.let { p ->
                    (0 until p.ledCount).toSet() - p.needViews
                }.orEmpty()
            )
        )
    private val layout = ColorScanSession.BlobLayout(TakeIo.BLOB_FIELDS)
    private val exec =
        Executors.newSingleThreadExecutor {
            Thread({
                Process.setThreadPriority(Process.THREAD_PRIORITY_DISPLAY)
                it.run()
            }, "ColorScan")
        }
    private val backlog = AtomicInteger(0)
    private val activeW: Double
    private val activeH: Double
    private val androidDist: DoubleArray?
    private val staticIntr: FloatArray?
    private val sensorOrientation: Int =
        characteristics.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90

    // Game-rotation-vector samples (IMU thread appends, solve reads after finish).
    private val grvT = ArrayList<Long>()
    private val grvV = ArrayList<FloatArray>()

    // Capture-result metadata by sensor timestamp (written on the camera thread).
    private val metaRing = arrayOfNulls<FrameMeta>(64)
    private var metaNext = 0

    @Volatile var snapshot = Snapshot(ledCount = ledCount)
        private set

    private var speedEma = 0.0
    private var frames = 0L
    private var fxSum = 0.0
    private var fxCount = 0

    @Volatile private var failed: String? = null

    init {
        val active = characteristics.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
        activeW = active?.width()?.toDouble() ?: 4624.0
        activeH = active?.height()?.toDouble() ?: 3472.0
        androidDist =
            if (Build.VERSION.SDK_INT >= 28) {
                characteristics.get(CameraCharacteristics.LENS_DISTORTION)?.map {
                    it.toDouble()
                }?.toDoubleArray()
            } else {
                null
            }
        staticIntr = characteristics.get(CameraCharacteristics.LENS_INTRINSIC_CALIBRATION)
    }

    /** Driver thread. */
    fun onStepSent(step: Long, sendNs: Long, symbols: ByteArray) {
        post { session.onStepSent(step, sendNs, symbols) }
    }

    /** IMU thread: game rotation vector (kept at ~50 Hz for gravity and the coverage view spread). */
    fun onGameRotationVector(tNs: Long, values: FloatArray) {
        synchronized(grvT) {
            if (grvT.isNotEmpty() && tNs - grvT.last() < 20_000_000L) return
            grvT.add(tNs)
            grvV.add(values)
        }
    }

    /** Camera callback thread. */
    fun onCaptureResult(r: TotalCaptureResult) {
        val ts = r.get(CaptureResult.SENSOR_TIMESTAMP) ?: return
        val m =
            FrameMeta(
                ts,
                r.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: 0L,
                r.get(CaptureResult.SENSOR_ROLLING_SHUTTER_SKEW) ?: 0L,
                r.get(CaptureResult.LENS_INTRINSIC_CALIBRATION)
            )
        synchronized(metaRing) {
            metaRing[metaNext] = m
            metaNext = (metaNext + 1) % metaRing.size
        }
    }

    /** GL thread: one processed frame's blobs. */
    fun onFrame(fb: ScanGlPipeline.FrameBlobs) {
        post { processFrame(fb) }
    }

    private fun post(task: () -> Unit) {
        backlog.incrementAndGet()
        try {
            exec.execute {
                try {
                    if (failed == null) task()
                } catch (t: Throwable) {
                    Log.e(TAG, "colour scan", t)
                    failed = "Colour scan: ${t.message}"
                    snapshot = snapshot.copy(error = failed)
                } finally {
                    backlog.decrementAndGet()
                }
            }
        } catch (_: RejectedExecutionException) {
            backlog.decrementAndGet()
        }
    }

    private fun lookupMeta(ts: Long): FrameMeta? {
        synchronized(metaRing) {
            var best: FrameMeta? = null
            for (m in metaRing) {
                if (m == null) continue
                if (best == null || abs(m.tNs - ts) < abs(best.tNs - ts)) best = m
            }
            return best
        }
    }

    /** Camera -> world rotation from the game rotation vector nearest [t] (within 50 ms). */
    private fun orientationAt(t: Long): DoubleArray? {
        synchronized(grvT) {
            if (grvT.isEmpty()) return null
            var j = grvT.binarySearch(t).let {
                if (it <
                    0
                ) {
                    -it - 1
                } else {
                    it
                }
            }.coerceIn(0, grvT.size - 1)
            if (j > 0 && abs(grvT[j - 1] - t) < abs(grvT[j] - t)) j--
            return if (abs(grvT[j] - t) <
                50_000_000L
            ) {
                ColorScanTreeFrame.worldFromCamera(grvV[j], sensorOrientation)
            } else {
                null
            }
        }
    }

    private fun processFrame(fb: ScanGlPipeline.FrameBlobs) {
        val m = lookupMeta(fb.timestampNs)
        val intr = m?.intr ?: staticIntr
        val k =
            if (intr != null && intr.size >= 4) {
                ColorScanSession.Intrinsics.fromActiveArray(
                    intr[0].toDouble(), intr[1].toDouble(), intr[2].toDouble(), intr[3].toDouble(),
                    activeW, activeH, streamW, streamH, androidDist
                )
            } else {
                // No calibration: nominal ~70 degree horizontal field of view.
                ColorScanSession.Intrinsics(
                    1.43 * streamW / 2,
                    1.43 * streamW / 2,
                    streamW / 2.0,
                    streamH / 2.0
                )
            }
        fxSum += k.fx
        fxCount++
        val frame = layout.toFrame(
            fb.timestampNs,
            m?.exposureNs ?: 1_000_000L,
            m?.skewNs ?: 0L,
            fb.blobs,
            fb.nWritten,
            k,
            orientationAt(fb.timestampNs)
        )
        val res = session.onFrame(frame)
        frames++
        val inst = session.lastShiftPx * fps
        speedEma = if (frames == 1L) inst else 0.85 * speedEma + 0.15 * inst
        var nId = 0
        for (l in res.leds) if (l >= 0) nId++
        val uv = FloatArray(2 * nId)
        var j = 0
        for (i in 0 until frame.n) {
            if (res.leds[i] < 0) continue
            uv[j++] = frame.u[i]
            uv[j++] = frame.v[i]
        }
        val d = session.decoder
        // Coverage every 6th frame (10 Hz is plenty for the overlay).
        val prev = snapshot
        val cov = if (frames % 6 == 1L) session.coverageCounts() else null
        val hints = if (cov != null) session.coverageHints(frame, res.leds) else prev.hints
        snapshot =
            Snapshot(
                identified = session.identifiedLedCount,
                ledCount = session.ledCount,
                latencyMs = d.latencyMs,
                latencyLocked = d.latencyLocked,
                keyframes = session.keyframeCount,
                speedPxPerSec = speedEma,
                backlog = backlog.get(),
                frames = frames,
                identifiedUv = uv,
                captured = cov?.get(ColorScanSession.CAPTURED) ?: prev.captured,
                weak = cov?.get(ColorScanSession.WEAK) ?: prev.weak,
                unseen = cov?.get(ColorScanSession.UNSEEN) ?: prev.unseen,
                hints = hints,
                error = failed
            )
    }

    /** Stops accepting input and waits for the queue to drain (any thread but the worker). */
    fun finish() {
        exec.shutdown()
        exec.awaitTermination(30, TimeUnit.SECONDS)
    }

    /**
     * After [finish]: SfM on this take's keyframes, together with [previous] for a rescan (tens of
     * seconds on the phone, more for a rescan).
     */
    fun solve(
        neighbourSpacingM: Double = ColorScanTreeFrame.DEFAULT_NEIGHBOUR_SPACING_M
    ): TreeSolve {
        val fx = if (fxCount > 0) fxSum / fxCount else 1.43 * streamW / 2
        val gravity = HashMap<Long, DoubleArray>()
        synchronized(grvT) {
            if (grvT.isNotEmpty()) {
                for ((id, t) in session.keyframeTimes()) {
                    var j = grvT.binarySearch(t).let {
                        if (it <
                            0
                        ) {
                            -it - 1
                        } else {
                            it
                        }
                    }.coerceIn(0, grvT.size - 1)
                    if (j > 0 && abs(grvT[j - 1] - t) < abs(grvT[j] - t)) j--
                    if (abs(grvT[j] - t) < 50_000_000L) {
                        gravity[id] = ColorScanTreeFrame.gravityUpCamera(grvV[j], sensorOrientation)
                    }
                }
            }
        }
        val take = session.keyframes()
        val kfs =
            previous?.plusTake(take, gravity, fx)
                ?: ScanKeyframes.firstTake(session.ledCount, sensorOrientation, take, gravity, fx)
        return TreeSolve.solve(kfs, neighbourSpacingM)
    }

    /** Decoder statistics for the take's colorscan.json. */
    fun stats(): Map<String, Any> = mapOf(
        "identifiedLeds" to session.identifiedLedCount,
        "ledCount" to session.ledCount,
        "latencyMs" to session.decoder.latencyMs,
        "latencyLocked" to session.decoder.latencyLocked,
        "windowsAccepted" to session.decoder.windowsAccepted,
        "windowsScored" to session.decoder.windowsScored,
        "frames" to frames,
        "captured" to session.coverageCounts()[ColorScanSession.CAPTURED],
        "notCaptured" to
            (0 until session.ledCount).filter {
                session.coverage(it) !=
                    ColorScanSession.CAPTURED
            }.joinToString(","),
        "error" to (failed ?: "")
    )

    private companion object {
        const val TAG = "LiveColorScan"
    }
}
