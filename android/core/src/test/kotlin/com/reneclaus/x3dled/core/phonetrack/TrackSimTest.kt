package com.reneclaus.x3dled.core.phonetrack

import com.reneclaus.x3dled.core.model.LedCloud
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Closed-loop checks of the phone tracker in the simulator (see `runTrackSim` for the full runs). */
class TrackSimTest {
    private val cloud = LedCloud.jsonFormat.decodeFromString(LedCloud.serializer(), javaClass.getResource("/phonetrack/tree-dec10.json")!!.readText())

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

    /**
     * Other animations' content: Depth Slice (a thin slice, often out of the tree) and the
     * projected GIF (mostly dark), each with its visibility glow. The mixed path turns away from
     * the tree and back: a color gate learned on the slice's colors once stopped it recovering.
     */
    @Test
    fun tracksUnderOtherAnimations() {
        for ((content, scenario) in listOf("slice" to "mixed", "slice" to "close", "gif" to "walk")) {
            val r = FlashSim(cloud, FlashSim.Config(seconds = if (scenario == "mixed") 20.0 else 8.0, scenario = scenario, content = content)).run()
            assertEquals("$content $scenario: wrong fixes", 0, r.wrongFixes)
            assertTrue("$content $scenario: fixes per second ${r.fixes / r.seconds}", r.fixes / r.seconds > 50)
            assertTrue("$content $scenario: eye error ${r.eyeErrMedianCm}", r.eyeErrMedianCm < 1.5)
        }
    }

    @Test
    fun learnsALongerLatency() {
        val r = run("fast", latencyMs = 80.0)
        assertEquals(80.0, r.latencyMs, 15.0)
        assertEquals(0, r.wrongFixes)
    }
}
