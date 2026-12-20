package com.reneclaus.x3dled.app.ui.play

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.reneclaus.x3dled.app.data.GifLibrary
import com.reneclaus.x3dled.app.data.TreeProfile
import com.reneclaus.x3dled.app.data.TreeProfileStore
import com.reneclaus.x3dled.app.playback.PlaybackController
import com.reneclaus.x3dled.app.playback.PlaybackState
import com.reneclaus.x3dled.app.wled.ConnectionState
import com.reneclaus.x3dled.app.wled.WledRepository
import com.reneclaus.x3dled.core.anim.AnimationParams
import com.reneclaus.x3dled.core.anim.AnimationRegistry
import com.reneclaus.x3dled.core.anim.ColorPalette
import com.reneclaus.x3dled.core.anim.LedAnimation
import com.reneclaus.x3dled.core.anim.ParamSpec
import com.reneclaus.x3dled.core.anim.ProjectionAnimation
import com.reneclaus.x3dled.core.gif.GifFrames
import com.reneclaus.x3dled.core.model.LedCloud
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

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
    private val playbackController: PlaybackController,
    private val gifLibrary: GifLibrary = GifLibrary(null)
) : ViewModel() {
    /** The projection's recently picked GIFs (ids, newest first) and the one shown (null: built-in). */
    val recentGifs: StateFlow<List<String>> = gifLibrary.recent
    val selectedGif: StateFlow<String?> = gifLibrary.selected

    init {
        // Put the chosen picture back on the projection after a restart.
        val chosen = gifLibrary.selected.value
        if (chosen != null) {
            viewModelScope.launch(Dispatchers.IO) { gifLibrary.frames(chosen)?.let(::showGif) }
        }
    }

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

    /** Sets the palette chosen by the [ParamKind.PALETTE][com.reneclaus.x3dled.core.anim.ParamKind.PALETTE] parameter [key]. */
    fun selectPalette(key: String, paletteId: String) {
        playbackController.updateParams { it.withPalette(key, paletteId) }
    }

    /** Sets a color parameter's hue (0..360°) or saturation (0..1), at [key] ([ParamSpec.hueKey], [ParamSpec.saturationKey]). */
    fun setColorPart(key: String, value: Float) {
        val v = if (key.endsWith("Hue")) value.coerceIn(0f, 360f) else value.coerceIn(0f, 1f)
        playbackController.updateParams { it.with(key, v) }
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

    /** Locks the projected picture to where the phone is now, or unlocks it. */
    fun toggleViewLock() {
        playbackController.toggleViewLock()
    }

    /** A finger went down on (true) or lifted from (false) the button of an animation played with one. */
    fun setTouch(down: Boolean) = playbackController.setTouch(down)

    fun setFlashlightRecording(on: Boolean) = playbackController.setFlashlightRecording(on)


    /** Adds the GIF in [bytes] to the recent ones and shows it; false if it cannot be read. */
    suspend fun addGif(bytes: ByteArray): Boolean =
        withContext(Dispatchers.IO) {
            val id = gifLibrary.add(bytes) ?: return@withContext false
            gifLibrary.frames(id)?.let(::showGif) != null
        }

    /** Shows the recent GIF [id] (null: the built-in one). */
    fun selectGif(id: String?) {
        gifLibrary.select(id)
        viewModelScope.launch(Dispatchers.IO) { gifLibrary.frames(id)?.let(::showGif) }
    }

    /** A still of [animation] with [params] as the 3D view shows it, for the pages beside the live one. */
    fun previewStill(animation: LedAnimation, cloud: LedCloud, params: AnimationParams): ByteArray =
        playbackController.previewStill(animation, cloud, params)

    /** A thumbnail of [id] (null: the built-in GIF); blocks, so call it off the main thread. */
    fun gifThumbnail(id: String?): GifFrames? = gifLibrary.thumbnail(id)

    private fun showGif(frames: GifFrames) {
        ProjectionAnimation.gif = frames
        playbackController.renderSingleFrame()
    }

    fun togglePlayPause() {
        playbackController.togglePlayPause()
    }

    fun stop() {
        playbackController.stop()
    }
}
