package com.reneclaus.x3dled.core.wled

import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/**
 * Low-level HTTP + UDP transport abstraction so WLED networking can be mocked in tests.
 */
interface WledTransport {
    suspend fun httpGet(url: String): String

    suspend fun httpPostJson(url: String, jsonBody: String): String

    suspend fun sendUdpPackets(host: String, port: Int, packets: List<ByteArray>)

    /**
     * Round trip to [host] in milliseconds (a ping), or null if no answer came within [timeoutMs]
     * or pinging is not possible here.
     */
    suspend fun ping(host: String, timeoutMs: Int): Long? = null

    fun close() {}
}

/**
 * Standard JVM/Android transport backed by OkHttp and UDP [DatagramSocket].
 */
class JvmWledTransport internal constructor(private val httpClient: OkHttpClient) : WledTransport {
    constructor() : this(defaultHttpClient())

    companion object {
        private fun defaultHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(3, TimeUnit.SECONDS)
            .readTimeout(3, TimeUnit.SECONDS)
            .writeTimeout(3, TimeUnit.SECONDS)
            .build()
    }
    private val udpSocket = DatagramSocket()
    private val mediaType = "application/json; charset=utf-8".toMediaType()

    @Volatile
    private var cachedHost: String? = null

    @Volatile
    private var cachedAddress: InetAddress? = null

    override suspend fun httpGet(url: String): String = withContext(Dispatchers.IO) {
        val req = Request.Builder().url(url).get().build()
        httpClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                throw IOException("HTTP ${resp.code} from $url")
            }
            resp.body?.string() ?: throw IOException("Empty response body from $url")
        }
    }

    override suspend fun httpPostJson(url: String, jsonBody: String): String =
        withContext(Dispatchers.IO) {
            val body = jsonBody.toRequestBody(mediaType)
            val req = Request.Builder().url(url).post(body).build()
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    throw IOException("HTTP ${resp.code} from $url")
                }
                resp.body?.string() ?: "{}"
            }
        }

    private fun resolve(host: String): InetAddress =
        if (cachedHost == host && cachedAddress != null) {
            cachedAddress!!
        } else {
            InetAddress.getByName(host).also {
                cachedHost = host
                cachedAddress = it
            }
        }

    /** On Android `isReachable` sends an ICMP echo (a ping socket); elsewhere it may try TCP port 7. */
    override suspend fun ping(host: String, timeoutMs: Int): Long? = withContext(Dispatchers.IO) {
        val address = resolve(host)
        val t0 = System.nanoTime()
        val answered = runCatching { address.isReachable(timeoutMs) }.getOrDefault(false)
        if (answered) (System.nanoTime() - t0) / 1_000_000L else null
    }

    override suspend fun sendUdpPackets(host: String, port: Int, packets: List<ByteArray>) {
        if (packets.isEmpty()) return
        withContext(Dispatchers.IO) {
            val address = resolve(host)
            for (payload in packets) {
                val datagram = DatagramPacket(payload, payload.size, address, port)
                udpSocket.send(datagram)
            }
        }
    }

    override fun close() {
        runCatching { udpSocket.close() }
    }
}
