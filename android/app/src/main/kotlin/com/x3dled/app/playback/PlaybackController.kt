package com.x3dled.app.playback

import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.content.ContextCompat
import com.x3dled.app.data.AnimationSettingsStore
import com.x3dled.app.data.TreeProfileStore
import com.x3dled.app.ui.components.TreeDiorama
import com.x3dled.app.wled.ConnectionState
import com.x3dled.app.wled.WledRepository
import com.x3dled.core.anim.AnimationParams
import com.x3dled.core.anim.AnimationRegistry
import com.x3dled.core.anim.LedAnimation
import com.x3dled.core.anim.PreviewBoost
import com.x3dled.core.anim.ProjectionAnimation
import com.x3dled.core.anim.TouchAnimation
import com.x3dled.core.model.LedCloud
import com.x3dled.core.model.RgbBuffer
import com.x3dled.core.phonetrack.SentFrames
import com.x3dled.core.wled.LinkPacer
import com.x3dled.core.wled.WledClient
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

data class PlaybackState(
    /** Frames go to the WLED tree. The 3D view on the Play page animates either way. */
    val isPlaying: Boolean = false,
    val selectedAnimationId: String = AnimationRegistry.all.first().id,
    /** Each animation's own settings, by animation id; one missing has the defaults. */
    val paramsById: Map<String, AnimationParams> = emptyMap(),
    val measuredFps: Double = 0.0,
    val isStreamingToWled: Boolean = false,
    val wledTargetName: String? = null,
    val latestRgb: ByteArray? = null,
    val frameSequence: Long = 0L,
    /** The projection animation is looking for the phone (the lock sweep is playing). */
    val isLocking: Boolean = false,
    /** What the last lock attempt said, for the user; null before any. */
    val lockMessage: String? = null,
    /** The phone tracker, while it runs. */
    val aimStatus: AimStatus? = null,
    /** Record the phone tracker's camera frames (for testing). */
    val flashlightRecording: Boolean = false,
    /** What the Wi-Fi to the tree is doing to the stream ([LinkPacer.note]); null when nothing. */
    val linkNote: String? = null
) {
    /** The selected animation's settings. */
    val params: AnimationParams
        get() = paramsFor(selectedAnimationId)

    fun paramsFor(animationId: String): AnimationParams =
        paramsById[animationId] ?: AnimationRegistry.byId(animationId).defaults
}

/**
 * Runs the selected animation at 60 FPS. The frames feed the Play page's 3D view while it is on
 * screen ([setPreviewVisible]) and go to the WLED tree over DDP while playing ([play], which needs
 * a connected controller), kept alive in the background by [AnimationPlaybackService].
 *
 * The view gets its own render: at full brightness, lifted by [PreviewBoost] so faint patterns
 * show, and seen from the view's camera ([previewEye]). The tree's frame uses the settings as set.
 */
class PlaybackController(
    private val appContext: Context,
    private val treeProfileStore: TreeProfileStore,
    private val wledRepository: WledRepository,
    private val startServiceHook: (Context, Intent) -> Unit = { ctx, intent ->
        runCatching { ContextCompat.startForegroundService(ctx, intent) }
    },
    private val stopServiceHook: (Context, Intent) -> Unit = { ctx, intent ->
        runCatching { ctx.stopService(intent) }
    },
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    /**
     * The phone tracker for every animation that follows the phone ([LedAnimation.usesPhonePose]:
     * Flashlight, Depth Slice, the projected GIF, the beam games).
     */
    private val phoneTracker: AimSource = PhoneTracker(appContext),
    private val lockSource: LockSource = LockTracker(appContext),
    private val settingsStore: AnimationSettingsStore =
        AnimationSettingsStore(File(appContext.filesDir, AnimationSettingsStore.FILE_NAME)),
    /** Where the 3D view's camera is, in the tree's frame. */
    private val previewEye: (LedCloud) -> DoubleArray = TreeDiorama::cameraEye
) {
    private val _state = MutableStateFlow(PlaybackState(paramsById = settingsStore.load()))
    val state: StateFlow<PlaybackState> = _state.asStateFlow()

    private var renderJob: Job? = null
    private var pendingPin: Pair<DoubleArray, Double>? = null
    private var saveJob: Job? = null

    /** The Play page's 3D view is on screen, so frames are rendered even when not playing. */
    @Volatile
    private var previewVisible = false

    @Volatile
    private var activeLoopToken: Any? = null

    /** When a frame last went to the tree; a start long after it warms the link up first. */
    @Volatile
    private var lastSentNs = Long.MIN_VALUE
    private var simTimeSec: Double = 0.0

    init {
        phoneTracker.setStatusListener { st -> _state.update { it.copy(aimStatus = st) } }
        renderSingleFrame()
    }

    /** Starts or stops recording what the phone tracker sees (written while it runs). */
    fun setFlashlightRecording(on: Boolean) {
        _state.update { it.copy(flashlightRecording = on) }
        phoneTracker.setRecording(on)
    }

    fun selectAnimation(animationId: String) {
        if (animationId == _state.value.selectedAnimationId) return
        cancelLock()
        AnimationRegistry.byId(animationId).reset()
        _state.update { it.copy(selectedAnimationId = animationId) }
        syncAimSource()
        renderSingleFrame()
    }

    /** The Play page shows (true) or hides (false) its 3D view: it animates only while shown. */
    fun setPreviewVisible(visible: Boolean) {
        if (previewVisible == visible) return
        previewVisible = visible
        syncRenderLoop()
    }

    /** Whether there is a WLED controller to play on. */
    private fun hasController(): Boolean =
        wledRepository.currentClient() != null &&
            wledRepository.connectionState.value is ConnectionState.Connected

    /**
     * Runs the phone tracker only while an animation that follows the phone is actually playing
     * (it keeps running, and keeps its fix, when switching between two of those).
     */
    private fun syncAimSource() {
        val s = _state.value
        // The lock needs the camera to itself.
        val on = s.isPlaying && !s.isLocking
        if (on && AnimationRegistry.byId(s.selectedAnimationId).usesPhonePose) {
            phoneTracker.start(treeProfileStore.activeProfile.value.cloud)
        } else {
            phoneTracker.stop()
        }
    }

    /**
     * A finger went down on (true) or lifted from (false) the Play page's 3D view: passed to the
     * selected animation if it is played by touch ([TouchAnimation]).
     */
    fun setTouch(down: Boolean) {
        (AnimationRegistry.byId(_state.value.selectedAnimationId) as? TouchAnimation)?.onPress(down)
    }

    /** A short touch on the Play page's 3D view that lifted without moving: passed to the selected animation if it is played by touch. */
    fun tap() {
        (AnimationRegistry.byId(_state.value.selectedAnimationId) as? TouchAnimation)?.onTap()
    }

    /**
     * Finds where the phone is: plays the lock sweep on the tree while the camera watches it. The
     * projection then shows its picture for that viewpoint; the phone tracker starts from there,
     * with the sensor's heading matched to the tree's.
     */
    fun startLock() {
        val id = _state.value.selectedAnimationId
        val followsPhone = AnimationRegistry.byId(id).usesPhonePose
        if ((id != ProjectionAnimation.id && !followsPhone) || _state.value.isLocking) return
        if (!_state.value.isPlaying && !hasController()) {
            _state.update { it.copy(lockMessage = "Connect to the tree's WLED controller first.") }
            return
        }
        _state.update { it.copy(isLocking = true, lockMessage = "Locking: hold the phone still on the tree...") }
        if (!_state.value.isPlaying) play()
        syncAimSource()
        lockSource.lock(treeProfileStore.activeProfile.value.cloud) { outcome ->
            val r = outcome.result
            if (outcome.success && r != null) {
                if (id == ProjectionAnimation.id) ProjectionAnimation.eye = r.eye
                val yaw = r.yawRad
                if (followsPhone && yaw != null) pendingPin = r.eye to yaw
            }
            _state.update { it.copy(isLocking = false, lockMessage = outcome.message) }
            syncAimSource()
            // The phone tracker starts afresh after the lock: pin it once it runs.
            pendingPin?.let { (eye, yaw) -> phoneTracker.calibrate(eye, yaw) }
            pendingPin = null
        }
    }

    /** Changes the selected animation's settings; the others keep theirs. */
    fun updateParams(transform: (AnimationParams) -> AnimationParams) {
        _state.update {
            it.copy(paramsById = it.paramsById + (it.selectedAnimationId to transform(it.params)))
        }
        renderSingleFrame()
        saveSettingsSoon()
    }

    /** Writes the settings once a slider has stopped moving for a moment. */
    private fun saveSettingsSoon() {
        saveJob?.cancel()
        saveJob =
            scope.launch(Dispatchers.IO) {
                delay(SAVE_DELAY_MS)
                settingsStore.save(_state.value.paramsById)
            }
    }

    fun togglePlayPause() {
        if (_state.value.isPlaying) pause() else play()
    }

    /** Starts sending the animation to the tree; does nothing without a connected controller. */
    fun play(notifyService: Boolean = true) {
        if (_state.value.isPlaying && renderJob?.isActive == true) return
        if (!hasController()) return
        val conn = wledRepository.connectionState.value as? ConnectionState.Connected
        _state.update {
            it.copy(
                isPlaying = true,
                isStreamingToWled = true,
                wledTargetName = conn?.device?.name
            )
        }
        syncRenderLoop()
        syncAimSource()
        if (notifyService && conn != null) {
            startServiceHook(appContext, AnimationPlaybackService.startIntent(appContext))
        }
    }

    /** Stops sending to the tree, which keeps the last frame; the 3D view carries on. */
    fun pause(notifyService: Boolean = true) {
        val wasPlaying = _state.value.isPlaying
        _state.update { it.copy(isPlaying = false, isStreamingToWled = false, linkNote = null) }
        syncRenderLoop()
        syncAimSource()
        val conn = wledRepository.connectionState.value as? ConnectionState.Connected
        if (notifyService && wasPlaying && conn != null) {
            startServiceHook(appContext, AnimationPlaybackService.pauseIntent(appContext))
        }
    }

    private fun cancelLock() {
        if (_state.value.isLocking) {
            lockSource.cancel()
            _state.update { it.copy(isLocking = false) }
            syncAimSource()
        }
    }

    /** Stops sending to the tree and hands it back to WLED's own effects; the 3D view carries on. */
    fun stop(notifyService: Boolean = true) {
        cancelLock()
        phoneTracker.stop()
        _state.update {
            it.copy(
                isPlaying = false,
                isStreamingToWled = false,
                wledTargetName = null,
                linkNote = null
            )
        }
        syncRenderLoop()
        scope.launch(Dispatchers.IO) {
            wledRepository.currentClient()?.releaseLiveOverride()
        }
        if (notifyService) {
            stopServiceHook(appContext, AnimationPlaybackService.stopIntent(appContext))
        }
    }

    /**
     * Releases WLED live override (`lor=0`) cleanly when the foreground service is torn down.
     */
    fun releaseWledSync() {
        scope.launch(Dispatchers.IO) {
            wledRepository.currentClient()?.releaseLiveOverride()
        }
    }

    /** Renders one frame for the view when the loop is not running (it would draw the change itself). */
    fun renderSingleFrame() {
        if (renderJob?.isActive == true) return
        val cloud = treeProfileStore.activeProfile.value.cloud
        val anim = AnimationRegistry.byId(_state.value.selectedAnimationId)
        val params = _state.value.params
        val buf = RgbBuffer(cloud.ledCount)
        renderForView(anim, cloud, simTimeSec, params, buf)
        _state.update { prev ->
            prev.copy(
                latestRgb = buf.bytes.copyOf(),
                frameSequence = prev.frameSequence + 1L
            )
        }
    }

    @Volatile
    private var eyeFor: Pair<LedCloud, DoubleArray>? = null

    private fun eyeOf(cloud: LedCloud): DoubleArray =
        eyeFor?.takeIf { it.first === cloud }?.second ?: previewEye(cloud).also { eyeFor = cloud to it }

    /** The 3D view's frame: full brightness (the slider is for the tree), boosted, from the view's camera. */
    private fun renderForView(
        anim: LedAnimation,
        cloud: LedCloud,
        timeSec: Double,
        params: AnimationParams,
        out: RgbBuffer
    ) {
        anim.renderPreview(cloud, timeSec, params.copy(brightness = 1f), out, eyeOf(cloud))
        PreviewBoost.apply(out)
    }

    /**
     * A representative frame of [anim] with [params] for the 3D view, for the pages beside the
     * live one. It does not touch the playing animation's state unless [anim] is the playing one.
     */
    fun previewStill(anim: LedAnimation, cloud: LedCloud, params: AnimationParams): ByteArray {
        val buf = RgbBuffer(cloud.ledCount)
        renderForView(anim, cloud, 3.0, params, buf)
        anim.reset()
        return buf.bytes
    }

    /** The loop runs while the 3D view is on screen or the tree is playing. */
    @Synchronized
    private fun syncRenderLoop() {
        val wanted = previewVisible || _state.value.isPlaying
        val running = renderJob?.isActive == true
        if (wanted && !running) {
            startRenderLoop()
        } else if (!wanted && running) {
            activeLoopToken = null
            renderJob?.cancel()
            renderJob = null
            _state.update { it.copy(measuredFps = 0.0) }
        }
    }

    private fun startRenderLoop() {
        renderJob?.cancel()
        val loopToken = Any()
        activeLoopToken = loopToken
        renderJob =
            scope.launch(Dispatchers.Default) {
                // The client live streaming was last switched on for; null while not playing.
                var streamingClient: WledClient? = null
                var probeJob: Job? = null
                // Holds the stream back when the Wi-Fi to the tree cannot keep up; one per stream.
                var linkPacer = LinkPacer()
                var rgbBuffer = RgbBuffer(treeProfileStore.activeProfile.value.cloud.ledCount)
                var viewBuffer = RgbBuffer(rgbBuffer.ledCount)
                var lastTickNs = System.nanoTime()
                var emaFps = 60.0
                var sendFailures = 0L

                while (isActive && activeLoopToken === loopToken) {
                    val nowNs = System.nanoTime()
                    val dtSec = ((nowNs - lastTickNs) / 1_000_000_000.0).coerceIn(0.001, 0.1)
                    lastTickNs = nowNs
                    simTimeSec += dtSec
                    val instFps = 1.0 / dtSec
                    emaFps = 0.9 * emaFps + 0.1 * instFps

                    val cloud = treeProfileStore.activeProfile.value.cloud
                    if (rgbBuffer.ledCount != cloud.ledCount) {
                        rgbBuffer = RgbBuffer(cloud.ledCount)
                        viewBuffer = RgbBuffer(cloud.ledCount)
                    }
                    val curState = _state.value
                    val anim = AnimationRegistry.byId(curState.selectedAnimationId)

                    val liveClient = if (curState.isPlaying) wledRepository.currentClient() else null
                    val liveConn =
                        wledRepository.connectionState.value as? ConnectionState.Connected
                    if (liveClient != null) {
                        anim.render(cloud, simTimeSec, curState.params, rgbBuffer)
                        if (streamingClient !== liveClient) {
                            streamingClient = liveClient
                            val warm = lastSentNs != Long.MIN_VALUE && nowNs - lastSentNs < WARM_LINK_NS
                            probeJob?.cancel()
                            val pacer = LinkPacer().also { it.start(nowNs, warm) }
                            linkPacer = pacer
                            probeJob = launch(Dispatchers.IO) { probeLink(liveClient, pacer) }
                            liveClient.enableLiveStream().onFailure { err ->
                                Log.w("PlaybackController", "enableLiveStream failed: ${err.message}")
                            }
                        }
                        val sendNs = System.nanoTime()
                        if (linkPacer.admit(sendNs)) {
                            lastSentNs = sendNs
                            // What the tree is told to show, and when: the phone tracker matches camera frames to it.
                            SentFrames.record(sendNs, rgbBuffer.bytes)
                            liveClient.sendFrame(rgbBuffer).onFailure { err ->
                                if (sendFailures == 0L || sendFailures % 60L == 0L) {
                                    Log.w("PlaybackController", "DDP sendFrame failed: ${err.message}")
                                }
                                sendFailures++
                            }
                        }
                    } else if (streamingClient != null) {
                        streamingClient = null
                        probeJob?.cancel()
                        probeJob = null
                    }
                    val viewRgb =
                        if (previewVisible) {
                            renderForView(anim, cloud, simTimeSec, curState.params, viewBuffer)
                            viewBuffer.bytes.copyOf()
                        } else {
                            null
                        }

                    _state.update { prev ->
                        if (activeLoopToken !== loopToken) {
                            prev
                        } else {
                            prev.copy(
                                measuredFps = emaFps,
                                isStreamingToWled = prev.isPlaying && liveClient != null,
                                wledTargetName = if (prev.isPlaying) liveConn?.device?.name else null,
                                latestRgb = viewRgb ?: prev.latestRgb,
                                frameSequence = prev.frameSequence + 1L,
                                linkNote = if (liveClient != null) linkPacer.note() else null
                            )
                        }
                    }
                    delay(16L)
                }
                probeJob?.cancel()
            }
    }

    /**
     * Pings the controller twice a second while streaming to it and tells [linkPacer] how long the
     * answers take (until cancelled).
     */
    private suspend fun probeLink(client: WledClient, linkPacer: LinkPacer) {
        var lastPhase: LinkPacer.Phase? = null
        var lastFps = -1.0
        while (currentCoroutineContext().isActive) {
            val t0 = System.nanoTime()
            val rtt = client.probeLatencyMs(WledClient.PROBE_TIMEOUT_MS)
            val tookMs = (System.nanoTime() - t0) / 1_000_000L
            if (rtt == null && tookMs < WledClient.PROBE_TIMEOUT_MS / 2) {
                // Failed at once: no ping here. The pacer streams as before.
                linkPacer.probeUnavailable()
                Log.i(LINK_TAG, "ping unavailable; streaming without pacing")
                return
            }
            linkPacer.onProbe(rtt)
            val phase = linkPacer.phase
            val fps = linkPacer.fps
            if (phase != lastPhase || fps != lastFps) {
                Log.i(LINK_TAG, "rtt=${rtt ?: "none"} ms -> $phase %.0f fps".format(fps))
                lastPhase = phase
                lastFps = fps
            }
            delay((PROBE_INTERVAL_MS - tookMs).coerceAtLeast(0L))
        }
    }

    private companion object {
        const val LINK_TAG = "WledLink"

        /** Probes of the link while streaming are this far apart. */
        const val PROBE_INTERVAL_MS = 500L

        /** Streaming that starts within this long of the last frame sent skips the warm-up. */
        const val WARM_LINK_NS = 60_000_000_000L
        const val SAVE_DELAY_MS = 400L
    }
}
