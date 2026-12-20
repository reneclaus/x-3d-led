package com.reneclaus.x3dled.app.wled

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import com.reneclaus.x3dled.core.model.WledDevice
import com.reneclaus.x3dled.core.wled.DdpPacketizer
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow

interface WledDiscoveryService {
    fun discover(): Flow<List<WledDevice>>
}

/**
 * Discovers WLED controllers on the local Wi-Fi network via Android [NsdManager] (`_wled._tcp.`).
 */
class NsdWledDiscovery(private val context: Context) : WledDiscoveryService {
    override fun discover(): Flow<List<WledDevice>> = callbackFlow {
        val nsdManager = context.getSystemService(Context.NSD_SERVICE) as? NsdManager
        if (nsdManager == null) {
            trySend(emptyList())
            close()
            return@callbackFlow
        }

        val wifiManager = context.applicationContext.getSystemService(
            Context.WIFI_SERVICE
        ) as? WifiManager
        val multicastLock =
            runCatching {
                wifiManager?.createMulticastLock("x3dled_mdns")?.apply {
                    setReferenceCounted(true)
                    acquire()
                }
            }.getOrNull()

        val discovered = ConcurrentHashMap<String, WledDevice>()

        val listener =
            object : NsdManager.DiscoveryListener {
                override fun onDiscoveryStarted(regType: String) {}

                override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                    val resolveListener =
                        object : NsdManager.ResolveListener {
                            override fun onResolveFailed(info: NsdServiceInfo, errorCode: Int) {}

                            override fun onServiceResolved(info: NsdServiceInfo) {
                                @Suppress("DEPRECATION")
                                val host = info.host?.hostAddress ?: return
                                val port = if (info.port > 0) info.port else 80
                                val device =
                                    WledDevice(
                                        name = info.serviceName,
                                        host = host,
                                        httpPort = port,
                                        ddpPort = DdpPacketizer.DEFAULT_DDP_PORT
                                    )
                                discovered[info.serviceName] = device
                                trySend(discovered.values.sortedBy { it.name })
                            }
                        }
                    @Suppress("DEPRECATION")
                    runCatching { nsdManager.resolveService(serviceInfo, resolveListener) }
                }

                override fun onServiceLost(serviceInfo: NsdServiceInfo) {
                    discovered.remove(serviceInfo.serviceName)
                    trySend(discovered.values.sortedBy { it.name })
                }

                override fun onDiscoveryStopped(serviceType: String) {}

                override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                    trySend(discovered.values.sortedBy { it.name })
                }

                override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}
            }

        val started =
            runCatching {
                nsdManager.discoverServices("_wled._tcp.", NsdManager.PROTOCOL_DNS_SD, listener)
                true
            }.getOrDefault(false)

        if (!started) {
            trySend(emptyList())
        }

        awaitClose {
            if (started) {
                runCatching { nsdManager.stopServiceDiscovery(listener) }
            }
            runCatching { multicastLock?.release() }
        }
    }
}
