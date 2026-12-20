package com.reneclaus.x3dled.core.cli

import com.reneclaus.x3dled.core.model.RgbBuffer
import com.reneclaus.x3dled.core.model.WledDevice
import com.reneclaus.x3dled.core.wled.WledClient
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking

/**
 * Simple CLI smoke driver verifying live HTTP JSON + 60 FPS UDP DDP streaming against WLED / `sim/wled_mock.py`.
 */
object WledSmokeMain {
    @JvmStatic
    fun main(args: Array<String>) = runBlocking {
        val host = args.getOrNull(0) ?: "127.0.0.1"
        val httpPort = args.getOrNull(1)?.toIntOrNull() ?: 8080
        val ddpPort = args.getOrNull(2)?.toIntOrNull() ?: 4048
        val frames = args.getOrNull(3)?.toIntOrNull() ?: 60

        val client =
            WledClient(
                WledDevice(
                    name = "SmokeTarget",
                    host = host,
                    httpPort = httpPort,
                    ddpPort = ddpPort
                )
            )
        try {
            val info = client.fetchInfo().getOrThrow()
            println("Connected to ${info.name} v${info.version} (${info.ledCount} LEDs)")
            client.enableLiveStream(brightness = 180).getOrThrow()
            val buf = RgbBuffer(info.ledCount)
            for (f in 0 until frames) {
                for (i in 0 until info.ledCount) {
                    val v = (i + f * 4) % 256
                    buf.setLed(i, v, (255 - v), (i * 3) % 256)
                }
                client.sendFrame(buf).getOrThrow()
                delay(16L)
            }
            client.releaseLiveOverride().getOrThrow()
            println("Streamed $frames frames cleanly")
        } finally {
            client.close()
        }
    }
}
