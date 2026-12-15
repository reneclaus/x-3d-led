package com.x3dled.app.ui.connect

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.x3dled.app.data.DeviceEntry
import com.x3dled.app.data.SavedWledDevice
import com.x3dled.app.data.WledDeviceStore
import com.x3dled.app.wled.ConnectionState
import com.x3dled.app.wled.WledDiscoveryService
import com.x3dled.app.wled.WledRepository
import com.x3dled.core.model.WledDevice
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

data class ConnectUiState(
    val isScanningNetwork: Boolean = false,
    /** What the latest discovery found. */
    val discoveredDevices: List<WledDevice> = emptyList(),
    /** The device list: remembered and discovered controllers, most recently connected first. */
    val devices: List<DeviceEntry> = emptyList(),
    /** How many controllers are hidden from [devices] (shown, marked, while [showHidden]). */
    val hiddenCount: Int = 0,
    val showHidden: Boolean = false,
    val connectionState: ConnectionState = ConnectionState.Disconnected,
    val statusBanner: String? = null
)

class ConnectViewModel(
    private val wledRepository: WledRepository,
    private val discoveryService: WledDiscoveryService,
    private val deviceStore: WledDeviceStore = WledDeviceStore(null),
    private val clock: () -> Long = System::currentTimeMillis,
    /** How long one discovery listens before it stops by itself. */
    private val discoveryWindowMs: Long = 15_000
) : ViewModel() {
    private val _uiState = MutableStateFlow(ConnectUiState())
    val uiState: StateFlow<ConnectUiState> = _uiState.asStateFlow()

    private var discoveryJob: Job? = null

    init {
        viewModelScope.launch {
            wledRepository.connectionState.collect { conn ->
                _uiState.update { it.copy(connectionState = conn) }
            }
        }
        viewModelScope.launch {
            deviceStore.devices.collect { refreshDevices() }
        }
    }

    private fun refreshDevices() {
        _uiState.update { st ->
            val all = WledDeviceStore.merge(deviceStore.devices.value, st.discoveredDevices, includeHidden = true)
            val hidden = all.count { it.hidden }
            val showHidden = st.showHidden && hidden > 0
            st.copy(
                devices = if (showHidden) all else all.filterNot { it.hidden },
                hiddenCount = hidden,
                showHidden = showHidden
            )
        }
    }

    /** Listens for controllers for a while; the list keeps what was found after it stops. */
    fun startDiscovery() {
        discoveryJob?.cancel()
        _uiState.update { it.copy(isScanningNetwork = true, statusBanner = null) }
        discoveryJob =
            viewModelScope.launch {
                try {
                    withTimeoutOrNull(discoveryWindowMs) {
                        discoveryService.discover().collect { devices ->
                            _uiState.update { it.copy(discoveredDevices = devices) }
                            refreshDevices()
                        }
                    }
                } finally {
                    _uiState.update { it.copy(isScanningNetwork = false) }
                }
            }
    }

    fun stopDiscovery() {
        discoveryJob?.cancel()
        discoveryJob = null
        _uiState.update { it.copy(isScanningNetwork = false) }
    }

    fun connect(entry: DeviceEntry) {
        viewModelScope.launch {
            wledRepository.connectDevice(entry.toDevice()).onSuccess { info ->
                val current = deviceStore.get(entry.id)?.let { entry.copy(hidden = it.hidden) } ?: entry
                deviceStore.put(
                    current.toSaved().copy(
                        // A manual controller is known by its host until it tells us its name.
                        defaultName = if (entry.manual) info.name else entry.defaultName,
                        lastConnectedAt = clock()
                    )
                )
            }
        }
    }

    /** Adds a controller by address. Returns false (and adds nothing) without a host. */
    fun addManual(host: String, httpPort: String, ddpPort: String): Boolean {
        val cleanHost = host.trim()
        if (cleanHost.isEmpty()) return false
        val http = httpPort.toIntOrNull() ?: 80
        val ddp = ddpPort.toIntOrNull() ?: 4048
        val id = WledDeviceStore.manualId(cleanHost, http)
        val existing = deviceStore.get(id)
        deviceStore.put(
            existing?.copy(ddpPort = ddp)
                ?: SavedWledDevice(id = id, manual = true, defaultName = cleanHost, host = cleanHost, httpPort = http, ddpPort = ddp)
        )
        return true
    }

    /** A blank name goes back to the controller's own name. */
    fun rename(entry: DeviceEntry, name: String) {
        val base = deviceStore.get(entry.id) ?: entry.toSaved()
        deviceStore.put(base.copy(customName = name.trim().ifEmpty { null }))
    }

    fun setHidden(entry: DeviceEntry, hidden: Boolean) {
        val base = deviceStore.get(entry.id) ?: entry.toSaved()
        deviceStore.put(base.copy(hidden = hidden))
    }

    fun delete(entry: DeviceEntry) {
        deviceStore.remove(entry.id)
    }

    fun toggleShowHidden() {
        _uiState.update { it.copy(showHidden = !it.showHidden) }
        refreshDevices()
    }

    fun connectDemoMode() {
        viewModelScope.launch {
            wledRepository.connectDemo(ledCount = 500)
        }
    }

    fun testFlash() {
        viewModelScope.launch {
            val res = wledRepository.testFlash()
            _uiState.update {
                it.copy(
                    statusBanner =
                    if (res.isSuccess) {
                        "Test flash sent over UDP DDP!"
                    } else {
                        "Flash failed: ${res.exceptionOrNull()?.message}"
                    }
                )
            }
        }
    }

    fun disconnect() {
        viewModelScope.launch {
            wledRepository.disconnect()
            _uiState.update { it.copy(statusBanner = "Disconnected from WLED") }
        }
    }

    override fun onCleared() {
        super.onCleared()
        discoveryJob?.cancel()
    }
}
