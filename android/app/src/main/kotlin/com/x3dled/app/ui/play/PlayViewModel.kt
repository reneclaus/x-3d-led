package com.x3dled.app.ui.play

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.x3dled.app.data.TreeProfile
import com.x3dled.app.data.TreeProfileStore
import com.x3dled.app.playback.PlaybackController
import com.x3dled.app.playback.PlaybackState
import com.x3dled.app.wled.ConnectionState
import com.x3dled.app.wled.WledRepository
import com.x3dled.core.anim.AnimationRegistry
import com.x3dled.core.anim.ColorPalette
import com.x3dled.core.anim.LedAnimation
import com.x3dled.core.anim.ParamSpec
import com.x3dled.core.anim.ProjectionAnimation
import com.x3dled.core.gif.GifDecoder
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlin.math.roundToInt

/** The longest side, in pixels, a projected GIF is shrunk to: LEDs are far coarser than that. */
private const val GIF_MAX_SIDE = 96

data class PlayUiState(
    val activeProfile: TreeProfile,
    val connectionState: ConnectionState,
    val playback: PlaybackState,
    val animations: List<LedAnimation> = AnimationRegistry.all,
    val palettes: List<ColorPalette> = ColorPalette.ALL
) {
    /** Play sends to the tree, so it needs a connected WLED controller (Stop always works). */
    val canPlay: Boolean
        get() = playback.isPlaying || connectionState is ConnectionState.Connected
}

/**
 * ViewModel for the Play page: the animated 3D view (always running while the page shows), each
 * animation's own settings, and Play / Stop, which sends the animation to the WLED tree.
 */
class PlayViewModel(
    treeProfileStore: TreeProfileStore,
    wledRepository: WledRepository,
    private val playbackController: PlaybackController
) : ViewModel() {
    val uiState: StateFlow<PlayUiState> =
        combine(
            treeProfileStore.activeProfile,
            wledRepository.connectionState,
            playbackController.state
        ) { profile, conn, pb ->
            PlayUiState(
                activeProfile = profile,
                connectionState = conn,
                playback = pb
            )
        }.stateIn(
            scope = viewModelScope,
            started = SharingStarted.Eagerly,
            initialValue =
            PlayUiState(
                activeProfile = treeProfileStore.activeProfile.value,
                connectionState = wledRepository.connectionState.value,
                playback = playbackController.state.value
            )
        )

    /**
     * [uiState] without the per-frame data (pixels, frame counter, FPS to the whole number), so
     * the screen around the tree is recomposed only when something it shows actually changes.
     */
    val screenState: StateFlow<PlayUiState> =
        uiState
            .map {
                it.copy(
                    playback =
                    it.playback.copy(
                        latestRgb = null,
                        frameSequence = 0L,
                        measuredFps = it.playback.measuredFps.roundToInt().toDouble()
                    )
                )
            }
            .distinctUntilChanged()
            .stateIn(viewModelScope, SharingStarted.Eagerly, uiState.value)

    /** The latest frame's pixels, for the tree canvas alone. */
    val liveRgb: StateFlow<ByteArray?> =
        playbackController.state
            .map { it.latestRgb }
            .stateIn(viewModelScope, SharingStarted.Eagerly, playbackController.state.value.latestRgb)

    /** The page's 3D view went on (true) or off (false) screen. */
    fun setPreviewVisible(visible: Boolean) {
        playbackController.setPreviewVisible(visible)
    }

    fun selectAnimation(animationId: String) {
        playbackController.selectAnimation(animationId)
    }

    fun selectPalette(paletteId: String) {
        playbackController.updateParams { it.copy(paletteId = paletteId) }
    }

    fun setBrightness(brightness: Float) {
        playbackController.updateParams { it.copy(brightness = brightness.coerceIn(0f, 1f)) }
    }

    fun setSpeed(speed: Float) {
        playbackController.updateParams { it.copy(speed = speed.coerceIn(0.1f, 3.0f)) }
    }

    fun setScale(scale: Float) {
        playbackController.updateParams { it.copy(scale = scale.coerceIn(0.3f, 3.0f)) }
    }

    fun setDensity(density: Float) {
        playbackController.updateParams { it.copy(density = density.coerceIn(0.05f, 1.0f)) }
    }

    fun setFireworkMaxSize(maxSize: Float) {
        playbackController.updateParams {
            it.copy(fireworkMaxSize = maxSize.coerceIn(0.15f, 1.20f))
        }
    }

    fun setFireworkFrequency(frequency: Float) {
        playbackController.updateParams {
            it.copy(fireworkFrequency = frequency.coerceIn(0.3f, 5.0f))
        }
    }

    fun setFireworkFadeWithSize(fadeWithSize: Boolean) {
        playbackController.updateParams { it.copy(fireworkFadeWithSize = fadeWithSize) }
    }

    /** Sets the parameter [spec] describes; sliders clamp to the spec's range, toggles take 0 or 1. */
    fun setParam(spec: ParamSpec, value: Float) {
        playbackController.updateParams { it.with(spec.key, value, spec) }
    }

    /** The one Play button: starts sending the animation to the tree, or stops it. */
    fun togglePlayStop() {
        if (playbackController.state.value.isPlaying) playbackController.stop() else playbackController.play()
    }

    /** Locks the projected picture to where the phone is now. */
    fun lockView() {
        playbackController.startLock()
    }

    fun setFlashlightRecording(on: Boolean) = playbackController.setFlashlightRecording(on)

    fun setFlashlightGpu(on: Boolean) = playbackController.setFlashlightGpu(on)

    /** Uses the GIF in [bytes] for the projection animation; false if it cannot be read. */
    fun setGif(bytes: ByteArray): Boolean {
        val gif = GifDecoder.decode(bytes)?.downscaled(GIF_MAX_SIDE) ?: return false
        ProjectionAnimation.gif = gif
        playbackController.renderSingleFrame()
        return true
    }

    fun togglePlayPause() {
        playbackController.togglePlayPause()
    }

    fun stop() {
        playbackController.stop()
    }
}
