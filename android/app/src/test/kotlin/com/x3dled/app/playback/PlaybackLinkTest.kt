package com.x3dled.app.playback

import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.x3dled.app.data.TreeProfileStore
import com.x3dled.app.wled.FakeWledTransport
import com.x3dled.app.wled.WledRepository
import com.x3dled.core.model.LedCloud
import com.x3dled.core.model.WledDevice
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/** Playback holds the stream back while the Wi-Fi to the tree is asleep or behind. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [35])
class PlaybackLinkTest {
    /** A controller whose pings take [pingMs] (null: never answered, after the timeout). */
    private class SlowLinkTransport(@Volatile var pingMs: Long?) : FakeWledTransport() {
        override suspend fun ping(host: String, timeoutMs: Int): Long? {
            val ms = pingMs
            delay(ms ?: timeoutMs.toLong())
            return ms
        }
    }

    private class NoAim : AimSource {
        override fun start(cloud: LedCloud) = Unit

        override fun stop() = Unit

        override fun calibrate(eye: DoubleArray, yawRad: Double) = Unit

        override fun setRecording(on: Boolean) = Unit

        override fun setStatusListener(listener: ((AimStatus?) -> Unit)?) = Unit
    }

    private fun controller(transport: FakeWledTransport): PlaybackController {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val repo = WledRepository { transport }
        runBlocking { repo.connectDevice(WledDevice(name = "Fake Tree", host = "fake.local")).getOrThrow() }
        return PlaybackController(
            appContext = ctx,
            treeProfileStore = TreeProfileStore(ctx),
            wledRepository = repo,
            startServiceHook = { _, _ -> },
            stopServiceHook = { _, _ -> },
            phoneTracker = NoAim(),
            lockSource =
            object : LockSource {
                override fun lock(cloud: LedCloud, onDone: (LockOutcome) -> Unit) = Unit

                override fun cancel() = Unit
            }
        )
    }

    @Test
    fun aColdStartWaitsForThePingAndAQuickLinkStreamsAtTheFullRate() = runBlocking {
        val transport = SlowLinkTransport(pingMs = 300)
        val c = controller(transport)
        c.play(notifyService = false)
        delay(150)
        // The first ping is still out: nothing sent yet, and the button says why.
        assertEquals(0L, transport.framesReceived)
        assertEquals("Waking the tree's Wi-Fi…", c.state.value.linkNote)
        transport.pingMs = 5
        delay(3_500)
        val before = transport.framesReceived
        assertTrue("frames flow after the warm-up", before > 0)
        delay(1_000)
        val perSecond = transport.framesReceived - before
        assertTrue("about 30 frames/s once ramped up, got $perSecond", perSecond in 20..31)
        assertNull(c.state.value.linkNote)
        c.stop(notifyService = false)
    }

    @Test
    fun aLinkThatFallsBehindSlowsTheStreamAndPausesIt() = runBlocking {
        val transport = SlowLinkTransport(pingMs = 5)
        val c = controller(transport)
        c.play(notifyService = false)
        delay(3_000)
        assertNull(c.state.value.linkNote)
        transport.pingMs = null // pings go unanswered: frames are queuing somewhere
        delay(2_800)
        assertNotNull(c.state.value.linkNote)
        val before = transport.framesReceived
        delay(1_000)
        assertEquals("paused while the link is behind", before, transport.framesReceived)
        c.stop(notifyService = false)
        assertNull(c.state.value.linkNote)
    }
}
