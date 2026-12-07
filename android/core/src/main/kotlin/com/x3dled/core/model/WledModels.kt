package com.x3dled.core.model

import kotlinx.serialization.Serializable

/**
 * Discovered or manually configured WLED controller on the local network.
 */
@Serializable
data class WledDevice(
    val name: String,
    val host: String,
    val httpPort: Int = 80,
    val ddpPort: Int = 4048,
    val ledCount: Int? = null,
    val version: String? = null,
    val mac: String? = null,
    val isDemo: Boolean = false
)

/**
 * Parsed subset of WLED `/json/info` response.
 */
@Serializable
data class WledInfo(
    val name: String,
    val version: String,
    val ledCount: Int,
    val mac: String = "",
    val udpPort: Int = 21324,
    val ddpPort: Int = 4048
)

/**
 * Mutable RGB byte buffer (`3 * ledCount` bytes: `[R0, G0, B0, R1, G1, B1, ...]`)
 * reused across animation frames to minimize GC pressure at 60 FPS.
 */
class RgbBuffer(val ledCount: Int) {
    val bytes: ByteArray = ByteArray(ledCount * 3)

    fun setLed(index: Int, r: Int, g: Int, b: Int) {
        if (index !in 0 until ledCount) return
        val base = index * 3
        bytes[base] = r.coerceIn(0, 255).toByte()
        bytes[base + 1] = g.coerceIn(0, 255).toByte()
        bytes[base + 2] = b.coerceIn(0, 255).toByte()
    }

    fun getRed(index: Int): Int = bytes[index * 3].toInt() and 0xFF

    fun getGreen(index: Int): Int = bytes[index * 3 + 1].toInt() and 0xFF

    fun getBlue(index: Int): Int = bytes[index * 3 + 2].toInt() and 0xFF

    fun fill(r: Int, g: Int, b: Int) {
        val rb = r.coerceIn(0, 255).toByte()
        val gb = g.coerceIn(0, 255).toByte()
        val bb = b.coerceIn(0, 255).toByte()
        for (i in 0 until ledCount) {
            val base = i * 3
            bytes[base] = rb
            bytes[base + 1] = gb
            bytes[base + 2] = bb
        }
    }

    fun clear() {
        bytes.fill(0)
    }

    fun copyFrom(other: RgbBuffer) {
        require(other.ledCount == ledCount) { "LED count mismatch: ${other.ledCount} != $ledCount" }
        other.bytes.copyInto(bytes)
    }
}

/**
 * Platform-independent 8-bit grayscale camera image buffer (`0..255` unsigned luma).
 */
class GrayscaleFrame(val width: Int, val height: Int, val luma: ByteArray) {
    init {
        require(width > 0 && height > 0) { "Dimensions must be positive" }
        require(luma.size == width * height) {
            "Expected ${width * height} luma bytes, got ${luma.size}"
        }
    }

    fun getLuma(x: Int, y: Int): Int = luma[y * width + x].toInt() and 0xFF

    fun computeMeanLuma(): Double {
        var sum = 0L
        for (b in luma) {
            sum += (b.toInt() and 0xFF)
        }
        return sum.toDouble() / luma.size.toDouble()
    }
}
