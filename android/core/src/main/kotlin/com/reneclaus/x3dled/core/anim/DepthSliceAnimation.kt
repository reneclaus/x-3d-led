package com.reneclaus.x3dled.core.anim

import com.reneclaus.x3dled.core.model.LedCloud
import com.reneclaus.x3dled.core.model.LedStatus
import com.reneclaus.x3dled.core.model.RgbBuffer
import com.reneclaus.x3dled.core.phonetrack.PhonePose
import com.reneclaus.x3dled.core.phonetrack.PhoneTracking
import com.reneclaus.x3dled.core.phonetrack.TrackingVisibility
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * A vertical slice of light through the tree, square to where the phone points. Holding the
 * button on the Play page pushes the slice through the tree away from the phone, starting at the
 * front of the tree each time (its nearest LEDs light at once); letting go leaves it where it is.
 * Until the first press the tree shows only the glow; a press sends the slice off square to the
 * phone's view at that moment (its pose from the phone tracker, [PhoneTracking]), and from then on
 * it is fixed in the tree, however the phone moves, until the next press.
 *
 * With no tracker running (the 3D view alone) the slice is seen from in front of the tree, and
 * until it is touched it sweeps through by itself, so the effect still previews.
 */
object DepthSliceAnimation : LedAnimation, TouchAnimation {
    override val id: String = "depth_slice"
    override val displayName: String = "Depth Slice"
    override val description: String =
        "A slice of light, square to your view, moves through the tree away from you. " +
            "Hold the button to push it deeper; let go to leave it there. Once sent, it stays put " +
            "in the tree as you walk round it."

    override val usesPhonePose: Boolean = true

    override val buttonLabel: String = "Hold to push"

    // Tuned on the real tree (2026-12-16).
    override val defaults: AnimationParams = AnimationParams(sliceThickness = 0.075f)

    private const val SLICE = "Slice"

    override val parameters: List<ParamSpec> =
        listOf(
            TrackingParams.brightness("Scales everything on the tree: the slice and the glow."),
            ParamSpec(
                "sliceThickness",
                "Thickness",
                "How thick the slice of light is, front to back.",
                min = 0.03f,
                max = 0.6f,
                display = ParamDisplay.CENTIMETERS,
                section = SLICE
            ),
            ParamSpec(
                "sliceSpeed",
                "Slide Speed",
                "How fast the slice moves away from you while you hold the button.",
                min = 0.05f,
                max = 1.5f,
                display = ParamDisplay.CM_PER_SECOND,
                section = SLICE
            ),
            ParamSpec(
                "palette",
                "Slice Palette",
                "The slice's colors: they change with height up the tree and with depth through it.",
                kind = ParamKind.PALETTE,
                section = SLICE
            ),
            TrackingParams.glowBrightness(
                "A dim light on the rest of the tree, outside the slice. It also helps the camera keep track of the tree."
            ),
            TrackingParams.glowColor("The color of the dim light outside the slice.")
        )

    /**
     * The tracker needs lit LEDs in view; a thin slice, or one that has left the tree, lights too
     * few. Then over half the LEDs outside the slice glow faintly in the glow's color, and brighter
     * while the camera cannot find the tree. The slice itself is never touched.
     */
    val visibility =
        TrackingVisibility(
            TrackingVisibility.Policy(
                floor = 40.0,
                minLit = 80,
                litLevel = 40,
                share = 0.6,
                findLevel = 90.0,
                blend = TrackingVisibility.Blend.MAX,
                firstDelaySec = 1.0,
                lostDelaySec = 2.0,
                lostMax = 0.6
            )
        )

    private enum class Mode { IDLE, PUSHING, PARKED }

    private val lock = Any()
    @Volatile private var held = false
    private var presses = 0
    private var seenPresses = 0
    private var mode = Mode.IDLE
    private var pushStartSec = 0.0
    private var parkedAt = 0.0

    /** The slice's normal since the last touch sent it (fixed in the tree). */
    private var sentNx = 0.0
    private var sentNy = 1.0

    /** Seconds between the demo's sweeps (no tracker, not pressed). */
    private const val DEMO_PAUSE_SEC = 0.8

    /** Whether the button is held down; for tests. */
    fun held(): Boolean = held

    override fun onPress(down: Boolean) {
        synchronized(lock) {
            if (down && !held) presses++
            held = down
        }
    }

    override fun reset() {
        synchronized(lock) {
            mode = Mode.IDLE
            seenPresses = presses
        }
        visibility.reset()
    }

    override fun render(cloud: LedCloud, timeSec: Double, params: AnimationParams, outBuffer: RgbBuffer) {
        val n = min(cloud.leds.size, outBuffer.ledCount)
        if (n == 0) return
        val (nx, ny) =
            synchronized(lock) {
                if (presses != seenPresses) {
                    // A new touch sends the slice off square to the phone's view now.
                    seenPresses = presses
                    mode = Mode.PUSHING
                    pushStartSec = timeSec
                    sliceNormal(PhoneTracking.pose).let { (x, y) ->
                        sentNx = x
                        sentNy = y
                    }
                }
                if (mode == Mode.IDLE) sliceNormal(null) else sentNx to sentNy
            }
        var lo = Double.MAX_VALUE
        var hi = -Double.MAX_VALUE
        for (i in 0 until n) {
            val led = cloud.leds[i]
            if (led.status == LedStatus.UNSEEN) continue
            val p = nx * led.x + ny * led.y
            lo = min(lo, p)
            hi = max(hi, p)
        }
        if (lo > hi) {
            for (i in 0 until n) outBuffer.setLed(i, 0, 0, 0)
            return
        }
        val (half, soft) = profileOf(params)
        // A press lights the front of the tree at once: the slice starts centered on its nearest LEDs.
        val front = lo
        val back = hi + half + soft
        val speed = params.sliceSpeed.toDouble().coerceIn(0.02, 3.0)
        val s = synchronized(lock) { position(timeSec, front, back, speed, PhoneTracking.running) }
        val inSlice = FloatArray(n)
        draw(cloud, params, nx, ny, s, outBuffer, inSlice)
        val tint = TrackingParams.glowTint(params)
        visibility.apply(
            cloud,
            outBuffer,
            params.brightness.toDouble(),
            weight = { i -> 1.0 - inSlice[i] },
            tint = { tint }
        )
    }

    /**
     * Where the slice is now, along the slice's normal from the trunk (m); minus infinity for no
     * slice. Holds [lock].
     */
    private fun position(timeSec: Double, front: Double, back: Double, speed: Double, tracking: Boolean): Double {
        return when (mode) {
            Mode.PUSHING -> {
                val s = min(front + speed * (timeSec - pushStartSec).coerceAtLeast(0.0), back)
                if (!held) {
                    mode = Mode.PARKED
                    parkedAt = s
                }
                s
            }
            Mode.PARKED -> parkedAt
            Mode.IDLE ->
                if (tracking) {
                    // Nothing pressed yet: no slice, only the glow.
                    Double.NEGATIVE_INFINITY
                } else {
                    // The preview: sweep through and start again, as a long press would.
                    val travel = (back - front) / speed
                    val ph = timeSec.mod(travel + DEMO_PAUSE_SEC)
                    front + speed * min(ph, travel)
                }
        }
    }

    /** Half the slice's thickness, and the width of its soft edge (m). */
    private fun profileOf(params: AnimationParams): Pair<Double, Double> {
        val thick = params.sliceThickness.toDouble().coerceIn(0.02, 1.0)
        return thick / 2 to (thick * 0.25).coerceIn(0.01, 0.05)
    }

    /**
     * The slice's normal in the horizontal plane (unit, pointing away from the viewer): the
     * phone's view direction, turned towards the trunk as the phone tips to point up or down
     * (where its heading means little); seen from in front of the tree without a pose.
     */
    fun sliceNormal(pose: PhonePose?): Pair<Double, Double> {
        if (pose == null) return 0.0 to 1.0
        val d = pose.viewDir
        val h = hypot(d[0], d[1])
        val e = pose.eye
        val te = hypot(e[0], e[1])
        val tx = if (te > 0.05) -e[0] / te else d[0] / h.coerceAtLeast(1e-9)
        val ty = if (te > 0.05) -e[1] / te else d[1] / h.coerceAtLeast(1e-9)
        val w = ((h - 0.2) / 0.3).coerceIn(0.0, 1.0).let { it * it * (3 - 2 * it) }
        val x = w * d[0] / h.coerceAtLeast(1e-9) + (1 - w) * tx
        val y = w * d[1] / h.coerceAtLeast(1e-9) + (1 - w) * ty
        val l = hypot(x, y)
        return if (l < 1e-6) tx to ty else x / l to y / l
    }

    /**
     * Draws the slice at [s] along ([nx], [ny]) into [out]: the slice in the palette's colors
     * (by height, and by depth through the tree), the rest the glow. [inSlice] gets each LED's
     * share of the slice (0..1).
     */
    fun draw(
        cloud: LedCloud,
        params: AnimationParams,
        nx: Double,
        ny: Double,
        s: Double,
        out: RgbBuffer,
        inSlice: FloatArray = FloatArray(out.ledCount)
    ) {
        val n = min(cloud.leds.size, out.ledCount)
        val palette = ColorPalette.byId(params.paletteId)
        val (half, soft) = profileOf(params)
        val inner = max(half - soft, 0.0)
        val outer = half + soft
        val glow = TrackingParams.glowRgb(params)
        val bri = params.brightness.toDouble().coerceIn(0.0, 1.0)
        var lo = Double.MAX_VALUE
        var hi = -Double.MAX_VALUE
        for (i in 0 until n) {
            val led = cloud.leds[i]
            if (led.status == LedStatus.UNSEEN) continue
            val p = nx * led.x + ny * led.y
            lo = min(lo, p)
            hi = max(hi, p)
        }
        val span = (hi - lo).coerceAtLeast(1e-6)
        for (i in 0 until n) {
            val led = cloud.leds[i]
            if (led.status == LedStatus.UNSEEN) {
                out.setLed(i, 0, 0, 0)
                inSlice[i] = 0f
                continue
            }
            val p = nx * led.x + ny * led.y
            val d = kotlin.math.abs(p - s)
            val k =
                when {
                    d <= inner -> 1.0
                    d >= outer -> 0.0
                    else -> {
                        val t = (outer - d) / (outer - inner)
                        t * t * (3 - 2 * t)
                    }
                }
            val c = palette.sample(0.65 * led.zNorm + 0.35 * (p - lo) / span)
            inSlice[i] = k.toFloat()
            BeamGame.put(out, i, c.r * k + glow[0] * (1 - k), c.g * k + glow[1] * (1 - k), c.b * k + glow[2] * (1 - k), bri)
        }
    }
}
