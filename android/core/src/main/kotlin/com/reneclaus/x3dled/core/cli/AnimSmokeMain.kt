package com.reneclaus.x3dled.core.cli

import com.reneclaus.x3dled.core.anim.AnimationParams
import com.reneclaus.x3dled.core.anim.AnimationRegistry
import com.reneclaus.x3dled.core.model.LedPoint
import com.reneclaus.x3dled.core.model.LedStatus
import com.reneclaus.x3dled.core.model.RgbBuffer
import com.reneclaus.x3dled.core.model.TreeNormalizer
import com.reneclaus.x3dled.core.model.WledDevice
import com.reneclaus.x3dled.core.wled.WledClient
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking

/**
 * Streams a 60 FPS 3D volumetric animation to WLED / `sim/wled_mock.py` over UDP DDP.
 */
object AnimSmokeMain {
    @JvmStatic
    fun main(args: Array<String>) = runBlocking {
        val host = args.getOrNull(0) ?: "127.0.0.1"
        val httpPort = args.getOrNull(1)?.toIntOrNull() ?: 8080
        val ddpPort = args.getOrNull(2)?.toIntOrNull() ?: 4048
        val frames = args.getOrNull(3)?.toIntOrNull() ?: 120
        val animId = args.getOrNull(4) ?: "volumetric_plasma"

        val client =
            WledClient(
                WledDevice(
                    name = "AnimSmokeTarget",
                    host = host,
                    httpPort = httpPort,
                    ddpPort = ddpPort
                )
            )
        try {
            val info = client.fetchInfo().getOrThrow()
            val rawPoints =
                (0 until info.ledCount).map { idx ->
                    val u = idx.toDouble() / (info.ledCount - 1).coerceAtLeast(1)
                    val r = (1.0 - 0.88 * u) * 0.62
                    val th = u * 15.0 * 2.0 * PI
                    LedPoint(
                        index = idx,
                        x = r * cos(th),
                        y = r * sin(th),
                        z = u * 1.8,
                        status = LedStatus.MEASURED
                    )
                }
            val cloud = TreeNormalizer.normalize("anim-smoke", rawPoints)
            val anim = AnimationRegistry.byId(animId)
            val params = AnimationParams()
            val buf = RgbBuffer(info.ledCount)

            client.enableLiveStream(brightness = 200).getOrThrow()
            for (f in 0 until frames) {
                anim.render(cloud, timeSec = f / 60.0, params = params, outBuffer = buf)
                client.sendFrame(buf).getOrThrow()
                delay(16L)
            }
            client.releaseLiveOverride().getOrThrow()
            println("Streamed $frames 3D animation frames (${anim.id}) cleanly")
        } finally {
            client.close()
        }
    }
}
