package com.x3dled.app.ui.trees

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.x3dled.app.data.TreeProfile
import com.x3dled.app.data.TreeProfileStore
import com.x3dled.app.playback.PlaybackController
import com.x3dled.app.wled.ConnectionState
import com.x3dled.app.wled.WledRepository
import com.x3dled.core.model.LedStatus
import com.x3dled.core.model.RgbBuffer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

data class TreesUiState(
    val profiles: List<TreeProfile> = emptyList(),
    val activeProfile: TreeProfile? = null,
    val inspectedProfile: TreeProfile? = null,
    val exportedJson: String? = null,
    val isWledConnected: Boolean = false,
    val isShowingStatusOnTree: Boolean = false,
    /** The inspected tree keeps its scans' keyframes, so a rescan can add views to it. */
    val canRescanInspected: Boolean = false
)

/**
 * ViewModel managing saved tree profiles, demo tree selection, 3D/linear strip inspection,
 * physical WLED status LED verification, rescan, rename, delete, and JSON export.
 */
class TreesViewModel(
    private val store: TreeProfileStore,
    private val wledRepository: WledRepository,
    private val playbackController: PlaybackController
) : ViewModel() {
    private val inspectedId = MutableStateFlow<String?>(null)
    private val exportedJsonState = MutableStateFlow<String?>(null)
    private val showingStatusState = MutableStateFlow(false)
    private var statusStreamJob: Job? = null

    val uiState: StateFlow<TreesUiState> =
        combine(
            store.profiles,
            store.activeProfile,
            inspectedId,
            exportedJsonState,
            wledRepository.connectionState,
            showingStatusState
        ) { arr ->
            @Suppress("UNCHECKED_CAST")
            val profiles = arr[0] as List<TreeProfile>
            val active = arr[1] as TreeProfile
            val inspectId = arr[2] as String?
            val exported = arr[3] as String?
            val conn = arr[4] as ConnectionState
            val showing = arr[5] as Boolean
            val inspected = profiles.firstOrNull { it.id == inspectId } ?: active
            TreesUiState(
                profiles = profiles,
                activeProfile = active,
                inspectedProfile = inspected,
                exportedJson = exported,
                isWledConnected = conn is ConnectionState.Connected,
                isShowingStatusOnTree = showing,
                canRescanInspected = !inspected.isDemo && store.hasScanData(inspected.id)
            )
        }.stateIn(
            scope = viewModelScope,
            started = SharingStarted.Eagerly,
            initialValue =
            TreesUiState(
                profiles = store.profiles.value,
                activeProfile = store.activeProfile.value,
                inspectedProfile = store.activeProfile.value,
                isWledConnected = wledRepository.connectionState.value is ConnectionState.Connected
            )
        )

    fun inspectProfile(id: String) {
        inspectedId.update { id }
        if (showingStatusState.value) {
            startShowingStatusOnTree()
        }
    }

    fun setActive(id: String) {
        store.setActive(id)
        inspectedId.update { id }
        if (showingStatusState.value) {
            startShowingStatusOnTree()
        }
    }

    /** Makes the next scan add views to this tree (the caller then opens the Scan tab). */
    fun requestRescan(id: String) {
        stopShowingStatusOnTree()
        store.requestRescan(id)
    }

    fun toggleShowStatusOnTree() {
        if (showingStatusState.value) {
            stopShowingStatusOnTree()
        } else {
            startShowingStatusOnTree()
        }
    }

    fun stopShowingStatusOnTree() {
        statusStreamJob?.cancel()
        statusStreamJob = null
        if (showingStatusState.value) {
            showingStatusState.value = false
            viewModelScope.launch(Dispatchers.IO) {
                wledRepository.currentClient()?.releaseLiveOverride()
            }
        }
    }

    private fun startShowingStatusOnTree() {
        val client = wledRepository.currentClient() ?: return
        val cloud = uiState.value.inspectedProfile?.cloud ?: return
        playbackController.pause()
        statusStreamJob?.cancel()
        showingStatusState.value = true

        val buf = RgbBuffer(cloud.ledCount)
        for (p in cloud.leds) {
            when (p.status) {
                LedStatus.MEASURED -> buf.setLed(p.index, 0, 200, 30)
                LedStatus.INTERPOLATED -> buf.setLed(p.index, 210, 0, 240)
                LedStatus.UNSEEN -> buf.setLed(p.index, 230, 20, 0)
            }
        }

        statusStreamJob =
            viewModelScope.launch(Dispatchers.IO) {
                client.enableLiveStream()
                while (isActive) {
                    client.sendFrame(buf)
                    delay(900L)
                }
            }
    }

    fun rename(id: String, newName: String) {
        store.rename(id, newName)
    }

    fun delete(id: String) {
        store.delete(id)
        if (inspectedId.value == id) {
            inspectedId.update { null }
        }
    }

    fun exportProfile(id: String) {
        exportedJsonState.update { store.exportJson(id) }
    }

    fun dismissExport() {
        exportedJsonState.update { null }
    }

    override fun onCleared() {
        stopShowingStatusOnTree()
        super.onCleared()
    }
}
