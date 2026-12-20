package com.reneclaus.x3dled.app.playback

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CameraWatchdogTest {
    /** Times (ms, from 0 to [untilMs] in 50 ms steps) at which the watchdog asks for a reopen. */
    private fun reopens(w: CameraWatchdog, fromMs: Long, untilMs: Long, onReopen: (Long) -> Unit = {}): List<Long> {
        val out = mutableListOf<Long>()
        var t = fromMs
        while (t <= untilMs) {
            if (w.shouldReopen(t)) {
                out += t
                onReopen(t)
            }
            t += 50
        }
        return out
    }

    @Test
    fun streamingCameraIsLeftAlone() {
        val w = CameraWatchdog()
        w.opened(0)
        var t = 0L
        while (t < 10_000) {
            w.frame(t)
            assertFalse(w.shouldReopen(t))
            t += 17
        }
    }

    @Test
    fun aCameraErrorReopensAtOnce() {
        val w = CameraWatchdog()
        w.opened(0)
        w.frame(500)
        w.failed()
        assertTrue(w.shouldReopen(520))
        assertEquals(1, w.attempts)
    }

    @Test
    fun framesThatStopReopenAfterTheStallWindow() {
        val w = CameraWatchdog(stallMs = 1500)
        w.opened(0)
        w.frame(1000)
        assertFalse(w.shouldReopen(2400))
        assertTrue(w.shouldReopen(2550))
    }

    @Test
    fun failingAttemptsBackOffUpToTheCap() {
        // In the background every reopen fails at once.
        val w = CameraWatchdog(stallMs = 1500, firstRetryMs = 1000, maxRetryMs = 4000)
        w.opened(0)
        w.failed()
        val times = reopens(w, 0, 16_000) { w.failed() }
        assertEquals(listOf(0L, 1000L, 3000L, 7000L, 11_000L, 15_000L), times)
    }

    @Test
    fun aNudgeRetriesAtOnceAndAFrameResets() {
        val w = CameraWatchdog(stallMs = 1500, firstRetryMs = 1000, maxRetryMs = 4000)
        w.opened(0)
        w.failed()
        reopens(w, 0, 8000) { w.failed() } // backed off to 4 s
        // Back on screen: the camera manager says the camera may be free.
        w.nudge()
        assertTrue(w.shouldReopen(8100))
        // The reopened camera streams again: nothing more to do, and the backoff starts over.
        w.frame(8400)
        assertEquals(0, w.attempts)
        assertFalse(w.shouldReopen(9000))
        w.failed()
        assertTrue(w.shouldReopen(9100))
        w.failed()
        assertFalse(w.shouldReopen(10_000))
        assertTrue(w.shouldReopen(10_100))
    }

    @Test
    fun aNudgeDoesNothingWhileTheCameraWorks() {
        val w = CameraWatchdog()
        w.opened(0)
        w.frame(100)
        w.nudge()
        assertFalse(w.shouldReopen(150))
    }
}
