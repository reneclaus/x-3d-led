package com.x3dled.core.anim

import com.x3dled.core.flashlight.LockState
import com.x3dled.core.model.LedCloud
import com.x3dled.core.model.LedStatus
import com.x3dled.core.model.RgbBuffer
import com.x3dled.core.phonetrack.PhonePose
import com.x3dled.core.phonetrack.PhoneTracking
import com.x3dled.core.phonetrack.TrackingVisibility
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random

/**
 * A game for the phone tracker: a ball is hidden somewhere in the tree and the phone is a
 * flashlight whose beam warms from blue through green and yellow to red as it points closer to
 * the ball (by how far the ball is from the beam's axis, scaled by [AnimationParams.seekRange]).
 * A tap on the Play page sends a shockwave out from where the beam meets the tree; if the ball
 * was in the beam, it flickers into view when the wave reaches it. Another tap fades it out and
 * hides it somewhere new.
 *
 * With no tracker running (the 3D view alone) a beam of its own homes in on the ball and taps
 * by itself, so the game previews.
 */
object HideAndSeekAnimation : LedAnimation, TouchAnimation {
    override val id: String = "hide_and_seek"
    override val displayName: String = "Hide and Seek"
    override val description: String =
        "A ball is hidden in the tree: your beam turns from blue to red as you point closer. Tap to send a shockwave that shows it if it is in your beam."

    override val touchHint: String = "Tap to send a shockwave from where the beam hits; tap again once found to hide it somewhere new."

    override val usesPhonePose: Boolean = true

    override val defaults: AnimationParams = AnimationParams(flashlightConeDeg = 15f)

    val HINT_RANGE =
        ParamSpec(
            "seekRange",
            "Hint Range",
            "How far from the ball the beam starts to warm; smaller is harder.",
            min = 0.15f,
            max = 1.0f,
            display = ParamDisplay.CENTIMETERS
        )

    override val parameters: List<ParamSpec> =
        listOf(
            ParamSpec.BRIGHTNESS,
            TargetPracticeAnimation.BEAM_WIDTH,
            TargetPracticeAnimation.TARGET_SIZE.copy(description = "How big the hidden ball is; a bigger one is easier to catch in the beam."),
            HINT_RANGE
        )

    /** As the flashlight: the background glow rises while the tracker looks for the tree. */
    val visibility = TrackingVisibility(TrackingVisibility.Policy())

    enum class Phase {
        /** Hidden: drawn like the rest of the tree. */
        HIDDEN,

        /** A shockwave showed it. */
        FOUND,

        /** Fading out, to be hidden somewhere new. */
        HIDING
    }

    private class Shock(val at: DoubleArray, val t0: Double, val rgb: DoubleArray)

    private val lock = Any()
    private var rnd = Random(SEED)
    private var cloudRef: LedCloud? = null
    private var lastT = Double.NaN
    private var phase = Phase.HIDDEN
    private var center = doubleArrayOf(0.0, 0.0, 0.0)
    private var revealAt = Double.NaN
    private var foundT = 0.0
    private var hideT = 0.0
    private val shocks = ArrayList<Shock>()
    private var taps = 0
    private var seenTaps = 0
    private val demo = BeamGame.DemoBeam()

    /** Where the game is; for tests and the sim. */
    fun state(): Phase = synchronized(lock) { phase }

    /** Where the ball is hidden; for tests and the sim. */
    fun target(): DoubleArray = synchronized(lock) { center.copyOf() }

    /** Where the preview's beam points (with no tracker); for tests. */
    internal fun previewPoint(): DoubleArray = synchronized(lock) { demo.point() }

    override fun onTap() {
        synchronized(lock) { taps++ }
    }

    override fun reset() {
        synchronized(lock) {
            lastT = Double.NaN
            cloudRef = null
            seenTaps = taps
        }
        visibility.reset()
    }

    override fun render(cloud: LedCloud, timeSec: Double, params: AnimationParams, outBuffer: RgbBuffer) {
        if (cloud.leds.isEmpty() || outBuffer.ledCount == 0) return
        if (LockState.renderSweep(cloud, outBuffer)) return
        val signal = PhoneTracking.signal()
        renderFor(cloud, timeSec, params, outBuffer, PhoneTracking.pose, signal.running, visibility.level(System.nanoTime(), signal))
    }

    /**
     * The game at [timeSec] with the phone at [pose] (null: not placed yet). [tracking]: a phone
     * tracker runs (false: the preview's own beam plays, and taps by itself). [find] raises the
     * glow (0..1).
     */
    fun renderFor(
        cloud: LedCloud,
        timeSec: Double,
        params: AnimationParams,
        out: RgbBuffer,
        pose: PhonePose?,
        tracking: Boolean,
        find: Double
    ) {
        synchronized(lock) {
            val b = TreeBounds.of(cloud)
            val aim = if (tracking) pose?.toAim() else null
            if (cloudRef !== cloud) lastT = Double.NaN
            cloudRef = cloud
            lastT = BeamGame.advance(lastT, timeSec, { start(cloud, b, it, params) }) { t, dt ->
                if (!tracking) {
                    demo.follow(demoGoal(b, t), dt)
                    // The preview taps once its beam is on the ball, and again to hide it.
                    for (p in DEMO_TAPS) if (floor((t - p) / DEMO_CYCLE) > floor((t - dt - p) / DEMO_CYCLE)) {
                        tap(cloud, b, t, params, demo.aim(b))
                    }
                }
                step(cloud, b, t, params)
            }
            // Taps from the screen, with the beam where it points now.
            val beam = if (tracking) aim else demo.aim(b)
            while (seenTaps != taps) {
                seenTaps++
                tap(cloud, b, timeSec, params, beam)
            }
            draw(cloud, timeSec, params, out, beam, find)
        }
    }

    private fun start(cloud: LedCloud, b: TreeBounds, t: Double, params: AnimationParams) {
        rnd = Random(SEED)
        shocks.clear()
        seenTaps = taps
        hide(cloud, b, params, first = true)
        demo.reset(demoGoal(b, t))
    }

    private fun hide(cloud: LedCloud, b: TreeBounds, params: AnimationParams, first: Boolean = false) {
        center = BeamGame.place(cloud, b, rnd, radius(params), if (first) null else center)
        phase = Phase.HIDDEN
        revealAt = Double.NaN
    }

    private fun radius(params: AnimationParams) = params.targetSize.toDouble().coerceIn(0.03, 0.5)

    /** A tap at [t] with the beam at [aim]: a shockwave (and maybe a find), or hiding a found ball. */
    private fun tap(cloud: LedCloud, b: TreeBounds, t: Double, params: AnimationParams, aim: FlashlightAim?) {
        when (phase) {
            Phase.FOUND -> {
                phase = Phase.HIDING
                hideT = t
            }
            Phase.HIDING -> {}
            Phase.HIDDEN -> {
                if (aim == null) return
                val at = BeamGame.hitPoint(cloud, aim, b)
                shocks.add(Shock(at, t, heatColor(heat(aim, params))))
                val (half, _) = BeamGame.cone(params)
                if (revealAt.isNaN() && BeamGame.offAxis(aim, center, radius(params)) <= half) {
                    revealAt = t + (BeamGame.dist(at, center) - radius(params)).coerceAtLeast(0.0) / SHOCK_SPEED
                }
            }
        }
    }

    private fun step(cloud: LedCloud, b: TreeBounds, t: Double, params: AnimationParams) {
        if (phase == Phase.HIDDEN && !revealAt.isNaN() && t >= revealAt) {
            phase = Phase.FOUND
            foundT = revealAt
            revealAt = Double.NaN
        }
        if (phase == Phase.HIDING && t - hideT >= HIDE_SEC) hide(cloud, b, params)
        shocks.removeAll { t - it.t0 > SHOCK_SEC }
    }

    /** How close the beam points to the ball, 0 (far) to 1 (its axis through the ball's center). */
    private fun heat(aim: FlashlightAim, params: AnimationParams): Double {
        val range = params.seekRange.toDouble().coerceIn(0.05, 3.0)
        return exp(-BeamGame.axisDistance(aim, center) / range)
    }

    /** The beam's color at [heat]: blue when cold, through cyan, green, yellow and orange, to red. */
    fun heatColor(heat: Double): DoubleArray {
        val h = heat.coerceIn(0.0, 1.0)
        var k = 1
        while (k < HEAT_AT.size - 1 && HEAT_AT[k] < h) k++
        val f = ((h - HEAT_AT[k - 1]) / (HEAT_AT[k] - HEAT_AT[k - 1])).coerceIn(0.0, 1.0)
        return DoubleArray(3) { HEAT_RGB[k - 1][it] + (HEAT_RGB[k][it] - HEAT_RGB[k - 1][it]) * f }
    }

    private val HEAT_AT = doubleArrayOf(0.0, 0.3, 0.5, 0.7, 0.85, 1.0)
    private val HEAT_RGB =
        arrayOf(
            doubleArrayOf(30.0, 60.0, 255.0),
            doubleArrayOf(0.0, 200.0, 220.0),
            doubleArrayOf(60.0, 255.0, 60.0),
            doubleArrayOf(255.0, 220.0, 0.0),
            doubleArrayOf(255.0, 110.0, 0.0),
            doubleArrayOf(255.0, 20.0, 10.0)
        )

    /**
     * Where the preview's beam heads: each [DEMO_CYCLE] it wanders, homes in on the ball (warming
     * as it goes) before the first of [DEMO_TAPS], and lets go of it after the second, before the
     * ball is hidden anew. The beam follows this smoothly ([BeamGame.DemoBeam]), so it sweeps
     * rather than jumps when the ball moves.
     */
    private fun demoGoal(b: TreeBounds, t: Double): DoubleArray {
        val ph = t.mod(DEMO_CYCLE)
        val w = BeamGame.wander(b, t)
        val s = BeamGame.smooth((ph - 0.5) / 2.3) * (1 - BeamGame.smooth((ph - DEMO_TAPS[1] - 0.2) / 1.0))
        return BeamGame.lerp(w, center, s)
    }

    private fun draw(cloud: LedCloud, t: Double, params: AnimationParams, out: RgbBuffer, aim: FlashlightAim?, find: Double) {
        val n = minOf(cloud.leds.size, out.ledCount)
        val bri = params.brightness.toDouble().coerceIn(0.0, 1.0)
        val (half, soft) = BeamGame.cone(params)
        val glow = BeamGame.glow(find)
        val beamRgb = if (aim == null) DoubleArray(3) else heatColor(heat(aim, params))
        // A found ball stands out: the beam dims while it shows.
        val shown = ballLevel(t)
        val beamLevel = 1 - 0.45 * shown.coerceAtMost(1.0)
        val r = radius(params)
        val live = shocks.filter { t >= it.t0 }

        for (i in 0 until n) {
            val led = cloud.leds[i]
            if (led.status == LedStatus.UNSEEN) {
                out.setLed(i, 0, 0, 0)
                continue
            }
            val beam = if (aim == null) 0.0 else BeamGame.coneWeight(led.x, led.y, led.z, aim, half, soft) * beamLevel
            var cr = glow[0] + beamRgb[0] * beam
            var cg = glow[1] + beamRgb[1] * beam
            var cb = glow[2] + beamRgb[2] * beam
            for (s in live) {
                // A thin shell, whitish with a hint of the beam's color then, fading as it spreads.
                val age = t - s.t0
                val d = sqrt((led.x - s.at[0]).pow(2) + (led.y - s.at[1]).pow(2) + (led.z - s.at[2]).pow(2))
                val x = (d - SHOCK_SPEED * age) / SHOCK_WIDTH
                if (x * x > 9) continue
                val k = exp(-x * x) * (1 - age / SHOCK_SEC).coerceAtLeast(0.0).pow(1.2)
                cr = maxOf(cr, (0.6 * 255 + 0.4 * s.rgb[0]) * k)
                cg = maxOf(cg, (0.6 * 255 + 0.4 * s.rgb[1]) * k)
                cb = maxOf(cb, (0.6 * 255 + 0.4 * s.rgb[2]) * k)
            }
            if (shown > 0) {
                val d = sqrt((led.x - center[0]).pow(2) + (led.y - center[1]).pow(2) + (led.z - center[2]).pow(2))
                val k = BeamGame.sphereWeight(d, r) * shown
                if (k > 0) {
                    cr = maxOf(cr, BALL_R * k)
                    cg = maxOf(cg, BALL_G * k)
                    cb = maxOf(cb, BALL_B * k)
                }
            }
            BeamGame.put(out, i, cr, cg, cb, bri)
        }
    }

    /**
     * How much of the ball shows at [t], 0..1: it flickers on, flickering less and less, then
     * glows with a slow throb; it fades out when hidden.
     */
    private fun ballLevel(t: Double): Double {
        val age = t - foundT
        val base =
            when {
                age < 0 -> 0.0
                age < FLICKER_SEC -> {
                    val p = 0.25 + 0.75 * age / FLICKER_SEC
                    if (BeamGame.hash(foundT.toBits(), floor(age * 20).toLong()) < p) 1.0 else 0.12
                }
                else -> 0.85 + 0.15 * sin(2 * PI * 0.8 * (age - FLICKER_SEC))
            }
        return when (phase) {
            Phase.HIDDEN -> 0.0
            Phase.FOUND -> base
            Phase.HIDING -> base * (1 - (t - hideT) / HIDE_SEC).coerceIn(0.0, 1.0)
        }
    }

    private const val SEED = 0x5EE4L
    private const val SHOCK_SPEED = 1.4
    private const val SHOCK_WIDTH = 0.07
    private const val SHOCK_SEC = 2.0
    private const val FLICKER_SEC = 0.8
    private const val HIDE_SEC = 1.0

    // A found ball is a white with a touch of violet: apart from every color the beam takes.
    private const val BALL_R = 235.0
    private const val BALL_G = 215.0
    private const val BALL_B = 255.0

    private const val DEMO_CYCLE = 9.0
    private val DEMO_TAPS = doubleArrayOf(3.2, 7.2)
}
