package com.reneclaus.x3dled.app.playback

import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.reneclaus.x3dled.app.data.AnimationSettingsStore
import com.reneclaus.x3dled.app.data.TreeProfileStore
import com.reneclaus.x3dled.app.ui.components.TreeDiorama
import com.reneclaus.x3dled.app.wled.WledRepository
import com.reneclaus.x3dled.app.wled.connectFake
import com.reneclaus.x3dled.app.wled.fakeWledRepository
import com.reneclaus.x3dled.core.anim.AnimationParams
import com.reneclaus.x3dled.core.anim.HelixSpiralAnimation
import com.reneclaus.x3dled.core.anim.VolumetricPlasmaAnimation
import com.reneclaus.x3dled.core.model.LedCloud
import com.reneclaus.x3dled.core.model.RgbBuffer
import com.reneclaus.x3dled.core.phonetrack.SentFrames
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [35])
class PreviewRenderingTest {
    private val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
    private val store = TreeProfileStore(ctx)

    @After
    fun tidy() {
        SentFrames.listener = null
    }

    private fun controller(repo: WledRepository = fakeWledRepository()) =
        PlaybackController(
            appContext = ctx,
            treeProfileStore = store,
            wledRepository = repo,
            startServiceHook = { _, _ -> },
            stopServiceHook = { _, _ -> },
            phoneTracker = object : AimSource {
                override fun start(cloud: LedCloud) = Unit

                override fun stop() = Unit
            },
            settingsStore = AnimationSettingsStore(null)
        )

    private fun total(b: ByteArray) = b.sumOf { it.toInt() and 0xFF }

    @Test
    fun theViewIgnoresTheBrightnessSliderAndIsBrighterThanTheTree() {
        val c = controller()
        val cloud = store.activeProfile.value.cloud
        val dim = c.previewStill(HelixSpiralAnimation, cloud, AnimationParams(brightness = 0.15f))
        val full = c.previewStill(HelixSpiralAnimation, cloud, AnimationParams(brightness = 1f))
        assertArrayEquals(full, dim)
        val tree = RgbBuffer(cloud.ledCount)
        HelixSpiralAnimation.render(cloud, 3.0, AnimationParams(brightness = 1f), tree)
        assertTrue(total(full) > total(tree.bytes) * 1.3)
    }

    @Test
    fun theTreeStillGetsTheSettingsAsSet() {
        val repo = fakeWledRepository()
        runBlocking { repo.connectFake(500).getOrThrow() }
        val c = controller(repo)
        c.selectAnimation(HelixSpiralAnimation.id)
        c.updateParams { it.copy(brightness = 0.2f) }
        val sent = mutableListOf<ByteArray>()
        SentFrames.listener = { _, rgb -> synchronized(sent) { sent += rgb.copyOf() } }
        c.setPreviewVisible(true)
        c.play(notifyService = false)
        val deadline = System.currentTimeMillis() + 3_000L
        while (System.currentTimeMillis() < deadline && synchronized(sent) { sent.size } < 3) Thread.sleep(20)
        c.stop(notifyService = false)
        c.setPreviewVisible(false)
        val frame = synchronized(sent) { sent.last() }
        // At 20% brightness no LED of the tree's frame goes above 20% of full.
        assertTrue(frame.all { (it.toInt() and 0xFF) <= 52 })
        assertTrue(total(frame) > 0)
        runBlocking { repo.disconnect() }
    }

    @Test
    fun plasmaStartsWithItsTunedSettings() {
        val c = controller()
        assertEquals(2.0f, c.state.value.paramsFor(VolumetricPlasmaAnimation.id).speed, 0f)
        assertEquals(1.0f, c.state.value.paramsFor(HelixSpiralAnimation.id).speed, 0f)
    }

    @Test
    fun theViewsCameraSitsWhereTheCanvasLooksFrom() {
        val cloud = store.activeProfile.value.cloud
        val eye = TreeDiorama.cameraEye(cloud)
        val zMid = cloud.leds.map { it.z }.average()
        // Seven meters from the tree's middle, at the diorama's bearing, a little above it.
        val horiz = hypot(eye[0], eye[1])
        assertEquals(TreeDiorama.CAMERA_DISTANCE, hypot(horiz, eye[2] - zMid), 1e-9)
        assertEquals(TreeDiorama.CAMERA_DISTANCE * sin(-TreeDiorama.ELEVATION), eye[2] - zMid, 1e-9)
        assertEquals(TreeDiorama.CAMERA_DISTANCE * cos(TreeDiorama.ELEVATION), horiz, 1e-9)
        // The canvas turns the scene by the azimuth, so the camera sits at bearing azimuth + 180°.
        assertEquals(atan2(-sin(TreeDiorama.AZIMUTH), -cos(TreeDiorama.AZIMUTH)), atan2(eye[0], eye[1]), 1e-9)
    }
}
