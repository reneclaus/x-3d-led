package com.x3dled.core.phonetrack

import com.x3dled.core.flashlight.GlowBoost
import com.x3dled.core.model.LedCloud
import com.x3dled.core.model.LedStatus
import com.x3dled.core.model.RgbBuffer
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.pow

/**
 * Keeps enough of the tree lit for the phone tracker to see it, the way each animation wants. The
 * tracker needs a dozen or more lit LEDs in view to follow the phone, and more to find it again;
 * a dark GIF frame, a thin slice or a dim glow can leave it too few. Each animation that follows
 * the phone owns one of these with its own [Policy] and decides how to use it:
 *
 * - [apply] adds the glow to a rendered frame: a [Policy.floor] while the tracker runs (only when
 *   the frame lights fewer than [Policy.minLit] LEDs, if set), raised towards [Policy.findLevel]
 *   while the tracker cannot find the tree, on all LEDs or a scattered [Policy.share] of them,
 *   in the animation's colours, under or over its picture ([Policy.blend]), and only where its
 *   `weight` says.
 * - [level] is the find ramp alone (0..1), for an animation that draws its own glow (the
 *   flashlight raises its background glow with it).
 *
 * The ramp follows the tracker ([PhoneTracking]; a [TrackingSignal] in tests and the simulator):
 * nothing while no tracker runs, so previews and stills are untouched; before the first fix it
 * rises after [Policy.firstDelaySec]; once the tree has been found it waits [Policy.lostDelaySec]
 * after the last fix and rises only to [Policy.lostMax]; it falls quickly after a fix ([GlowBoost]).
 * Thread-safe.
 */
class TrackingVisibility(policy: Policy = Policy()) {
    enum class Blend {
        /** Each channel is the brighter of the picture's and the glow's. */
        MAX,

        /** The glow is added under the picture. */
        ADD
    }

    data class Policy(
        /** Channel level (0..255, before brightness) every chosen LED keeps while the tracker runs; 0 for none. */
        val floor: Double = 0.0,
        /** The floor's colour (0xRRGGBB, scaled so its brightest channel is [floor]). */
        val floorColor: Int = 0xFFFFFF,
        /**
         * The floor only goes on when the picture lights fewer than this many LEDs at [litLevel]
         * or more (eased in and out over [floorEaseSec]); 0 keeps it on always.
         */
        val minLit: Int = 0,
        /** An LED counts as lit at this level (0..255, before brightness) in its brightest channel. */
        val litLevel: Int = 40,
        val floorEaseSec: Double = 0.4,
        /** Keep the floor while tracking (false: only while searching or holding). */
        val floorWhileTracking: Boolean = true,
        /** The share of LEDs, scattered evenly over the tree, that take the floor and the find glow. */
        val share: Double = 1.0,
        /** The level (0..255, before brightness) the glow rises to at a full find ramp; 0 for no find glow. */
        val findLevel: Double = 110.0,
        val findColor: Int = 0xFFFFFF,
        val blend: Blend = Blend.MAX,
        /** Scale the glow by the animation's brightness. */
        val followBrightness: Boolean = true,
        // The find ramp (see GlowBoost).
        val firstDelaySec: Double = 1.0,
        val lostDelaySec: Double = 3.0,
        val lostMax: Double = 0.5,
        val firstRiseRate: Double = 0.4,
        val lostRiseRate: Double = 0.15,
        val fallRate: Double = 1.0
    )

    @Volatile var policy: Policy = policy
        set(value) {
            synchronized(this) {
                field = value
                boost = boostFor(value)
            }
        }

    private var boost = boostFor(policy)
    private var session = -1
    private var floorW = 0.0
    private var floorNs = Long.MIN_VALUE

    private fun boostFor(p: Policy) =
        GlowBoost(p.firstDelaySec, p.lostDelaySec, p.lostMax, p.firstRiseRate, p.lostRiseRate, p.fallRate)

    /** Forgets the ramp and the floor's easing. */
    @Synchronized
    fun reset() {
        boost.reset()
        session = -1
        floorW = 0.0
        floorNs = Long.MIN_VALUE
    }

    /** The find ramp at [nowNs], 0..1 (0 while no tracker runs). */
    @Synchronized
    fun level(nowNs: Long = System.nanoTime(), signal: TrackingSignal = PhoneTracking.signal()): Double {
        if (!signal.running) {
            if (session != -1) reset()
            return 0.0
        }
        if (signal.session != session) {
            reset()
            session = signal.session
        }
        val fixed = signal.lastFixNs != Long.MIN_VALUE && nowNs - signal.lastFixNs < FIXED_NS
        val l = boost.update(nowNs, fixed)
        if (signal === PhoneTracking.signal()) PhoneTracking.reportFind(l, nowNs)
        return l
    }

    /**
     * Adds the glow to [out] (the animation's frame, rendered at [brightness]). [weight] (0..1 per
     * LED index; null: 1) lets the animation keep the glow off parts of its picture, and [tint]
     * (0xRRGGBB per LED index; null: the policy's colours) colours it LED by LED. Returns the find
     * ramp's level. Does nothing while no tracker runs.
     */
    fun apply(
        cloud: LedCloud,
        out: RgbBuffer,
        brightness: Double,
        nowNs: Long = System.nanoTime(),
        signal: TrackingSignal = PhoneTracking.signal(),
        weight: ((Int) -> Double)? = null,
        tint: ((Int) -> Int)? = null
    ): Double {
        if (!signal.running) {
            level(nowNs, signal)
            return 0.0
        }
        val p = policy
        val find = level(nowNs, signal)
        val n = minOf(cloud.leds.size, out.ledCount)
        val bri = brightness.coerceIn(0.0, 1.0)
        val fw = floorWeight(cloud, out, n, bri, nowNs, signal, p)
        if (fw <= 0.0 && (find <= 0.0 || p.findLevel <= 0.0)) return find
        val gain = if (p.followBrightness) bri else 1.0
        val t = if (p.findLevel > 0) find else 0.0
        fun glowOf(floorRgb: Int, findRgb: Int, into: DoubleArray) {
            for (c in 0 until 3) into[c] = towards(channel(floorRgb, c) * p.floor * fw, channel(findRgb, c) * p.findLevel, t) * gain
        }
        val glow = DoubleArray(3)
        glowOf(p.floorColor, p.findColor, glow)
        if (tint == null && glow[0] < 0.05 && glow[1] < 0.05 && glow[2] < 0.05) return find
        val b = out.bytes
        for (i in 0 until n) {
            if (cloud.leds[i].status == LedStatus.UNSEEN) continue
            if (p.share < 1.0 && scatter(i) >= p.share) continue
            val w = weight?.invoke(i)?.coerceIn(0.0, 1.0) ?: 1.0
            if (w <= 0.0) continue
            if (tint != null) tint(i).let { glowOf(it, it, glow) }
            val th = dither(i)
            for (c in 0 until 3) {
                val g = glow[c] * w
                val cur = b[3 * i + c].toInt() and 0xFF
                val v =
                    when (p.blend) {
                        Blend.MAX -> maxOf(cur, (g + th).toInt())
                        Blend.ADD -> cur + (g + th).toInt()
                    }
                b[3 * i + c] = v.coerceIn(0, 255).toByte()
            }
        }
        return find
    }

    /** How much of the floor is on (0..1), eased: on while the picture lights too few LEDs. */
    @Synchronized
    private fun floorWeight(
        cloud: LedCloud,
        out: RgbBuffer,
        n: Int,
        bri: Double,
        nowNs: Long,
        signal: TrackingSignal,
        p: Policy
    ): Double {
        if (p.floor <= 0.0) return 0.0
        val tracking = signal.lastFixNs != Long.MIN_VALUE && nowNs - signal.lastFixNs < (PhoneTracking.TRACKING_SEC * 1e9).toLong()
        val goal =
            when {
                !p.floorWhileTracking && tracking -> 0.0
                p.minLit <= 0 -> 1.0
                else -> {
                    // Compared before brightness, so the tree's frame and the 3D view's (rendered
                    // at full brightness) agree.
                    val th = p.litLevel * bri
                    var lit = 0
                    val b = out.bytes
                    for (i in 0 until n) {
                        if (cloud.leds[i].status == LedStatus.UNSEEN) continue
                        val m = maxOf(b[3 * i].toInt() and 0xFF, b[3 * i + 1].toInt() and 0xFF, b[3 * i + 2].toInt() and 0xFF)
                        if (m >= th) lit++
                    }
                    ((p.minLit - lit) / (0.5 * p.minLit)).coerceIn(0.0, 1.0)
                }
            }
        val dt = if (floorNs == Long.MIN_VALUE) Double.POSITIVE_INFINITY else ((nowNs - floorNs) / 1e9).coerceAtLeast(0.0)
        floorNs = nowNs
        val a = if (p.floorEaseSec <= 0) 1.0 else 1 - exp(-dt / p.floorEaseSec)
        floorW += (goal - floorW) * a
        return floorW
    }

    companion object {
        /** A fix this recent means the camera has the tree (fixes come every frame while tracking). */
        private const val FIXED_NS = 250_000_000L
        private const val GAMMA = 2.2

        /** Channel [c] (0 red, 1 green, 2 blue) of [rgb], scaled so the brightest channel is 1. */
        fun channel(rgb: Int, c: Int): Double {
            val r = (rgb shr 16) and 0xFF
            val g = (rgb shr 8) and 0xFF
            val b = rgb and 0xFF
            val m = maxOf(r, g, b).coerceAtLeast(1)
            return (
                when (c) {
                    0 -> r
                    1 -> g
                    else -> b
                }
                ).toDouble() / m
        }

        /**
         * [base] raised [t] (0..1) of the way to [target], evenly as the eye sees it: LEDs are
         * linear, so a straight blend makes a dim channel's first steps look like a jump.
         */
        fun towards(base: Double, target: Double, t: Double): Double {
            if (t <= 0.0 || target <= base) return base
            val a = base.pow(1 / GAMMA)
            val b = target.pow(1 / GAMMA)
            return (a + (b - a) * t.coerceAtMost(1.0)).pow(GAMMA)
        }

        /** LED [i]'s rounding threshold in [0, 1), so a rising glow steps up LED by LED. */
        fun dither(i: Int): Double {
            val x = i * 0.6180339887498949
            return x - floor(x)
        }

        /** LED [i]'s place in an even scatter over the strand, [0, 1): the first [Policy.share] are chosen. */
        fun scatter(i: Int): Double {
            val x = i * 0.7548776662466927 + 0.5
            return x - floor(x)
        }
    }
}
