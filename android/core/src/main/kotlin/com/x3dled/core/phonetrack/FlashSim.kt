package com.x3dled.core.phonetrack

import com.x3dled.core.anim.AnimationParams
import com.x3dled.core.anim.DepthSliceAnimation
import com.x3dled.core.anim.HideAndSeekAnimation
import com.x3dled.core.anim.ProjectionAnimation
import com.x3dled.core.anim.TargetPracticeAnimation
import com.x3dled.core.anim.FlashlightAim
import com.x3dled.core.anim.FlashlightAnimation
import com.x3dled.core.colorscan.ColorScanSession
import com.x3dled.core.colorscan.CsMath
import com.x3dled.core.flashlight.CameraModel
import com.x3dled.core.flashlight.CpuPoseScorer
import com.x3dled.core.flashlight.FlashlightPose
import com.x3dled.core.flashlight.PassiveTracker
import com.x3dled.core.flashlight.Spots
import com.x3dled.core.model.LedCloud
import com.x3dled.core.model.LedStatus
import com.x3dled.core.model.RgbBuffer
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random

/**
 * A closed-loop simulation of the flashlight on a tree map: a phone moving round the tree on a
 * scripted path, the rotation sensor (with a heading offset, a wandering tilt error and lag), the
 * animation rendered at 60 Hz from wherever the tracker aims the beam and shown on the tree after
 * a network and display latency, and a camera that sees the lit LEDs through a distorted lens with
 * a rolling shutter: occlusion by the tree, brightness falling off with distance under a simple
 * auto-exposure, colour crosstalk and saturation, a map that is a few millimetres off, room
 * lights and flicker.
 *
 * It runs either Flashlight2 ([TrackingEngine] and [PoseFilter], searches handed back after
 * [Config.searchDelayMs]) or the original Flashlight ([PassiveTracker] and [FlashlightPose], one
 * frame at a time with frames dropped while it works, as on the phone) and reports how well the
 * beam followed the phone.
 */
class FlashSim(private val cloud: LedCloud, private val config: Config = Config()) {
    data class Config(
        val seconds: Double = 30.0,
        /** mixed, wave, walk, close or fast. */
        val scenario: String = "mixed",
        val fps: Int = 60,
        val width: Int = 1440,
        val height: Int = 1080,
        val fxPx: Double = 1060.0,
        /** Lens distortion, OpenCV order (k1, k2, p1, p2, k3): the Pixel 8a main camera's. */
        val dist: DoubleArray = doubleArrayOf(0.08532, -0.202395, 0.0, 0.0, 0.1805),
        val sensorOrientation: Int = 90,
        val latencyMs: Double = 35.0,
        val latencyJitterMs: Double = 4.0,
        val exposureMs: Double = 8.0,
        val rollingSkewMs: Double = 15.0,
        /** Whether each row sees the phone where it was at that row's time (else all at mid-frame). */
        val rollingGeometry: Boolean = true,
        val mapErrM: Double = 0.005,
        val sensorLagMs: Double = 10.0,
        val tiltErrDeg: Double = 2.0,
        val pxNoise: Double = 0.35,
        val clutter: Int = 25,
        val flicker: Int = 4,
        /** Flashlight2: a search's result arrives this long after its frame (null: as long as it took here). */
        val searchDelayMs: Double? = 100.0,
        val ambient: Float = 0.12f,
        val coneDeg: Float = 20f,
        val brightness: Float = 0.85f,
        val leadSec: Double = 0.05,
        /** Run the original Flashlight instead of Flashlight2. */
        val old: Boolean = false,
        /** The original's camera model: its focal length this far off (it has no calibration). */
        val oldFocalErr: Double = 0.02,
        /**
         * The original's time per frame on the phone (HISTORY.md 6.42: tracking 8 ms, searches
         * about 80 ms with the GPU), and its camera's rate (LumaCamera, 30 fps); null measures
         * this machine's time instead.
         */
        val oldTrackMs: Double? = 8.0,
        val oldSearchMs: Double? = 80.0,
        val oldFps: Double = 30.0,
        /** Flashlight2's time to process a frame on the phone (its fixes reach the beam that much later). */
        val trackDelayMs: Double = 8.0,
        /** Faintest spot the detector finds (peak, 0..255). */
        val detectFloor: Double = 14.0,
        val useColour: Boolean = true,
        /**
         * What the tree shows (the tracker only, not the original): flashlight (the beam from the
         * tracked pose), slice (Depth Slice: pushed through the tree from the tracked view every
         * few seconds, parked in between) or gif (the projected GIF for the tracked eye), each with
         * its animation's visibility glow.
         */
        val content: String = "flashlight",
        val seed: Int = 1
    )

    class Report(
        val name: String,
        val seconds: Double,
        val frames: Int,
        val processed: Int,
        val fixes: Int,
        val firstFixSec: Double,
        val beamOnShare: Double,
        val missMedianDeg: Double,
        val missP90Deg: Double,
        val eyeErrMedianCm: Double,
        val wrongFixes: Int,
        val idErrors: Int,
        val idTotal: Int,
        val searches: Int,
        val adoptions: Int,
        val latencyMs: Double,
        val gateActive: Boolean,
        val trackMsMean: Double,
        val searchMsMean: Double,
        val lossTimeSec: Double
    ) {
        override fun toString(): String =
            "%-26s frames %d (processed %d), fixes %d (%.1f/s), first fix %.2f s, beam on %.0f%%, miss median %.2f° p90 %.2f°, eye err median %.1f cm, wrong fixes %d, gross id errors %d/%d, searches %d (adopted %d), lost %.1f s, latency %.0f ms, colour gate %s, track %.2f ms, search %.0f ms"
                .format(
                    name, frames, processed, fixes, fixes / seconds, firstFixSec, beamOnShare * 100, missMedianDeg, missP90Deg,
                    eyeErrMedianCm, wrongFixes, idErrors, idTotal, searches, adoptions, lossTimeSec, latencyMs,
                    if (gateActive) "on" else "off", trackMsMean, searchMsMean
                )
    }

    private val rnd = Random(config.seed)
    private val mapped = cloud.leds.indices.filter { cloud.leds[it].status != LedStatus.UNSEEN }.toIntArray()
    private val truePos: Array<DoubleArray> = Array(cloud.leds.size) { i ->
        val l = cloud.leds[i]
        doubleArrayOf(l.x + gauss() * config.mapErrM, l.y + gauss() * config.mapErrM, l.z + gauss() * config.mapErrM)
    }
    private val treeTop = mapped.maxOf { cloud.leds[it].z }
    private val treeBottom = mapped.minOf { cloud.leds[it].z }
    private val centre = doubleArrayOf(0.0, 0.0, (treeTop + treeBottom) / 2)
    private val heading = rnd.nextDouble(-PI, PI)
    private val lights: Array<DoubleArray> = Array(config.clutter) {
        val a = rnd.nextDouble(0.0, 2 * PI)
        val r = rnd.nextDouble(2.5, 4.5)
        doubleArrayOf(r * cos(a), r * sin(a), rnd.nextDouble(0.2, 2.6))
    }
    private val occlusionSalt = rnd.nextInt()
    private val idHist = IntArray(5)
    private val reasons = java.util.TreeMap<String, Int>()
    private val rejectedAt = ArrayList<String>()

    private fun gauss(): Double {
        var u = 0.0
        while (u < 1e-12) u = rnd.nextDouble()
        return sqrt(-2 * kotlin.math.ln(u)) * cos(2 * PI * rnd.nextDouble())
    }

    // ------------------------------------------------------------------ the phone's path

    private fun smoothBump(t: Double, start: Double, len: Double): Double {
        if (t <= start || t >= start + len) return 0.0
        val x = (t - start) / len
        return sin(PI * x).pow(2)
    }

    /** True eye (tree frame) and device-to-tree rotation at [t] seconds. */
    fun truth(t: Double): Pair<DoubleArray, DoubleArray> {
        val h = treeTop - treeBottom
        var d: Double
        var az: Double
        var eh: Double
        var sx: Double
        var sz: Double
        when (config.scenario) {
            "wave" -> {
                d = 2.4; az = -PI / 2; eh = 1.3
                sx = 0.35 * sin(2 * PI * 0.6 * t) + 0.12 * sin(2 * PI * 1.3 * t)
                sz = 0.4 * sin(2 * PI * 0.35 * t + 1)
            }
            "walk" -> {
                d = 1.8; az = -PI / 2 + 0.33 * t; eh = 1.3 + 0.04 * sin(2 * PI * 1.8 * t)
                sx = 0.25 * sin(2 * PI * 0.4 * t); sz = 0.3 * sin(2 * PI * 0.25 * t)
            }
            "close" -> {
                d = 0.95 + 0.4 * cos(2 * PI * t / 12); az = -PI / 2 + 0.6 * sin(2 * PI * t / 20); eh = 1.2
                sx = 0.2 * sin(2 * PI * 0.5 * t); sz = 0.35 * sin(2 * PI * 0.3 * t)
            }
            "fast" -> {
                d = 2.2; az = -PI / 2 + 0.3 * sin(2 * PI * t / 15); eh = 1.3
                sx = 0.55 * sin(2 * PI * 1.1 * t); sz = 0.35 * sin(2 * PI * 0.7 * t + 0.5)
            }
            else -> {
                d = 2.0 + 0.9 * cos(2 * PI * t / 24)
                az = -PI / 2 + 0.9 * sin(2 * PI * t / 40)
                eh = 1.25 + 0.1 * sin(2 * PI * t / 7)
                sx = 0.35 * sin(2 * PI * 0.5 * t) + 0.12 * sin(2 * PI * 1.7 * t)
                sz = 0.45 * sin(2 * PI * 0.31 * t + 1)
                // A quick flick every 8 s, and the phone turned away from the tree for a moment every 15 s.
                for (k in 0 until 10) sx += 0.5 * smoothBump(t, 5.0 + 8.0 * k, 0.6) * (if (k % 2 == 0) 1 else -1)
                for (k in 0 until 5) sx += 2.2 * smoothBump(t, 13.0 + 15.0 * k, 2.5)
            }
        }
        val eye = doubleArrayOf(d * cos(az), d * sin(az), eh)
        // Sideways from the eye's view of the trunk, and up.
        val right = doubleArrayOf(-sin(az), cos(az), 0.0)
        val target = doubleArrayOf(centre[0] + right[0] * sx * h / 1.6, centre[1] + right[1] * sx * h / 1.6, centre[2] + sz * h / 1.6)
        val fwd = unit(doubleArrayOf(target[0] - eye[0], target[1] - eye[1], target[2] - eye[2]))
        val roll = 0.12 * sin(2 * PI * 0.2 * t)
        // Portrait phone: device y up, z towards the user (the camera looks along -z).
        val zDev = doubleArrayOf(-fwd[0], -fwd[1], -fwd[2])
        val up = doubleArrayOf(0.0, 0.0, 1.0)
        val dot = up[0] * fwd[0] + up[1] * fwd[1] + up[2] * fwd[2]
        var yDev = unit(doubleArrayOf(up[0] - dot * fwd[0], up[1] - dot * fwd[1], up[2] - dot * fwd[2]))
        var xDev = CsMath.cross(yDev, zDev)
        // Roll about the viewing axis.
        val c = cos(roll)
        val s = sin(roll)
        val x2 = DoubleArray(3) { c * xDev[it] + s * yDev[it] }
        val y2 = DoubleArray(3) { -s * xDev[it] + c * yDev[it] }
        xDev = x2
        yDev = y2
        val dRot = doubleArrayOf(xDev[0], yDev[0], zDev[0], xDev[1], yDev[1], zDev[1], xDev[2], yDev[2], zDev[2])
        return eye to dRot
    }

    /** Camera-to-tree rotation for a device rotation (see ColorScanTreeFrame.worldFromCamera). */
    private fun camOf(dRot: DoubleArray): DoubleArray {
        val s = if (config.sensorOrientation == 270) 1.0 else -1.0
        return CsMath.mul3(dRot, doubleArrayOf(0.0, s, 0.0, s, 0.0, 0.0, 0.0, 0.0, -1.0))
    }

    /** Sensor world from tree: the heading offset and the wandering tilt error. */
    private fun sensorFromTree(t: Double): DoubleArray {
        val a = Math.toRadians(config.tiltErrDeg)
        val e = CsMath.rodrigues(doubleArrayOf(a * sin(2 * PI * t / 6), a * cos(2 * PI * t / 9), 0.0))
        val c = cos(heading)
        val s = sin(heading)
        return CsMath.mul3(e, doubleArrayOf(c, -s, 0.0, s, c, 0.0, 0.0, 0.0, 1.0))
    }

    /** What the rotation sensor reports at [t] (it lags). */
    private fun sensor(t: Double): DoubleArray = CsMath.mul3(sensorFromTree(t), truth(t - config.sensorLagMs / 1000).second)

    /** The gyro's rate (device frame, rad/s) at [t]. */
    private fun gyro(t: Double): DoubleArray {
        val dt = 0.004
        val a = truth(t - config.sensorLagMs / 1000).second
        val b = truth(t - config.sensorLagMs / 1000 + dt).second
        val w = Rot3.log(CsMath.mul3(CsMath.transpose3(a), b))
        return doubleArrayOf(w[0] / dt, w[1] / dt, w[2] / dt)
    }

    // ------------------------------------------------------------------ the camera

    private val cm = doubleArrayOf(1.0, 0.12, 0.02, 0.10, 1.0, 0.12, 0.02, 0.15, 1.0)
    private var expGain = 3.0
    private var lastExpT = 0.0

    /** Simulation time (seconds) as a frame timestamp. */
    private fun ns(t: Double) = T0_NS + (t * 1e9).toLong()

    private class SimSpots(val raw: RawSpots, val trueLed: IntArray)

    /** The spots the detector would report for a frame exposed around [tm] (seconds). */
    private fun see(tm: Double, shown: ListShownFrames, buf: ByteArray, lumaOnly: Boolean, latencyS: Double): SimSpots {
        val (eye, dRot) = truth(tm)
        val rcw = camOf(dRot)
        val r = CsMath.transpose3(rcw)
        val w = config.width
        val h = config.height
        val k1 = config.dist[0]
        val k2 = config.dist[1]
        val k3 = config.dist[4]
        val f = config.fxPx
        class S(val u: Double, val v: Double, val peak: Double, val rgb: DoubleArray, val led: Int)
        val list = ArrayList<S>()
        val toCam = unit(doubleArrayOf(eye[0], eye[1], 0.0))
        val azBucket = Math.floorDiv((Math.toDegrees(kotlin.math.atan2(eye[1], eye[0])) * 1000).toLong(), 15_000L).toInt()
        val r0 = r
        val eye0 = eye
        fun proj(p: DoubleArray, r: DoubleArray = r0, eye: DoubleArray = eye0): DoubleArray? {
            val c = CsMath.mulVec3(r, doubleArrayOf(p[0] - eye[0], p[1] - eye[1], p[2] - eye[2]))
            if (c[2] < 0.05) return null
            val x = c[0] / c[2]
            val y = c[1] / c[2]
            val r2 = x * x + y * y
            val rad = 1 + r2 * (k1 + r2 * (k2 + r2 * k3))
            val u = w / 2.0 + f * x * rad
            val v = h / 2.0 + f * y * rad
            if (u < 4 || v < 4 || u >= w - 4 || v >= h - 4) return null
            return doubleArrayOf(u, v, c[2])
        }
        fun encode(lin: Double) = 255.0 * lin.coerceIn(0.0, 1.0).pow(1 / 2.2)
        fun lumaW(rgb: DoubleArray) = if (lumaOnly) (0.299 * rgb[0] + 0.587 * rgb[1] + 0.114 * rgb[2]) / maxOf(rgb[0], rgb[1], rgb[2]).coerceAtLeast(1e-9) else 1.0
        for (i in mapped) {
            var q = proj(truePos[i]) ?: continue
            if (config.rollingGeometry) {
                // Rolling shutter: each row is exposed at its own time, with the phone where it was then.
                val (eR, dR) = truth(tm + (q[1] / h - 0.5) * config.rollingSkewMs / 1000)
                q = proj(truePos[i], CsMath.transpose3(camOf(dR)), eR) ?: continue
            }
            // The far side of the tree is mostly hidden, the same way while the view holds.
            val behind = -(truePos[i][0] * toCam[0] + truePos[i][1] * toCam[1])
            val pVis = (0.88 - 1.6 * behind.coerceAtLeast(0.0)).coerceIn(0.12, 0.88)
            val hsh = ((i * 7919 + azBucket * 104729 + occlusionSalt) and 0x7fffffff) % 10007 / 10007.0
            if (hsh > pVis) continue
            if (rnd.nextDouble() < 0.03) continue
            val tRow = tm + (q[1] / h - 0.5) * config.rollingSkewMs / 1000
            if (!shown.sentAt(ns(tRow - latencyS), buf)) continue
            val lr = (buf[3 * i].toInt() and 0xFF) / 255.0
            val lg = (buf[3 * i + 1].toInt() and 0xFF) / 255.0
            val lb = (buf[3 * i + 2].toInt() and 0xFF) / 255.0
            if (maxOf(lr, lg, lb) < 6 / 255.0) continue
            val cam = CsMath.mulVec3(cm, doubleArrayOf(lr, lg, lb))
            val scale = 1.5 / (q[2] * q[2]) * expGain
            val lin = maxOf(cam[0], cam[1], cam[2]) * scale * lumaW(cam)
            val peak = encode(lin)
            if (peak < config.detectFloor) continue
            // A saturated spot's colour comes from its unsaturated halo: the colour, not as bright.
            val norm = minOf(lin, 0.5) / maxOf(cam[0], cam[1], cam[2]).coerceAtLeast(1e-9)
            val rgb = DoubleArray(3) { encode(cam[it] * norm * (1 + 0.03 * gauss())) }
            list.add(S(q[0] + gauss() * config.pxNoise, q[1] + gauss() * config.pxNoise, peak, rgb, i))
        }
        for (p in lights) {
            val q = proj(p) ?: continue
            val lin = 0.4 * 9 / (q[2] * q[2]) * expGain / 3
            list.add(S(q[0], q[1], encode(lin), doubleArrayOf(encode(lin), encode(lin * 0.75), encode(lin * 0.5)), -1))
        }
        repeat(config.flicker) {
            val pk = rnd.nextDouble(40.0, 200.0)
            list.add(S(rnd.nextDouble(10.0, w - 10.0), rnd.nextDouble(10.0, h - 10.0), pk, doubleArrayOf(pk, pk * rnd.nextDouble(0.5, 1.0), pk * rnd.nextDouble(0.3, 1.0)), -1))
        }
        // Spots closer than the detector resolves merge into the brighter.
        list.sortByDescending { it.peak }
        val kept = ArrayList<S>()
        val grid = HashMap<Long, MutableList<S>>()
        fun key(a: Int, b: Int) = (a.toLong() shl 32) xor (b.toLong() and 0xffffffffL)
        for (s in list) {
            val gx = (s.u / 4).toInt()
            val gy = (s.v / 4).toInt()
            var clash = false
            for (ox in -1..1) for (oy in -1..1) {
                grid[key(gx + ox, gy + oy)]?.forEach { o -> if (hypot(o.u - s.u, o.v - s.v) < 3.0) clash = true }
            }
            if (clash) continue
            kept.add(s)
            grid.getOrPut(key(gx, gy)) { ArrayList() }.add(s)
        }
        if (kept.size > 1000) kept.subList(1000, kept.size).clear()
        // Auto-exposure: the median spot between 70 and 200, as the app does.
        if (tm - lastExpT > 0.4 && kept.size >= 15) {
            lastExpT = tm
            val med = kept.map { it.peak }.sorted()[kept.size / 2]
            if (med > 200) expGain *= 0.7 else if (med < 70) expGain *= 1.4
            expGain = expGain.coerceIn(0.2, 6.0)
        }
        val n = kept.size
        return SimSpots(
            RawSpots(
                n,
                FloatArray(n) { kept[it].u.toFloat() }, FloatArray(n) { kept[it].v.toFloat() },
                FloatArray(n) { kept[it].peak.toFloat() }, FloatArray(n) { kept[it].peak.toFloat() },
                FloatArray(n) { kept[it].rgb[0].toFloat() }, FloatArray(n) { kept[it].rgb[1].toFloat() }, FloatArray(n) { kept[it].rgb[2].toFloat() }
            ),
            IntArray(n) { kept[it].led }
        )
    }

    // ------------------------------------------------------------------ the run

    fun run(): Report {
        val t0Ns = T0_NS
        // The games play with their own beam widths.
        val cone = when (config.content) {
            "target" -> TargetPracticeAnimation.defaults.flashlightConeDeg
            "seek" -> HideAndSeekAnimation.defaults.flashlightConeDeg
            else -> config.coneDeg
        }
        val params = AnimationParams(
            brightness = config.brightness, flashlightConeDeg = cone, flashlightAmbient = config.ambient
        )
        TargetPracticeAnimation.reset()
        HideAndSeekAnimation.reset()
        // Content other than the beam, with its animation's own visibility policy.
        val visibility = when (config.content) {
            "slice" -> TrackingVisibility(DepthSliceAnimation.visibility.policy)
            "gif" -> TrackingVisibility(ProjectionAnimation.visibility.policy)
            else -> TrackingVisibility()
        }
        val shown = ListShownFrames()
        val buf = ByteArray(3 * cloud.ledCount)
        val rgb = RgbBuffer(cloud.ledCount)
        val intr = ColorScanSession.Intrinsics(config.fxPx, config.fxPx, config.width / 2.0, config.height / 2.0, config.dist)

        // Flashlight2
        val inline = InlineSearchRunner(LocalSearch(cloud, config.sensorOrientation) { CpuPoseScorer(1) }, config.searchDelayMs?.let { (it * 1e6).toLong() })
        val engine = if (!config.old) TrackingEngine(cloud, config.sensorOrientation, inline, useColour = config.useColour) else null
        val beam = PoseFilter()
        // The original
        val oldW = 1280
        val oldH = 960
        val oldScale = oldW.toDouble() / config.width
        val oldF = config.fxPx * oldScale * (1 + config.oldFocalErr)
        val oldModel = CameraModel(oldW / 2.0 / oldF, oldH / 2.0 / oldF, config.sensorOrientation)
        val oldTracker = if (config.old) PassiveTracker(cloud, oldModel, oldW, oldH, 2, CpuPoseScorer(1)) else null
        val oldPose = if (config.old) FlashlightPose(treeTop, oldModel).apply { easeSec = 0.1 } else null
        var oldBusyUntil = 0.0
        var oldNextFrame = 0.0
        val pending = ArrayDeque<Pair<Double, () -> Unit>>()

        val dtRender = 1.0 / 60
        val dtFrame = 1.0 / config.fps
        var nextRender = 0.0
        var nextFrame = dtFrame
        var frames = 0
        var processed = 0
        var fixes = 0
        var firstFix = Double.NaN
        var wrong = 0
        var idErr = 0
        var idTot = 0
        var adoptions = 0
        var trackMs = 0.0
        var trackN = 0
        var oldSearchMs = 0.0
        var oldSearches = 0
        val misses = ArrayList<Double>()
        val eyeErrs = ArrayList<Double>()
        var ticks = 0
        var beamTicks = 0
        var lostTicks = 0
        var lastFixT = Double.NEGATIVE_INFINITY

        while (nextRender < config.seconds || nextFrame < config.seconds) {
            if (nextRender <= nextFrame) {
                val t = nextRender
                while (pending.isNotEmpty() && pending.first().first <= t) pending.removeFirst().second()
                nextRender += dtRender
                val now = ns(t)
                val rot = sensor(t)
                val pose = if (!config.old) beam.pose(rot, gyro(t), engine?.leadSec ?: config.leadSec, now) else null
                val aim: FlashlightAim? =
                    if (!config.old) {
                        pose?.toAim()
                    } else {
                        val p = oldPose!!
                        if (p.calibrated) p.update(PoseFilter.lead(rot, gyro(t), config.leadSec), null, now) else null
                    }
                val signal = TrackingSignal(true, 1, if (lastFixT.isInfinite()) Long.MIN_VALUE else ns(lastFixT))
                when (config.content) {
                    "slice" -> renderSlice(pose, t, params, rgb, visibility, signal, now)
                    "gif" -> {
                        ProjectionAnimation.renderFor(pose?.eye, cloud, t, params, rgb)
                        visibility.apply(cloud, rgb, params.brightness.toDouble(), now, signal)
                    }
                    "target" -> TargetPracticeAnimation.renderFor(cloud, t, params, rgb, pose, true, visibility.level(now, signal))
                    "seek" -> {
                        // A tap every few seconds: shockwaves, finds and hides.
                        if (floor(t / SEEK_TAP_SEC) > floor((t - dtRender) / SEEK_TAP_SEC)) HideAndSeekAnimation.onTap()
                        HideAndSeekAnimation.renderFor(cloud, t, params, rgb, pose, true, visibility.level(now, signal))
                    }
                    else -> FlashlightAnimation.renderBeam(cloud, params, aim, 0.0, rgb)
                }
                shown.add(now, rgb.bytes.copyOf())
                if (shown.size > 600) shown.trimBefore(now - 2_000_000_000L)
                if (t > 1.0) {
                    ticks++
                    if (aim != null) {
                        beamTicks++
                        // The tree shows this frame a latency later: compare with where the phone points then.
                        val (eye, dRot) = truth(t + config.latencyMs / 1000)
                        val d = CsMath.mulVec3(camOf(dRot), doubleArrayOf(0.0, 0.0, 1.0))
                        val dist = sqrt((eye[0] - centre[0]).pow(2) + (eye[1] - centre[1]).pow(2) + (eye[2] - centre[2]).pow(2))
                        val pe = doubleArrayOf(aim.ox + aim.dx * dist, aim.oy + aim.dy * dist, aim.oz + aim.dz * dist)
                        misses.add(Math.toDegrees(Rot3.vecAngle(doubleArrayOf(pe[0] - eye[0], pe[1] - eye[1], pe[2] - eye[2]), d)))
                        if (t - lastFixT > 0.5) lostTicks++
                    } else {
                        lostTicks++
                    }
                }
            } else {
                val t = nextFrame
                nextFrame += dtFrame
                frames++
                val lat = (config.latencyMs + (rnd.nextDouble() * 2 - 1) * config.latencyJitterMs) / 1000
                val (eyeT, _) = truth(t)
                if (!config.old) {
                    val ss = see(t, shown, buf, lumaOnly = false, latencyS = lat)
                    val f = SpotFrame.of(
                        ns(t), (config.exposureMs * 1e6).toLong(), (config.rollingSkewMs * 1e6).toLong(), sensor(t),
                        ss.raw, intr, config.width, config.height
                    )
                    val out = engine!!.onFrame(f, shown)
                    processed++
                    trackMs += out.ms
                    trackN++
                    if (out.adopted != null) adoptions++
                    out.track?.let { tr -> if (!tr.accepted) { reasons[tr.reason] = (reasons[tr.reason] ?: 0) + 1; if (DEBUG) rejectedAt.add("%.0f s: %s".format(t, tr.reason)) } }
                    val e = out.eye
                    val c = out.corr
                    if (e != null && c != null) {
                        val fixNs = if (out.track?.accepted == true) f.timeNs else out.adopted!!.frame.timeNs
                        val v = if (out.track?.accepted == true) engine.tracker.velocity else null
                        val ec = e.copyOf()
                        val cc = c.copyOf()
                        pending.addLast(t + config.trackDelayMs / 1000 to { beam.onFix(ec, cc, fixNs, v) })
                        fixes++
                        lastFixT = t
                        if (firstFix.isNaN()) firstFix = t
                        val fixT = if (out.track?.accepted == true) t else (out.adopted!!.frame.timeNs - t0Ns) / 1e9
                        val err = dist(e, truth(fixT).first)
                        eyeErrs.add(err * 100)
                        if (err > 0.25) wrong++
                    }
                    out.track?.takeIf { it.accepted }?.let { tr ->
                        for (k in tr.spots.indices) {
                            idTot++
                            val tl = ss.trueLed[tr.spots[k]]
                            if (tl != tr.leds[k]) {
                                // Under the map's error a neighbour a few pixels away is often the
                                // nearer LED; gross errors are a clutter spot or an LED far off.
                                val (ey, dr) = truth(t)
                                val rr = CsMath.transpose3(camOf(dr))
                                fun px(p: DoubleArray): DoubleArray {
                                    val c = CsMath.mulVec3(rr, doubleArrayOf(p[0] - ey[0], p[1] - ey[1], p[2] - ey[2]))
                                    return doubleArrayOf(c[0] / c[2] * config.fxPx, c[1] / c[2] * config.fxPx)
                                }
                                val a = px(truePos[tr.leds[k]])
                                val dpx = if (tl < 0) -1.0 else px(truePos[tl]).let { b -> hypot(a[0] - b[0], a[1] - b[1]) }
                                val bin = when { tl < 0 -> 0; dpx < 2 -> 1; dpx < 5 -> 2; dpx < 10 -> 3; else -> 4 }
                                idHist[bin]++
                                if (bin == 0 || bin == 4) idErr++
                            }
                        }
                    }
                } else {
                    // The original processes a frame only when it is free.
                    if (t < oldBusyUntil) continue
                    // Its camera runs at oldFps: skip the frames it does not take.
                    if (t < oldNextFrame - 1e-6) continue
                    oldNextFrame = t + 1 / config.oldFps
                    val ss = see(t, shown, buf, lumaOnly = true, latencyS = lat)
                    val n = ss.raw.n
                    val spots = Spots(
                        n, FloatArray(n) { (ss.raw.px[it] * oldScale).toFloat() }, FloatArray(n) { (ss.raw.py[it] * oldScale).toFloat() },
                        ss.raw.peak.copyOf()
                    )
                    val nowNs = ns(t)
                    val lv = IntArray(cloud.ledCount).also { l ->
                        if (shown.maxOver(nowNs - 500_000_000L, nowNs - 30_000_000L, buf)) {
                            for (i in l.indices) l[i] = maxOf(buf[3 * i].toInt() and 0xFF, buf[3 * i + 1].toInt() and 0xFF, buf[3 * i + 2].toInt() and 0xFF)
                        }
                    }
                    val ms0 = System.nanoTime()
                    val tr = oldTracker!!
                    val step = tr.processSpots(spots, nowNs, sensor(t), lv)
                    val ms = (System.nanoTime() - ms0) / 1e6
                    processed++
                    if (step.outcome.searched) {
                        oldSearchMs += ms
                        oldSearches++
                    }
                    val busyMs = (if (step.outcome.searched) config.oldSearchMs else config.oldTrackMs) ?: ms
                    oldBusyUntil = t + busyMs / 1000
                    val eye = tr.eye
                    // The fix reaches the beam once the frame has been processed.
                    val applyAt = t + busyMs / 1000
                    val tilt = if (eye != null) tr.tiltAt(nowNs) else null
                    if (step.accepted && eye != null) {
                        val e = eye.copyOf()
                        val yaw = tr.yawRad
                        pending.addLast(applyAt to { oldPose!!.calibrate(e, yaw) })
                        fixes++
                        lastFixT = t
                        if (firstFix.isNaN()) firstFix = t
                        val err = dist(eye, eyeT)
                        eyeErrs.add(err * 100)
                        if (err > 0.25) wrong++
                    }
                    if (tilt != null) pending.addLast(applyAt to { oldPose!!.setTilt(tilt) })
                }
            }
        }
        if (DEBUG) println("rejected: $reasons gate keep ${engine?.gate?.keepRate}")
        if (DEBUG) println("rejected by second: ${rejectedAt.groupingBy { it }.eachCount()}")
        if (DEBUG) println("id errors by distance between the true and assigned LEDs' images: clutter ${idHist[0]}, <2px ${idHist[1]}, 2-5 ${idHist[2]}, 5-10 ${idHist[3]}, >10 ${idHist[4]}")
        misses.sort()
        eyeErrs.sort()
        fun pct(l: List<Double>, p: Double) = if (l.isEmpty()) Double.NaN else l[((l.size - 1) * p).toInt()]
        val name = "${if (config.old) "Flashlight" else "Tracker"} ${config.scenario}${if (config.content != "flashlight") " " + config.content else ""}"
        if (System.getenv("F2_LAT") != null) engine?.latency?.let { println("latency curve $name: " + it.curve()) }
        return Report(
            name, config.seconds, frames, processed, fixes, firstFix, beamTicks.toDouble() / ticks.coerceAtLeast(1),
            pct(misses, 0.5), pct(misses, 0.9), pct(eyeErrs, 0.5), wrong, idErr, idTot,
            if (config.old) oldSearches else inline.searches, adoptions, (engine?.latency?.latencyNs ?: 0L) / 1e6,
            engine?.gate?.active ?: false, if (trackN > 0) trackMs / trackN else 0.0,
            if (config.old) oldSearchMs / oldSearches.coerceAtLeast(1) else inline.totalMs / inline.searches.coerceAtLeast(1),
            lostTicks / 60.0
        ).also {
            engine?.close()
            oldTracker?.close()
        }
    }

    /**
     * Depth Slice as a user plays it: every [SLICE_PERIOD_SEC] a press pushes the slice from in
     * front of the tree to behind it; between presses it stays where it stopped.
     */
    private fun renderSlice(
        pose: PhonePose?,
        t: Double,
        params: AnimationParams,
        rgb: RgbBuffer,
        visibility: TrackingVisibility,
        signal: TrackingSignal,
        nowNs: Long
    ) {
        val (nx, ny) = DepthSliceAnimation.sliceNormal(pose)
        var lo = Double.MAX_VALUE
        var hi = -Double.MAX_VALUE
        for (i in mapped) {
            val p = nx * cloud.leds[i].x + ny * cloud.leds[i].y
            lo = minOf(lo, p)
            hi = maxOf(hi, p)
        }
        val half = params.sliceThickness / 2.0
        val front = lo - half - 0.03
        val back = hi + half + 0.03
        val ph = t.mod(SLICE_PERIOD_SEC)
        // Pushed for the first part of each period; the press ends at a varying depth.
        val pushSec = SLICE_PERIOD_SEC * (0.3 + 0.4 * ((t / SLICE_PERIOD_SEC).toInt() % 3) / 2.0)
        val s = minOf(front + params.sliceSpeed * minOf(ph, pushSec), back)
        val inSlice = FloatArray(rgb.ledCount)
        val colours = IntArray(rgb.ledCount)
        DepthSliceAnimation.draw(cloud, params, nx, ny, s, rgb, inSlice, colours)
        visibility.apply(cloud, rgb, params.brightness.toDouble(), nowNs, signal, weight = { 1.0 - inSlice[it] }, tint = { colours[it] })
    }

    private companion object {
        const val SLICE_PERIOD_SEC = 6.0
        const val SEEK_TAP_SEC = 4.0
        const val T0_NS = 1_000_000_000L
        val DEBUG = System.getenv("FS_DEBUG") != null
    }

    private fun unit(v: DoubleArray): DoubleArray {
        val l = CsMath.norm(v).coerceAtLeast(1e-12)
        return doubleArrayOf(v[0] / l, v[1] / l, v[2] / l)
    }

    private fun dist(a: DoubleArray, b: DoubleArray) =
        sqrt((a[0] - b[0]) * (a[0] - b[0]) + (a[1] - b[1]) * (a[1] - b[1]) + (a[2] - b[2]) * (a[2] - b[2]))
}
