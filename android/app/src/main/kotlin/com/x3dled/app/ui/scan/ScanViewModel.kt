package com.x3dled.app.ui.scan

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.x3dled.app.data.TreeProfile
import com.x3dled.app.data.TreeProfileStore
import com.x3dled.app.scan.ArCoreFramePoseSource
import com.x3dled.app.scan.FramePoseSource
import com.x3dled.app.scan.ScanExperimentOptions
import com.x3dled.app.scan.ScanExperimentSettings
import com.x3dled.app.scan.ScanLiveDiagnostics
import com.x3dled.app.scan.ScanOrchestrator
import com.x3dled.app.wled.WledRepository
import com.x3dled.core.recon.CloudMerger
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
    val experiments: ScanExperimentOptions = ScanExperimentOptions(),
    val isReconstructing: Boolean = false,
    val reconStage: ReconstructionStage? = null,
    val reconProgress: Float = 0f,
    val result: ReconstructionResult? = null,
    val mergeTargetProfile: TreeProfile? = null,
    val mergeResult: CloudMerger.MergeResult? = null,
    val mergeError: String? = null,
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

    private val experimentSettings = ScanExperimentSettings(appContext)

    private val internalState =
        MutableStateFlow(ScanUiState(experiments = experimentSettings.load()))

    val uiState: StateFlow<ScanUiState> =
        combine(
            orchestrator.diagnostics,
            internalState,
            treeProfileStore.pendingMergeProfileId,
            treeProfileStore.profiles
        ) { diag, state, mergeId, profiles ->
            val target = mergeId?.let { id -> profiles.firstOrNull { it.id == id } }
            state.copy(diagnostics = diag, mergeTargetProfile = target)
        }.stateIn(
            scope = viewModelScope,
            started = SharingStarted.Eagerly,
            initialValue = ScanUiState()
        )

    fun clearMergeTarget() {
        treeProfileStore.requestMergeForProfile(null)
        internalState.update { it.copy(mergeResult = null, mergeError = null) }
    }

    fun setRecordRawSession(enabled: Boolean) {
        internalState.update { it.copy(recordRawSession = enabled) }
    }

    fun setBrightnessCalibration(enabled: Boolean) {
        updateExperiments { it.copy(brightnessCalibration = enabled) }
    }

    fun setShortExposureCapture(enabled: Boolean) {
        updateExperiments { it.copy(shortExposureCapture = enabled) }
    }

    private fun updateExperiments(change: (ScanExperimentOptions) -> ScanExperimentOptions) {
        internalState.update { it.copy(experiments = change(it.experiments)) }
        experimentSettings.save(internalState.value.experiments)
    }

    fun startArCoreScan(sourceOverride: FramePoseSource? = null) {
        internalState.update {
            it.copy(
                result = null,
                mergeResult = null,
                mergeError = null,
                savedProfile = null,
                errorMessage = null,
                isReconstructing = false
            )
        }
        val experiments = internalState.value.experiments
        val source =
            sourceOverride
                ?: ArCoreFramePoseSource(
                    context = appContext,
                    scope = viewModelScope,
                    sessionStartMonoNsProvider = orchestrator.sessionStartMonoNsProvider,
                    experiments = experiments
                )
        orchestrator.startLiveScan(
            source = source,
            recordRawSession = internalState.value.recordRawSession,
            rescanBaseCloud = uiState.value.mergeTargetProfile?.cloud,
            experiments = experiments
        )
    }

    fun startDemoScan() {
        internalState.update {
            it.copy(
                result = null,
                mergeResult = null,
                mergeError = null,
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
                    val target = uiState.value.mergeTargetProfile
                    var mRes: CloudMerger.MergeResult? = null
                    var mErr: String? = null
                    if (target != null) {
                        CloudMerger.merge(target.cloud, reconResult.cloud).fold(
                            onSuccess = { merged -> mRes = merged },
                            onFailure = { err -> mErr = err.message ?: "Merge failed" }
                        )
                    }
                    internalState.update {
                        it.copy(
                            isReconstructing = false,
                            reconProgress = 1f,
                            result = reconResult,
                            mergeResult = mRes,
                            mergeError = mErr,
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

    fun applyMergeToExistingProfile(): TreeProfile? {
        val target = uiState.value.mergeTargetProfile ?: return null
        val mergedCloud = internalState.value.mergeResult?.mergedCloud ?: return null
        val updated = treeProfileStore.updateProfileCloud(target.id, mergedCloud) ?: return null
        treeProfileStore.requestMergeForProfile(null)
        internalState.update { it.copy(savedProfile = updated) }
        return updated
    }

    fun saveReconstructedProfile(name: String): TreeProfile? {
        val cloudToSave =
            internalState.value.mergeResult?.mergedCloud
                ?: internalState.value.result?.cloud
                ?: return null
        val saved = treeProfileStore.saveProfile(name = name, cloud = cloudToSave)
        treeProfileStore.requestMergeForProfile(null)
        internalState.update { it.copy(savedProfile = saved) }
        return saved
    }

    fun cancelScan() {
        viewModelScope.launch {
            orchestrator.stopCaptureOnly()
            orchestrator.releaseResources()
            internalState.update { it.copy(isReconstructing = false) }
        }
    }

    override fun onCleared() {
        super.onCleared()
        orchestrator.releaseResources()
    }
}
