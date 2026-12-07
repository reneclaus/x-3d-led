package com.x3dled.app.ui.trees

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.x3dled.app.data.TreeProfile
import com.x3dled.app.data.TreeProfileStore
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update

data class TreesUiState(
    val profiles: List<TreeProfile> = emptyList(),
    val activeProfile: TreeProfile? = null,
    val inspectedProfile: TreeProfile? = null,
    val exportedJson: String? = null
)

/**
 * ViewModel managing saved tree profiles, demo tree selection, 3D inspection, rename, delete,
 * and JSON export.
 */
class TreesViewModel(private val store: TreeProfileStore) : ViewModel() {
    private val inspectedId = MutableStateFlow<String?>(null)
    private val exportedJsonState = MutableStateFlow<String?>(null)

    val uiState: StateFlow<TreesUiState> =
        combine(
            store.profiles,
            store.activeProfile,
            inspectedId,
            exportedJsonState
        ) { profiles, active, inspectId, exported ->
            val inspected =
                profiles.firstOrNull { it.id == inspectId }
                    ?: active
            TreesUiState(
                profiles = profiles,
                activeProfile = active,
                inspectedProfile = inspected,
                exportedJson = exported
            )
        }.stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000),
            initialValue =
            TreesUiState(
                profiles = store.profiles.value,
                activeProfile = store.activeProfile.value,
                inspectedProfile = store.activeProfile.value
            )
        )

    fun inspectProfile(id: String) {
        inspectedId.update { id }
    }

    fun setActive(id: String) {
        store.setActive(id)
        inspectedId.update { id }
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
}
