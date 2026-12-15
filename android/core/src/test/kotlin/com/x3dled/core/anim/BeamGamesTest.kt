package com.x3dled.core.anim

import com.x3dled.core.model.LedCloud
import com.x3dled.core.model.LedPoint
import com.x3dled.core.model.LedStatus
import com.x3dled.core.model.RgbBuffer
import com.x3dled.core.model.TreeNormalizer
import com.x3dled.core.phonetrack.PhonePose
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
    private val params = AnimationParams(brightness = 1f, flashlightConeDeg = 12f, targetSize = 0.12f, targetAimSec = 2f, seekRange = 0.4f)
    private val eye = doubleArrayOf(0.0, -2.5, 1.0)

    @Before
    fun start() {
        TargetPracticeAnimation.reset()
        HideAndSeekAnimation.reset()
    }

    @After
    fun tidy() = start()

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
                BeamGame.coneWeight(l.x, l.y, l.z, a, Math.toRadians(8.0), 0.01) > 0.9 && BeamGame.dist(doubleArrayOf(l.x, l.y, l.z), c) > 0.2
            }
            return inBeam.map { b.getRed(it).toDouble() }.average() to inBeam.map { b.getBlue(it).toDouble() }.average()
        }
        val (hotR, hotB) = beamColor(c)
        val (coldR, coldB) = beamColor(doubleArrayOf(-c[0], c[1], if (c[2] > 0.9) 0.3 else 1.5))
        assertTrue("on target: red $hotR blue $hotB", hotR > 200 && hotB < 60)
        assertTrue("away: red $coldR blue $coldB", coldB > coldR)
    }

    @Test
    fun aShockwaveShowsTheTargetInTheBeamAndASecondTapHidesIt() {
        hs(0.0, null)
        val c = HideAndSeekAnimation.target()
        val on = poseAt(c)
        hs(0.5, on)
        HideAndSeekAnimation.onTap()
        hs(0.6, on)
        // A shell of light spreads from where the beam hits.
        assertEquals(HideAndSeekAnimation.Phase.HIDDEN, HideAndSeekAnimation.state())
        hs(2.5, on)
        assertEquals(HideAndSeekAnimation.Phase.FOUND, HideAndSeekAnimation.state())
        val b = hs(4.0, on)
        val ball = near(c, 0.05)
        assertTrue("the ball shows in its own white", ball.all { b.getBlue(it) > 180 && b.getGreen(it) > 150 })
        // Tap again: it fades and hides elsewhere.
        HideAndSeekAnimation.onTap()
        hs(4.1, on)
        assertEquals(HideAndSeekAnimation.Phase.HIDING, HideAndSeekAnimation.state())
        hs(5.5, on)
        assertEquals(HideAndSeekAnimation.Phase.HIDDEN, HideAndSeekAnimation.state())
        assertTrue(BeamGame.dist(c, HideAndSeekAnimation.target()) > 0.3)
    }

    @Test
    fun aShockwaveMissesATargetOutsideTheBeam() {
        hs(0.0, null)
        val c = HideAndSeekAnimation.target()
        val away = poseAt(doubleArrayOf(c[0] + 1.2, c[1], c[2]))
        hs(0.4, away)
        HideAndSeekAnimation.onTap()
        hs(0.5, away)
        val mid = hs(0.9, away)
        val shell = cloud.leds.indices.count { mid.sum(it) > 300 }
        assertTrue("the shockwave lights a shell: $shell", shell > 10)
        hs(5.0, away)
        assertEquals(HideAndSeekAnimation.Phase.HIDDEN, HideAndSeekAnimation.state())
        assertFalse(BeamGame.dist(c, HideAndSeekAnimation.target()) > 1e-9)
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
