package com.x3dled.core.anim

import com.x3dled.core.gif.DancingSanta
import com.x3dled.core.gif.GifFrames
import com.x3dled.core.model.LedCloud
import com.x3dled.core.model.LedStatus
import com.x3dled.core.model.RgbBuffer
import com.x3dled.core.phonetrack.LockState
import com.x3dled.core.phonetrack.PhoneTracking
import com.x3dled.core.phonetrack.TrackingVisibility
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.min

/**
 * A picture (a GIF) projected through the tree: every LED shows the pixel of the picture that lies
 * along the line from the viewer's eye through that LED, so from the couch the tree looks like a
 * screen. The eye follows the phone while the phone tracker has it ([PhoneTracking]; hold the
 * phone up to the tree from where you watch) and stays at the last place it was seen when the
 * phone is put down. Lock is still there: [beginLock] starts the sweep the lock tracker reads to
 * find the phone and [endLock] hands the answer back, which also gives the tracker its start.
 */
object ProjectionAnimation : LedAnimation {
    override val id: String = "gif_projection"
    override val displayName: String = "Projected GIF"
    override val description: String =
        "The tree plays a GIF that looks right from where you stand, as if the tree were a screen."

    override val usesPhonePose: Boolean = true

    // Tuned on the real tree (2026-12-16).
    override val defaults: AnimationParams = AnimationParams(scale = 0.66f)

    /**
     * Keeps the tracker going through dark frames: when the picture lights fewer than 60 LEDs, a
     * third of the LEDs (scattered) keep a faint neutral glow where the picture is darker, and
     * glow a little brighter while the camera cannot find the tree. Bright frames are untouched.
     */
    val visibility =
        TrackingVisibility(
            TrackingVisibility.Policy(
                floor = 22.0,
                minLit = 60,
                litLevel = 40,
                share = 0.35,
                findLevel = 70.0,
                blend = TrackingVisibility.Blend.MAX,
                firstDelaySec = 1.5,
                lostDelaySec = 3.0,
                lostMax = 0.4
            )
        )

    private const val PICTURE = "Picture"

    override val parameters: List<ParamSpec> =
        listOf(
            TrackingParams.brightness("Scales everything on the tree: the picture and the glow."),
            ParamSpec(
                "gif",
                "Picture",
                "The GIF the tree shows. Tap + to add one from the phone.",
                kind = ParamKind.GIF,
                section = PICTURE
            ),
            ParamSpec.SPEED.copy(description = "How fast the GIF plays: 1x is its own frame rate.", section = PICTURE),
            ParamSpec.SCALE.copy(
                label = "Size",
                description = "How big the picture is: at 1x it is as tall as the tree looks from where you stand.",
                section = PICTURE
            ),
            TrackingParams.glowBrightness(
                "A dim light under the picture, where it is dark, so the tree never goes black. " +
                    "It also helps the camera keep track of the tree."
            ),
            TrackingParams.glowColor("The color of the dim light where the picture is dark.")
        )

    /** The picture; null shows the built-in dancing Santa. */
    @Volatile var gif: GifFrames? = null

    /**
     * Where the viewer sits in the tree frame: the phone while the tracker has it, else where it
     * was last seen or locked; null for a default view.
     */
    @Volatile var eye: DoubleArray? = null

    /** Seconds since [beginLock] while a lock is running, else null. */
    fun lockElapsedSec(nowNs: Long = System.nanoTime()): Double? = LockState.elapsedSec(nowNs)

    val isLocking: Boolean
        get() = LockState.isLocking

    /** Starts the lock sweep; returns the clock reading ([System.nanoTime]) it began at. */
    fun beginLock(nowNs: Long = System.nanoTime()): Long = LockState.begin(nowNs)

    /** Ends the sweep; [newEye] is the solved viewpoint, or null to keep the previous one. */
    fun endLock(newEye: DoubleArray?) {
        if (newEye != null) eye = newEye
        LockState.end()
    }

    override fun reset() = visibility.reset()

    override fun render(
        cloud: LedCloud,
        timeSec: Double,
        params: AnimationParams,
        outBuffer: RgbBuffer
    ) {
        if (LockState.renderSweep(cloud, outBuffer)) return
        PhoneTracking.pose?.let { eye = it.eye }
        renderFor(eye, cloud, timeSec, params, outBuffer)
        val tint = TrackingParams.glowTint(params)
        visibility.apply(cloud, outBuffer, params.brightness.toDouble(), tint = { tint })
    }

    /** The phone's 3D view shows the picture facing its own camera, not the locked viewer. */
    override fun renderPreview(
        cloud: LedCloud,
        timeSec: Double,
        params: AnimationParams,
        outBuffer: RgbBuffer,
        viewer: DoubleArray
    ) = renderFor(viewer, cloud, timeSec, params, outBuffer)

    internal fun renderFor(
        viewer: DoubleArray?,
        cloud: LedCloud,
        timeSec: Double,
        params: AnimationParams,
        outBuffer: RgbBuffer
    ) {
        val n = min(cloud.leds.size, outBuffer.ledCount)
        if (n == 0) return
        val bri = params.brightness.toDouble().coerceIn(0.0, 1.0)

        if (LockState.renderSweep(cloud, outBuffer)) return

        val glow = TrackingParams.glowRgb(params)
        val picture = gif ?: DancingSanta.frames
        val frame = picture.frameAt(timeSec * params.speed)
        val bounds = TreeBounds.of(cloud)
        val e = viewer ?: doubleArrayOf(0.0, -2.5, bounds.zMax * 0.6)

        // The viewer looks horizontally at the trunk: the picture plane stays upright.
        var fx = -e[0]
        var fy = -e[1]
        val fl = hypot(fx, fy).coerceAtLeast(1e-6)
        fx /= fl
        fy /= fl
        val rx = fy
        val ry = -fx

        val u = DoubleArray(n)
        val v = DoubleArray(n)
        val ok = BooleanArray(n)
        var u0 = Double.MAX_VALUE
        var u1 = -Double.MAX_VALUE
        var v0 = Double.MAX_VALUE
        var v1 = -Double.MAX_VALUE
        for (i in 0 until n) {
            val led = cloud.leds[i]
            if (led.status == LedStatus.UNSEEN) continue
            val dx = led.x - e[0]
            val dy = led.y - e[1]
            val dz = led.z - e[2]
            val depth = dx * fx + dy * fy
            if (depth < 0.1) continue
            u[i] = (dx * rx + dy * ry) / depth
            v[i] = dz / depth
            ok[i] = true
            u0 = min(u0, u[i]); u1 = kotlin.math.max(u1, u[i])
            v0 = min(v0, v[i]); v1 = kotlin.math.max(v1, v[i])
        }
        // An LED out of the picture (behind the viewer) shows the glow alone.
        fun glowOnly(i: Int) =
            if (cloud.leds[i].status == LedStatus.UNSEEN) outBuffer.setLed(i, 0, 0, 0) else BeamGame.put(outBuffer, i, glow[0], glow[1], glow[2], bri)
        if (u0 > u1) {
            for (i in 0 until n) glowOnly(i)
            return
        }
        // The picture's height spans the tree's projected height, times the scale control.
        val picH = (v1 - v0) * params.scale.toDouble().coerceIn(0.3, 3.0)
        val picW = picH * picture.width / picture.height
        val uc = (u0 + u1) / 2
        val vc = (v0 + v1) / 2

        for (i in 0 until n) {
            if (!ok[i]) {
                glowOnly(i)
                continue
            }
            val gx = ((u[i] - uc) / picW + 0.5) * picture.width - 0.5
            val gy = (0.5 - (v[i] - vc) / picH) * picture.height - 0.5
            val c = sample(frame, picture.width, picture.height, gx, gy)
            // The glow shows where the picture is darker.
            BeamGame.put(
                outBuffer,
                i,
                maxOf(((c shr 16) and 0xFF).toDouble(), glow[0]),
                maxOf(((c shr 8) and 0xFF).toDouble(), glow[1]),
                maxOf((c and 0xFF).toDouble(), glow[2]),
                bri
            )
        }
    }

    /** Bilinear sample over black; transparent pixels count as black. Returns 0xRRGGBB. */
    private fun sample(px: IntArray, w: Int, h: Int, gx: Double, gy: Double): Int {
        // Outside the picture is black; inside, the edge pixels extend to its border.
        if (gx < -0.5 || gy < -0.5 || gx > w - 0.5 || gy > h - 0.5) return 0
        val x = gx.coerceIn(0.0, w - 1.0)
        val y = gy.coerceIn(0.0, h - 1.0)
        val x0 = floor(x).toInt()
        val y0 = floor(y).toInt()
        val fx = x - x0
        val fy = y - y0
        var r = 0.0
        var g = 0.0
        var b = 0.0
        for (k in 0 until 4) {
            val xi = min(x0 + (k and 1), w - 1)
            val yi = min(y0 + (k shr 1), h - 1)
            val wgt = (if (k and 1 == 1) fx else 1 - fx) * (if (k shr 1 == 1) fy else 1 - fy)
            val p = px[yi * w + xi]
            val a = (p ushr 24) / 255.0
            r += wgt * a * ((p shr 16) and 0xFF)
            g += wgt * a * ((p shr 8) and 0xFF)
            b += wgt * a * (p and 0xFF)
        }
        return (r.toInt().coerceIn(0, 255) shl 16) or (g.toInt().coerceIn(0, 255) shl 8) or b.toInt().coerceIn(0, 255)
    }
}
