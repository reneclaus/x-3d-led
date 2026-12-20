package com.reneclaus.x3dled.app.ui.trees

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.reneclaus.x3dled.app.data.TreeProfile
import com.reneclaus.x3dled.app.data.TreeProfileStore
import com.reneclaus.x3dled.app.playback.PlaybackController
import com.reneclaus.x3dled.app.wled.ConnectionState
import com.reneclaus.x3dled.app.wled.WledRepository
import com.reneclaus.x3dled.core.model.LedStatus
import com.reneclaus.x3dled.core.model.RgbBuffer
import java.io.InputStream
import java.io.OutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class TreesUiState(
    /** The scanned trees, newest first. */
    val profiles: List<TreeProfile> = emptyList(),
    /** The tree Play uses, or null while Play shows the demo set (no tree scanned yet). */
    val activeProfile: TreeProfile? = null,
    /** The tree shown in detail, or null when there is none. */
    val inspectedProfile: TreeProfile? = null,
    val isWledConnected: Boolean = false,
    val isShowingStatusOnTree: Boolean = false,
    /** The inspected tree keeps its scans' keyframes, so a rescan can add views to it. */
    val canRescanInspected: Boolean = false
)

/**
 * ViewModel managing the scanned trees: selecting one, its 3D/linear status view, showing the
 * status on the physical tree, starting a (re)scan, set active, rename, delete, and saving the JSON
 * to a file or importing one.
 */
class TreesViewModel(
    private val store: TreeProfileStore,
    private val wledRepository: WledRepository,
    private val playbackController: PlaybackController
) : ViewModel() {
    private val inspectedId = MutableStateFlow<String?>(null)
    private val showingStatusState = MutableStateFlow(false)
    private var statusStreamJob: Job? = null

    val uiState: StateFlow<TreesUiState> =
        combine(
            store.profiles,
            store.activeProfile,
            inspectedId,
            wledRepository.connectionState,
            showingStatusState
        ) { arr ->
            @Suppress("UNCHECKED_CAST")
            val profiles = arr[0] as List<TreeProfile>
            val active = (arr[1] as TreeProfile).takeUnless { it.isDemo }
            val inspectId = arr[2] as String?
            val conn = arr[3] as ConnectionState
            val showing = arr[4] as Boolean
            val inspected =
                profiles.firstOrNull { it.id == inspectId }
                    ?: profiles.firstOrNull { it.id == active?.id }
                    ?: profiles.firstOrNull()
            TreesUiState(
                profiles = profiles,
                activeProfile = active,
                inspectedProfile = inspected,
                isWledConnected = conn is ConnectionState.Connected,
                isShowingStatusOnTree = showing,
                canRescanInspected = inspected != null && store.hasScanData(inspected.id)
            )
        }.stateIn(
            scope = viewModelScope,
            started = SharingStarted.Eagerly,
            initialValue =
            TreesUiState(
                profiles = store.profiles.value,
                activeProfile = store.activeProfile.value.takeUnless { it.isDemo },
                inspectedProfile =
                store.profiles.value.firstOrNull { it.id == store.activeProfile.value.id }
                    ?: store.profiles.value.firstOrNull(),
                isWledConnected = wledRepository.connectionState.value is ConnectionState.Connected
            )
        )

    init {
        // A newly saved or updated tree becomes the active one: show it.
        viewModelScope.launch {
            store.activeProfile.map { it.id }.distinctUntilChanged().drop(1).collect {
                inspectedId.value = null
            }
        }
    }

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

    /**
     * Prepares the next scan (the caller then opens the scan page): it adds views to the tree
     * [rescanId], or scans a new tree when that is null.
     */
    fun prepareScan(rescanId: String?) {
        stopShowingStatusOnTree()
        // The scan drives the tree itself: two streams to one controller would flood it.
        playbackController.pause()
        store.requestRescan(rescanId)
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

    /**
     * Writes the tree [id]'s LedCloud JSON to the stream [open] gives (the file the user picked).
     * Returns false when the tree is gone or the file could not be written.
     */
    suspend fun saveExport(id: String, open: () -> OutputStream?): Boolean =
        withContext(Dispatchers.IO) {
            val json = store.exportJson(id) ?: return@withContext false
            runCatching {
                open()?.use { it.write(json.toByteArray(Charsets.UTF_8)) } != null
            }.getOrDefault(false)
        }

    /**
     * Imports an exported tree JSON from the stream [open] gives (the file the user picked) as a new
     * tree, named after [fileName] without its extension; it becomes the active tree. Returns null
     * when the file could not be read or is not a tree map.
     */
    suspend fun importScan(fileName: String?, open: () -> InputStream?): TreeProfile? =
        withContext(Dispatchers.IO) {
            val text =
                runCatching {
                    open()?.use { input ->
                        readAtMost(input, MAX_IMPORT_BYTES)?.toString(Charsets.UTF_8)
                    }
                }.getOrNull() ?: return@withContext null
            store.importJson(importedTreeName(fileName), text)
        }

    override fun onCleared() {
        stopShowingStatusOnTree()
        super.onCleared()
    }
}

/** Exported maps are about 200 bytes per LED; this allows tens of thousands of LEDs. */
private const val MAX_IMPORT_BYTES = 32 * 1024 * 1024

/** The stream's bytes, or null past [limit] bytes (InputStream.readNBytes needs API 33). */
private fun readAtMost(input: InputStream, limit: Int): ByteArray? {
    val out = java.io.ByteArrayOutputStream()
    val buf = ByteArray(64 * 1024)
    while (true) {
        val n = input.read(buf)
        if (n < 0) return out.toByteArray()
        out.write(buf, 0, n)
        if (out.size() > limit) return null
    }
}

/** The name for an imported tree: the file's name without a .json extension. */
internal fun importedTreeName(fileName: String?): String =
    fileName.orEmpty().trim().removeSuffix(".json").removeSuffix(".JSON").trim().ifEmpty {
        "Imported Tree"
    }
