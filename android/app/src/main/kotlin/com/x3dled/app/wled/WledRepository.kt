package com.x3dled.app.wled

import com.x3dled.core.model.RgbBuffer
import com.x3dled.core.model.WledDevice
import com.x3dled.core.model.WledInfo
import com.x3dled.core.wled.DemoWledTransport
import com.x3dled.core.wled.JvmWledTransport
import com.x3dled.core.wled.WledClient
import com.x3dled.core.wled.WledTransport
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

sealed interface ConnectionState {
    data object Disconnected : ConnectionState

    data class Connecting(val host: String) : ConnectionState

    data class Connected(val device: WledDevice, val info: WledInfo) : ConnectionState

    data class Error(val host: String, val message: String) : ConnectionState
}

/**
 * Owns the active [WledClient] session, supporting physical WLED controllers and Demo Mode.
 */
class WledRepository(
    private val transportFactory: (WledDevice) -> WledTransport = { device ->
        if (device.isDemo) {
            DemoWledTransport(
                ledCount = device.ledCount ?: 500
            )
        } else {
            JvmWledTransport()
        }
    }
) {
    private val _connectionState = MutableStateFlow<ConnectionState>(ConnectionState.Disconnected)
    val connectionState: StateFlow<ConnectionState> = _connectionState.asStateFlow()

    @Volatile
    private var activeClient: WledClient? = null

    fun currentClient(): WledClient? = activeClient

    fun activeLedCount(): Int = when (val st = _connectionState.value) {
        is ConnectionState.Connected -> st.info.ledCount
        else -> 500
    }

    suspend fun connect(
        host: String,
        httpPort: Int = 80,
        ddpPort: Int = 4048,
        displayName: String? = null
    ): Result<WledInfo> {
        val cleanHost = host.trim()
        if (cleanHost.isEmpty()) {
            val err = IllegalArgumentException("Host or IP address is required")
            _connectionState.value = ConnectionState.Error(cleanHost, err.message!!)
            return Result.failure(err)
        }
        val device =
            WledDevice(
                name = displayName ?: cleanHost,
                host = cleanHost,
                httpPort = httpPort,
                ddpPort = ddpPort,
                isDemo = false
            )
        return connectDevice(device)
    }

    suspend fun connectDemo(ledCount: Int = 500): Result<WledInfo> {
        val device =
            WledDevice(
                name = "Demo Virtual Tree",
                host = "demo.local",
                httpPort = 80,
                ddpPort = 4048,
                ledCount = ledCount,
                isDemo = true
            )
        return connectDevice(device)
    }

    suspend fun connectDevice(device: WledDevice): Result<WledInfo> {
        disconnect()
        _connectionState.value = ConnectionState.Connecting(device.host)
        val client = WledClient(device, transportFactory(device))
        val infoResult = client.fetchInfo()
        return infoResult.onSuccess { info ->
            val resolvedDevice =
                device.copy(
                    name = info.name,
                    ledCount = info.ledCount,
                    version = info.version,
                    mac = info.mac
                )
            activeClient = client
            _connectionState.value = ConnectionState.Connected(resolvedDevice, info)
        }.onFailure { err ->
            client.close()
            _connectionState.value =
                ConnectionState.Error(
                    host = device.host,
                    message = err.message ?: "Unable to connect to ${device.host}"
                )
        }
    }

    suspend fun testFlash(): Result<Unit> {
        val client = activeClient ?: return Result.failure(IllegalStateException("Not connected"))
        val count = activeLedCount()
        val buf = RgbBuffer(count)
        client.enableLiveStream(brightness = 180)
        buf.fill(255, 220, 140)
        val res = client.sendFrame(buf)
        delay(150)
        client.sendFrame(buf)
        delay(200)
        buf.clear()
        client.sendFrame(buf)
        delay(50)
        client.releaseLiveOverride()
        return res
    }

    suspend fun disconnect() {
        val prev = activeClient
        activeClient = null
        if (prev != null) {
            runCatching { prev.releaseLiveOverride() }
            prev.close()
        }
        _connectionState.value = ConnectionState.Disconnected
    }
}
