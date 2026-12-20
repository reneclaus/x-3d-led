package com.reneclaus.x3dled.app.ui.scan

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.reneclaus.x3dled.app.data.TreeProfile
import com.reneclaus.x3dled.app.data.TreeProfileStore
import com.reneclaus.x3dled.app.scan.ScanController
import com.reneclaus.x3dled.app.scan.ScanUiState
import com.reneclaus.x3dled.app.wled.WledRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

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

    /** Saves the result as a new tree off the main thread (files and the tree list), then [onDone] (saved?) on it. */
    fun saveResult(name: String, heightM: Double?, onDone: (Boolean) -> Unit) =
        inBackground(onDone) { controller.saveResult(name, heightM) }

    /** A rescan: replaces the tree's map off the main thread, then [onDone] (saved?) on it. */
    fun updateRescannedTree(heightM: Double?, onDone: (Boolean) -> Unit) =
        inBackground(onDone) { controller.updateRescannedTree(heightM) }

    private fun inBackground(onDone: (Boolean) -> Unit, save: () -> TreeProfile?) {
        viewModelScope.launch {
            val profile = withContext(Dispatchers.IO) { runCatching(save).getOrNull() }
            onDone(profile != null)
        }
    }

    override fun cancelRescan() = controller.cancelRescan()

    fun discardResult() = controller.discardResult()

    override fun setKeepRawRecording(keep: Boolean) = controller.setKeepRawRecording(keep)

    fun refreshTakes() = controller.refreshTakes()

    override fun deleteTake(name: String) = controller.deleteTake(name)

    override fun onCleared() {
        controller.release()
    }
}
