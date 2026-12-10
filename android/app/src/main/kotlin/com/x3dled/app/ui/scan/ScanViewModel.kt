package com.x3dled.app.ui.scan

import android.content.Context
import androidx.lifecycle.ViewModel
import com.x3dled.app.data.TreeProfile
import com.x3dled.app.data.TreeProfileStore
import com.x3dled.app.scan.ScanController
import com.x3dled.app.scan.ScanUiState
import com.x3dled.app.wled.WledRepository
import kotlinx.coroutines.flow.StateFlow

class ScanViewModel(
    appContext: Context,
    wledRepository: WledRepository,
    treeProfileStore: TreeProfileStore
) : ViewModel() {
    private val controller = ScanController(appContext, wledRepository, treeProfileStore)
    val state: StateFlow<ScanUiState> = controller.state

    val takesPath: String get() = controller.takesDir.absolutePath

    fun onResume() = controller.startPreview()

    fun onPause() = controller.stopPreview()

    fun setPreviewSurface(surface: android.view.Surface?, w: Int, h: Int) =
        controller.setPreviewSurface(surface, w, h)

    fun startScan() = controller.startScan()

    fun stopScan() = controller.stopScan()

    fun saveResult(name: String): TreeProfile? = controller.saveResult(name)

    fun updateRescannedTree(): TreeProfile? = controller.updateRescannedTree()

    fun cancelRescan() = controller.cancelRescan()

    fun discardResult() = controller.discardResult()

    fun setKeepRawRecording(keep: Boolean) = controller.setKeepRawRecording(keep)

    fun refreshTakes() = controller.refreshTakes()

    fun deleteTake(name: String) = controller.deleteTake(name)

    override fun onCleared() {
        controller.release()
    }
}
