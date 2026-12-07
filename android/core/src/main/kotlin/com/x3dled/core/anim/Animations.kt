package com.x3dled.core.anim

import com.x3dled.core.model.LedCloud
import com.x3dled.core.model.LedStatus
import com.x3dled.core.model.RgbBuffer
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Deterministic 3D spatial LED animation evaluated per LED `(x, y, z, r, theta, zNorm)`
 * at playback timestamp [timeSec].
 */
interface LedAnimation {
    val id: String
    val displayName: String
    val description: String

    fun render(cloud: LedCloud, timeSec: Double, params: AnimationParams, outBuffer: RgbBuffer)
}

internal fun writeScaledRgb(
    outBuffer: RgbBuffer,
    index: Int,
    r: Int,
    g: Int,
    b: Int,
    brightness: Float,
    intensity: Double = 1.0
) {
    val gain = brightness.toDouble().coerceIn(0.0, 1.0) * intensity.coerceIn(0.0, 1.0)
    outBuffer.setLed(
        index = index,
        r = (r * gain).roundToInt().coerceIn(0, 255),
        g = (g * gain).roundToInt().coerceIn(0, 255),
        b = (b * gain).roundToInt().coerceIn(0, 255)
    )
}

object RainbowPlaneAnimation : LedAnimation {
    override val id: String = "rainbow_plane"
    override val displayName: String = "3D Rainbow Plane"
    override val description: String = "Tilted volumetric spectrum sweeping through the tree."

    override fun render(
        cloud: LedCloud,
        timeSec: Double,
        params: AnimationParams,
        outBuffer: RgbBuffer
    ) {
        val n = minOf(cloud.leds.size, outBuffer.ledCount)
        val palette = ColorPalette.byId(params.paletteId)
        val tiltRad = Math.toRadians(params.axisAngleDeg.toDouble())
        val nx = sin(tiltRad)
        val nz = cos(tiltRad)
        val scale = params.scale.toDouble().coerceIn(0.25, 4.0)
        val phase = timeSec * params.speed * 0.45

        for (i in 0 until n) {
            val led = cloud.leds[i]
            if (led.status == LedStatus.UNSEEN) {
                outBuffer.setLed(i, 0, 0, 0)
                continue
            }
            val proj = led.x * nx + led.zNorm * nz
            val t = proj * 0.85 * scale - phase
            val c = palette.sample(t, cyclic = true)
            writeScaledRgb(outBuffer, i, c.r, c.g, c.b, params.brightness)
        }
    }
}

object HelixSpiralAnimation : LedAnimation {
    override val id: String = "helix_spiral"
    override val displayName: String = "Helix Spiral"
    override val description: String = "Twisting vertical corkscrew ribbons climbing the cone."

    override fun render(
        cloud: LedCloud,
        timeSec: Double,
        params: AnimationParams,
        outBuffer: RgbBuffer
    ) {
        val n = minOf(cloud.leds.size, outBuffer.ledCount)
        val palette = ColorPalette.byId(params.paletteId)
        val scale = params.scale.toDouble().coerceIn(0.25, 4.0)
        val tPhase = timeSec * params.speed * 1.4

        for (i in 0 until n) {
            val led = cloud.leds[i]
            if (led.status == LedStatus.UNSEEN) {
                outBuffer.setLed(i, 0, 0, 0)
                continue
            }
            val waveArg = 2.0 * led.theta + led.zNorm * (6.0 * PI * scale) - tPhase * 2.0
            val band = (0.5 + 0.5 * sin(waveArg)).pow(1.6)
            val colorT = led.zNorm * 0.7 + timeSec * params.speed * 0.15
            val c = palette.sample(colorT, cyclic = true)
            writeScaledRgb(outBuffer, i, c.r, c.g, c.b, params.brightness, intensity = band)
        }
    }
}

object ExpandingSpheresAnimation : LedAnimation {
    override val id: String = "expanding_spheres"
    override val displayName: String = "Expanding Spheres"
    override val description: String = "Concentric 3D energy shells pulsing from the core."

    override fun render(
        cloud: LedCloud,
        timeSec: Double,
        params: AnimationParams,
        outBuffer: RgbBuffer
    ) {
        val n = minOf(cloud.leds.size, outBuffer.ledCount)
        val palette = ColorPalette.byId(params.paletteId)
        val scale = params.scale.toDouble().coerceIn(0.25, 4.0)
        val travel = timeSec * params.speed * 0.85

        for (i in 0 until n) {
            val led = cloud.leds[i]
            if (led.status == LedStatus.UNSEEN) {
                outBuffer.setLed(i, 0, 0, 0)
                continue
            }
            val dz = led.zNorm - 0.45
            val dist = sqrt(led.x * led.x + led.y * led.y + dz * dz)
            val ringPhase = (dist * 1.6 * scale - travel)
            val pulse = (0.5 + 0.5 * cos(ringPhase * 2.0 * PI)).pow(2.2)
            val c = palette.sample(dist * 0.8 - travel * 0.25, cyclic = true)
            writeScaledRgb(outBuffer, i, c.r, c.g, c.b, params.brightness, intensity = pulse)
        }
    }
}

object VolumetricPlasmaAnimation : LedAnimation {
    override val id: String = "volumetric_plasma"
    override val displayName: String = "Volumetric Plasma"
    override val description: String = "Organic 3D simplex noise fields flowing through space."

    override fun render(
        cloud: LedCloud,
        timeSec: Double,
        params: AnimationParams,
        outBuffer: RgbBuffer
    ) {
        val n = minOf(cloud.leds.size, outBuffer.ledCount)
        val palette = ColorPalette.byId(params.paletteId)
        val freq = 2.2 * params.scale.toDouble().coerceIn(0.25, 4.0)
        val drift = timeSec * params.speed * 0.45

        for (i in 0 until n) {
            val led = cloud.leds[i]
            if (led.status == LedStatus.UNSEEN) {
                outBuffer.setLed(i, 0, 0, 0)
                continue
            }
            val nv =
                SimplexNoise3D.noise(
                    led.x * freq + drift,
                    led.y * freq - drift * 0.7,
                    led.zNorm * freq * 1.4 + drift * 0.5
                )
            val u = 0.5 + 0.5 * nv
            val c = palette.sample(u, cyclic = false)
            writeScaledRgb(outBuffer, i, c.r, c.g, c.b, params.brightness)
        }
    }
}

object SnowfallTwinkleAnimation : LedAnimation {
    override val id: String = "snowfall_twinkle"
    override val displayName: String = "Snowfall & Twinkle"
    override val description: String = "Falling 3D winter snowflakes blended with warm starlight."

    override fun render(
        cloud: LedCloud,
        timeSec: Double,
        params: AnimationParams,
        outBuffer: RgbBuffer
    ) {
        val n = minOf(cloud.leds.size, outBuffer.ledCount)
        val palette = ColorPalette.byId(params.paletteId)
        val speed = params.speed.toDouble().coerceIn(0.1, 4.0)
        val scale = params.scale.toDouble().coerceIn(0.25, 4.0)

        for (i in 0 until n) {
            val led = cloud.leds[i]
            if (led.status == LedStatus.UNSEEN) {
                outBuffer.setLed(i, 0, 0, 0)
                continue
            }
            // Deterministic hash per spatial voxel for falling flakes
            val hSeed = ((led.index * 2654435761L) ushr 16 and 0xFFFFL) / 65535.0
            val fall = (led.zNorm * 1.4 * scale + timeSec * speed * 0.55 + hSeed * 0.25)
            val flakePhase = fall - floor(fall)
            val flake = exp(-((flakePhase - 0.15) * 14.0).pow(2))
            val twinkle = 0.5 + 0.5 * sin(timeSec * speed * (2.2 + hSeed * 3.0) + hSeed * 6.28)
            val twinkleBoost = twinkle.pow(4.0) * 0.75
            val intensity = (0.14 + 0.86 * max(flake, twinkleBoost)).coerceIn(0.0, 1.0)
            val c =
                if (flake > twinkleBoost) {
                    RgbColor(228, 244, 255)
                } else {
                    palette.sample(hSeed + timeSec * 0.05, cyclic = true)
                }
            writeScaledRgb(outBuffer, i, c.r, c.g, c.b, params.brightness, intensity = intensity)
        }
    }
}

object VolumetricFireAnimation : LedAnimation {
    override val id: String = "volumetric_fire"
    override val displayName: String = "Volumetric Fire"
    override val description: String = "Turbulent rising flames hottest near the base and trunk."

    override fun render(
        cloud: LedCloud,
        timeSec: Double,
        params: AnimationParams,
        outBuffer: RgbBuffer
    ) {
        val n = minOf(cloud.leds.size, outBuffer.ledCount)
        val freq = 2.6 * params.scale.toDouble().coerceIn(0.25, 4.0)
        val rise = timeSec * params.speed * 1.35

        for (i in 0 until n) {
            val led = cloud.leds[i]
            if (led.status == LedStatus.UNSEEN) {
                outBuffer.setLed(i, 0, 0, 0)
                continue
            }
            val turb =
                0.5 +
                    0.5 *
                    SimplexNoise3D.noise(
                        led.x * freq,
                        led.y * freq,
                        led.zNorm * freq - rise
                    )
            val heat = ((1.0 - led.zNorm * 0.85) * 0.65 + turb * 0.55 - led.r * 0.18).coerceIn(
                0.0,
                1.0
            )
            val c = ColorPalette.FIRE.sample(heat, cyclic = false)
            writeScaledRgb(
                outBuffer,
                i,
                c.r,
                c.g,
                c.b,
                params.brightness,
                intensity = (heat * 1.15).coerceIn(0.0, 1.0)
            )
        }
    }
}

object RadarSweepAnimation : LedAnimation {
    override val id: String = "radar_sweep"
    override val displayName: String = "3D Radar Sweep"
    override val description: String =
        "Rotating azimuthal beam with a decaying phosphorescent trail."

    override fun render(
        cloud: LedCloud,
        timeSec: Double,
        params: AnimationParams,
        outBuffer: RgbBuffer
    ) {
        val n = minOf(cloud.leds.size, outBuffer.ledCount)
        val palette = ColorPalette.byId(params.paletteId)
        val beamAngle = (timeSec * params.speed * 2.4) % (2.0 * PI)
        val beamWidth = (0.75 / params.scale.toDouble().coerceIn(0.35, 3.0))

        for (i in 0 until n) {
            val led = cloud.leds[i]
            if (led.status == LedStatus.UNSEEN) {
                outBuffer.setLed(i, 0, 0, 0)
                continue
            }
            // Angular trail behind beamAngle
            var delta = beamAngle - led.theta
            delta = ((delta % (2.0 * PI)) + 2.0 * PI) % (2.0 * PI)
            val trail = exp(-delta / beamWidth)
            val core = if (delta < 0.22) 1.0 else trail * 0.85
            val c = palette.sample(led.zNorm * 0.8 + timeSec * 0.1, cyclic = true)
            writeScaledRgb(outBuffer, i, c.r, c.g, c.b, params.brightness, intensity = core)
        }
    }
}

object Fireworks3DAnimation : LedAnimation {
    override val id: String = "fireworks_3d"
    override val displayName: String = "3D Fireworks"
    override val description: String = "Periodic spherical bursts blooming throughout the volume."

    override fun render(
        cloud: LedCloud,
        timeSec: Double,
        params: AnimationParams,
        outBuffer: RgbBuffer
    ) {
        val n = minOf(cloud.leds.size, outBuffer.ledCount)
        val palette = ColorPalette.byId(params.paletteId)
        val rate = params.speed.toDouble().coerceIn(0.15, 4.0) * 0.65
        val scale = params.scale.toDouble().coerceIn(0.3, 3.0)

        val cycle0 = floor(timeSec * rate).toInt()
        val age0 = timeSec * rate - cycle0
        val cycle1 = floor(timeSec * rate + 0.5).toInt()
        val age1 = (timeSec * rate + 0.5) - cycle1

        fun burstCenter(cycle: Int): Triple<Double, Double, Double> {
            val h1 = sin(cycle * 12.9898) * 43758.5453
            val h2 = sin(cycle * 78.233) * 19341.123
            val h3 = sin(cycle * 39.425) * 28411.771
            val f1 = h1 - floor(h1)
            val f2 = h2 - floor(h2)
            val f3 = h3 - floor(h3)
            val zN = 0.22 + 0.62 * f3
            val rad = 0.28 * (1.0 - 0.7 * zN)
            val ang = f1 * 2.0 * PI
            return Triple(rad * cos(ang), rad * sin(ang), zN + (f2 - 0.5) * 0.1)
        }

        val c0 = burstCenter(cycle0)
        val c1 = burstCenter(cycle1)
        val r0 = age0 * 0.85 / scale
        val r1 = age1 * 0.85 / scale
        val fade0 = (1.0 - age0).coerceIn(0.0, 1.0)
        val fade1 = (1.0 - age1).coerceIn(0.0, 1.0)
        val col0 = palette.sample(cycle0 * 0.37, cyclic = true)
        val col1 = palette.sample(cycle1 * 0.37 + 0.5, cyclic = true)

        for (i in 0 until n) {
            val led = cloud.leds[i]
            if (led.status == LedStatus.UNSEEN) {
                outBuffer.setLed(i, 0, 0, 0)
                continue
            }
            val d0 =
                sqrt(
                    (led.x - c0.first).pow(2) +
                        (led.y - c0.second).pow(2) +
                        (led.zNorm - c0.third).pow(2)
                )
            val d1 =
                sqrt(
                    (led.x - c1.first).pow(2) +
                        (led.y - c1.second).pow(2) +
                        (led.zNorm - c1.third).pow(2)
                )
            val w0 = exp(-((d0 - r0) * 10.5).pow(2)) * fade0
            val w1 = exp(-((d1 - r1) * 10.5).pow(2)) * fade1

            val r = (col0.r * w0 + col1.r * w1).roundToInt().coerceIn(0, 255)
            val g = (col0.g * w0 + col1.g * w1).roundToInt().coerceIn(0, 255)
            val b = (col0.b * w0 + col1.b * w1).roundToInt().coerceIn(0, 255)
            val bri = params.brightness.toDouble().coerceIn(0.0, 1.0)
            outBuffer.setLed(
                i,
                (r * bri).roundToInt().coerceIn(0, 255),
                (g * bri).roundToInt().coerceIn(0, 255),
                (b * bri).roundToInt().coerceIn(0, 255)
            )
        }
    }
}
