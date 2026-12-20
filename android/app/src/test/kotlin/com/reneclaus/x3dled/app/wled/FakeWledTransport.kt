package com.reneclaus.x3dled.app.wled

import android.content.Context
import com.reneclaus.x3dled.app.di.AppContainer
import com.reneclaus.x3dled.core.model.WledDevice
import com.reneclaus.x3dled.core.model.WledInfo
import com.reneclaus.x3dled.core.wled.DdpPacketizer
import com.reneclaus.x3dled.core.wled.WledTransport
import java.io.IOException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * In-memory WLED controller for tests: it answers the HTTP calls and keeps the last DDP frame it
 * was sent, so tests can run playback without hardware.
 */
open class FakeWledTransport(var ledCount: Int = 500, var name: String = "Fake Tree") : WledTransport {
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
                  "ver": "0.14.4-fake",
                  "leds": { "count": $ledCount },
                  "name": "$name",
                  "udpport": 21324,
                  "mac": "fake00000500"
                }
            """.trimIndent()
        }
        url.endsWith("/json/state") -> stateJson()
        else -> throw IOException("Unknown fake endpoint: $url")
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

    /** The fake answers pings at once. */
    override suspend fun ping(host: String, timeoutMs: Int): Long? = 2L

    private fun stateJson(): String = buildJsonObject {
        put("on", on)
        put("bri", brightness)
        put("lor", liveOverride)
    }.toString()
}

/** A repository whose controllers are [FakeWledTransport]s; connect one with [connectFake]. */
fun fakeWledRepository(ledCount: Int = 500): WledRepository = WledRepository { FakeWledTransport(ledCount) }

/** Connects [this] repository to a fake controller with [ledCount] LEDs. */
suspend fun WledRepository.connectFake(ledCount: Int = 500): Result<WledInfo> =
    connectDevice(WledDevice(name = "Fake Tree", host = "fake.local", ledCount = ledCount))

/** An app container whose controller is a [FakeWledTransport], for tests that run the real playback. */
fun fakeWledContainer(appContext: Context): AppContainer = object : AppContainer(appContext) {
    override val wledRepository: WledRepository = fakeWledRepository()
}
