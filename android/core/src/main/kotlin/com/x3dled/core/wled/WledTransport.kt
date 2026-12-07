package com.x3dled.core.wled

import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/**
 * Low-level HTTP + UDP transport abstraction so WLED networking can be mocked in tests and Demo Mode.
 */
interface WledTransport {
    suspend fun httpGet(url: String): String

    suspend fun httpPostJson(url: String, jsonBody: String): String

    suspend fun sendUdpPackets(host: String, port: Int, packets: List<ByteArray>)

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

    override suspend fun sendUdpPackets(host: String, port: Int, packets: List<ByteArray>) {
        if (packets.isEmpty()) return
        withContext(Dispatchers.IO) {
            val address =
                if (cachedHost == host && cachedAddress != null) {
                    cachedAddress!!
                } else {
                    InetAddress.getByName(host).also {
                        cachedHost = host
                        cachedAddress = it
                    }
                }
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

/**
 * In-memory virtual 500-LED WLED controller for Demo Mode without hardware.
 */
class DemoWledTransport(var ledCount: Int = 500, var name: String = "Demo Virtual Tree") :
    WledTransport {
    @Volatile
    var on: Boolean = true

    @Volatile
    var brightness: Int = 255

    @Volatile
    var liveOverride: Int = 0

    @Volatile
    var lastLatchedRgb: ByteArray = ByteArray(ledCount * 3)
        private set

    @Volatile
    var framesReceived: Long = 0
        private set

    private val json = Json { ignoreUnknownKeys = true }

    override suspend fun httpGet(url: String): String = when {
        url.endsWith("/json/info") -> {
            """
                {
                  "ver": "0.14.4-demo",
                  "leds": { "count": $ledCount },
                  "name": "$name",
                  "udpport": 21324,
                  "mac": "demo00000500"
                }
            """.trimIndent()
        }
        url.endsWith("/json/state") -> stateJson()
        else -> throw IOException("Unknown demo endpoint: $url")
    }

    override suspend fun httpPostJson(url: String, jsonBody: String): String {
        val obj: JsonObject = json.parseToJsonElement(jsonBody).jsonObject
        obj["on"]?.jsonPrimitive?.booleanOrNull?.let { on = it }
        obj["bri"]?.jsonPrimitive?.intOrNull?.let { brightness = it.coerceIn(0, 255) }
        obj["lor"]?.jsonPrimitive?.intOrNull?.let { liveOverride = it }
        return stateJson()
    }

    override suspend fun sendUdpPackets(host: String, port: Int, packets: List<ByteArray>) {
        if (packets.isEmpty()) return
        val staging = ByteArray(ledCount * 3)
        var latched = false
        for (pkt in packets) {
            if (pkt.size < DdpPacketizer.HEADER_SIZE) continue
            val flags = pkt[0].toInt() and 0xFF
            val offset =
                ((pkt[4].toInt() and 0xFF) shl 24) or
                    ((pkt[5].toInt() and 0xFF) shl 16) or
                    ((pkt[6].toInt() and 0xFF) shl 8) or
                    (pkt[7].toInt() and 0xFF)
            val len = ((pkt[8].toInt() and 0xFF) shl 8) or (pkt[9].toInt() and 0xFF)
            if (offset < staging.size && pkt.size >= DdpPacketizer.HEADER_SIZE + len) {
                val copyLen = minOf(len, staging.size - offset)
                pkt.copyInto(
                    destination = staging,
                    destinationOffset = offset,
                    startIndex = DdpPacketizer.HEADER_SIZE,
                    endIndex = DdpPacketizer.HEADER_SIZE + copyLen
                )
            }
            if ((flags and DdpPacketizer.FLAG_PUSH) != 0) {
                latched = true
            }
        }
        if (latched) {
            lastLatchedRgb = staging
            framesReceived++
        }
    }

    private fun stateJson(): String = buildJsonObject {
        put("on", on)
        put("bri", brightness)
        put("lor", liveOverride)
    }.toString()
}
