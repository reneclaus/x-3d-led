package com.x3dled.app.ui.connect

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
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

data class ConnectUiState(
    val hostInput: String = "192.168.1.100",
    val httpPortInput: String = "80",
    val ddpPortInput: String = "4048",
    val isScanningNetwork: Boolean = false,
    val discoveredDevices: List<WledDevice> = emptyList(),
    val connectionState: ConnectionState = ConnectionState.Disconnected,
    val statusBanner: String? = null
)

class ConnectViewModel(
    private val wledRepository: WledRepository,
    private val discoveryService: WledDiscoveryService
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
    }

    fun updateHostInput(value: String) {
        _uiState.update { it.copy(hostInput = value, statusBanner = null) }
    }

    fun updateHttpPortInput(value: String) {
        _uiState.update { it.copy(httpPortInput = value.filter { ch -> ch.isDigit() }) }
    }

    fun updateDdpPortInput(value: String) {
        _uiState.update { it.copy(ddpPortInput = value.filter { ch -> ch.isDigit() }) }
    }

    fun startDiscovery() {
        discoveryJob?.cancel()
        _uiState.update { it.copy(isScanningNetwork = true, statusBanner = null) }
        discoveryJob =
            viewModelScope.launch {
                discoveryService.discover().collect { devices ->
                    _uiState.update { it.copy(discoveredDevices = devices) }
                }
            }
    }

    fun stopDiscovery() {
        discoveryJob?.cancel()
        discoveryJob = null
        _uiState.update { it.copy(isScanningNetwork = false) }
    }

    fun connectManual() {
        val st = _uiState.value
        val httpPort = st.httpPortInput.toIntOrNull() ?: 80
        val ddpPort = st.ddpPortInput.toIntOrNull() ?: 4048
        viewModelScope.launch {
            wledRepository.connect(
                host = st.hostInput,
                httpPort = httpPort,
                ddpPort = ddpPort
            )
        }
    }

    fun connectDiscovered(device: WledDevice) {
        _uiState.update {
            it.copy(
                hostInput = device.host,
                httpPortInput = device.httpPort.toString(),
                ddpPortInput = device.ddpPort.toString()
            )
        }
        viewModelScope.launch {
            wledRepository.connectDevice(device)
        }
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
