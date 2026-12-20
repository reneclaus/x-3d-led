package com.reneclaus.x3dled.app.data

import android.util.Log
import com.reneclaus.x3dled.core.model.WledDevice
import java.io.File
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * A WLED controller the app remembers: one added by hand, or a discovered one that was connected,
 * renamed or hidden.
 */
@Serializable
data class SavedWledDevice(
    /** `manual:<host>:<port>` or `mdns:<service name>`; see [WledDeviceStore.manualId], [WledDeviceStore.discoveredId]. */
    val id: String,
    val manual: Boolean,
    /** The controller's own name (its mDNS name, or for a manual one its host until it connects). */
    val defaultName: String,
    /** The user's name for it, if renamed. */
    val customName: String? = null,
    val host: String,
    val httpPort: Int = 80,
    val ddpPort: Int = 4048,
    /** Wall-clock milliseconds of the last successful connection; 0 if never. */
    val lastConnectedAt: Long = 0,
    /** Hidden from the list (discovered controllers only; manual ones are deleted instead). */
    val hidden: Boolean = false
)

/** One row of the connection panel's device list. */
data class DeviceEntry(
    val id: String,
    val name: String,
    val defaultName: String,
    val host: String,
    val httpPort: Int,
    val ddpPort: Int,
    val manual: Boolean,
    /** Found by the latest discovery. */
    val online: Boolean,
    val hidden: Boolean,
    val lastConnectedAt: Long,
    val customName: String?
) {
    fun toDevice(): WledDevice = WledDevice(name = name, host = host, httpPort = httpPort, ddpPort = ddpPort)

    fun toSaved(): SavedWledDevice =
        SavedWledDevice(
            id = id,
            manual = manual,
            defaultName = defaultName,
            customName = customName,
            host = host,
            httpPort = httpPort,
            ddpPort = ddpPort,
            lastConnectedAt = lastConnectedAt,
            hidden = hidden
        )
}

/**
 * The remembered WLED controllers, kept in `wled_devices.json` in `filesDir`. A null [file] keeps
 * them in memory only.
 */
class WledDeviceStore(private val file: File?) {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private val _devices = MutableStateFlow(load())
    val devices: StateFlow<List<SavedWledDevice>> = _devices.asStateFlow()

    fun get(id: String): SavedWledDevice? = _devices.value.firstOrNull { it.id == id }

    /** Adds [device], or replaces the one with the same id. */
    fun put(device: SavedWledDevice) {
        _devices.value = _devices.value.filterNot { it.id == device.id } + device
        save()
    }

    fun remove(id: String) {
        _devices.value = _devices.value.filterNot { it.id == id }
        save()
    }

    private fun load(): List<SavedWledDevice> {
        val f = file?.takeIf { it.isFile } ?: return emptyList()
        return runCatching { json.decodeFromString<List<SavedWledDevice>>(f.readText()) }
            .onFailure { Log.w(TAG, "Ignoring unreadable ${f.name}: ${it.message}") }
            .getOrDefault(emptyList())
    }

    private fun save() {
        val f = file ?: return
        runCatching {
            val tmp = File(f.parentFile, "${f.name}.tmp")
            tmp.writeText(json.encodeToString(_devices.value))
            if (!tmp.renameTo(f)) {
                f.delete()
                tmp.renameTo(f)
            }
        }.onFailure { Log.w(TAG, "Could not save ${f.name}: ${it.message}") }
    }

    companion object {
        private const val TAG = "WledDeviceStore"
        const val FILE_NAME = "wled_devices.json"

        fun manualId(host: String, httpPort: Int): String = "manual:${host.trim().lowercase()}:$httpPort"

        fun discoveredId(serviceName: String): String = "mdns:$serviceName"

        /**
         * The device list: remembered controllers and the ones discovery found, merged (a discovered
         * controller's fresh address wins over the remembered one), most recently connected first,
         * then never-connected ones by name. Hidden ones are left out unless [includeHidden].
         */
        fun merge(
            saved: List<SavedWledDevice>,
            discovered: List<WledDevice>,
            includeHidden: Boolean = false
        ): List<DeviceEntry> {
            val byId = saved.associateBy { it.id }
            val found =
                discovered.map { d ->
                    val id = discoveredId(d.name)
                    val s = byId[id]
                    DeviceEntry(
                        id = id,
                        name = s?.customName ?: d.name,
                        defaultName = d.name,
                        host = d.host,
                        httpPort = d.httpPort,
                        ddpPort = d.ddpPort,
                        manual = false,
                        online = true,
                        hidden = s?.hidden ?: false,
                        lastConnectedAt = s?.lastConnectedAt ?: 0,
                        customName = s?.customName
                    )
                }
            val foundIds = found.map { it.id }.toSet()
            val remembered =
                saved.filter { it.id !in foundIds }.map { s ->
                    DeviceEntry(
                        id = s.id,
                        name = s.customName ?: s.defaultName,
                        defaultName = s.defaultName,
                        host = s.host,
                        httpPort = s.httpPort,
                        ddpPort = s.ddpPort,
                        manual = s.manual,
                        online = false,
                        hidden = s.hidden,
                        lastConnectedAt = s.lastConnectedAt,
                        customName = s.customName
                    )
                }
            return (found + remembered)
                .filter { includeHidden || !it.hidden }
                .sortedWith(compareByDescending<DeviceEntry> { it.lastConnectedAt }.thenBy { it.name.lowercase() })
        }
    }
}
