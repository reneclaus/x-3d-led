package com.reneclaus.x3dled.app.playback

import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.reneclaus.x3dled.app.data.TreeProfileStore
import com.reneclaus.x3dled.app.wled.connectFake
import com.reneclaus.x3dled.app.wled.fakeWledRepository
import com.reneclaus.x3dled.core.anim.FlashlightAnimation
import com.reneclaus.x3dled.core.anim.HideAndSeekAnimation
import com.reneclaus.x3dled.core.anim.ProjectionAnimation
import com.reneclaus.x3dled.core.model.LedCloud
import com.reneclaus.x3dled.core.phonetrack.PhonePose
import com.reneclaus.x3dled.core.phonetrack.PhoneTracking
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [35])
class PlaybackPhoneTrackerTest {
    /** Stands in for the phone tracker: running while started, publishing nothing by itself. */
    private class FakeAim : AimSource {
        var running = false

        override fun start(cloud: LedCloud) {
            if (!running) PhoneTracking.begin()
            running = true
        }

        override fun stop() {
            if (running) PhoneTracking.end()
            running = false
        }

        var recordingOn = false
        var listener: ((AimStatus?) -> Unit)? = null

        override fun setRecording(on: Boolean) {
            recordingOn = on
        }

        override fun setStatusListener(listener: ((AimStatus?) -> Unit)?) {
            this.listener = listener
        }
    }

    private val aim = FakeAim()

    private fun controller(connected: Boolean = true): PlaybackController {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val repo = fakeWledRepository()
        if (connected) runBlocking { repo.connectFake(500).getOrThrow() }
        return PlaybackController(
            appContext = ctx,
            treeProfileStore = TreeProfileStore(ctx),
            wledRepository = repo,
            startServiceHook = { _, _ -> },
            stopServiceHook = { _, _ -> },
            phoneTracker = aim
        )
    }

    private fun phoneAt(eye: DoubleArray) =
        PhonePose(eye, doubleArrayOf(1.0, 0.0, 0.0, 0.0, 1.0, 0.0, 0.0, 0.0, 1.0), DoubleArray(3), System.nanoTime(), 0.0)

    @After
    fun tidy() {
        ProjectionAnimation.unlockView()
        ProjectionAnimation.eye = null
        PhoneTracking.end()
    }

    @Test
    fun lockFixesTheViewWhereThePhoneIsTrackedAndRestsTheCamera() {
        val c = controller()
        c.selectAnimation(ProjectionAnimation.id)
        c.play()
        assertTrue(aim.running)
        PhoneTracking.publish(phoneAt(doubleArrayOf(1.0, -3.0, 1.2)))
        c.toggleViewLock()
        assertTrue(c.state.value.viewLocked)
        assertEquals(-3.0, ProjectionAnimation.lockedEye!![1], 0.0)
        assertTrue(c.state.value.lockMessage!!.startsWith("Locked"))
        // Locked, the picture needs no tracker.
        assertFalse(aim.running)
        // Unlock: it follows the phone again.
        c.toggleViewLock()
        assertFalse(c.state.value.viewLocked)
        assertNull(ProjectionAnimation.lockedEye)
        assertTrue(aim.running)
        c.stop()
    }

    @Test
    fun lockNeedsThePhoneTracked() {
        val c = controller()
        c.selectAnimation(ProjectionAnimation.id)
        c.toggleViewLock()
        assertFalse(c.state.value.viewLocked)
        assertTrue(c.state.value.lockMessage!!.contains("Press Play"))
        c.play()
        // Playing, but the tracker has not placed the phone yet.
        c.toggleViewLock()
        assertFalse(c.state.value.viewLocked)
        assertTrue(c.state.value.lockMessage!!.contains("isn't tracked yet"))
        assertNull(ProjectionAnimation.lockedEye)
        c.stop()
    }

    @Test
    fun theButtonLabelFollowsTheSelectedAnimation() {
        val c = controller()
        c.selectAnimation(HideAndSeekAnimation.id)
        assertEquals("Search", c.state.value.buttonLabel)
        c.selectAnimation(FlashlightAnimation.id)
        assertNull(c.state.value.buttonLabel)
    }

    @Test
    fun theFlashlightTracksByItselfAndReportsWhatItSees() {
        val c = controller()
        c.selectAnimation(FlashlightAnimation.id)
        assertFalse(aim.running)
        c.play()
        // Playing the flashlight starts the phone tracker.
        assertTrue(aim.running)
        aim.listener!!(AimStatus(cameraOn = true, located = true, message = "Found you", distanceM = 2.4))
        assertEquals("Found you", c.state.value.aimStatus!!.message)
        c.setFlashlightRecording(true)
        assertTrue(aim.recordingOn)
        assertTrue(c.state.value.flashlightRecording)
        c.setFlashlightRecording(false)
        assertFalse(aim.recordingOn)
        c.selectAnimation("snake")
        assertFalse(aim.running)
        c.stop()
    }
}
