package com.x3dled.core.anim

import com.x3dled.core.flashlight.LockState
import com.x3dled.core.model.LedCloud
import com.x3dled.core.model.LedStatus
import com.x3dled.core.model.RgbBuffer
import com.x3dled.core.phonetrack.PhonePose
import com.x3dled.core.phonetrack.PhoneTracking
import com.x3dled.core.phonetrack.TrackingVisibility
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random

/**
 * A game for the phone tracker: a small glowing ball sits somewhere in the tree and the phone is a
 * flashlight. Keeping the beam on the ball charges it: it pulses faster and brighter, and after
 * [AnimationParams.targetAimSec] of aiming it bursts into sparkles; then a new ball appears
 * elsewhere. Looking away lets the charge drain slowly.
 *
 * With no tracker running (the 3D view alone) a beam of its own finds each ball, so the game
 * previews.
 */
object TargetPracticeAnimation : LedAnimation {
    override val id: String = "target_practice"
    override val displayName: String = "Target Practice"
    override val description: String =
        "Glowing balls appear in the tree for you to burst with your flashlight beam. " +
            "Keep the beam on a ball until it bursts into sparkles."

    override val usesPhonePose: Boolean = true

    override val defaults: AnimationParams = AnimationParams(flashlightConeDeg = 12f)

    val BEAM_WIDTH =
        ParamSpec(
            "flashlightConeDeg",
            "Beam Width",
            "Half-angle of the beam; narrower is harder to aim.",
            min = 4f,
            max = 40f,
            display = ParamDisplay.DEGREES
        )
    val TARGET_SIZE =
        ParamSpec("targetSize", "Target Size", "How big the ball is.", min = 0.06f, max = 0.3f, display = ParamDisplay.CENTIMETERS)
    val AIM_TIME =
        ParamSpec(
            "targetAimSec",
            "Aim Time",
            "How long the beam must stay on the ball before it bursts.",
            min = 0.5f,
            max = 6f,
            display = ParamDisplay.TENTHS_OF_SECONDS
        )

    override val parameters: List<ParamSpec> =
        listOf(ParamSpec.BRIGHTNESS, BEAM_WIDTH, TARGET_SIZE, AIM_TIME, ParamSpec.PALETTE)

    /** As the flashlight: the background glow rises while the tracker looks for the tree. */
    val visibility = TrackingVisibility(TrackingVisibility.Policy())

    private enum class Phase { LIVE, BURST }

    private val lock = Any()
    private var rnd = Random(SEED)
    private var cloudRef: LedCloud? = null
    private var lastT = Double.NaN
    private var phase = Phase.LIVE
    private var center: DoubleArray? = null
    private var hue = 0.0
    private var bornT = 0.0
    private var charge = 0.0
    private var pulse = 0.0
    private var burstT = 0.0
    private var burstSeed = 0L
    private var burstCenter = doubleArrayOf(0.0, 0.0, 0.0)
    private var burstSize = 0.12
    private val demo = BeamGame.DemoBeam()

    /** Seconds the beam has been on the ball, as a share of the aim time (0..1); for tests and the sim. */
    val chargeLevel: Double
        get() = synchronized(lock) { charge }

    /** Balls burst since the start. */
    var bursts: Int = 0
        private set

    /** Where the ball is now (null between a burst and the next ball); for tests and the sim. */
    fun target(): DoubleArray? = synchronized(lock) { if (phase == Phase.LIVE) center?.copyOf() else null }

    /** Where the preview's beam points (with no tracker); for tests. */
    internal fun previewPoint(): DoubleArray = synchronized(lock) { demo.point() }

    override fun reset() {
        synchronized(lock) {
            lastT = Double.NaN
            cloudRef = null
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
     * tracker runs (false: the preview's own beam plays). [find] raises the glow (0..1).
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
                if (!tracking) demo.follow(demoGoal(b, t), dt)
                step(cloud, b, t, dt, params, if (tracking) aim else demo.aim(b))
            }
            draw(cloud, timeSec, params, out, if (tracking) aim else demo.aim(b), find)
        }
    }

    private fun start(cloud: LedCloud, b: TreeBounds, t: Double, params: AnimationParams) {
        rnd = Random(SEED)
        bursts = 0
        hue = rnd.nextDouble()
        center = null
        newTarget(cloud, b, t, params)
        demo.reset(demoGoal(b, t))
    }

    private fun newTarget(cloud: LedCloud, b: TreeBounds, t: Double, params: AnimationParams) {
        center = BeamGame.place(cloud, b, rnd, radius(params), center)
        hue = (hue + 0.3 + 0.4 * rnd.nextDouble()).mod(1.0)
        phase = Phase.LIVE
        bornT = t
        charge = 0.0
        pulse = 0.0
    }

    private fun radius(params: AnimationParams) = params.targetSize.toDouble().coerceIn(0.03, 0.5)

    /** One step of the game, [dt] long, ending at [t], with the beam at [aim]. */
    private fun step(cloud: LedCloud, b: TreeBounds, t: Double, dt: Double, params: AnimationParams, aim: FlashlightAim?) {
        when (phase) {
            Phase.LIVE -> {
                val c = center ?: return newTarget(cloud, b, t, params)
                val aimSec = params.targetAimSec.toDouble().coerceIn(0.2, 20.0)
                val on = if (aim == null) 0.0 else aimed(aim, c, params)
                // The ball can be charged while it fades in; it drains at half the rate.
                charge = (charge + dt / aimSec * (on - 0.5 * (1 - on))).coerceIn(0.0, 1.0)
                pulse += 2 * PI * (0.5 + 5.5 * charge) * dt
                if (charge >= 1.0) {
                    phase = Phase.BURST
                    burstT = t
                    burstSeed = rnd.nextLong()
                    burstCenter = c
                    burstSize = radius(params)
                    bursts++
                }
            }
            Phase.BURST -> if (t - burstT >= BURST_SEC + GAP_SEC) newTarget(cloud, b, t, params)
        }
    }

    /**
     * How squarely the beam is on the ball, 0..1: fully when its nearest part is within the inner
     * half of the beam, not at all outside the beam.
     */
    private fun aimed(aim: FlashlightAim, c: DoubleArray, params: AnimationParams): Double {
        val (half, _) = BeamGame.cone(params)
        val off = BeamGame.offAxis(aim, c, radius(params))
        return BeamGame.smooth((half - off) / (0.5 * half))
    }

    /**
     * Where the preview's beam heads: wandering at first, then settling on the ball a second after
     * it appears; it wanders again between a burst and the next ball. The beam follows this
     * smoothly ([BeamGame.DemoBeam]), so it sweeps rather than jumps when the goal changes.
     */
    private fun demoGoal(b: TreeBounds, t: Double): DoubleArray {
        val w = BeamGame.wander(b, t)
        val c = center
        if (phase != Phase.LIVE || c == null) return w
        return BeamGame.lerp(w, c, BeamGame.smooth((t - bornT - 1.0) / 1.5))
    }

    private fun draw(cloud: LedCloud, t: Double, params: AnimationParams, out: RgbBuffer, aim: FlashlightAim?, find: Double) {
        val n = minOf(cloud.leds.size, out.ledCount)
        val bri = params.brightness.toDouble().coerceIn(0.0, 1.0)
        val (half, soft) = BeamGame.cone(params)
        val glow = BeamGame.glow(find)
        val palette = ColorPalette.byId(params.paletteId)

        // The ball: brighter and pulsing harder as it charges, swelling a little with each pulse,
        // whitening near the burst.
        val c = center
        val live = phase == Phase.LIVE && c != null
        val beat = 0.5 + 0.5 * sin(pulse)
        val q = charge
        val fade = BeamGame.smooth((t - bornT) / APPEAR_SEC)
        val amp = 0.2 + 0.6 * q
        val level = fade * (0.55 + 0.45 * q) * (1 - amp + amp * beat)
        val r = radius(params) * (1 + 0.3 * q * beat)
        val tc = palette.sample(hue, cyclic = true)
        val white = 0.4 * q * q
        val ballR = (tc.r + (255 - tc.r) * white) * level
        val ballG = (tc.g + (255 - tc.g) * white) * level
        val ballB = (tc.b + (255 - tc.b) * white) * level

        val sparks = if (phase == Phase.BURST) sparkles(t, palette) else null

        for (i in 0 until n) {
            val led = cloud.leds[i]
            if (led.status == LedStatus.UNSEEN) {
                out.setLed(i, 0, 0, 0)
                continue
            }
            val beam = if (aim == null) 0.0 else BeamGame.coneWeight(led.x, led.y, led.z, aim, half, soft)
            var cr = glow[0] + BEAM_R * beam
            var cg = glow[1] + BEAM_G * beam
            var cb = glow[2] + BEAM_B * beam
            if (live) {
                val d = sqrt((led.x - c!![0]).pow(2) + (led.y - c[1]).pow(2) + (led.z - c[2]).pow(2))
                val k = BeamGame.sphereWeight(d, r)
                if (k > 0) {
                    cr += ballR * k
                    cg += ballG * k
                    cb += ballB * k
                }
            }
            if (sparks != null) {
                val s = sparks.at(led.x, led.y, led.z)
                cr += s[0]
                cg += s[1]
                cb += s[2]
            }
            BeamGame.put(out, i, cr, cg, cb, bri)
        }
    }

    /** The burst at [t]: a white flash where the ball was, and sparks flying out, falling and twinkling. */
    private fun sparkles(t: Double, palette: ColorPalette): Sparks? {
        val age = t - burstT
        if (age < 0 || age > BURST_SEC) return null
        val n = SPARKS
        val px = DoubleArray(n)
        val py = DoubleArray(n)
        val pz = DoubleArray(n)
        val pr = DoubleArray(n)
        val pg = DoubleArray(n)
        val pb = DoubleArray(n)
        val c = burstCenter
        val reach = sqrt(burstSize / 0.12).coerceIn(0.7, 1.6)
        val drift = (1 - exp(-DRAG * age)) / DRAG
        val fall = GRAVITY * (age / DRAG - (1 - exp(-DRAG * age)) / (DRAG * DRAG))
        val hot = exp(-age / 0.15)
        for (j in 0 until n) {
            val h = { k: Int -> BeamGame.hash(burstSeed, (j * 8 + k).toLong()) }
            val u = 2 * h(0) - 1
            val phi = 2 * PI * h(1)
            val s = sqrt(1 - u * u)
            val speed = (0.7 + 1.1 * h(2)) * reach
            val life = 1.1 + 0.9 * h(3)
            px[j] = c[0] + s * cos(phi) * speed * drift
            py[j] = c[1] + s * sin(phi) * speed * drift
            pz[j] = c[2] + u * speed * drift - fall
            val left = (1 - age / life).coerceAtLeast(0.0)
            val twinkle = 0.35 + 0.65 * BeamGame.hash(burstSeed + 31 * j + 7, floor(age * 16).toLong())
            val i = left.pow(1.3) * twinkle * 255
            val col = palette.sample(h(4), cyclic = true)
            pr[j] = i * (col.r + (255 - col.r) * hot) / 255
            pg[j] = i * (col.g + (255 - col.g) * hot) / 255
            pb[j] = i * (col.b + (255 - col.b) * hot) / 255
        }
        val flash = (1 - age / FLASH_SEC).coerceAtLeast(0.0).pow(2) * 255
        val flashR = burstSize * (1 + 2.5 * (age / FLASH_SEC).coerceAtMost(1.0))
        return Sparks(px, py, pz, pr, pg, pb, c, flash, flashR)
    }

    private class Sparks(
        val x: DoubleArray,
        val y: DoubleArray,
        val z: DoubleArray,
        val r: DoubleArray,
        val g: DoubleArray,
        val b: DoubleArray,
        val c: DoubleArray,
        val flash: Double,
        val flashR: Double
    ) {
        private val rgb = DoubleArray(3)

        /** The light the burst throws on an LED at ([lx], [ly], [lz]). */
        fun at(lx: Double, ly: Double, lz: Double): DoubleArray {
            rgb[0] = 0.0
            rgb[1] = 0.0
            rgb[2] = 0.0
            val cut = 9 * SPARK_SIGMA * SPARK_SIGMA
            for (j in x.indices) {
                val dx = lx - x[j]
                val dy = ly - y[j]
                val dz = lz - z[j]
                val d2 = dx * dx + dy * dy + dz * dz
                if (d2 > cut) continue
                val k = exp(-d2 / (2 * SPARK_SIGMA * SPARK_SIGMA))
                rgb[0] += r[j] * k
                rgb[1] += g[j] * k
                rgb[2] += b[j] * k
            }
            if (flash > 0) {
                val d = sqrt((lx - c[0]).pow(2) + (ly - c[1]).pow(2) + (lz - c[2]).pow(2))
                val k = BeamGame.sphereWeight(d, flashR) * flash
                rgb[0] += k
                rgb[1] += k
                rgb[2] += k
            }
            return rgb
        }
    }

    private const val SEED = 0x7A26E7L
    private const val APPEAR_SEC = 0.8
    private const val BURST_SEC = 2.0
    private const val GAP_SEC = 0.7
    private const val FLASH_SEC = 0.35
    private const val SPARKS = 44
    private const val SPARK_SIGMA = 0.055
    private const val DRAG = 2.5
    private const val GRAVITY = 1.2

    // The beam: a warm white, dimmer than the flashlight's so the ball stands out in it.
    private const val BEAM_R = 120.0
    private const val BEAM_G = 112.0
    private const val BEAM_B = 100.0
}
