package com.x3dled.core.flashlight2

import com.x3dled.core.model.LedCloud
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Closed-loop checks of Flashlight2 in the simulator (see `runFlashlight2Sim` for the full runs). */
class Flashlight2SimTest {
    private val cloud = LedCloud.jsonFormat.decodeFromString(LedCloud.serializer(), javaClass.getResource("/flashlight/tree-dec10.json")!!.readText())

    private fun run(scenario: String, latencyMs: Double = 35.0) =
        FlashSim(cloud, FlashSim.Config(seconds = 8.0, scenario = scenario, latencyMs = latencyMs)).run()

    @Test
    fun tracksEveryFrameWithoutWrongFixes() {
        for (scenario in listOf("wave", "walk", "close")) {
            val r = run(scenario)
            assertEquals("$scenario: wrong fixes", 0, r.wrongFixes)
            assertTrue("$scenario: fixes per second ${r.fixes / r.seconds}", r.fixes / r.seconds > 50)
            assertTrue("$scenario: beam miss ${r.missMedianDeg}", r.missMedianDeg < 1.5)
            assertTrue("$scenario: eye error ${r.eyeErrMedianCm}", r.eyeErrMedianCm < 1.5)
        }
    }

    @Test
    fun learnsALongerLatency() {
        val r = run("fast", latencyMs = 80.0)
        assertEquals(80.0, r.latencyMs, 15.0)
        assertEquals(0, r.wrongFixes)
    }
}
