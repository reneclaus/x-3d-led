package com.reneclaus.x3dled.core.anim

import com.reneclaus.x3dled.core.model.LedCloud
import com.reneclaus.x3dled.core.model.LedStatus
import com.reneclaus.x3dled.core.model.RgbBuffer
import java.util.Random
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Snow falls through the tree and settles into a drift that creeps up from the bottom. Every so
 * often a gust blows the drift back into the air and carries it off, and the cycle starts over.
 *
 * This is a small particle simulation, so it keeps state between frames; it is advanced by the
 * difference between successive `timeSec` values and starts afresh whenever time goes backwards.
 */
object SnowdriftAnimation : LedAnimation {
    override val id: String = "snowdrift"
    override val displayName: String = "Snowdrift"
    override val description: String =
        "Snow falls and piles up at the base, then a gust blows it away."

    // Tuned on the real tree (2026-12-16).
    override val defaults: AnimationParams = AnimationParams(speed = 0.58f, density = 0.15f)

    override val parameters: List<ParamSpec> =
        listOf(
            ParamSpec.BRIGHTNESS,
            ParamSpec(
                "speed",
                "Fall Speed",
                "How fast the snow falls and the drift builds.",
                min = 0.2f,
                max = 3f,
                display = ParamDisplay.MULTIPLIER
            ),
            ParamSpec(
                "density",
                "Snowfall",
                "How many flakes are in the air.",
                min = 0.05f,
                max = 1f,
                display = ParamDisplay.PERCENT
            ),
            ParamSpec(
                "snowWindIntervalSec",
                "Gust Interval",
                "Roughly how long the snow builds up between gusts.",
                min = 8f,
                max = 90f,
                display = ParamDisplay.SECONDS
            ),
            ParamSpec(
                "snowGustStrength",
                "Gust Strength",
                "How hard the wind blows the snow away.",
                min = 0.2f,
                max = 1f,
                display = ParamDisplay.PERCENT
            )
        )

    private const val MAX_FLAKES = 900
    private const val STEP = 1.0 / 30.0
    private const val PREWARM_SEC = 12.0
    private const val GUST_SEC = 3.0
    private const val RELEASE_SEC = 1.4
    private const val SIGMA = 0.085

    // Flake state, struct-of-arrays. Kind 0 falls through the tree, kind 1 is blown snow.
    private val fx = DoubleArray(MAX_FLAKES)
    private val fy = DoubleArray(MAX_FLAKES)
    private val fz = DoubleArray(MAX_FLAKES)
    private val fvx = DoubleArray(MAX_FLAKES)
    private val fvy = DoubleArray(MAX_FLAKES)
    private val fvz = DoubleArray(MAX_FLAKES)
    private val fphase = DoubleArray(MAX_FLAKES)
    private val fkind = IntArray(MAX_FLAKES)
    private var count = 0

    private var rng = Random(1)
    private var cloudRef: LedCloud? = null
    private var lastT = Double.NaN
    private var pile = 0.0
    private var gustStart = Double.NaN
    private var gustDirX = 1.0
    private var gustDirY = 0.0
    private var pileAtGust = 0.0
    private var nextGust = 0.0
    private var emitAcc = 0.0

    @Synchronized
    override fun reset() {
        lastT = Double.NaN
        cloudRef = null
    }

    /** Height of the settled drift in meters (for tests and the UI). */
    @Synchronized
    fun pileHeight(): Double = pile

    @Synchronized
    override fun render(
        cloud: LedCloud,
        timeSec: Double,
        params: AnimationParams,
        outBuffer: RgbBuffer
    ) {
        val n = minOf(cloud.leds.size, outBuffer.ledCount)
        if (n == 0) return
        val bounds = TreeBounds.of(cloud)

        if (cloudRef !== cloud || lastT.isNaN() || timeSec < lastT - 1e-6) {
            start(cloud, timeSec, params, bounds)
        } else {
            advance(timeSec, params, bounds)
        }

        val bri = params.brightness.toDouble().coerceIn(0.0, 1.0)
        val inv = 1.0 / (SIGMA * SIGMA)
        val cutoff2 = 9.0 * SIGMA * SIGMA
        val sparkleSlot = floor(timeSec * 4.0).toLong()
        for (i in 0 until n) {
            val led = cloud.leds[i]
            if (led.status == LedStatus.UNSEEN) {
                outBuffer.setLed(i, 0, 0, 0)
                continue
            }
            var w = 0.0
            for (f in 0 until count) {
                val dx = led.x - fx[f]
                val dy = led.y - fy[f]
                val dz = led.z - fz[f]
                val d2 = dx * dx + dy * dy + dz * dz
                if (d2 < cutoff2) w += exp(-d2 * inv)
            }
            var pileW = 0.0
            if (pile > 0.0) {
                val t = ((pile + 0.03 - led.z) / 0.06).coerceIn(0.0, 1.0)
                pileW = t * t * (3 - 2 * t)
                if (pileW > 0.0) {
                    val h = (led.index * 2654435761L + sparkleSlot * 40503L) ushr 8 and 0xFF
                    pileW *= 0.7 + 0.3 * (h / 255.0)
                }
            }
            val total = (w + pileW).coerceIn(0.0, 1.0)
            if (total < 0.03) {
                outBuffer.setLed(i, 0, 0, 0)
                continue
            }
            val g = total * bri
            outBuffer.setLed(
                i,
                (228 * g).toInt().coerceIn(0, 255),
                (242 * g).toInt().coerceIn(0, 255),
                (255 * g).toInt().coerceIn(0, 255)
            )
        }
    }

    private fun start(cloud: LedCloud, timeSec: Double, params: AnimationParams, b: TreeBounds) {
        cloudRef = cloud
        rng = Random(20260101L)
        count = 0
        pile = 0.0
        gustStart = Double.NaN
        pileAtGust = 0.0
        emitAcc = 0.0
        gustDirX = 1.0
        gustDirY = 0.0
        val interval = params.snowWindIntervalSec.toDouble().coerceIn(5.0, 120.0)
        val t0 = (timeSec - PREWARM_SEC).coerceAtLeast(0.0)
        nextGust = t0 + interval * (0.7 + 0.3 * rng.nextDouble())
        fillAir(params, b, scatter = true)
        lastT = t0
        advance(timeSec, params, b)
    }

    private fun advance(timeSec: Double, params: AnimationParams, b: TreeBounds) {
        var t = lastT
        while (timeSec - t > 1e-9) {
            val dt = minOf(STEP, timeSec - t)
            t += dt
            step(t, dt, params, b)
        }
        lastT = timeSec
    }

    private fun targetFlakes(params: AnimationParams): Int =
        (40 + 260 * params.density.toDouble().coerceIn(0.05, 1.0)).toInt()

    private fun spawnFlake(b: TreeBounds, z: Double): Boolean {
        if (count >= MAX_FLAKES) return false
        val ang = rng.nextDouble() * 2 * PI
        val rad = sqrt(rng.nextDouble()) * b.rMax * 1.2
        fx[count] = rad * cos(ang)
        fy[count] = rad * sin(ang)
        fz[count] = z
        fvx[count] = 0.0
        fvy[count] = 0.0
        fvz[count] = -(0.28 + 0.22 * rng.nextDouble())
        fphase[count] = rng.nextDouble() * 2 * PI
        fkind[count] = 0
        count++
        return true
    }

    private fun fillAir(params: AnimationParams, b: TreeBounds, scatter: Boolean) {
        var falling = 0
        for (f in 0 until count) if (fkind[f] == 0) falling++
        val target = targetFlakes(params)
        while (falling < target && count < MAX_FLAKES) {
            val z = if (scatter) rng.nextDouble() * (b.zMax + 0.1) else b.zMax + 0.1
            spawnFlake(b, z)
            falling++
        }
    }

    private fun remove(f: Int) {
        val last = count - 1
        if (f != last) {
            fx[f] = fx[last]
            fy[f] = fy[last]
            fz[f] = fz[last]
            fvx[f] = fvx[last]
            fvy[f] = fvy[last]
            fvz[f] = fvz[last]
            fphase[f] = fphase[last]
            fkind[f] = fkind[last]
        }
        count--
    }

    private fun step(t: Double, dt: Double, params: AnimationParams, b: TreeBounds) {
        val speed = params.speed.toDouble().coerceIn(0.1, 4.0)
        val strength = params.snowGustStrength.toDouble().coerceIn(0.1, 1.0)
        val interval = params.snowWindIntervalSec.toDouble().coerceIn(5.0, 120.0)
        val pileMax = 0.30 * b.zMax
        val dPile = 0.00045 * b.zMax / 1.8

        val gusting = !gustStart.isNaN()
        if (!gusting && (t >= nextGust || pile >= pileMax)) {
            gustStart = t
            pileAtGust = pile
            val a = rng.nextDouble() * 2 * PI
            gustDirX = cos(a)
            gustDirY = sin(a)
        }

        var wind = 0.0
        if (!gustStart.isNaN()) {
            val g = t - gustStart
            if (g > GUST_SEC) {
                gustStart = Double.NaN
                pile = 0.0
                pileAtGust = 0.0
                nextGust = t + interval * (0.85 + 0.3 * rng.nextDouble())
            } else {
                // Smooth gust envelope: ramps up, holds, dies away.
                wind = strength * sin(PI * (g / GUST_SEC)).coerceAtLeast(0.0)
                if (g < RELEASE_SEC && pileAtGust > 0.0) {
                    val before = pile
                    pile = (pile - pileAtGust * dt / RELEASE_SEC).coerceAtLeast(0.0)
                    // Lift snow off the drift into the wind.
                    emitAcc += 160.0 * strength * dt
                    while (emitAcc >= 1.0) {
                        emitAcc -= 1.0
                        emitBlown(before, b, strength)
                    }
                }
            }
        }

        var f = 0
        while (f < count) {
            if (fkind[f] == 0) {
                fvx[f] = fvx[f] * 0.9 + gustDirX * wind * 2.2 * 0.1 + 0.03 * sin(t * 0.9 + fphase[f]) * 0.1
                fvy[f] = fvy[f] * 0.9 + gustDirY * wind * 2.2 * 0.1
            } else {
                fvx[f] += gustDirX * wind * 1.2 * dt
                fvy[f] += gustDirY * wind * 1.2 * dt
                fvz[f] -= 0.12 * dt
            }
            val vz = if (fkind[f] == 0) fvz[f] * speed else fvz[f]
            fx[f] += fvx[f] * dt
            fy[f] += fvy[f] * dt
            fz[f] += vz * dt

            var dead = false
            if (fkind[f] == 0) {
                if (fz[f] <= pile) {
                    if (gustStart.isNaN() && pile < pileMax) pile += dPile
                    dead = true
                } else if (fz[f] < 0.0) {
                    dead = true
                }
            } else if (fz[f] < 0.0 || fz[f] > b.zMax + 2.0 ||
                fx[f] * fx[f] + fy[f] * fy[f] > 3.5 * 3.5
            ) {
                dead = true
            }
            if (dead) remove(f) else f++
        }
        fillAir(params, b, scatter = false)
    }

    private fun emitBlown(pileTop: Double, b: TreeBounds, strength: Double) {
        if (count >= MAX_FLAKES) return
        // A point on the drift: random height below its surface, random bearing inside the tree.
        val z = rng.nextDouble() * pileTop
        val ang = rng.nextDouble() * 2 * PI
        val rad = sqrt(rng.nextDouble()) * b.radiusAt(z / b.zMax).coerceAtLeast(0.1)
        fx[count] = rad * cos(ang)
        fy[count] = rad * sin(ang)
        fz[count] = z
        val along = 0.8 + 1.4 * rng.nextDouble()
        fvx[count] = gustDirX * strength * along + (rng.nextDouble() - 0.5) * 0.4
        fvy[count] = gustDirY * strength * along + (rng.nextDouble() - 0.5) * 0.4
        fvz[count] = 0.25 + 0.7 * rng.nextDouble()
        fphase[count] = 0.0
        fkind[count] = 1
        count++
    }
}
