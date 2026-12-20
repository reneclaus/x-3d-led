package com.reneclaus.x3dled.core.wled

import com.reneclaus.x3dled.core.model.RgbBuffer
import com.reneclaus.x3dled.core.model.WledDevice
import com.reneclaus.x3dled.core.model.WledInfo
import java.io.IOException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * High-level WLED controller client supporting HTTP JSON inspection/control and UDP DDP streaming.
 *
 * Frame streaming is rate limited so no caller can flood the controller: it shows at most about
 * 42 frames/s (a 600 LED strip), and past that it drops packets, which makes animations stutter,
 * loses timed codes, and can starve the controller of memory. [sendFrame] therefore sends at most
 * [maxFrameRateHz] frames per second and silently skips the frames above that; a caller that
 * renders faster just has its extra frames dropped.
 * Pass 0 to disable the limit (tests).
 */
class WledClient(
    private val device: WledDevice,
    private val transport: WledTransport = JvmWledTransport(),
    private val packetizer: DdpPacketizer = DdpPacketizer(),
    private val maxFrameRateHz: Double = DEFAULT_MAX_FRAME_RATE_HZ,
    private val clockNs: () -> Long = System::nanoTime
) {
    private val minFrameIntervalNs: Long =
        if (maxFrameRateHz > 0.0) (1e9 / maxFrameRateHz).toLong() else 0L
    private val frameGate = Any()
    private var nextFrameAtNs = Long.MIN_VALUE

    /** True when a frame may be sent now (and reserves the slot), false to drop it. Never queues. */
    private fun admitFrame(): Boolean {
        if (minFrameIntervalNs == 0L) return true
        synchronized(frameGate) {
            val now = clockNs()
            if (nextFrameAtNs != Long.MIN_VALUE && now < nextFrameAtNs) return false
            nextFrameAtNs = now + minFrameIntervalNs
            return true
        }
    }

    private val json = Json { ignoreUnknownKeys = true }

    private fun baseUrl(): String {
        val host = device.host.trim()
        val formattedHost = if (host.contains(":") && !host.startsWith("[")) "[$host]" else host
        return "http://$formattedHost:${device.httpPort}"
    }

    suspend fun fetchInfo(): Result<WledInfo> = runCatching {
        val raw = transport.httpGet("${baseUrl()}/json/info")
        parseWledInfo(raw, device.ddpPort)
    }

    /** Raw JSON from a WLED endpoint such as `/json/info` or `/json/cfg` (diagnostics). */
    suspend fun fetchRawJson(path: String): Result<String> = runCatching {
        transport.httpGet("${baseUrl()}$path")
    }

    suspend fun setState(
        on: Boolean? = null,
        brightness: Int? = null,
        liveOverride: Int? = null,
        live: Boolean? = null
    ): Result<Unit> = runCatching {
        val payload =
            buildJsonObject {
                if (on != null) put("on", on)
                if (brightness != null) put("bri", brightness.coerceIn(0, 255))
                if (liveOverride != null) put("lor", liveOverride)
                if (live != null) put("live", live)
            }.toString()
        transport.httpPostJson("${baseUrl()}/json/state", payload)
        Unit
    }

    /**
     * Enables incoming UDP/DDP realtime streaming on WLED (`on = true`, `lor = 0`).
     * Note: in WLED's JSON API `lor = 0` accepts DDP packets while `lor = 1/2` suppresses them.
     */
    suspend fun enableLiveStream(brightness: Int? = null): Result<Unit> =
        setState(on = true, brightness = brightness, liveOverride = 0)

    /**
     * Releases WLED realtime playback (`live = false`, `lor = 0`) so normal effects resume cleanly.
     */
    suspend fun releaseLiveOverride(): Result<Unit> = setState(live = false, liveOverride = 0)

    /**
     * Streams a full per-LED RGB frame to WLED via UDP DDP (`device.ddpPort`).
     */
    suspend fun sendFrame(rgbBuffer: RgbBuffer): Result<Unit> = runCatching {
        if (!admitFrame()) return@runCatching
        val packets = packetizer.buildPackets(rgbBuffer)
        transport.sendUdpPackets(device.host, device.ddpPort, packets)
    }

    /**
     * Streams a raw RGB byte array (`3 * ledCount` bytes) via UDP DDP.
     */
    suspend fun sendFrame(rgbBytes: ByteArray): Result<Unit> = runCatching {
        if (!admitFrame()) return@runCatching
        val packets = packetizer.buildPackets(rgbBytes)
        transport.sendUdpPackets(device.host, device.ddpPort, packets)
    }

    /** Round trip to the controller in milliseconds (a ping), or null without an answer in [timeoutMs]. */
    suspend fun probeLatencyMs(timeoutMs: Int = PROBE_TIMEOUT_MS): Long? =
        runCatching { transport.ping(device.host, timeoutMs) }.getOrNull()

    fun close() {
        transport.close()
    }

    companion object {
        /** About 30 frames/s: under what the controller can show (see the class comment). */
        const val DEFAULT_MAX_FRAME_RATE_HZ = 30.0

        const val PROBE_TIMEOUT_MS = 1_000

        fun parseWledInfo(
            rawJson: String,
            ddpPort: Int = DdpPacketizer.DEFAULT_DDP_PORT
        ): WledInfo {
            val root: JsonObject =
                try {
                    Json.parseToJsonElement(rawJson).jsonObject
                } catch (e: Exception) {
                    throw IOException("Invalid WLED /json/info JSON", e)
                }
            val ledsObj =
                root["leds"]?.jsonObject
                    ?: throw IOException("Missing 'leds' object in WLED /json/info")
            val ledCount =
                ledsObj["count"]?.jsonPrimitive?.intOrNull
                    ?: throw IOException("Missing 'leds.count' in WLED /json/info")
            if (ledCount <= 0) {
                throw IOException("Invalid WLED LED count: $ledCount")
            }
            val name = root["name"]?.jsonPrimitive?.content ?: "WLED"
            val version = root["ver"]?.jsonPrimitive?.content ?: "unknown"
            val mac = root["mac"]?.jsonPrimitive?.content ?: ""
            val udpPort = root["udpport"]?.jsonPrimitive?.intOrNull ?: 21324
            return WledInfo(
                name = name,
                version = version,
                ledCount = ledCount,
                mac = mac,
                udpPort = udpPort,
                ddpPort = ddpPort
            )
        }
    }
}
