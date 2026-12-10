package com.x3dled.app.ui.lab

import android.content.Context
import androidx.lifecycle.ViewModel
import com.x3dled.app.data.TreeProfileStore
import com.x3dled.app.lab.LabController
import com.x3dled.app.lab.LabUiState
import com.x3dled.app.wled.WledRepository
import com.x3dled.core.lab.LabPreset
import com.x3dled.core.lab.LabPresets
import com.x3dled.core.lab.LabSettings
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

class LabViewModel(
    appContext: Context,
    wledRepository: WledRepository,
    treeProfileStore: TreeProfileStore? = null
) : ViewModel() {
    private val controller = LabController(appContext, wledRepository, treeProfileStore)
    val state: StateFlow<LabUiState> = controller.state

    private val _preset = MutableStateFlow(LabPresets.ALL.first())
    val preset: StateFlow<LabPreset> = _preset.asStateFlow()

    private val _settings = MutableStateFlow(LabPresets.ALL.first().settings)
    val settings: StateFlow<LabSettings> = _settings.asStateFlow()

    private val _brightPreview = MutableStateFlow(true)
    val brightPreview: StateFlow<Boolean> = _brightPreview.asStateFlow()

    fun selectPreset(p: LabPreset) {
        _preset.value = p
        updateSettings(p.settings)
    }

    fun updateSettings(s: LabSettings) {
        _settings.value = s
        controller.updateSettings(s)
    }

    fun setBrightPreview(on: Boolean) {
        _brightPreview.value = on
        controller.setPreviewGain(if (on) 4f else 1f)
    }

    fun onResume() {
        controller.startPreview(_settings.value)
        controller.setPreviewGain(if (_brightPreview.value) 4f else 1f)
    }

    fun onPause() = controller.stopPreview()

    fun setPreviewSurface(surface: android.view.Surface?, w: Int, h: Int) =
        controller.setPreviewSurface(surface, w, h)

    fun startRecording() = controller.startRecording()

    fun stopRecording() = controller.stopRecording()

    fun mark(type: String, detail: String) = controller.mark(type, detail)

    fun delete(name: String) = controller.deleteRecording(name)

    fun saveSolvedAsProfile() = controller.saveSolvedAsProfile()

    fun refresh() = controller.refreshRecordings()

    val recordingsPath: String get() = controller.rootDir.absolutePath

    override fun onCleared() {
        controller.release()
    }
}
