package com.reneclaus.x3dled.app.scan

import android.content.Context
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.os.Build
import android.os.Process
import android.util.Log
import com.reneclaus.x3dled.app.util.WorkHint
import com.reneclaus.x3dled.core.colorscan.ColorCodeDecoder
import com.reneclaus.x3dled.core.colorscan.ColorModelParams
import com.reneclaus.x3dled.core.colorscan.ColorScanSession
import com.reneclaus.x3dled.core.colorscan.ColorScanTreeFrame
import com.reneclaus.x3dled.core.colorscan.LiveMapper
import com.reneclaus.x3dled.core.colorscan.ScanGuide
import com.reneclaus.x3dled.core.colorscan.ScanKeyframes
import com.reneclaus.x3dled.core.colorscan.TakeIo
import com.reneclaus.x3dled.core.colorscan.TreeSolve
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs

/**
 * Live color scan for one take (ALGORITHM_SCAN.md): LED steps from [ScanLedDriver] and GPU
 * blobs from [ScanGlPipeline] go, in arrival order, to one worker thread that runs the
 * [ColorScanSession] (tracker, color model, code decoder, keyframes). Steps are posted as they
 * are sent and a frame only reaches the worker ~2 frames after exposure, so every step a frame
 * can show is already known.
 *
 * Keyframes go, about a second after capture (once their labels have settled), to a
 * [LiveMapper] on a second thread that builds the 3D map as the user walks (DECISIONS.md S8);
 * LEDs it has localized are turned off except tracking anchors ([ledStates], DECISIONS.md S9). Once a
 * keyframe has a pose, the map lists for each of its unidentified blobs the few LEDs that can be
 * there, and the worker decodes the blob's track against just those (geometry-gated decoding,
 * DECISIONS.md S6). [solve] runs the final SfM once the take has stopped, starting from the live map.
 */
class LiveColorScan(
    /** For the worker's performance hint session (DECISIONS.md G7); none when null. */
    private val context: Context?,
    ledCount: Int,
    characteristics: CameraCharacteristics,
    private val streamW: Int,
    private val streamH: Int,
    /** Video frame rate, for the image-speed readout. */
    private val fps: Double,
    /** A rescan: the tree's earlier keyframes, solved together with this take's. */
    private val previous: ScanKeyframes? = null,
    /** [com.reneclaus.x3dled.core.colorscan.ColorScanSettings.anchorStride]; 0 keeps every LED lit. */
    private val anchorStride: Int = 4,
    /** A rescan: the tree's measured LED positions, which the live map starts from. */
    private val priorPoints: Map<Int, DoubleArray> = emptyMap(),
    /** The LED code being sent ([com.reneclaus.x3dled.core.colorscan.ColorCodePattern.schemeFor]). */
    code: String = com.reneclaus.x3dled.core.colorscan.ColorCodePattern.CODE_GOLAY,
    /**
     * The LED spacing (m) the final solve scales the map with ([com.reneclaus.x3dled.core.colorscan.TreeSize]);
     * the live map only uses it to show the guide in meters.
     */
    val neighborSpacingM: Double = ColorScanTreeFrame.DEFAULT_NEIGHBOR_SPACING_M,
    /** The scan's calibrated color model ([com.reneclaus.x3dled.core.colorscan.ColorCalibration]); null: the default. */
    colorModel: ColorModelParams? = null,
    /**
     * Added to camera timestamps to put them on the elapsedRealtimeNanos clock of the LED steps
     * and the IMU (0 when the camera's timestamp source is REALTIME).
     */
    private val cameraClockOffsetNs: Long = 0L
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
        /** Their LEDs, one per (u, v) pair. */
        val identifiedLeds: IntArray = IntArray(0),
        /** Every LED's [ColorScanSession.coverage] (empty until the first update). */
        val coverage: ByteArray = ByteArray(0),
        /** The live map for the guide views, once it has an up and a point. */
        val guide: ScanGuide? = null,
        /** Tree-frame azimuth the camera faces in the latest frame ([ScanGuide.viewAzimuth]), NaN if unknown. */
        val viewAzimuth: Double = Double.NaN,
        /** LEDs with enough views for 3D, identified but too few views, never identified. */
        val captured: Int = 0,
        val weak: Int = 0,
        val unseen: Int = 0,
        /** Where not-yet-captured LEDs should be in the latest frame: (u, v, radius) triples. */
        val hints: FloatArray = FloatArray(0),
        /** Live map: keyframes registered of those handed over, LEDs localized, LEDs turned off. */
        val mapRegistered: Int = 0,
        val mapKeyframes: Int = 0,
        val localized: Int = 0,
        val ledsOff: Int = 0,
        /** Age of the newest keyframe in the map when it was last updated, and that update's time. */
        val mapLagMs: Double = 0.0,
        val mapUpdateMs: Double = 0.0,
        val error: String? = null
    )

    private class FrameMeta(
        val tNs: Long,
        val exposureNs: Long,
        val skewNs: Long,
        val intr: FloatArray?
    )

    private val prior: Set<Int> = previous?.let { p -> (0 until p.ledCount).toSet() - p.needViews }.orEmpty()
    private val session = ColorScanSession(
        ledCount,
        ColorScanSession.Config(
            decoder = ColorCodeDecoder.Config.forCode(code).copy(frameHeight = streamH),
            priorCaptured = prior,
            colorModel = colorModel
        )
    )

    // Live map: created on the first frame (needs the focal length), fed from the worker thread,
    // updated on its own thread; [mapQueue] hands keyframes over.
    @Volatile private var mapper: LiveMapper? = null

    @Volatile private var mapFailed = false
    private val mapQueue = ConcurrentLinkedQueue<LiveMapper.Keyframe>()

    // Geometry-gated decoding (DECISIONS.md S6): the map thread lists the LEDs that can be at
    // each unidentified blob of a registered keyframe, the worker decodes the blob's track
    // against them, and identified blobs go back into the map.
    private val gateQueue = ConcurrentLinkedQueue<LiveMapper.GateRequest>()
    private val gateResults = ConcurrentLinkedQueue<LiveMapper.GateResult>()
    private val mapScheduled = AtomicBoolean(false)
    private val mapExec =
        Executors.newSingleThreadExecutor {
            Thread({
                Process.setThreadPriority(Process.THREAD_PRIORITY_DEFAULT)
                it.run()
            }, "ColorScanMap")
        }

    @Volatile private var lastFrameNs = 0L

    @Volatile private var mapStats = MapStats()

    /** The map thread's latest [ScanGuide], and when it was built (ns, [System.nanoTime]). */
    @Volatile private var guideNow: ScanGuide? = null
    private var guideBuiltNs = 0L

    private class MapStats(
        val registered: Int = 0,
        val keyframes: Int = 0,
        val localized: Int = 0,
        val off: Int = 0,
        val lagMs: Double = 0.0,
        val updateMs: Double = 0.0
    )

    /** Per-LED drive states for the LED driver (read every step); null until any LED is localized. */
    @Volatile private var ledStatesNow: ByteArray? = null

    fun ledStates(): ByteArray? = ledStatesNow
    private val layout = ColorScanSession.BlobLayout(TakeIo.BLOB_FIELDS)
    private val exec =
        Executors.newSingleThreadExecutor {
            Thread({
                Process.setThreadPriority(Process.THREAD_PRIORITY_DISPLAY)
                // Frames must keep up with the camera: in sunlight a frame can carry well over a
                // thousand blobs, more work than the system expects from this thread's load.
                hint = context?.let { c -> WorkHint.forThisThread(c, HINT_TARGET_NS) }
                try {
                    it.run()
                } finally {
                    hint?.close()
                }
            }, "ColorScan")
        }
    private val backlog = AtomicInteger(0)

    /** The worker's performance hint session (set and used on the worker only). */
    private var hint: WorkHint? = null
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
        val ts = (r.get(CaptureResult.SENSOR_TIMESTAMP) ?: return) + cameraClockOffsetNs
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
        post {
            val t0 = System.nanoTime()
            processFrame(fb)
            hint?.report(System.nanoTime() - t0)
        }
    }

    private fun post(task: () -> Unit) {
        backlog.incrementAndGet()
        try {
            exec.execute {
                try {
                    if (failed == null) task()
                } catch (t: Throwable) {
                    Log.e(TAG, "color scan", t)
                    failed = "Color scan: ${t.message}"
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
        while (true) {
            val q = gateQueue.poll() ?: break
            val led = session.gate(q.trackId, q.candidates)
            if (led >= 0) gateResults.add(LiveMapper.GateResult(q.keyframeId, led, q.x, q.y))
        }
        val res = session.onFrame(frame)
        frames++
        lastFrameNs = fb.timestampNs
        feedMapper(k.fx, fb.timestampNs)
        val inst = session.lastShiftPx * fps
        speedEma = if (frames == 1L) inst else 0.85 * speedEma + 0.15 * inst
        var nId = 0
        for (l in res.leds) if (l >= 0) nId++
        val uv = FloatArray(2 * nId)
        val ids = IntArray(nId)
        var j = 0
        for (i in 0 until frame.n) {
            if (res.leds[i] < 0) continue
            ids[j / 2] = res.leds[i]
            uv[j++] = frame.u[i]
            uv[j++] = frame.v[i]
        }
        val d = session.decoder
        // Coverage every 6th frame (10 Hz is plenty for the overlay).
        val prev = snapshot
        val cov = if (frames % 6 == 1L) session.coverageCounts() else null
        // Strand neighbors of an unlocalized LED may be dark: interpolate across anchors.
        val hints = if (cov != null) session.coverageHints(frame, res.leds, maxOf(3, anchorStride)) else prev.hints
        val guide = guideNow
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
                identifiedLeds = ids,
                coverage = if (cov != null) session.coverageStates() else prev.coverage,
                guide = guide,
                viewAzimuth = guide?.viewAzimuth(frame.worldFromCamera) ?: Double.NaN,
                captured = cov?.get(ColorScanSession.CAPTURED) ?: prev.captured,
                weak = cov?.get(ColorScanSession.WEAK) ?: prev.weak,
                unseen = cov?.get(ColorScanSession.UNSEEN) ?: prev.unseen,
                hints = hints,
                mapRegistered = mapStats.registered,
                mapKeyframes = mapStats.keyframes,
                localized = mapStats.localized,
                ledsOff = mapStats.off,
                mapLagMs = mapStats.lagMs,
                mapUpdateMs = mapStats.updateMs,
                error = failed
            )
    }

    /** Worker thread: hands keyframes whose labels have settled to the map thread. */
    private fun feedMapper(fx: Double, nowNs: Long) {
        if (mapFailed) return
        val m = mapper ?: LiveMapper(
            session.ledCount,
            fx,
            LiveMapper.Config(anchorStride = anchorStride, neighborSpacingM = neighborSpacingM),
            (previous?.takes ?: 0) * ScanKeyframes.TAKE_ID_STRIDE,
            prior,
            priorPoints.filterKeys { it in prior }
        ).also {
            mapper = it
            if (prior.isNotEmpty()) publish(it)
            if (prior.isNotEmpty()) updateGuide(it, force = true)
        }
        val kfs = m.takeKeyframes(session, nowNs)
        if (kfs.isEmpty()) return
        mapQueue.addAll(kfs)
        if (!mapScheduled.compareAndSet(false, true)) return
        try {
            mapExec.execute { runMapper(m) }
        } catch (_: RejectedExecutionException) {
            mapScheduled.set(false)
        }
    }

    /** Map thread: adds the queued keyframes and runs one update. */
    private fun runMapper(m: LiveMapper) {
        mapScheduled.set(false)
        try {
            var added = 0
            while (true) {
                val kf = mapQueue.poll() ?: break
                m.addKeyframe(kf)
                added++
            }
            val gated = ArrayList<LiveMapper.GateResult>()
            while (true) gated.add(gateResults.poll() ?: break)
            m.addGateResults(gated)
            if (added == 0 && gated.isEmpty()) return
            val t0 = System.nanoTime()
            val now = lastFrameNs
            val newly = m.update(now)
            gateQueue.addAll(m.gateRequests())
            val ms = (System.nanoTime() - t0) / 1e6
            if (newly.isNotEmpty() || session.liveLocalized == null) publish(m)
            updateGuide(m)
            mapStats = MapStats(
                m.registeredCount, m.keyframeCount, m.localizedCount, mapStats.off,
                (now - m.latestKeyframeNs) / 1e6, ms
            )
            if (ms > 500) Log.i(TAG, "map update %.0f ms (%d keyframes)".format(ms, m.keyframeCount))
        } catch (t: Throwable) {
            // The map only guides the scan: without it every LED is lit again and the final
            // solve starts from scratch.
            Log.e(TAG, "live map", t)
            mapFailed = true
            ledStatesNow = null
            session.liveLocalized = null
        }
    }

    /** Rebuilds the guide views' map, at most every [GUIDE_INTERVAL_NS] unless [force]d. */
    private fun updateGuide(m: LiveMapper, force: Boolean = false) {
        val now = System.nanoTime()
        if (!force && now - guideBuiltNs < GUIDE_INTERVAL_NS) return
        guideBuiltNs = now
        m.guide()?.let { guideNow = it }
    }

    /** Publishes the mapper's localized LEDs to coverage and its off mask to the LED driver. */
    private fun publish(m: LiveMapper) {
        if (m.registeredCount > 0 || prior.isNotEmpty()) session.liveLocalized = m.localized
        val states = m.driveStates()
        val off = states.count { it == com.reneclaus.x3dled.core.colorscan.ColorCodePattern.OFF }
        ledStatesNow = if (m.localizedCount > 0) states else null
        mapStats = MapStats(mapStats.registered, mapStats.keyframes, m.localizedCount, off, mapStats.lagMs, mapStats.updateMs)
    }

    /** Stops accepting input and waits for the queue to drain (any thread but the worker). */
    fun finish() {
        exec.shutdown()
        exec.awaitTermination(30, TimeUnit.SECONDS)
        mapExec.shutdown()
        mapExec.awaitTermination(30, TimeUnit.SECONDS)
    }

    /**
     * After [finish]: SfM on this take's keyframes, together with [previous] for a rescan (tens of
     * seconds on the phone, more for a rescan), scaled to meters with [neighborSpacingM].
     */
    fun solve(): TreeSolve {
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
        // Start from the live map (its poses and well-supported points; for a rescan it started
        // from the tree's map): seconds instead of minutes, and registration from scratch is
        // unreliable once LEDs have gone dark (HISTORY.md 6.31).
        val m = mapper?.takeIf { !mapFailed }
        return TreeSolve.solve(kfs, neighborSpacingM, seed = m?.seedOrNull(), seedMinPoints = m?.expectedPoints ?: 0)
    }

    /** Decoder statistics for the take's colorscan.json. */
    fun stats(): Map<String, Any> = mapOf(
        "identifiedLeds" to session.identifiedLedCount,
        "ledCount" to session.ledCount,
        "latencyMs" to session.decoder.latencyMs,
        "latencyLocked" to session.decoder.latencyLocked,
        "windowsAccepted" to session.decoder.windowsAccepted,
        "windowsScored" to session.decoder.windowsScored,
        "windowsSteady" to session.decoder.windowsSteady,
        "gatedTracks" to session.gatedTracks,
        "gateAttempts" to session.decoder.gateAttempts,
        "frames" to frames,
        "captured" to session.coverageCounts()[ColorScanSession.CAPTURED],
        "liveLocalized" to mapStats.localized,
        "liveRegistered" to mapStats.registered,
        "liveKeyframes" to mapStats.keyframes,
        "anchorStride" to anchorStride,
        "notCaptured" to
            (0 until session.ledCount).filter {
                session.coverage(it) !=
                    ColorScanSession.CAPTURED
            }.joinToString(","),
        "error" to (failed ?: "")
    )

    private companion object {
        const val TAG = "LiveColorScan"
        const val GUIDE_INTERVAL_NS = 500_000_000L

        /** Hint target per frame: well inside the 16.7 ms frame period at 60 fps (as PhoneTracker). */
        const val HINT_TARGET_NS = 12_000_000L
    }
}
