package com.x3dled.app.wled

import java.net.DatagramPacket
import java.net.DatagramSocket
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WledRepositoryTest {
    @Test
    fun `connects to MockWebServer and sends test flash over UDP DDP`() = runTest {
        MockWebServer().use { server ->
            server.enqueue(
                MockResponse().setBody(
                    """{"ver":"0.14.4","leds":{"count":500},"name":"MockTree","udpport":21324}"""
                )
            )
            server.enqueue(MockResponse().setBody("""{"on":true,"bri":180,"lor":0}"""))
            server.enqueue(MockResponse().setBody("""{"on":true,"live":false,"lor":0}"""))
            server.enqueue(MockResponse().setBody("""{"on":true,"live":false,"lor":0}"""))
            server.start()

            DatagramSocket(0).use { udp ->
                udp.soTimeout = 2000
                val repo = WledRepository()
                val res = repo.connect(server.hostName, server.port, udp.localPort)
                assertTrue(res.isSuccess)
                assertTrue(repo.connectionState.value is ConnectionState.Connected)
                assertEquals(500, repo.activeLedCount())

                val flashRes = repo.testFlash()
                assertTrue(flashRes.isSuccess)

                val buf = ByteArray(2048)
                val pkt = DatagramPacket(buf, buf.size)
                udp.receive(pkt)
                assertEquals(1450, pkt.length)

                repo.disconnect()
                assertTrue(repo.connectionState.value is ConnectionState.Disconnected)
            }
        }
    }

    @Test
    fun `connectDemo sets connected state with 500 virtual LEDs`() = runTest {
        val repo = WledRepository()
        val res = repo.connectDemo(500)
        assertTrue(res.isSuccess)
        val state = repo.connectionState.value as ConnectionState.Connected
        assertEquals("Demo Virtual Tree", state.info.name)
        assertEquals(500, state.info.ledCount)
        repo.disconnect()
    }
}
