package com.reneclaus.x3dled.core.wled

import com.reneclaus.x3dled.core.model.RgbBuffer
import com.reneclaus.x3dled.core.model.WledDevice
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class WledClientTest {
    @Test
    fun `parses valid info and fails cleanly on malformed json or http error`() = runTest {
        MockWebServer().use { server ->
            server.enqueue(
                MockResponse().setBody(
                    """{"ver":"0.14.4","leds":{"count":500},"name":"LivingTree","udpport":21324,"mac":"aabb"}"""
                )
            )
            server.enqueue(MockResponse().setBody("""{"broken":true}"""))
            server.enqueue(MockResponse().setResponseCode(503))
            server.start()

            val device =
                WledDevice(name = "Test", host = server.hostName, httpPort = server.port)
            val client = WledClient(device)
            try {
                val info = client.fetchInfo().getOrThrow()
                assertEquals(500, info.ledCount)
                assertEquals("LivingTree", info.name)
                assertEquals("0.14.4", info.version)

                assertTrue(client.fetchInfo().isFailure)
                assertTrue(client.fetchInfo().isFailure)
            } finally {
                client.close()
            }
        }
    }

    @Test
    fun `streams 60 frames of 500 LEDs over UDP DDP to local socket`() = runTest {
        MockWebServer().use { httpServer ->
            httpServer.enqueue(MockResponse().setBody("""{"on":true,"bri":128,"lor":0}"""))
            httpServer.enqueue(MockResponse().setBody("""{"on":true,"live":false,"lor":0}"""))
            httpServer.start()

            DatagramSocket(0).use { udpListener ->
                udpListener.soTimeout = 3000
                val latch = CountDownLatch(60)
                val staged = ByteArray(500 * 3)
                var lastLatched = ByteArray(0)
                var packetsCount = 0

                val receiver =
                    thread(start = true) {
                        val buf = ByteArray(2048)
                        val pkt = DatagramPacket(buf, buf.size)
                        while (latch.count > 0) {
                            try {
                                udpListener.receive(pkt)
                                packetsCount++
                                val len =
                                    ((buf[8].toInt() and 0xFF) shl 8) or
                                        (buf[9].toInt() and 0xFF)
                                val off =
                                    ((buf[4].toInt() and 0xFF) shl 24) or
                                        ((buf[5].toInt() and 0xFF) shl 16) or
                                        ((buf[6].toInt() and 0xFF) shl 8) or
                                        (buf[7].toInt() and 0xFF)
                                buf.copyInto(staged, off, 10, 10 + len)
                                if ((buf[0].toInt() and 0x01) != 0) {
                                    lastLatched = staged.copyOf()
                                    latch.countDown()
                                }
                            } catch (_: Exception) {
                                break
                            }
                        }
                    }

                val device =
                    WledDevice(
                        name = "LocalUdp",
                        host = "127.0.0.1",
                        httpPort = httpServer.port,
                        ddpPort = udpListener.localPort
                    )
                val client = WledClient(device, maxFrameRateHz = 0.0)
                try {
                    assertTrue(
                        client.enableLiveStream(brightness = 128).isSuccess
                    )
                    val enableReq = httpServer.takeRequest(1, TimeUnit.SECONDS)
                    assertTrue(enableReq!!.body.readUtf8().contains(""""lor":0"""))

                    val frame = RgbBuffer(500)
                    for (f in 0 until 60) {
                        frame.setLed(0, f, 10, 20)
                        frame.setLed(499, 250 - f, 40, 80)
                        assertTrue(client.sendFrame(frame).isSuccess)
                    }
                    assertTrue(latch.await(5, TimeUnit.SECONDS))
                    receiver.join(2000)
                    assertEquals(120, packetsCount)
                    assertEquals(59.toByte(), lastLatched[0])
                    assertEquals((250 - 59).toByte(), lastLatched[499 * 3])
                    assertTrue(client.releaseLiveOverride().isSuccess)
                    val releaseReq = httpServer.takeRequest(1, TimeUnit.SECONDS)
                    val releaseBody = releaseReq!!.body.readUtf8()
                    assertTrue(releaseBody.contains(""""live":false"""))
                    assertTrue(releaseBody.contains(""""lor":0"""))
                } finally {
                    client.close()
                }
            }
        }
    }

    private class CountingTransport : WledTransport {
        var packets = 0
        override suspend fun httpGet(url: String) = "{}"

        override suspend fun httpPostJson(url: String, jsonBody: String) = "{}"

        override suspend fun sendUdpPackets(host: String, port: Int, packets: List<ByteArray>) {
            this.packets += packets.size
        }
    }

    @Test
    fun `frames above the rate limit are dropped so the controller is never flooded`() = runTest {
        val device = WledDevice(name = "d", host = "h", httpPort = 80, ddpPort = 4048)
        val transport = CountingTransport()
        var now = 0L
        val client = WledClient(device, transport, maxFrameRateHz = 30.0, clockNs = { now })
        val frame = RgbBuffer(100)
        // A caller rendering at 1 kHz for one second.
        var sent = 0
        for (i in 0 until 1000) {
            now = i * 1_000_000L
            val before = transport.packets
            assertTrue(client.sendFrame(frame).isSuccess)
            if (transport.packets > before) sent++
        }
        assertTrue(sent in 29..31, "sent $sent frames in one second")
        // Slower callers are not held back.
        val before = transport.packets
        now += 1_000_000_000L
        client.sendFrame(frame)
        assertEquals(before + 1, transport.packets)
    }
}
