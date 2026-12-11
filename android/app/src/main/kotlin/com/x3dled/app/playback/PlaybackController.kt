package com.x3dled.app.playback

import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.content.ContextCompat
import com.x3dled.app.data.TreeProfileStore
import com.x3dled.app.wled.ConnectionState
import com.x3dled.app.wled.WledRepository
import com.x3dled.core.anim.AnimationParams
import com.x3dled.core.anim.AnimationRegistry
import com.x3dled.core.anim.FlashlightAnimation
import com.x3dled.core.anim.ProjectionAnimation
import com.x3dled.core.flashlight.SentFrames
import com.x3dled.core.model.RgbBuffer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

data class PlaybackState(
    val isPlaying: Boolean = false,
    val selectedAnimationId: String = AnimationRegistry.all.first().id,
    val params: AnimationParams = AnimationParams(),
    val measuredFps: Double = 0.0,
    val isStreamingToWled: Boolean = false,
    val wledTargetName: String? = null,
    val latestRgb: ByteArray? = null,
    val frameSequence: Long = 0L,
    /** The projection animation is looking for the phone (the lock sweep is playing). */
    val isLocking: Boolean = false,
    /** What the last lock attempt said, for the user; null before any. */
    val lockMessage: String? = null,
    /** The flashlight's phone tracker, while it runs. */
    val aimStatus: AimStatus? = null,
    /** Record the flashlight tracker's camera frames (for testing). */
    val flashlightRecording: Boolean = false,
    /** Score the flashlight localizer's searches on the GPU (debug). */
    val flashlightGpu: Boolean = false
)

/**
 * Coordinates 60 FPS 3D animation evaluation, live UI preview updates, optional WLED DDP
 * transmission, and [AnimationPlaybackService] foreground persistence.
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
    private val aimSource: AimSource = FlashlightTracker(appContext),
    private val lockSource: LockSource = LockTracker(appContext)
) {
    private val _state = MutableStateFlow(PlaybackState())
    val state: StateFlow<PlaybackState> = _state.asStateFlow()

    private var renderJob: Job? = null

    @Volatile
    private var activeLoopToken: Any? = null
    private var simTimeSec: Double = 0.0

    init {
        aimSource.setStatusListener { st -> _state.update { it.copy(aimStatus = st) } }
        renderSingleFrame()
    }

    /** Starts or stops recording what the flashlight tracker sees (written while it runs). */
    fun setFlashlightRecording(on: Boolean) {
        _state.update { it.copy(flashlightRecording = on) }
        aimSource.setRecording(on)
    }

    fun setFlashlightGpu(on: Boolean) {
        _state.update { it.copy(flashlightGpu = on) }
        aimSource.setUseGpu(on)
    }

    fun selectAnimation(animationId: String) {
        if (animationId == _state.value.selectedAnimationId) return
        cancelLock()
        AnimationRegistry.byId(animationId).reset()
        _state.update { it.copy(selectedAnimationId = animationId) }
        syncAimSource()
        renderSingleFrame()
    }

    /** Runs the phone tracker only while the flashlight animation is actually playing. */
    private fun syncAimSource() {
        val s = _state.value
        // The lock needs the camera to itself.
        if (s.isPlaying && !s.isLocking && s.selectedAnimationId == FlashlightAnimation.id) {
            aimSource.start(treeProfileStore.activeProfile.value.cloud)
        } else {
            aimSource.stop()
        }
    }

    /**
     * Finds where the phone is: plays the lock sweep on the tree while the camera watches it. The
     * projection then shows its picture for that viewpoint; the flashlight starts its beam from
     * there and with the sensor's heading matched to the tree's.
     */
    fun startLock() {
        val id = _state.value.selectedAnimationId
        if ((id != ProjectionAnimation.id && id != FlashlightAnimation.id) || _state.value.isLocking) return
        _state.update { it.copy(isLocking = true, lockMessage = "Locking: hold the phone still on the tree...") }
        if (!_state.value.isPlaying) play()
        syncAimSource()
        lockSource.lock(treeProfileStore.activeProfile.value.cloud) { outcome ->
            val r = outcome.result
            if (outcome.success && r != null) {
                if (id == ProjectionAnimation.id) ProjectionAnimation.eye = r.eye
                val yaw = r.yawRad
                if (id == FlashlightAnimation.id && yaw != null) aimSource.calibrate(r.eye, yaw)
            }
            _state.update { it.copy(isLocking = false, lockMessage = outcome.message) }
            syncAimSource()
        }
    }

    fun updateParams(transform: (AnimationParams) -> AnimationParams) {
        _state.update { it.copy(params = transform(it.params)) }
        if (!_state.value.isPlaying) {
            renderSingleFrame()
        }
    }

    fun togglePlayPause() {
        if (_state.value.isPlaying) pause() else play()
    }

    fun play(notifyService: Boolean = true) {
        if (_state.value.isPlaying && renderJob?.isActive == true) return
        val conn = wledRepository.connectionState.value as? ConnectionState.Connected
        val client = wledRepository.currentClient()
        _state.update {
            it.copy(
                isPlaying = true,
                isStreamingToWled = client != null,
                wledTargetName = conn?.device?.name
            )
        }
        if (simTimeSec == 0.0) AnimationRegistry.byId(_state.value.selectedAnimationId).reset()
        startRenderLoop()
        syncAimSource()
        if (notifyService && conn != null) {
            startServiceHook(appContext, AnimationPlaybackService.startIntent(appContext))
        }
    }

    fun pause(notifyService: Boolean = true) {
        val wasPlaying = _state.value.isPlaying || renderJob != null
        activeLoopToken = null
        renderJob?.cancel()
        renderJob = null
        _state.update { it.copy(isPlaying = false, measuredFps = 0.0) }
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

    fun stop(notifyService: Boolean = true) {
        cancelLock()
        activeLoopToken = null
        renderJob?.cancel()
        renderJob = null
        simTimeSec = 0.0
        aimSource.stop()
        AnimationRegistry.byId(_state.value.selectedAnimationId).reset()
        _state.update {
            it.copy(
                isPlaying = false,
                measuredFps = 0.0,
                isStreamingToWled = false,
                wledTargetName = null
            )
        }
        renderSingleFrame()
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

    fun renderSingleFrame() {
        val cloud = treeProfileStore.activeProfile.value.cloud
        val anim = AnimationRegistry.byId(_state.value.selectedAnimationId)
        val params = _state.value.params
        val buf = RgbBuffer(cloud.ledCount)
        anim.render(cloud, simTimeSec, params, buf)
        _state.update { prev ->
            prev.copy(
                latestRgb = buf.bytes.copyOf(),
                frameSequence = prev.frameSequence + 1L
            )
        }
    }

    private fun startRenderLoop() {
        renderJob?.cancel()
        val loopToken = Any()
        activeLoopToken = loopToken
        renderJob =
            scope.launch(Dispatchers.Default) {
                val connState = wledRepository.connectionState.value
                val client = wledRepository.currentClient()
                if (client != null && connState is ConnectionState.Connected) {
                    client.enableLiveStream().onFailure { err ->
                        Log.w("PlaybackController", "enableLiveStream failed: ${err.message}")
                    }
                }

                var rgbBuffer = RgbBuffer(treeProfileStore.activeProfile.value.cloud.ledCount)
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
                    }
                    val curState = _state.value
                    val anim = AnimationRegistry.byId(curState.selectedAnimationId)
                    anim.render(cloud, simTimeSec, curState.params, rgbBuffer)
                    // What the tree is told to show, and when: the phone tracker matches camera frames to it.
                    SentFrames.record(System.nanoTime(), rgbBuffer.bytes)

                    val liveClient = wledRepository.currentClient()
                    val liveConn =
                        wledRepository.connectionState.value as? ConnectionState.Connected
                    if (liveClient != null) {
                        liveClient.sendFrame(rgbBuffer).onFailure { err ->
                            if (sendFailures == 0L || sendFailures % 60L == 0L) {
                                Log.w("PlaybackController", "DDP sendFrame failed: ${err.message}")
                            }
                            sendFailures++
                        }
                    }

                    _state.update { prev ->
                        if (activeLoopToken !== loopToken) {
                            prev
                        } else {
                            prev.copy(
                                isPlaying = true,
                                measuredFps = emaFps,
                                isStreamingToWled = liveClient != null,
                                wledTargetName = liveConn?.device?.name,
                                latestRgb = rgbBuffer.bytes.copyOf(),
                                frameSequence = prev.frameSequence + 1L
                            )
                        }
                    }
                    delay(16L)
                }
            }
    }
}
