package com.reneclaus.x3dled.core.anim

import com.reneclaus.x3dled.core.model.LedCloud
import com.reneclaus.x3dled.core.model.LedStatus
import com.reneclaus.x3dled.core.model.RgbBuffer
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.sin

/**
 * Glowing snakes winding around the tree's surface. The head follows a smooth closed-form path,
 * so the body is just the path sampled at earlier times: no state, fully deterministic.
 */
object SnakeAnimation : LedAnimation {
    override val id: String = "snake"
    override val displayName: String = "Snake"
    override val description: String = "Glowing snakes slither up and down and around the tree."

    override val parameters: List<ParamSpec> =
        listOf(
            ParamSpec.BRIGHTNESS,
            ParamSpec.SPEED,
            ParamSpec(
                "snakeCount",
                "Snakes",
                "How many snakes are on the tree.",
                min = 1f,
                max = 6f,
                display = ParamDisplay.INTEGER
            ),
            ParamSpec(
                "snakeLength",
                "Length",
                "How long each snake's body is.",
                min = 0.1f,
                max = 1f,
                display = ParamDisplay.PERCENT
            ),
            ParamSpec(
                "scale",
                "Thickness",
                "How fat the snakes are.",
                min = 0.3f,
                max = 3f,
                display = ParamDisplay.MULTIPLIER
            ),
            ParamSpec.PALETTE
        )

    private const val SAMPLES = 28

    override fun render(
        cloud: LedCloud,
        timeSec: Double,
        params: AnimationParams,
        outBuffer: RgbBuffer
    ) {
        val n = minOf(cloud.leds.size, outBuffer.ledCount)
        if (n == 0) return
        val bounds = TreeBounds.of(cloud)
        val palette = ColorPalette.byId(params.paletteId)
        val snakes = params.snakeCount.coerceIn(1, 6)
        val bodyU = 0.35 + 2.2 * params.snakeLength.toDouble().coerceIn(0.1, 1.0)
        val du = bodyU / SAMPLES
        val sigma = 0.075 * params.scale.toDouble().coerceIn(0.3, 3.0)
        val u0 = timeSec * params.speed.toDouble().coerceIn(0.1, 4.0) * 0.9

        for (i in 0 until n) outBuffer.setLed(i, 0, 0, 0)

        val px = DoubleArray(SAMPLES)
        val py = DoubleArray(SAMPLES)
        val pz = DoubleArray(SAMPLES)
        val taper = DoubleArray(SAMPLES) { j -> Math.pow(1.0 - j.toDouble() / SAMPLES, 0.8) }
        val sig2 = DoubleArray(SAMPLES) { j ->
            val s = sigma * (0.55 + 0.45 * taper[j])
            s * s
        }

        // Accumulate each snake additively so crossing snakes blend.
        val accR = DoubleArray(n)
        val accG = DoubleArray(n)
        val accB = DoubleArray(n)
        for (k in 0 until snakes) {
            for (j in 0 until SAMPLES) {
                val u = u0 - j * du + k * 11.3
                val zf = 0.5 + 0.42 * sin(0.37 * u + 1.7 * k)
                val theta = 2.1 * u + 0.8 * sin(0.29 * u) + k * 2.0
                val rad = bounds.radiusAt(zf) * 0.95
                px[j] = rad * cos(theta)
                py[j] = rad * sin(theta)
                pz[j] = zf * bounds.zMax
            }
            for (i in 0 until n) {
                val led = cloud.leds[i]
                if (led.status == LedStatus.UNSEEN) continue
                var best = 0.0
                var bestJ = 0
                for (j in 0 until SAMPLES) {
                    val dx = led.x - px[j]
                    val dy = led.y - py[j]
                    val dz = led.z - pz[j]
                    val d2 = dx * dx + dy * dy + dz * dz
                    if (d2 > sig2[j] * 9.0) continue
                    val w = taper[j] * exp(-d2 / sig2[j])
                    if (w > best) {
                        best = w
                        bestJ = j
                    }
                }
                if (best < 0.02) continue
                val c = palette.sample(k * 0.27 + bestJ.toDouble() / SAMPLES * 0.45, cyclic = true)
                // The head shades toward white.
                val head = if (bestJ < 3) (3 - bestJ) / 3.0 * 0.5 else 0.0
                accR[i] += (c.r + (255 - c.r) * head) * best
                accG[i] += (c.g + (255 - c.g) * head) * best
                accB[i] += (c.b + (255 - c.b) * head) * best
            }
        }
        val bri = params.brightness.toDouble().coerceIn(0.0, 1.0)
        for (i in 0 until n) {
            if (accR[i] + accG[i] + accB[i] <= 0.0) continue
            outBuffer.setLed(
                i,
                (accR[i] * bri).toInt().coerceIn(0, 255),
                (accG[i] * bri).toInt().coerceIn(0, 255),
                (accB[i] * bri).toInt().coerceIn(0, 255)
            )
        }
    }
}
