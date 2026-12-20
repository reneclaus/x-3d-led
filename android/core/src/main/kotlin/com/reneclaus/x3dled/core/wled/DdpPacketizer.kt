package com.reneclaus.x3dled.core.wled

import com.reneclaus.x3dled.core.model.RgbBuffer

/**
 * Builds 10-byte DDP v1 (Distributed Display Protocol) packets for RGB LED frames.
 *
 * Header layout (10 bytes, big-endian):
 * - Byte 0: flags (`0x40` = version 1, `0x01` = PUSH flag on final packet)
 * - Byte 1: sequence number (`1..15` cycling in lower 4 bits)
 * - Byte 2: data type (`0x01` = 8-bit RGB)
 * - Byte 3: destination ID (`0x01`)
 * - Bytes 4..7: 32-bit big-endian byte offset into frame buffer
 * - Bytes 8..9: 16-bit big-endian payload byte length (`<= 1440`)
 */
class DdpPacketizer(private val maxPayloadBytes: Int = DEFAULT_MAX_PAYLOAD_BYTES) {
    init {
        require(maxPayloadBytes in 3..DEFAULT_MAX_PAYLOAD_BYTES && maxPayloadBytes % 3 == 0) {
            "maxPayloadBytes must be a multiple of 3 in 3..$DEFAULT_MAX_PAYLOAD_BYTES"
        }
    }

    private var sequenceCounter: Int = 1

    /**
     * Fragments [rgbBuffer] into one or more ready-to-send UDP DDP packets.
     */
    fun buildPackets(rgbBuffer: RgbBuffer): List<ByteArray> = buildPackets(rgbBuffer.bytes)

    /**
     * Fragments raw RGB byte array (`3 * ledCount` bytes) into UDP DDP packets.
     */
    fun buildPackets(rgbBytes: ByteArray): List<ByteArray> {
        if (rgbBytes.isEmpty()) return emptyList()
        val total = rgbBytes.size
        val packets = ArrayList<ByteArray>((total + maxPayloadBytes - 1) / maxPayloadBytes)
        var offset = 0
        while (offset < total) {
            val chunkLen = minOf(maxPayloadBytes, total - offset)
            val isLast = (offset + chunkLen) >= total
            val flags = (FLAG_VER1 or if (isLast) FLAG_PUSH else 0).toByte()
            val seq = sequenceCounter.toByte()
            sequenceCounter = (sequenceCounter % 15) + 1

            val packet = ByteArray(HEADER_SIZE + chunkLen)
            packet[0] = flags
            packet[1] = seq
            packet[2] = DATA_TYPE_RGB_8BIT
            packet[3] = DEST_ID_DEFAULT
            packet[4] = ((offset ushr 24) and 0xFF).toByte()
            packet[5] = ((offset ushr 16) and 0xFF).toByte()
            packet[6] = ((offset ushr 8) and 0xFF).toByte()
            packet[7] = (offset and 0xFF).toByte()
            packet[8] = ((chunkLen ushr 8) and 0xFF).toByte()
            packet[9] = (chunkLen and 0xFF).toByte()

            rgbBytes.copyInto(
                packet,
                destinationOffset = HEADER_SIZE,
                startIndex = offset,
                endIndex =
                offset + chunkLen
            )
            packets.add(packet)
            offset += chunkLen
        }
        return packets
    }

    companion object {
        const val DEFAULT_DDP_PORT = 4048
        const val HEADER_SIZE = 10
        const val DEFAULT_MAX_PAYLOAD_BYTES = 1440 // 480 RGB LEDs
        const val FLAG_VER1 = 0x40
        const val FLAG_PUSH = 0x01
        const val DATA_TYPE_RGB_8BIT: Byte = 0x01
        const val DEST_ID_DEFAULT: Byte = 0x01
    }
}
