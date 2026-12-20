package com.reneclaus.x3dled.core.anim

import com.reneclaus.x3dled.core.model.LedCloud
import com.reneclaus.x3dled.core.model.LedStatus
import kotlin.math.acos
import kotlin.math.asin
import kotlin.math.floor
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random

/**
 * What the beam games ([TargetPracticeAnimation], [HideAndSeekAnimation]) share: the phone's
 * beam as a cone of light, where it meets the tree, targets placed among the LEDs, and the
 * preview's own beam for when no phone tracker runs.
 */
internal object BeamGame {
    /**
     * The glow on the whole tree per channel (0..255, before brightness): the glow parameters'
     * color and level, raised [find] (0..1) towards a neutral find level while the tracker looks
     * for the tree.
     */
    fun glow(params: AnimationParams, find: Double): DoubleArray {
        val g = TrackingParams.glowRgb(params)
        return DoubleArray(3) { FlashlightAnimation.towardsFind(g[it], find.coerceIn(0.0, 1.0)) }
    }

    /** The beam's color at its level (0..255 a channel, before brightness). */
    fun beamRgb(params: AnimationParams): DoubleArray {
        val c = params.color("beamColor")
        val l = params.beamBrightness.toDouble().coerceIn(0.0, 1.0)
        return doubleArrayOf(c.r * l, c.g * l, c.b * l)
    }

    /**
     * The phone's beam: a cone [half] radians wide on each side of its axis, or (with [cylinder]) a
     * straight beam of [radius] meters. Its edge is soft over [SOFT] of that width on each side.
     */
    class Beam(val cylinder: Boolean, val half: Double, val radius: Double) {
        private val width = if (cylinder) radius else half
        private val soft = width * SOFT

        /** How much of the beam from [a] falls on the point ([x], [y], [z]): 1 inside, 0 outside, smooth across the edge. */
        fun weight(x: Double, y: Double, z: Double, a: FlashlightAim): Double {
            val vx = x - a.ox
            val vy = y - a.oy
            val vz = z - a.oz
            val off =
                if (cylinder) {
                    val s = vx * a.dx + vy * a.dy + vz * a.dz
                    if (s <= 0) return 0.0
                    sqrt((vx * vx + vy * vy + vz * vz - s * s).coerceAtLeast(0.0))
                } else {
                    val dist = sqrt(vx * vx + vy * vy + vz * vz).coerceAtLeast(1e-6)
                    acos(((vx * a.dx + vy * a.dy + vz * a.dz) / dist).coerceIn(-1.0, 1.0))
                }
            return when {
                off <= width - soft -> 1.0
                off >= width + soft -> 0.0
                else -> smooth((width + soft - off) / (2 * soft))
            }
        }

        /**
         * How far the nearest part of a sphere at [c] of radius [r] is from the beam's axis, as a
         * share of the beam's half-width: 0 when the axis passes through it, 1 at the beam's edge.
         */
        fun offShare(a: FlashlightAim, c: DoubleArray, r: Double): Double =
            if (cylinder) {
                val s = (c[0] - a.ox) * a.dx + (c[1] - a.oy) * a.dy + (c[2] - a.oz) * a.dz
                if (s <= -r) Double.MAX_VALUE else (axisDistance(a, c) - r).coerceAtLeast(0.0) / width
            } else {
                offAxis(a, c, r) / width
            }
    }

    /** The beam [params] describe, on the tree [b] (a cylinder's diameter is a share of its height). */
    fun beam(params: AnimationParams, b: TreeBounds): Beam =
        Beam(
            params.beamCylinder,
            Math.toRadians(params.beamAngleDeg.toDouble().coerceIn(0.5, 120.0) / 2),
            params.beamDiameter.toDouble().coerceIn(0.005, 2.0) * b.zMax / 2
        )

    /** The width of a beam's soft edge on each side, as a share of its half-width. */
    private const val SOFT = 0.35

    /**
     * The angle (radians) between the beam's axis and the nearest part of a sphere at [c] of
     * radius [r]: 0 when the axis passes through it.
     */
    fun offAxis(a: FlashlightAim, c: DoubleArray, r: Double): Double {
        val vx = c[0] - a.ox
        val vy = c[1] - a.oy
        val vz = c[2] - a.oz
        val dist = sqrt(vx * vx + vy * vy + vz * vz)
        if (dist <= r) return 0.0
        val angle = acos(((vx * a.dx + vy * a.dy + vz * a.dz) / dist).coerceIn(-1.0, 1.0))
        return (angle - asin(r / dist)).coerceAtLeast(0.0)
    }

    /** How far [c] is from the beam's axis (m); from the phone if it is behind the phone. */
    fun axisDistance(a: FlashlightAim, c: DoubleArray): Double {
        val vx = c[0] - a.ox
        val vy = c[1] - a.oy
        val vz = c[2] - a.oz
        val s = vx * a.dx + vy * a.dy + vz * a.dz
        val v2 = vx * vx + vy * vy + vz * vz
        return if (s <= 0) sqrt(v2) else sqrt((v2 - s * s).coerceAtLeast(0.0))
    }

    /**
     * Where the beam's axis meets the tree: the nearest LED within [REACH] of the axis, taken
     * onto the axis; if the axis misses every LED, the LED closest to it (the tree's edge nearest
     * the beam).
     */
    fun hitPoint(cloud: LedCloud, a: FlashlightAim, b: TreeBounds): DoubleArray {
        var best = Double.MAX_VALUE
        var closest: DoubleArray? = null
        var closestPerp = Double.MAX_VALUE
        for (led in cloud.leds) {
            if (led.status == LedStatus.UNSEEN) continue
            val vx = led.x - a.ox
            val vy = led.y - a.oy
            val vz = led.z - a.oz
            val s = vx * a.dx + vy * a.dy + vz * a.dz
            if (s <= 0.05) continue
            val perp2 = vx * vx + vy * vy + vz * vz - s * s
            if (perp2 <= REACH * REACH && s < best) best = s
            if (perp2 < closestPerp) {
                closestPerp = perp2
                closest = doubleArrayOf(led.x, led.y, led.z)
            }
        }
        if (best != Double.MAX_VALUE) return doubleArrayOf(a.ox + a.dx * best, a.oy + a.dy * best, a.oz + a.dz * best)
        return closest ?: doubleArrayOf(0.0, 0.0, b.zMax / 2)
    }

    private const val REACH = 0.1

    /**
     * A place for a target of [radius]: an LED's position with several LEDs around it (so it
     * shows), off the very bottom of the tree, and away from [avoid] (the last target) if it can.
     */
    fun place(cloud: LedCloud, b: TreeBounds, rnd: Random, radius: Double, avoid: DoubleArray?): DoubleArray {
        val leds = cloud.leds.filter { it.status != LedStatus.UNSEEN && it.z > 0.1 * b.zMax && it.z < 0.92 * b.zMax }
            .ifEmpty { cloud.leds.filter { it.status != LedStatus.UNSEEN } }
        if (leds.isEmpty()) return doubleArrayOf(0.0, 0.0, b.zMax / 2)
        var best: DoubleArray? = null
        var bestScore = -1.0
        repeat(CANDIDATES) {
            val c = leds[rnd.nextInt(leds.size)]
            var near = 0
            for (o in leds) {
                val dx = o.x - c.x
                val dy = o.y - c.y
                val dz = o.z - c.z
                if (dx * dx + dy * dy + dz * dz <= radius * radius) near++
            }
            val far = avoid == null || dist(doubleArrayOf(c.x, c.y, c.z), avoid) > 0.45
            val score = minOf(near, 4) + (if (far) 10.0 else 0.0) + rnd.nextDouble()
            if (score > bestScore) {
                bestScore = score
                best = doubleArrayOf(c.x, c.y, c.z)
            }
        }
        return best!!
    }

    private const val CANDIDATES = 16

    /** How much of a glowing sphere of radius [r] an LED [d] from its center shows: full in the core, soft at the rim. */
    fun sphereWeight(d: Double, r: Double): Double {
        val inner = 0.45 * r
        val outer = 1.2 * r
        return when {
            d <= inner -> 1.0
            d >= outer -> 0.0
            else -> smooth((outer - d) / (outer - inner))
        }
    }

    /** The preview's phone: in front of the tree, at a bit over half its height (as the flashlight's preview). */
    fun demoEye(b: TreeBounds): DoubleArray = doubleArrayOf(0.0, -2.2, b.zMax * 0.55)

    /** A point on the tree that wanders about, for the preview's beam. */
    fun wander(b: TreeBounds, t: Double): DoubleArray =
        doubleArrayOf(b.rMax * 0.7 * sin(0.7 * t), 0.0, b.zMax * (0.5 + 0.35 * sin(0.45 * t + 1.0)))

    /** The preview's beam pointed at [p]. */
    fun aimAt(b: TreeBounds, p: DoubleArray): FlashlightAim {
        val e = demoEye(b)
        val dx = p[0] - e[0]
        val dy = p[1] - e[1]
        val dz = p[2] - e[2]
        val l = sqrt(dx * dx + dy * dy + dz * dz).coerceAtLeast(1e-9)
        return FlashlightAim(e[0], e[1], e[2], dx / l, dy / l, dz / l)
    }

    /**
     * The preview's beam point, following a goal that may jump (a new target, the beam letting go
     * of a burst one) on a critically damped spring, so the beam always sweeps smoothly.
     */
    class DemoBeam {
        private val p = DoubleArray(3)
        private val v = DoubleArray(3)

        /** Puts the beam point at [at], at rest. */
        fun reset(at: DoubleArray) {
            at.copyInto(p)
            v.fill(0.0)
        }

        /** Moves the beam point [dt] seconds towards [goal]. */
        fun follow(goal: DoubleArray, dt: Double) {
            for (k in 0 until 3) {
                v[k] += (DEMO_OMEGA * DEMO_OMEGA * (goal[k] - p[k]) - 2 * DEMO_OMEGA * v[k]) * dt
                p[k] += v[k] * dt
            }
        }

        /** Where the beam points now. */
        fun point(): DoubleArray = p.copyOf()

        /** The preview's beam through the point. */
        fun aim(b: TreeBounds): FlashlightAim = aimAt(b, p)
    }

    /** How quickly the preview's beam follows its goal (rad/s; settles in about 1 s). */
    private const val DEMO_OMEGA = 5.0

    fun lerp(a: DoubleArray, b: DoubleArray, s: Double): DoubleArray = DoubleArray(3) { a[it] + (b[it] - a[it]) * s }

    fun dist(a: DoubleArray, b: DoubleArray): Double {
        val dx = a[0] - b[0]
        val dy = a[1] - b[1]
        val dz = a[2] - b[2]
        return sqrt(dx * dx + dy * dy + dz * dz)
    }

    fun smooth(t0: Double): Double {
        val t = t0.coerceIn(0.0, 1.0)
        return t * t * (3 - 2 * t)
    }

    /** A steady pseudo-random number in [0, 1) for ([a], [b]): flicker and sparkle without state. */
    fun hash(a: Long, b: Long): Double {
        var x = a * -0x61c8864680b583ebL + b * 0x5851f42d4c957f2dL
        x = (x xor (x ushr 31)) * -0x40a7b892e31b1a47L
        x = x xor (x ushr 29)
        return (x ushr 11).toDouble() / (1L shl 53).toDouble()
    }

    /** LED [i]'s rounding threshold in [0, 1), so a dim glow steps up LED by LED. */
    fun dither(i: Int): Double {
        val x = i * 0.6180339887498949
        return x - floor(x)
    }

    /** Writes ([r], [g], [b]) (0..255, before brightness) for LED [i] at [bri], dithered. */
    fun put(out: com.reneclaus.x3dled.core.model.RgbBuffer, i: Int, r: Double, g: Double, b: Double, bri: Double) {
        val th = dither(i)
        out.setLed(
            i,
            (r * bri + th).toInt().coerceIn(0, 255),
            (g * bri + th).toInt().coerceIn(0, 255),
            (b * bri + th).toInt().coerceIn(0, 255)
        )
    }

    /**
     * Steps a game's clock from [last] to [now] in steps of at most [STEP] (so a game is the same
     * however often it is drawn), calling [step] with each step's time and length. Returns the new
     * clock: NaN or a clock that ran backwards restarts at [now] (reported by [restart]); a long
     * gap is skipped to its last [MAX_CATCH_UP] seconds.
     */
    inline fun advance(last: Double, now: Double, restart: (Double) -> Unit, step: (Double, Double) -> Unit): Double {
        if (last.isNaN() || now < last - 1e-6) {
            restart(now)
            return now
        }
        var t = maxOf(last, now - MAX_CATCH_UP)
        while (t < now - 1e-9) {
            val dt = minOf(STEP, now - t)
            t += dt
            step(t, dt)
        }
        return maxOf(last, now)
    }

    const val STEP = 1.0 / 30
    const val MAX_CATCH_UP = 60.0
}
