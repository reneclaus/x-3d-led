package com.x3dled.app.ui.scan

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.x3dled.app.data.TreeProfile
import com.x3dled.app.data.TreeProfileStore
import com.x3dled.app.scan.ArCoreFramePoseSource
import com.x3dled.app.scan.FramePoseSource
import com.x3dled.app.scan.ScanLiveDiagnostics
import com.x3dled.app.scan.ScanOrchestrator
import com.x3dled.app.wled.WledRepository
import com.x3dled.core.recon.ReconstructionResult
import com.x3dled.core.recon.ReconstructionStage
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class ScanUiState(
    val diagnostics: ScanLiveDiagnostics = ScanLiveDiagnostics(),
    val recordRawSession: Boolean = false,
    val isReconstructing: Boolean = false,
    val reconStage: ReconstructionStage? = null,
    val reconProgress: Float = 0f,
    val result: ReconstructionResult? = null,
    val savedProfile: TreeProfile? = null,
    val lastRecordedPath: String? = null,
    val errorMessage: String? = null
)

/**
 * ViewModel driving live ARCore scanning, synthetic Demo/Replay scanning, 360° coverage HUD,
 * 3D reconstruction execution, and saving reconstructed clouds into [TreeProfileStore].
 */
class ScanViewModel(
    private val appContext: Context,
    private val wledRepository: WledRepository,
    private val treeProfileStore: TreeProfileStore,
    private val demoFrameIntervalMs: Long = 18L
) : ViewModel() {
    private val orchestrator =
        ScanOrchestrator(
            appContext = appContext,
            wledRepository = wledRepository,
            scope = viewModelScope
        )

    private val internalState = MutableStateFlow(ScanUiState())

    val uiState: StateFlow<ScanUiState> =
        combine(orchestrator.diagnostics, internalState) { diag, state ->
            state.copy(diagnostics = diag)
        }.stateIn(
            scope = viewModelScope,
            started = SharingStarted.Eagerly,
            initialValue = ScanUiState()
        )

    fun setRecordRawSession(enabled: Boolean) {
        internalState.update { it.copy(recordRawSession = enabled) }
    }

    fun startArCoreScan(sourceOverride: FramePoseSource? = null) {
        internalState.update {
            it.copy(
                result = null,
                savedProfile = null,
                errorMessage = null,
                isReconstructing = false
            )
        }
        val source =
            sourceOverride
                ?: ArCoreFramePoseSource(
                    context = appContext,
                    scope = viewModelScope,
                    sessionStartMonoNsProvider = orchestrator.sessionStartMonoNsProvider
                )
        orchestrator.startLiveScan(
            source = source,
            recordRawSession = internalState.value.recordRawSession
        )
    }

    fun startDemoScan() {
        internalState.update {
            it.copy(
                result = null,
                savedProfile = null,
                errorMessage = null,
                isReconstructing = false
            )
        }
        orchestrator.startDemoScan(
            recordRawSession = internalState.value.recordRawSession,
            frameIntervalMs = demoFrameIntervalMs,
            onReplayAutoComplete = {
                viewModelScope.launch {
                    if (!internalState.value.isReconstructing &&
                        internalState.value.result == null
                    ) {
                        stopAndReconstruct()
                    }
                }
            }
        )
    }

    fun stopAndReconstruct() {
        if (internalState.value.isReconstructing) return
        internalState.update {
            it.copy(
                isReconstructing = true,
                reconStage = ReconstructionStage.SYNC_CALIBRATION,
                reconProgress = 0.05f,
                errorMessage = null
            )
        }
        viewModelScope.launch {
            val outcome =
                orchestrator.stopAndReconstruct { stage, progress ->
                    internalState.update {
                        it.copy(reconStage = stage, reconProgress = progress)
                    }
                }
            outcome.fold(
                onSuccess = { reconResult ->
                    internalState.update {
                        it.copy(
                            isReconstructing = false,
                            reconProgress = 1f,
                            result = reconResult,
                            lastRecordedPath = orchestrator.lastRecordedDir()
                        )
                    }
                },
                onFailure = { err ->
                    android.util.Log.e("ScanViewModel", "Reconstruction failed", err)
                    internalState.update {
                        it.copy(
                            isReconstructing = false,
                            errorMessage = err.message ?: "Reconstruction failed"
                        )
                    }
                }
            )
        }
    }

    fun saveReconstructedProfile(name: String): TreeProfile? {
        val recon = internalState.value.result ?: return null
        val saved = treeProfileStore.saveProfile(name = name, cloud = recon.cloud)
        internalState.update { it.copy(savedProfile = saved) }
        return saved
    }

    fun cancelScan() {
        viewModelScope.launch {
            orchestrator.stopCaptureOnly()
            internalState.update { it.copy(isReconstructing = false) }
        }
    }

    override fun onCleared() {
        super.onCleared()
        // Orchestrator jobs live in viewModelScope and are cancelled automatically.
    }
}
