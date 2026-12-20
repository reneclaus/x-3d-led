package com.reneclaus.x3dled.core.anim

import com.reneclaus.x3dled.core.model.LedCloud
import com.reneclaus.x3dled.core.model.LedPoint
import com.reneclaus.x3dled.core.model.LedStatus
import com.reneclaus.x3dled.core.model.RgbBuffer
import com.reneclaus.x3dled.core.model.TreeNormalizer
import com.reneclaus.x3dled.core.phonetrack.PhonePose
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** Target Practice and Hide and Seek, played with a phone pose given directly (as the tracker would). */
class BeamGamesTest {
    private val cloud: LedCloud =
        TreeNormalizer.normalize(
            "t",
            (0 until 600).map { idx ->
                val u = idx.toDouble() / 599
                val r = (1.0 - 0.88 * u) * 0.62
                val th = u * 23.0 * 2.0 * PI
                LedPoint(idx, r * cos(th), r * sin(th), u * 1.8, status = LedStatus.MEASURED)
            }
        )
    private val params = AnimationParams(brightness = 1f, beamAngleDeg = 20f, targetSize = 0.12f, targetAimSec = 2f, seekRange = 0.4f)
    private val eye = doubleArrayOf(0.0, -2.5, 1.0)

    @Before
    fun start() {
        TargetPracticeAnimation.reset()
        HideAndSeekAnimation.reset()
    }

    @After
    fun tidy() = start()

    /** A press of Hide and Seek's button. */
    private fun press() {
        HideAndSeekAnimation.onPress(true)
        HideAndSeekAnimation.onPress(false)
    }

    /** Where a search sphere from [eye] starts: just short of the tree's nearest LED. */
    private fun shellStart(): Double =
        cloud.leds.minOf { BeamGame.dist(eye, doubleArrayOf(it.x, it.y, it.z)) } - 0.07

    /** The phone at [eye] pointing at [at]. */
    private fun poseAt(at: DoubleArray): PhonePose {
        val d = DoubleArray(3) { at[it] - eye[it] }
        val l = sqrt(d[0] * d[0] + d[1] * d[1] + d[2] * d[2])
        for (k in 0 until 3) d[k] /= l
        // Device z = -d, y = up-ish, x = y × z.
        val z = doubleArrayOf(-d[0], -d[1], -d[2])
        val up = doubleArrayOf(0.0, 0.0, 1.0)
        val x0 = doubleArrayOf(up[1] * z[2] - up[2] * z[1], up[2] * z[0] - up[0] * z[2], up[0] * z[1] - up[1] * z[0])
        val xl = sqrt(x0[0] * x0[0] + x0[1] * x0[1] + x0[2] * x0[2])
        val x = DoubleArray(3) { x0[it] / xl }
        val y = doubleArrayOf(z[1] * x[2] - z[2] * x[1], z[2] * x[0] - z[0] * x[2], z[0] * x[1] - z[1] * x[0])
        val m = doubleArrayOf(x[0], y[0], z[0], x[1], y[1], z[1], x[2], y[2], z[2])
        return PhonePose(eye, m, DoubleArray(3), 0L, 0.0)
    }

    private fun tp(t: Double, pose: PhonePose?): RgbBuffer =
        RgbBuffer(cloud.ledCount).also { TargetPracticeAnimation.renderFor(cloud, t, params, it, pose, tracking = true, find = 0.0) }

    private fun hs(t: Double, pose: PhonePose?, p: AnimationParams = params): RgbBuffer =
        RgbBuffer(cloud.ledCount).also { HideAndSeekAnimation.renderFor(cloud, t, p, it, pose, tracking = true, find = 0.0) }

    /** The LEDs within [r] of [c]. */
    private fun near(c: DoubleArray, r: Double): List<Int> =
        cloud.leds.indices.filter { i ->
            val l = cloud.leds[i]
            BeamGame.dist(doubleArrayOf(l.x, l.y, l.z), c) <= r
        }

    private fun RgbBuffer.sum(i: Int) = getRed(i) + getGreen(i) + getBlue(i)

    @Test
    fun aTargetShowsAndHoldingTheBeamOnItBurstsIt() {
        tp(0.0, null)
        val c = TargetPracticeAnimation.target()!!
        assertTrue("several LEDs show the target", near(c, 0.06).size >= 1)
        // Looking well away: it glows (in the palette's color) but never charges.
        val away = poseAt(doubleArrayOf(c[0] + 1.5, c[1], c[2]))
        var b = tp(1.0, away)
        assertTrue("the target glows", near(c, 0.05).any { b.sum(it) > 150 })
        b = tp(6.0, away)
        assertEquals(0.0, TargetPracticeAnimation.chargeLevel, 1e-9)
        assertEquals(0, TargetPracticeAnimation.bursts)
        // On it: charges over the aim time, then bursts.
        val on = poseAt(c)
        tp(7.0, on)
        val q = TargetPracticeAnimation.chargeLevel
        assertTrue("charging: $q", q > 0.35 && q < 0.65)
        tp(8.1, on)
        assertEquals(1, TargetPracticeAnimation.bursts)
        assertTrue("gone while it bursts", TargetPracticeAnimation.target() == null)
        // Sparks fly out beyond the target.
        b = tp(8.5, on)
        val lit = cloud.leds.indices.filter { b.sum(it) > 120 }
        val far = lit.count { i -> val l = cloud.leds[i]; BeamGame.dist(doubleArrayOf(l.x, l.y, l.z), c) > 0.25 }
        assertTrue("sparks spread: $far", far >= 5)
        // A new target elsewhere.
        tp(11.5, away)
        val c2 = TargetPracticeAnimation.target()!!
        assertTrue(BeamGame.dist(c, c2) > 0.3)
    }

    @Test
    fun lookingAwayDrainsTheCharge() {
        tp(0.0, null)
        val c = TargetPracticeAnimation.target()!!
        tp(1.0, poseAt(c))
        val q = TargetPracticeAnimation.chargeLevel
        tp(2.0, poseAt(doubleArrayOf(c[0] + 1.5, c[1], c[2])))
        val q2 = TargetPracticeAnimation.chargeLevel
        assertTrue("$q then $q2", q2 < q && q2 > 0)
    }

    @Test
    fun theBeamWarmsAsItPointsCloser() {
        hs(0.0, null)
        val c = HideAndSeekAnimation.target()
        fun beamColor(at: DoubleArray): Pair<Double, Double> {
            val b = hs(0.5, poseAt(at))
            // The LEDs on the beam's axis near the tree: red share against blue.
            val a = poseAt(at).toAim()
            val inBeam = cloud.leds.indices.filter { i ->
                val l = cloud.leds[i]
                BeamGame.Beam(false, Math.toRadians(8.0), 0.0).weight(l.x, l.y, l.z, a) > 0.9 && BeamGame.dist(doubleArrayOf(l.x, l.y, l.z), c) > 0.2
            }
            return inBeam.map { b.getRed(it).toDouble() }.average() to inBeam.map { b.getBlue(it).toDouble() }.average()
        }
        val (hotR, hotB) = beamColor(c)
        val (coldR, coldB) = beamColor(doubleArrayOf(-c[0], c[1], if (c[2] > 0.9) 0.3 else 1.5))
        assertTrue("on target: red $hotR blue $hotB", hotR > 200 && hotB < 60)
        assertTrue("away: red $coldR blue $coldB", coldB > coldR)
    }

    @Test
    fun aSearchSphereFromThePhoneShowsTheTargetInTheBeamAndASecondTapHidesIt() {
        // A slow sphere: the ball is only a few centimeters behind the tree's front.
        val p = params.copy(sphereSpeed = 0.3f)
        hs(0.0, null, p)
        val c = HideAndSeekAnimation.target()
        val on = poseAt(c)
        hs(0.5, on, p)
        press()
        hs(0.5, on, p)
        // The sphere grows from the tree's front (centered on the phone) and shows the ball when it gets there.
        val reach = 0.5 + (BeamGame.dist(eye, c) - params.targetSize - shellStart()) / p.sphereSpeed
        hs(reach - 0.1, on, p)
        assertEquals(HideAndSeekAnimation.Phase.HIDDEN, HideAndSeekAnimation.state())
        assertEquals("Search", HideAndSeekAnimation.buttonLabel)
        hs(reach + 0.05, on, p)
        assertEquals(HideAndSeekAnimation.Phase.FOUND, HideAndSeekAnimation.state())
        // Found: the next press hides a new one, and the button says so.
        assertEquals("Hide", HideAndSeekAnimation.buttonLabel)
        val b = hs(reach + 1.5, on, p)
        val ball = near(c, 0.05)
        assertTrue("the ball shows in its own white", ball.all { b.getBlue(it) > 180 && b.getGreen(it) > 150 })
        // Tap again: it fades and hides elsewhere.
        press()
        hs(reach + 1.6, on, p)
        assertEquals(HideAndSeekAnimation.Phase.HIDING, HideAndSeekAnimation.state())
        hs(reach + 3.0, on, p)
        assertEquals(HideAndSeekAnimation.Phase.HIDDEN, HideAndSeekAnimation.state())
        assertEquals("Search", HideAndSeekAnimation.buttonLabel)
        assertTrue(BeamGame.dist(c, HideAndSeekAnimation.target()) > 0.3)
    }

    @Test
    fun aSearchSphereMissesATargetOutsideTheBeam() {
        hs(0.0, null)
        val c = HideAndSeekAnimation.target()
        val away = poseAt(doubleArrayOf(c[0] + 1.2, c[1], c[2]))
        hs(0.4, away)
        press()
        hs(0.5, away)
        // At once, the shell lights the front of the tree.
        val first = hs(0.5 + 1.0 / 30, away)
        assertTrue("the shell shows on the next frame", cloud.leds.indices.count { first.sum(it) > 150 } > 3)
        // 0.45 s on, it is 0.675 m further from the phone, through the middle of the tree.
        val mid = hs(0.95, away)
        val shell = cloud.leds.indices.filter { mid.sum(it) > 300 }
        assertTrue("the search sphere lights a shell: ${shell.size}", shell.size > 10)
        for (i in shell) {
            val l = cloud.leds[i]
            assertEquals("centered on the phone", shellStart() + 0.675, BeamGame.dist(doubleArrayOf(l.x, l.y, l.z), eye), 0.2)
        }
        hs(6.0, away)
        assertEquals(HideAndSeekAnimation.Phase.HIDDEN, HideAndSeekAnimation.state())
        assertFalse(BeamGame.dist(c, HideAndSeekAnimation.target()) > 1e-9)
    }

    @Test
    fun theGamesUseTheirColorAndBrightnessParameters() {
        // A green search sphere at half brightness.
        hs(0.0, null)
        val c = HideAndSeekAnimation.target()
        val away = poseAt(doubleArrayOf(c[0] + 1.2, c[1], c[2]))
        val green = params.copy(sphereColorHue = 120f, sphereColorSaturation = 1f, sphereBrightness = 0.5f)
        hs(0.4, away, green)
        press()
        hs(0.5, away, green)
        val mid = hs(0.95, away, green)
        val shell = cloud.leds.indices.filter { mid.getGreen(it) > 50 }
        assertTrue("shell ${shell.size}", shell.size > 10)
        // Green, and never above half of full.
        assertTrue(shell.all { mid.getGreen(it) <= 129 && mid.getRed(it) < mid.getGreen(it) / 3 })
        // Target Practice's ball in the Ice palette, at a quarter brightness.
        TargetPracticeAnimation.reset()
        val dim = params.copy(targetBrightness = 0.25f, paletteId = ColorPalette.ICE.id)
        val b = RgbBuffer(cloud.ledCount).also { TargetPracticeAnimation.renderFor(cloud, 1.0, dim, it, null, true, 0.0) }
        val t = TargetPracticeAnimation.target()!!
        val core = near(t, 0.04)
        assertTrue(core.isNotEmpty())
        assertTrue(core.all { maxOf(b.getRed(it), b.getGreen(it), b.getBlue(it)) < 90 })
        assertTrue(core.all { b.getBlue(it) >= b.getRed(it) })
    }

    @Test
    fun thePreviewFindsAndHidesByItself() {
        val phases = (0..90).map { k ->
            HideAndSeekAnimation.render(cloud, k * 0.2, params, RgbBuffer(cloud.ledCount))
            HideAndSeekAnimation.state()
        }
        assertTrue(HideAndSeekAnimation.Phase.FOUND in phases && HideAndSeekAnimation.Phase.HIDING in phases)
        TargetPracticeAnimation.reset()
        (0..90).forEach { k -> TargetPracticeAnimation.render(cloud, k * 0.2, params, RgbBuffer(cloud.ledCount)) }
        assertTrue("bursts: ${TargetPracticeAnimation.bursts}", TargetPracticeAnimation.bursts >= 2)
    }

    @Test
    fun thePreviewBeamSweepsSmoothlyBetweenTargets() {
        // Frame by frame through several targets: the beam's point never jumps.
        fun maxStep(render: (Double) -> Unit, point: () -> DoubleArray): Double {
            var last: DoubleArray? = null
            var worst = 0.0
            for (k in 0..900) {
                render(k / 30.0)
                val p = point()
                last?.let { worst = maxOf(worst, BeamGame.dist(it, p)) }
                last = p
            }
            return worst
        }
        val hsStep = maxStep({ HideAndSeekAnimation.render(cloud, it, params, RgbBuffer(cloud.ledCount)) }, HideAndSeekAnimation::previewPoint)
        val tpStep = maxStep({ TargetPracticeAnimation.render(cloud, it, params, RgbBuffer(cloud.ledCount)) }, TargetPracticeAnimation::previewPoint)
        assertTrue("bursts: ${TargetPracticeAnimation.bursts}", TargetPracticeAnimation.bursts >= 3)
        // At most 2 m/s.
        assertTrue("Hide and Seek step $hsStep m", hsStep < 2.0 / 30)
        assertTrue("Target Practice step $tpStep m", tpStep < 2.0 / 30)
    }
}
