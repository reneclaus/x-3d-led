package com.reneclaus.x3dled.core.wled

import com.reneclaus.x3dled.core.model.RgbBuffer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class DdpPacketizerTest {
    @Test
    fun `packet header layout and multi-packet fragmentation boundaries`() {
        val packetizer = DdpPacketizer()

        // 1 LED -> 1 packet, 3 bytes payload, PUSH=1
        val p1 = packetizer.buildPackets(RgbBuffer(1))
        assertEquals(1, p1.size)
        assertEquals(13, p1[0].size)
        assertEquals(0x41.toByte(), p1[0][0]) // VER1 | PUSH
        assertEquals(1.toByte(), p1[0][1]) // seq 1
        assertEquals(0x01.toByte(), p1[0][2]) // RGB
        assertEquals(0x01.toByte(), p1[0][3]) // dest 1
        assertEquals(0, readInt32BE(p1[0], 4))
        assertEquals(3, readUInt16BE(p1[0], 8))

        // 480 LEDs -> exactly 1 packet of 1440 bytes
        val p480 = packetizer.buildPackets(RgbBuffer(480))
        assertEquals(1, p480.size)
        assertEquals(1450, p480[0].size)
        assertEquals(0x41.toByte(), p480[0][0])
        assertEquals(2.toByte(), p480[0][1]) // seq 2
        assertEquals(1440, readUInt16BE(p480[0], 8))

        // 481 LEDs -> 2 packets (1440 + 3)
        val p481 = packetizer.buildPackets(RgbBuffer(481))
        assertEquals(2, p481.size)
        assertEquals(0x40.toByte(), p481[0][0]) // PUSH = 0
        assertEquals(0x41.toByte(), p481[1][0]) // PUSH = 1
        assertEquals(0, readInt32BE(p481[0], 4))
        assertEquals(1440, readInt32BE(p481[1], 4))
        assertEquals(3, readUInt16BE(p481[1], 8))

        // 500 LEDs -> 2 packets (1440 + 60)
        val buf500 = RgbBuffer(500)
        buf500.setLed(0, 11, 22, 33)
        buf500.setLed(499, 210, 220, 230)
        val p500 = packetizer.buildPackets(buf500)
        assertEquals(2, p500.size)
        assertEquals(1450, p500[0].size)
        assertEquals(70, p500[1].size)
        assertEquals(11.toByte(), p500[0][10])
        assertEquals(230.toByte(), p500[1][10 + 19 * 3 + 2])

        // 1000 LEDs -> 3 packets (1440 + 1440 + 120)
        val p1000 = packetizer.buildPackets(RgbBuffer(1000))
        assertEquals(3, p1000.size)
        assertEquals(0x40.toByte(), p1000[0][0])
        assertEquals(0x40.toByte(), p1000[1][0])
        assertEquals(0x41.toByte(), p1000[2][0])
        assertEquals(2880, readInt32BE(p1000[2], 4))
        assertEquals(120, readUInt16BE(p1000[2], 8))
    }

    @Test
    fun `sequence counter rolls over cleanly from 15 to 1`() {
        val packetizer = DdpPacketizer()
        val buf = RgbBuffer(1)
        val seqs = (1..20).map { packetizer.buildPackets(buf).single()[1].toInt() and 0x0F }
        assertEquals((1..15).toList() + (1..5).toList(), seqs)
        assertTrue(seqs.all { it in 1..15 })
    }

    private fun readInt32BE(b: ByteArray, off: Int): Int = ((b[off].toInt() and 0xFF) shl 24) or
        ((b[off + 1].toInt() and 0xFF) shl 16) or
        ((b[off + 2].toInt() and 0xFF) shl 8) or
        (b[off + 3].toInt() and 0xFF)

    private fun readUInt16BE(b: ByteArray, off: Int): Int =
        ((b[off].toInt() and 0xFF) shl 8) or (b[off + 1].toInt() and 0xFF)
}
