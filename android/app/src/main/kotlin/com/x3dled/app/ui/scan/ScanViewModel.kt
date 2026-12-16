package com.x3dled.app.ui.scan

import android.content.Context
import androidx.lifecycle.ViewModel
import com.x3dled.app.data.TreeProfile
import com.x3dled.app.data.TreeProfileStore
import com.x3dled.app.scan.ScanController
import com.x3dled.app.scan.ScanUiState
import com.x3dled.app.wled.WledRepository
import kotlinx.coroutines.flow.StateFlow

/** What the scan page's controls do ([ScanPage]). */
interface ScanActions {
    fun startScan()

    /** Finish: stop and solve. */
    fun stopScan()

    fun pauseScan()

    fun resumeScan()

    fun setInspecting(on: Boolean)

    fun setKeepRawRecording(keep: Boolean)

    fun cancelRescan()

    fun deleteTake(name: String)
}

class ScanViewModel(
    appContext: Context,
    wledRepository: WledRepository,
    treeProfileStore: TreeProfileStore
) : ViewModel(), ScanActions {
    private val controller = ScanController(appContext, wledRepository, treeProfileStore)
    val state: StateFlow<ScanUiState> = controller.state

    val takesPath: String get() = controller.takesDir.absolutePath

    fun onResume() = controller.startPreview()

    fun onPause() = controller.stopPreview()

    fun setPreviewSurface(surface: android.view.Surface?, w: Int, h: Int) =
        controller.setPreviewSurface(surface, w, h)

    override fun startScan() = controller.startScan()

    override fun stopScan() = controller.stopScan()

    override fun pauseScan() = controller.pauseScan()

    override fun resumeScan() = controller.resumeScan()

    override fun setInspecting(on: Boolean) = controller.setInspecting(on)

    fun saveResult(name: String): TreeProfile? = controller.saveResult(name)

    fun updateRescannedTree(): TreeProfile? = controller.updateRescannedTree()

    override fun cancelRescan() = controller.cancelRescan()

    fun discardResult() = controller.discardResult()

    override fun setKeepRawRecording(keep: Boolean) = controller.setKeepRawRecording(keep)

    fun refreshTakes() = controller.refreshTakes()

    override fun deleteTake(name: String) = controller.deleteTake(name)

    override fun onCleared() {
        controller.release()
    }
}
