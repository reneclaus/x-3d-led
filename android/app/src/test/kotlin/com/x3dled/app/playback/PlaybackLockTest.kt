package com.x3dled.app.playback

import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.x3dled.app.data.TreeProfileStore
import com.x3dled.app.wled.WledRepository
import com.x3dled.app.wled.connectFake
import com.x3dled.app.wled.fakeWledRepository
import com.x3dled.core.anim.FlashlightAnimation
import com.x3dled.core.anim.ProjectionAnimation
import com.x3dled.core.model.LedCloud
import com.x3dled.core.phonetrack.CamPose
import com.x3dled.core.phonetrack.LockResult
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [35])
class PlaybackLockTest {
    private class FakeLock : LockSource {
        var pending: ((LockOutcome) -> Unit)? = null
        var canceled = false

        override fun lock(cloud: LedCloud, onDone: (LockOutcome) -> Unit) {
            pending = onDone
        }

        override fun cancel() {
            canceled = true
        }
    }

    private class FakeAim : AimSource {
        var running = false
        var calibration: Pair<DoubleArray, Double>? = null

        override fun start(cloud: LedCloud) {
            running = true
        }

        override fun stop() {
            running = false
        }

        override fun calibrate(eye: DoubleArray, yawRad: Double) {
            calibration = eye to yawRad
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

    private val lock = FakeLock()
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
            phoneTracker = aim,
            lockSource = lock
        )
    }

    private fun result(eye: DoubleArray, yaw: Double?) =
        LockResult(CamPose(doubleArrayOf(1.0, 0.0, 0.0, 0.0, 1.0, 0.0, 0.0, 0.0, 1.0), DoubleArray(3)), eye, 100, 90, 0.8, 0.1, yaw)

    @After
    fun tidy() {
        ProjectionAnimation.eye = null
        ProjectionAnimation.endLock(null)
    }

    @Test
    fun lockingTheProjectionSetsTheViewersEye() {
        val c = controller()
        c.selectAnimation(ProjectionAnimation.id)
        c.startLock()
        assertTrue(c.state.value.isLocking)
        assertTrue(c.state.value.isPlaying)
        lock.pending!!(LockOutcome(true, "Locked", result(doubleArrayOf(1.0, -3.0, 1.2), 0.3)))
        assertFalse(c.state.value.isLocking)
        assertEquals(-3.0, ProjectionAnimation.eye!![1], 0.0)
        assertEquals("Locked", c.state.value.lockMessage)
        c.stop()
    }

    @Test
    fun aFailedLockKeepsTheOldEye() {
        val c = controller()
        ProjectionAnimation.eye = doubleArrayOf(0.0, -2.0, 1.0)
        c.selectAnimation(ProjectionAnimation.id)
        c.startLock()
        lock.pending!!(LockOutcome(false, "Couldn't see the tree"))
        assertEquals(-2.0, ProjectionAnimation.eye!![1], 0.0)
        assertEquals("Couldn't see the tree", c.state.value.lockMessage)
        c.stop()
    }

    @Test
    fun lockingTheFlashlightHandsPositionAndHeadingToThePhoneTracker() {
        val c = controller()
        c.selectAnimation(FlashlightAnimation.id)
        c.play()
        assertTrue(aim.running)
        c.startLock()
        // The lock needs the camera to itself.
        assertFalse(aim.running)
        lock.pending!!(LockOutcome(true, "Locked", result(doubleArrayOf(0.5, -2.5, 1.1), 1.25)))
        assertTrue(aim.running)
        assertEquals(1.25, aim.calibration!!.second, 0.0)
        assertEquals(-2.5, aim.calibration!!.first[1], 0.0)
        c.stop()
    }

    @Test
    fun theFlashlightTracksByItselfAndReportsWhatItSees() {
        val c = controller()
        c.selectAnimation(FlashlightAnimation.id)
        assertFalse(aim.running)
        c.play()
        // No lock needed: playing the flashlight starts the phone tracker.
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

    @Test
    fun lockingNeedsAConnectedTree() {
        val c = controller(connected = false)
        c.selectAnimation(ProjectionAnimation.id)
        c.startLock()
        assertFalse(c.state.value.isLocking)
        assertFalse(c.state.value.isPlaying)
        assertNull(lock.pending)
        assertTrue(c.state.value.lockMessage!!.contains("Connect"))
    }

    @Test
    fun otherAnimationsCannotBeLocked() {
        val c = controller()
        c.selectAnimation("snake")
        c.startLock()
        assertFalse(c.state.value.isLocking)
        assertNull(lock.pending)
        assertNotNull(c.state.value)
    }

    @Test
    fun leavingTheAnimationCancelsTheLock() {
        val c = controller()
        c.selectAnimation(ProjectionAnimation.id)
        c.startLock()
        c.selectAnimation("snake")
        assertTrue(lock.canceled)
        assertFalse(c.state.value.isLocking)
        c.stop()
    }
}
