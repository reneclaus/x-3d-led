package com.x3dled.core.anim

import com.x3dled.core.model.LedCloud
import com.x3dled.core.model.LedStatus
import com.x3dled.core.model.RgbBuffer
import com.x3dled.core.phonetrack.LockState
import com.x3dled.core.phonetrack.PhoneTracking
import com.x3dled.core.phonetrack.TrackingVisibility
import kotlin.math.acos
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/** A flashlight in the tree frame (meters, z up): where it is and the direction it points (unit). */
data class FlashlightAim(
    val ox: Double,
    val oy: Double,
    val oz: Double,
    val dx: Double,
    val dy: Double,
    val dz: Double
)

/**
 * A cone of light cast into the tree from wherever the phone points, over a dim glow. The phone's
 * pose comes from the shared phone tracker (`PhoneTracker` in the app: GPU spot detection on every
 * camera frame, LED identities carried from frame to frame, a search only to find the tree again;
 * its pose in [PhoneTracking]). With no tracker running the beam sweeps over the tree by itself,
 * so the effect still previews.
 */
object FlashlightAnimation : LedAnimation {
    override val id: String = "flashlight"
    override val displayName: String = "Flashlight"
    override val description: String = "Your phone is a flashlight: wherever its beam falls, the tree lights up."

    override val usesPhonePose: Boolean = true

    /**
     * The flashlight draws its own glow, raised with the find ramp alone: the glow is the beam's
     * background, so it rises on every LED.
     */
    val visibility = TrackingVisibility(TrackingVisibility.Policy())

    /** The boosted glow's level per channel at full find boost (before brightness). */
    const val FIND_LEVEL = 110.0

    override val parameters: List<ParamSpec> =
        listOf(
            ParamSpec.BRIGHTNESS,
            ParamSpec(
                "flashlightConeDeg",
                "Cone Width",
                "Half-angle of the beam; wider lights more of the tree.",
                min = 6f,
                max = 60f,
                display = ParamDisplay.DEGREES
            ),
            ParamSpec(
                "flashlightAmbient",
                "Background Glow",
                "A dim glow on the whole tree; also lets the camera find it.",
                min = 0f,
                max = 0.4f,
                display = ParamDisplay.PERCENT
            ),
            ParamSpec(
                "flashlightWarmth",
                "Warmth",
                "Beam color from cool white to warm amber.",
                min = 0f,
                max = 1f,
                display = ParamDisplay.PERCENT
            )
        )

    override fun reset() = visibility.reset()

    override fun render(
        cloud: LedCloud,
        timeSec: Double,
        params: AnimationParams,
        outBuffer: RgbBuffer
    ) {
        if (cloud.leds.isEmpty() || outBuffer.ledCount == 0) return
        if (LockState.renderSweep(cloud, outBuffer)) return
        val now = System.nanoTime()
        val signal = PhoneTracking.signal()
        // No beam while the tracker looks for the phone: a guessed one points anywhere.
        val a = PhoneTracking.pose?.toAim() ?: if (signal.running) null else demoAim(TreeBounds.of(cloud), timeSec)
        renderBeam(cloud, params, a, visibility.level(now, signal), outBuffer)
    }

    /**
     * The flashlight's picture: the beam from [a] (none if null) over the glow, raised [boost]
     * (0..1) towards the find level. Shared with the simulator.
     */
    fun renderBeam(cloud: LedCloud, params: AnimationParams, a: FlashlightAim?, boost0: Double, outBuffer: RgbBuffer) {
        val n = minOf(cloud.leds.size, outBuffer.ledCount)
        if (n == 0) return
        val half = Math.toRadians(params.flashlightConeDeg.toDouble().coerceIn(3.0, 80.0))
        val soft = half * 0.35
        val warmth = params.flashlightWarmth.toDouble().coerceIn(0.0, 1.0)
        val beamR = 255.0
        val beamG = 244.0 - 44.0 * warmth
        val beamB = 235.0 - 135.0 * warmth
        val ambient = params.flashlightAmbient.toDouble().coerceIn(0.0, 0.5)
        val bri = params.brightness.toDouble().coerceIn(0.0, 1.0)
        val boost = boost0.coerceIn(0.0, 1.0)
        // The glow, raised towards a neutral find level while the tracker looks for the tree.
        val glowR = towardsFind(40.0 * ambient, boost)
        val glowG = towardsFind(70.0 * ambient, boost)
        val glowB = towardsFind(160.0 * ambient, boost)

        for (i in 0 until n) {
            val led = cloud.leds[i]
            if (led.status == LedStatus.UNSEEN) {
                outBuffer.setLed(i, 0, 0, 0)
                continue
            }
            val beam =
                if (a == null) {
                    0.0
                } else {
                    val vx = led.x - a.ox
                    val vy = led.y - a.oy
                    val vz = led.z - a.oz
                    val dist = sqrt(vx * vx + vy * vy + vz * vz).coerceAtLeast(1e-6)
                    val cosA = ((vx * a.dx + vy * a.dy + vz * a.dz) / dist).coerceIn(-1.0, 1.0)
                    val angle = acos(cosA)
                    when {
                        angle <= half - soft -> 1.0
                        angle >= half + soft -> 0.0
                        else -> {
                            val t = (half + soft - angle) / (2 * soft)
                            t * t * (3 - 2 * t)
                        }
                    }
                }
            // Ambient is a cool, dim glow; the beam is added on top of it.
            val r = glowR + beamR * beam
            val g = glowG + beamG * beam
            val b = glowB + beamB * beam
            // Each LED rounds at its own fixed threshold: as the glow rises, the LEDs step up one
            // by one, scattered over the tree, rather than all at once (a dim channel's steps are
            // large: 4 to 5 is a quarter brighter). No LED flickers; the tree brightens smoothly.
            val th = dither(i)
            outBuffer.setLed(
                i,
                (r * bri + th).toInt().coerceIn(0, 255),
                (g * bri + th).toInt().coerceIn(0, 255),
                (b * bri + th).toInt().coerceIn(0, 255)
            )
        }
    }

    /**
     * A glow channel [base] raised [boost] (0..1) of the way to [FIND_LEVEL], evenly as the eye
     * sees it: LEDs are linear, so a straight blend makes a dim channel's first few steps (say red
     * from 4 to 9) look like a jump. Blending in gamma-encoded values spreads them out.
     */
    internal fun towardsFind(base: Double, boost: Double): Double {
        if (boost <= 0.0 || base >= FIND_LEVEL) return base
        val a = base.pow(1 / GLOW_GAMMA)
        val b = FIND_LEVEL.pow(1 / GLOW_GAMMA)
        return (a + (b - a) * boost).pow(GLOW_GAMMA)
    }

    private const val GLOW_GAMMA = 2.2

    /** LED [i]'s rounding threshold in [0, 1), evenly spread and scattered (golden-ratio sequence). */
    internal fun dither(i: Int): Double {
        val x = i * 0.6180339887498949
        return x - kotlin.math.floor(x)
    }

    /** A beam that wanders over the tree from a spot 2.2 m in front of it. */
    internal fun demoAim(bounds: TreeBounds, t: Double): FlashlightAim {
        val ox = 0.0
        val oy = -2.2
        val oz = bounds.zMax * 0.55
        val tx = bounds.rMax * 0.7 * sin(0.7 * t)
        val tz = bounds.zMax * (0.5 + 0.35 * sin(0.45 * t + 1.0))
        val dx = tx - ox
        val dy = 0.0 - oy
        val dz = tz - oz
        val len = sqrt(dx * dx + dy * dy + dz * dz)
        return FlashlightAim(ox, oy, oz, dx / len, dy / len, dz / len)
    }
}
