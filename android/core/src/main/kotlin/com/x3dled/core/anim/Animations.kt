package com.x3dled.core.anim

import com.x3dled.core.model.LedCloud
import com.x3dled.core.model.LedStatus
import com.x3dled.core.model.RgbBuffer
import kotlin.math.PI
import kotlin.math.ceil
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

    /**
     * The parameters the Play screen's panel offers for this animation: only those its [render]
     * reads (`AnimationParametersTest` checks that each one changes the picture and no other does).
     */
    val parameters: List<ParamSpec>

    /** The settings this animation starts with, before the user changes any. */
    val defaults: AnimationParams
        get() = AnimationParams()

    /**
     * Follows the phone ([com.x3dled.core.phonetrack.PhoneTracking]): the app runs the phone
     * tracker (camera and rotation sensor) while this animation plays on the tree.
     */
    val usesPhonePose: Boolean
        get() = false

    /** Drops any simulation state (stateful animations); called when the animation is started. */
    fun reset() {}

    fun render(cloud: LedCloud, timeSec: Double, params: AnimationParams, outBuffer: RgbBuffer)

    /**
     * Renders for the phone's 3D view, seen from [viewer] (the view's camera in the tree frame,
     * metres). Most animations look the same from anywhere; one drawn for a viewpoint (the
     * projected GIF) is drawn for the view's camera instead of the real viewer.
     */
    fun renderPreview(
        cloud: LedCloud,
        timeSec: Double,
        params: AnimationParams,
        outBuffer: RgbBuffer,
        viewer: DoubleArray
    ) = render(cloud, timeSec, params, outBuffer)
}

/**
 * An animation played by touching the tree on the Play page: [onPress] is called with true when
 * a finger goes down on the 3D view and false when it lifts (or the touch becomes a swipe), and
 * [onTap] after a short touch that lifted without moving.
 */
interface TouchAnimation {
    /** What the Play page tells the user about touching. */
    val touchHint: String

    fun onPress(down: Boolean) {}

    fun onTap() {}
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

    override val parameters: List<ParamSpec> =
        listOf(ParamSpec.BRIGHTNESS, ParamSpec.SPEED, ParamSpec.SCALE, ParamSpec.PALETTE)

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

    override val parameters: List<ParamSpec> =
        listOf(ParamSpec.BRIGHTNESS, ParamSpec.SPEED, ParamSpec.SCALE, ParamSpec.DENSITY, ParamSpec.PALETTE)

    override fun render(
        cloud: LedCloud,
        timeSec: Double,
        params: AnimationParams,
        outBuffer: RgbBuffer
    ) {
        val n = minOf(cloud.leds.size, outBuffer.ledCount)
        val palette = ColorPalette.byId(params.paletteId)
        val scale = params.scale.toDouble().coerceIn(0.25, 4.0)
        val density = params.density.toDouble().coerceIn(0.05, 1.0)
        val ribbonExp = (2.6 - 1.5 * density).coerceIn(0.8, 3.0)
        val tPhase = timeSec * params.speed * 1.4

        for (i in 0 until n) {
            val led = cloud.leds[i]
            if (led.status == LedStatus.UNSEEN) {
                outBuffer.setLed(i, 0, 0, 0)
                continue
            }
            val waveArg = 2.0 * led.theta + led.zNorm * (6.0 * PI * scale) - tPhase * 2.0
            val band = (0.5 + 0.5 * sin(waveArg)).pow(ribbonExp)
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

    override val parameters: List<ParamSpec> =
        listOf(ParamSpec.BRIGHTNESS, ParamSpec.SPEED, ParamSpec.SCALE, ParamSpec.PALETTE)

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

    // Tuned on the real tree (2026-12-11).
    override val defaults: AnimationParams = AnimationParams(speed = 2.0f, scale = 0.7f)

    override val parameters: List<ParamSpec> =
        listOf(ParamSpec.BRIGHTNESS, ParamSpec.SPEED, ParamSpec.SCALE, ParamSpec.PALETTE)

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

    override val parameters: List<ParamSpec> =
        listOf(ParamSpec.BRIGHTNESS, ParamSpec.SPEED, ParamSpec.SCALE, ParamSpec.DENSITY, ParamSpec.PALETTE)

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
        val density = params.density.toDouble().coerceIn(0.05, 1.0)
        val snowChance = density * 0.70
        val twinkleChance = density * 0.30

        for (i in 0 until n) {
            val led = cloud.leds[i]
            if (led.status == LedStatus.UNSEEN) {
                outBuffer.setLed(i, 0, 0, 0)
                continue
            }
            // Deterministic hash per LED & cycle for sparse falling snowflakes + twinkles
            val hSeed = ((led.index * 2654435761L) ushr 16 and 0xFFFFL) / 65535.0
            val fall = led.zNorm * 1.3 * scale + timeSec * speed * 0.50 + hSeed * 0.85
            val fallCycle = floor(fall).toInt()
            val fallFrac = fall - fallCycle
            val hSnowRaw = ((led.index * 2246822519L + fallCycle * 3266489917L) ushr 16) and 0xFFFFL
            val hSnow = hSnowRaw / 65535.0

            val snowPulse =
                if (hSnow < snowChance) {
                    val d = (fallFrac - 0.5) * 18.0
                    exp(-d * d)
                } else {
                    0.0
                }

            val twRate = timeSec * speed * (0.45 + 0.35 * hSeed) + hSeed * 7.0
            val twCycle = floor(twRate).toInt()
            val twFrac = twRate - twCycle
            val hTwRaw = ((led.index * 374761393L + twCycle * 668265263L) ushr 16) and 0xFFFFL
            val hTw = hTwRaw / 65535.0
            val twinklePulse =
                if (hTw < twinkleChance) {
                    sin(PI * twFrac).pow(3.0) * 0.80
                } else {
                    0.0
                }

            val intensity = max(snowPulse, twinklePulse)
            if (intensity < 0.04) {
                outBuffer.setLed(i, 0, 0, 0)
                continue
            }
            val c =
                if (snowPulse >= twinklePulse) {
                    RgbColor(230, 246, 255)
                } else {
                    palette.sample(hSeed + twCycle * 0.19, cyclic = true)
                }
            writeScaledRgb(outBuffer, i, c.r, c.g, c.b, params.brightness, intensity = intensity)
        }
    }
}

object VolumetricFireAnimation : LedAnimation {
    override val id: String = "volumetric_fire"
    override val displayName: String = "Volumetric Fire"
    override val description: String = "Turbulent rising flames hottest near the base and trunk."

    override val parameters: List<ParamSpec> =
        listOf(
            ParamSpec.BRIGHTNESS,
            ParamSpec.SPEED,
            ParamSpec.SCALE,
            ParamSpec.DENSITY.copy(label = "Flame Height", description = "How far up the tree the flames reach.")
        )

    override fun render(
        cloud: LedCloud,
        timeSec: Double,
        params: AnimationParams,
        outBuffer: RgbBuffer
    ) {
        val n = minOf(cloud.leds.size, outBuffer.ledCount)
        val freq = 2.6 * params.scale.toDouble().coerceIn(0.25, 4.0)
        val rise = timeSec * params.speed * 1.35
        val density = params.density.toDouble().coerceIn(0.05, 1.0)
        val flameHeight = (0.28 + 0.58 * density).coerceIn(0.24, 0.90)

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
            val flameRaw = (1.0 - led.zNorm / flameHeight) + turb * 0.45 - led.r * 0.30
            if (flameRaw <= 0.06) {
                // Rare rising ember spark above the flame tongues
                val spark =
                    if (led.zNorm <= flameHeight + 0.25) {
                        val spNoise =
                            0.5 +
                                0.5 *
                                SimplexNoise3D.noise(
                                    led.x * freq * 2.1,
                                    led.y * freq * 2.1,
                                    led.zNorm * freq * 2.1 - rise * 1.7
                                )
                        if (spNoise > 0.82) (spNoise - 0.82) * 3.5 else 0.0
                    } else {
                        0.0
                    }
                if (spark <= 0.05) {
                    outBuffer.setLed(i, 0, 0, 0)
                } else {
                    val sc = ColorPalette.FIRE.sample(0.65, cyclic = false)
                    writeScaledRgb(
                        outBuffer,
                        i,
                        sc.r,
                        sc.g,
                        sc.b,
                        params.brightness,
                        intensity = spark.coerceIn(0.0, 0.75)
                    )
                }
                continue
            }
            val heat = flameRaw.coerceIn(0.0, 1.0)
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

    override val parameters: List<ParamSpec> =
        listOf(ParamSpec.BRIGHTNESS, ParamSpec.SPEED, ParamSpec.SCALE, ParamSpec.PALETTE)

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

    override val parameters: List<ParamSpec> =
        listOf(
            ParamSpec.BRIGHTNESS,
            ParamSpec.SPEED,
            ParamSpec.SCALE,
            ParamSpec.DENSITY,
            ParamSpec(
                "fireworkMaxSize",
                "Max Firework Size",
                "How far each burst expands before it fades.",
                min = 0.15f,
                max = 1.2f
            ),
            ParamSpec(
                "fireworkFrequency",
                "Firework Frequency",
                "How many bursts launch per second.",
                min = 0.3f,
                max = 5f,
                display = ParamDisplay.PER_SECOND
            ),
            ParamSpec(
                "fireworkFadeWithSize",
                "Fade as It Grows",
                "Bursts dim as they expand instead of staying bright.",
                kind = ParamKind.TOGGLE
            ),
            ParamSpec.PALETTE
        )

    private const val MAX_ACTIVE_BURSTS = 12

    private fun hash01(seed: Int, salt: Double): Double {
        val v = sin((seed + 10007) * salt) * 43758.5453
        return v - floor(v)
    }

    override fun render(
        cloud: LedCloud,
        timeSec: Double,
        params: AnimationParams,
        outBuffer: RgbBuffer
    ) {
        val n = minOf(cloud.leds.size, outBuffer.ledCount)
        if (n == 0) return

        val palette = ColorPalette.byId(params.paletteId)
        val speed = params.speed.toDouble().coerceIn(0.15, 4.0)
        val scale = params.scale.toDouble().coerceIn(0.3, 3.0)
        val density = params.density.toDouble().coerceIn(0.05, 1.0)
        val freq = params.fireworkFrequency.toDouble().coerceIn(0.3, 5.0)
        val maxRadius = params.fireworkMaxSize.toDouble().coerceIn(0.10, 1.50)
        val fadeWithSize = params.fireworkFadeWithSize

        val burstDuration = (1.6 / speed).coerceIn(0.35, 6.0)
        val spawnPeriod = 1.0 / freq

        val baseThickness = (0.045 + 0.065 * density) / scale
        val effectiveThickness = minOf(baseThickness, maxRadius * 0.45).coerceAtLeast(0.025)
        val shellInv = 1.0 / effectiveThickness

        val cx = DoubleArray(MAX_ACTIVE_BURSTS)
        val cy = DoubleArray(MAX_ACTIVE_BURSTS)
        val cz = DoubleArray(MAX_ACTIVE_BURSTS)
        val radArr = DoubleArray(MAX_ACTIVE_BURSTS)
        val gainArr = DoubleArray(MAX_ACTIVE_BURSTS)
        val cutoffSqArr = DoubleArray(MAX_ACTIVE_BURSTS)
        val cr = IntArray(MAX_ACTIVE_BURSTS)
        val cg = IntArray(MAX_ACTIVE_BURSTS)
        val cb = IntArray(MAX_ACTIVE_BURSTS)

        val maxBurstId = ceil(timeSec / spawnPeriod + 0.65).toInt()
        val minBurstId = floor((timeSec - burstDuration) / spawnPeriod - 0.65).toInt()
        var activeCount = 0

        for (burstId in maxBurstId downTo minBurstId) {
            if (activeCount >= MAX_ACTIVE_BURSTS) break
            // Deterministic launch jitter allows overlapping or simultaneous starts.
            val jitter = (hash01(burstId, 91.345) - 0.5) * 1.3 * spawnPeriod
            val launchTime = burstId * spawnPeriod + jitter
            val age = (timeSec - launchTime) / burstDuration
            if (age < 0.0 || age > 1.0) continue

            val f1 = hash01(burstId, 12.9898)
            val f2 = hash01(burstId, 78.233)
            val f3 = hash01(burstId, 39.425)
            val zN = 0.22 + 0.62 * f3
            val centerR = 0.28 * (1.0 - 0.7 * zN)
            val ang = f1 * 2.0 * PI

            val r = age * maxRadius
            val gain =
                if (fadeWithSize) {
                    (1.0 - age).pow(2.4) * 1.45
                } else if (age < 0.85) {
                    1.0
                } else {
                    ((1.0 - age) / 0.15).coerceIn(0.0, 1.0)
                }
            if (gain <= 1e-4) continue

            val cutoff = minOf(r + effectiveThickness * 2.5, maxRadius + effectiveThickness * 1.5)
            val col = palette.sample(burstId * 0.37, cyclic = true)

            cx[activeCount] = centerR * cos(ang)
            cy[activeCount] = centerR * sin(ang)
            cz[activeCount] = zN + (f2 - 0.5) * 0.1
            radArr[activeCount] = r
            gainArr[activeCount] = gain
            cutoffSqArr[activeCount] = cutoff * cutoff
            cr[activeCount] = col.r
            cg[activeCount] = col.g
            cb[activeCount] = col.b
            activeCount++
        }

        val bri = params.brightness.toDouble().coerceIn(0.0, 1.0)
        for (i in 0 until n) {
            val led = cloud.leds[i]
            if (led.status == LedStatus.UNSEEN || activeCount == 0 || bri <= 0.0) {
                outBuffer.setLed(i, 0, 0, 0)
                continue
            }
            var accR = 0.0
            var accG = 0.0
            var accB = 0.0
            for (b in 0 until activeCount) {
                val dx = led.x - cx[b]
                val dy = led.y - cy[b]
                val dz = led.zNorm - cz[b]
                val dSq = dx * dx + dy * dy + dz * dz
                if (dSq > cutoffSqArr[b]) continue
                val d = sqrt(dSq)
                val shell = (d - radArr[b]) * shellInv
                val w = exp(-(shell * shell)) * gainArr[b]
                accR += cr[b] * w
                accG += cg[b] * w
                accB += cb[b] * w
            }
            val r = accR.roundToInt().coerceIn(0, 255)
            val g = accG.roundToInt().coerceIn(0, 255)
            val bVal = accB.roundToInt().coerceIn(0, 255)
            outBuffer.setLed(
                i,
                (r * bri).roundToInt().coerceIn(0, 255),
                (g * bri).roundToInt().coerceIn(0, 255),
                (bVal * bri).roundToInt().coerceIn(0, 255)
            )
        }
    }
}
