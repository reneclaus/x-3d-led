package com.reneclaus.x3dled.core.wled

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class LinkPacerTest {
    private val ms = 1_000_000L

    /** Frames [pacer] lets through from a 60 Hz loop over [durationMs] starting at [fromMs]. */
    private fun framesAdmitted(pacer: LinkPacer, fromMs: Long, durationMs: Long): Int {
        var n = 0
        var t = fromMs * ms
        val end = (fromMs + durationMs) * ms
        while (t < end) {
            if (pacer.admit(t)) n++
            t += 16_667_000L
        }
        return n
    }

    @Test
    fun `a warm start streams at once at the full rate and admits every tick`() {
        val p = LinkPacer()
        p.start(0, warm = true)
        assertEquals(LinkPacer.Phase.STREAMING, p.phase)
        assertEquals(30.0, p.fps)
        // At the full rate the client's own 30 fps limit paces, so the pacer lets every tick through.
        assertEquals(60, framesAdmitted(p, 0, 1000))
        assertNull(p.note())
    }

    @Test
    fun `a cold start sends nothing until a probe answers, then ramps up from 10 fps`() {
        val p = LinkPacer()
        p.start(0, warm = false)
        assertEquals(0, framesAdmitted(p, 0, 500))
        assertNotNull(p.note())
        p.onProbe(40)
        assertEquals(LinkPacer.Phase.STREAMING, p.phase)
        assertEquals(10.0, p.fps)
        assertEquals(10, framesAdmitted(p, 500, 1000))
        repeat(4) { p.onProbe(20) }
        assertEquals(30.0, p.fps)
        assertNull(p.note())
    }

    @Test
    fun `a cold start whose probes never answer streams after the warm-up timeout and rises blindly`() {
        val p = LinkPacer(warmupTimeoutMs = 2_000)
        p.start(0, warm = false)
        p.onProbe(null)
        assertEquals(0, framesAdmitted(p, 0, 1990))
        assertTrue(p.admit(2_000 * ms))
        assertEquals(10.0, p.fps)
        repeat(4) { p.onProbe(null) }
        assertEquals(30.0, p.fps)
    }

    @Test
    fun `no ping here streams at the full rate`() {
        val p = LinkPacer()
        p.start(0, warm = false)
        p.probeUnavailable()
        assertEquals(LinkPacer.Phase.STREAMING, p.phase)
        assertEquals(30.0, p.fps)
        p.onProbe(null)
        assertEquals(30.0, p.fps)
    }

    @Test
    fun `growing round trips halve the rate, unanswered probes pause, and it recovers once they come back`() {
        val p = LinkPacer()
        p.start(0, warm = true)
        p.onProbe(15) // the quickest so far
        assertEquals(30.0, p.fps)
        p.onProbe(100) // 85 ms over: neither quick nor slow, hold
        assertEquals(30.0, p.fps)
        p.onProbe(400) // the queue is filling
        assertEquals(15.0, p.fps)
        assertEquals(LinkPacer.Phase.STREAMING, p.phase)
        assertTrue(p.note()!!.contains("15"))
        p.onProbe(null) // second slow probe in a row: stop sending so the queue drains
        assertEquals(LinkPacer.Phase.PAUSED, p.phase)
        assertEquals(0, framesAdmitted(p, 0, 1000))
        p.onProbe(null)
        assertEquals(LinkPacer.Phase.PAUSED, p.phase)
        p.onProbe(30) // drained
        assertEquals(LinkPacer.Phase.STREAMING, p.phase)
        assertEquals(5.0 + 5.0, p.fps) // halved to the floor while paused, then one step up
        repeat(4) { p.onProbe(20) }
        assertEquals(30.0, p.fps)
    }

    @Test
    fun `one lost probe halves the rate but does not pause`() {
        val p = LinkPacer()
        p.start(0, warm = true)
        p.onProbe(10)
        p.onProbe(null)
        assertEquals(15.0, p.fps)
        p.onProbe(12)
        assertEquals(LinkPacer.Phase.STREAMING, p.phase)
        assertEquals(20.0, p.fps)
    }

    @Test
    fun `stopped, it ignores probes and sends nothing`() {
        val p = LinkPacer()
        p.start(0, warm = true)
        p.stop()
        p.onProbe(10)
        assertFalse(p.admit(0))
        assertNull(p.note())
    }
}
