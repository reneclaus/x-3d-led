package com.reneclaus.x3dled.core.colorscan

/**
 * Color-scan front end shared by the live scan and the desktop runner: blob tracking, color
 * log-posteriors, code decoding, track -> LED labels and keyframe capture for [ColorScanSfm].
 *
 * Feed every sent LED step to [onStepSent] and every processed camera frame to [onFrame] in time
 * order. Keyframes are stored with their track ids and resolved to LED ids in [keyframes], so
 * identifications that arrive later (a window needs ~0.5 s) still label earlier keyframes.
 */
class ColorScanSession(
    val ledCount: Int,
    private val config: Config = Config()
) {
    data class Config(
        val decoder: ColorCodeDecoder.Config = ColorCodeDecoder.Config(),
        val trackerMaxGap: Int = 3,
        val keyframeIntervalNs: Long = 100_000_000L,
        val maxKeyframes: Int = 3000,
        /**
         * An LED counts as captured once it was identified in this many keyframes spread over
         * [captureSpanNs] (enough views for triangulation; scan 2026-12-10: every LED
         * meeting it but one was reconstructed).
         */
        val captureKeyframes: Int = 5,
        val captureSpanNs: Long = 2_000_000_000L,
        /**
         * With camera orientation (IMU) on the frames, an LED counts as captured once its
         * viewing rays (world directions from the camera to the LED) span this angle instead:
         * parallax, which standing still and panning does not add. Scan 2026-12-10: LEDs
         * below 3 degrees were not placed, below 10 degrees placed up to 6 cm off.
         */
        val captureSpreadDeg: Double = 12.0,
        /**
         * LEDs that already have enough views from earlier scans of this tree (a rescan): they
         * count as captured from the start, so the coverage guidance points at the rest.
         */
        val priorCaptured: Set<Int> = emptySet(),
        /** Keep [identLog] (desktop diagnosis). */
        val logIdentifications: Boolean = false,
        /**
         * Frames further apart than this end every track (a paused scan): the phone may have
         * moved anywhere in between, so a blob near an old track's place is no evidence that it
         * is the same LED.
         */
        val trackBreakNs: Long = 1_000_000_000L,
        /** The scan's calibrated color model ([ColorCalibration]); null: the default. */
        val colorModel: ColorModelParams? = null
    )

    /** Pinhole + Brown-Conrady (OpenCV order k1, k2, p1, p2, k3) for one frame. */
    data class Intrinsics(
        val fx: Double,
        val fy: Double,
        val cx: Double,
        val cy: Double,
        val dist: DoubleArray = DoubleArray(5)
    ) {
        companion object {
            /**
             * Stream intrinsics from Camera2 LENS_INTRINSIC_CALIBRATION (active-array pixels), for a
             * stream that is a centered crop of the active array at the stream's aspect ratio,
             * uniformly scaled. [androidDist] is LENS_DISTORTION (k1, k2, k3, p1, p2), or null.
             */
            fun fromActiveArray(
                fx: Double,
                fy: Double,
                cx: Double,
                cy: Double,
                activeW: Double,
                activeH: Double,
                streamW: Int,
                streamH: Int,
                androidDist: DoubleArray?
            ): Intrinsics {
                val s = streamW / activeW
                val cropH = activeW * streamH / streamW
                val dist =
                    if (androidDist != null && androidDist.size >= 5) {
                        doubleArrayOf(androidDist[0], androidDist[1], androidDist[3], androidDist[4], androidDist[2])
                    } else {
                        DoubleArray(5)
                    }
                return Intrinsics(fx * s, fy * s, cx * s, (cy - (activeH - cropH) / 2) * s, dist)
            }
        }
    }

    /**
     * Where the detector's per-blob fields sit in a flat float record (the take blob layout,
     * [TakeIo.BLOB_FIELDS]); builds [Frame]s from such records. Color
     * is the halo color (unsaturated above-half-level pixels) when the layout has it, falling
     * back to the intensity-weighted color for a fully saturated blob.
     */
    class BlobLayout(fields: List<String>) {
        val stride = fields.size
        private val iu = fields.indexOf("u")
        private val iv = fields.indexOf("v")
        private val wr = fields.indexOf("r")
        private val wg = fields.indexOf("g")
        private val wb = fields.indexOf("b")
        private val hr = fields.indexOf("hr")
        private val hg = fields.indexOf("hg")
        private val hb = fields.indexOf("hb")
        val hasHalo = hr >= 0 && hg >= 0 && hb >= 0

        init {
            require(iu >= 0 && iv >= 0 && wr >= 0 && wg >= 0 && wb >= 0) { "blob layout lacks u/v/r/g/b: $fields" }
        }

        fun toFrame(
            timeNs: Long,
            exposureNs: Long,
            rollingSkewNs: Long,
            data: FloatArray,
            n: Int,
            intrinsics: Intrinsics,
            worldFromCamera: DoubleArray? = null
        ): Frame {
            val u = FloatArray(n)
            val v = FloatArray(n)
            val r = FloatArray(n)
            val g = FloatArray(n)
            val b = FloatArray(n)
            for (i in 0 until n) {
                val o = i * stride
                u[i] = data[o + iu]
                v[i] = data[o + iv]
                if (hasHalo && data[o + hr] + data[o + hg] + data[o + hb] > 0f) {
                    r[i] = data[o + hr]
                    g[i] = data[o + hg]
                    b[i] = data[o + hb]
                } else {
                    r[i] = data[o + wr]
                    g[i] = data[o + wg]
                    b[i] = data[o + wb]
                }
            }
            return Frame(timeNs, exposureNs, rollingSkewNs, n, u, v, r, g, b, intrinsics, worldFromCamera)
        }
    }

    class Frame(
        val timeNs: Long,
        val exposureNs: Long,
        val rollingSkewNs: Long,
        val n: Int,
        val u: FloatArray,
        val v: FloatArray,
        /** Blob color used for chromaticity (halo color when the detector provides it). */
        val r: FloatArray,
        val g: FloatArray,
        val b: FloatArray,
        val intrinsics: Intrinsics,
        /** Camera orientation (row-major camera -> world, e.g. [ColorScanTreeFrame.worldFromCamera]), if known. */
        val worldFromCamera: DoubleArray? = null
    )

    class FrameResult(val trackIds: IntArray, val leds: IntArray, val newIdentifications: Int)

    private class StoredKeyframe(
        val id: Long,
        val timeNs: Long,
        val tracks: IntArray,
        val u: FloatArray,
        val v: FloatArray,
        val flux: FloatArray,
        val k: Intrinsics,
        val worldFromCamera: DoubleArray?
    )

    private val model = config.colorModel?.model() ?: ColorModel()
    private val tracker = BlobTracker(maxGap = config.trackerMaxGap)
    val decoder = ColorCodeDecoder(ledCount, config.decoder)

    /** Track id -> LED (or [CONFLICT] when its windows disagreed). */
    private val trackLed = HashMap<Int, Int>()
    private val stored = ArrayList<StoredKeyframe>()
    private var lastKeyframeNs: Long? = null
    private var lastFrameNs: Long? = null
    private var frameCount = 0L

    /** LEDs identified at least once, and how many windows identified each. */
    val identifiedWindows = IntArray(ledCount)

    val identifiedLedCount: Int get() = identifiedWindows.count { it > 0 }

    val keyframeCount: Int get() = stored.size

    // Coverage: keyframes in which each LED was identified, and their time span.
    private val ledKeyframes = IntArray(ledCount)
    private val ledFirstNs = LongArray(ledCount)
    private val ledLastNs = LongArray(ledCount)

    // Viewing-ray spread per LED: first world ray, the ray furthest from it, and the largest
    // angle seen between rays (degrees); NaN rays until the first oriented keyframe.
    private val ledRay0 = DoubleArray(3 * ledCount) { Double.NaN }
    private val ledRay1 = DoubleArray(3 * ledCount) { Double.NaN }
    private val ledSpreadDeg = DoubleArray(ledCount)
    private var orientedKeyframes = 0

    /** Largest angle (deg) between the LED's viewing rays so far (needs oriented frames). */
    fun viewSpreadDeg(led: Int): Double = ledSpreadDeg[led]

    /**
     * LEDs localized by the live map ([LiveMapper.localized]); once set, coverage follows it
     * rather than the view-count heuristic. Written by the mapper thread, read here.
     */
    @Volatile var liveLocalized: BooleanArray? = null

    /** [UNSEEN], [WEAK] (identified, too few views yet) or [CAPTURED]. */
    fun coverage(led: Int): Int =
        when {
            led in config.priorCaptured -> CAPTURED
            liveLocalized?.get(led) == true -> CAPTURED
            liveLocalized != null -> if (ledKeyframes[led] == 0 && identifiedWindows[led] == 0) UNSEEN else WEAK
            ledKeyframes[led] == 0 && identifiedWindows[led] == 0 -> UNSEEN
            ledKeyframes[led] >= config.captureKeyframes &&
                (
                    if (orientedKeyframes > 0) {
                        ledSpreadDeg[led] >= config.captureSpreadDeg
                    } else {
                        ledLastNs[led] - ledFirstNs[led] >= config.captureSpanNs
                    }
                    ) -> CAPTURED
            else -> WEAK
        }

    /** [coverage] of every LED. */
    fun coverageStates(): ByteArray = ByteArray(ledCount) { coverage(it).toByte() }

    /** LEDs per coverage state: [UNSEEN, WEAK, CAPTURED]. */
    fun coverageCounts(): IntArray {
        val c = IntArray(3)
        for (i in 0 until ledCount) c[coverage(i)]++
        return c
    }

    /**
     * Where not-yet-captured LEDs should be in this frame, from their strand neighbors that are
     * identified in it: (u, v, radius px) triples. An LED between identified neighbors a < m < b
     * (gap at most [maxGap]) is interpolated by index; one beyond two consecutive identified
     * neighbors on one side is extrapolated by one step. The radius is the local pixel spacing.
     */
    fun coverageHints(f: Frame, leds: IntArray, maxGap: Int = 3): FloatArray {
        val pos = HashMap<Int, Int>()
        for (i in 0 until f.n) {
            val l = leds[i]
            if (l < 0) continue
            val j = pos[l]
            if (j == null || f.r[i] + f.g[i] + f.b[i] > f.r[j] + f.g[j] + f.b[j]) pos[l] = i
        }
        val out = ArrayList<Float>()
        for (m in 0 until ledCount) {
            if (pos.containsKey(m) || coverage(m) == CAPTURED) continue
            var a = -1
            for (k in 1..maxGap) if (pos.containsKey(m - k)) { a = m - k; break }
            var b = -1
            for (k in 1..maxGap) if (pos.containsKey(m + k)) { b = m + k; break }
            val u: Float
            val v: Float
            val step: Float
            if (a >= 0 && b >= 0) {
                val ia = pos[a]!!
                val ib = pos[b]!!
                val t = (m - a).toFloat() / (b - a)
                u = f.u[ia] + t * (f.u[ib] - f.u[ia])
                v = f.v[ia] + t * (f.v[ib] - f.v[ia])
                step = kotlin.math.hypot(f.u[ib] - f.u[ia], f.v[ib] - f.v[ia]) / (b - a)
            } else {
                // one step beyond a pair of consecutive identified neighbors
                val (p1, p2) = when {
                    pos.containsKey(m - 1) && pos.containsKey(m - 2) -> pos[m - 1]!! to pos[m - 2]!!
                    pos.containsKey(m + 1) && pos.containsKey(m + 2) -> pos[m + 1]!! to pos[m + 2]!!
                    else -> continue
                }
                u = 2 * f.u[p1] - f.u[p2]
                v = 2 * f.v[p1] - f.v[p2]
                step = kotlin.math.hypot(f.u[p1] - f.u[p2], f.v[p1] - f.v[p2])
            }
            if (step > 200f) continue // neighbors far apart in the image: not a useful hint
            out.add(u)
            out.add(v)
            out.add(maxOf(12f, 0.7f * step))
        }
        return out.toFloatArray()
    }

    var lastShiftPx = 0f
        private set

    fun onStepSent(step: Long, sendTimeNs: Long, symbols: ByteArray) =
        decoder.onStepSent(step, sendTimeNs, symbols)

    fun onFrame(f: Frame): FrameResult {
        lastFrameNs?.let { if (f.timeNs - it > config.trackBreakNs) tracker.reset() }
        lastFrameNs = f.timeNs
        val ids = tracker.update(f.u, f.v, f.n)
        lastShiftPx = kotlin.math.hypot(tracker.lastShiftX, tracker.lastShiftY)
        val logp = DoubleArray(3 * f.n)
        for (i in 0 until f.n) model.logPosterior(f.r[i], f.g[i], f.b[i], logp, 3 * i)
        val found = decoder.onFrame(f.timeNs, f.exposureNs, f.rollingSkewNs, f.n, f.v, ids, logp)
        for (id in found) {
            if (config.logIdentifications) identLog.add(longArrayOf(frameCount, id.trackId.toLong(), id.led.toLong(), id.firstStep, id.lastStep))
            val prev = trackLed[id.trackId]
            trackLed[id.trackId] = if (prev == null || prev == id.led) id.led else CONFLICT
            identifiedWindows[id.led]++
        }
        val leds = IntArray(f.n) { trackLed[ids[it]]?.takeIf { l -> l >= 0 } ?: -1 }
        val last = lastKeyframeNs
        if ((last == null || f.timeNs - last >= config.keyframeIntervalNs) && stored.size < config.maxKeyframes) {
            lastKeyframeNs = f.timeNs
            val w = f.worldFromCamera
            if (w != null) orientedKeyframes++
            val counted = HashSet<Int>()
            for (i in 0 until f.n) {
                val l = leds[i]
                if (l < 0 || !counted.add(l)) continue
                if (ledKeyframes[l] == 0) ledFirstNs[l] = f.timeNs
                ledKeyframes[l]++
                ledLastNs[l] = f.timeNs
                if (w != null) addRay(l, w, f.u[i].toDouble(), f.v[i].toDouble(), f.intrinsics)
            }
            stored.add(
                StoredKeyframe(
                    frameCount, f.timeNs, ids, f.u.copyOf(f.n), f.v.copyOf(f.n),
                    FloatArray(f.n) { f.r[it] + f.g[it] + f.b[it] }, f.intrinsics, f.worldFromCamera
                )
            )
        }
        frameCount++
        return FrameResult(ids, leds, found.size)
    }

    /**
     * Every accepted window (with [Config.logIdentifications]): (frame index, track id, LED, first
     * step, last step), and a sixth value 1 for a gated identification ([gate]).
     */
    val identLog = ArrayList<LongArray>()

    /** Keyframe id -> blob track ids (same order as the blobs), for diagnosis. */
    fun keyframeTracks(): Map<Long, IntArray> = stored.associate { it.id to it.tracks }

    private fun addRay(led: Int, w: DoubleArray, u: Double, v: Double, k: Intrinsics) {
        val (x, y) = undistort(u, v, k)
        val n = kotlin.math.sqrt(x * x + y * y + 1)
        val r = doubleArrayOf(
            (w[0] * x + w[1] * y + w[2]) / n,
            (w[3] * x + w[4] * y + w[5]) / n,
            (w[6] * x + w[7] * y + w[8]) / n
        )
        val o = 3 * led
        if (ledRay0[o].isNaN()) {
            r.copyInto(ledRay0, o)
            r.copyInto(ledRay1, o)
            return
        }
        fun angle(a: DoubleArray, ao: Int) =
            Math.toDegrees(kotlin.math.acos((a[ao] * r[0] + a[ao + 1] * r[1] + a[ao + 2] * r[2]).coerceIn(-1.0, 1.0)))
        val a0 = angle(ledRay0, o)
        val a1 = angle(ledRay1, o)
        // the ray furthest from the first approximates the extreme of the spread
        val far = Math.toDegrees(
            kotlin.math.acos(
                (ledRay0[o] * ledRay1[o] + ledRay0[o + 1] * ledRay1[o + 1] + ledRay0[o + 2] * ledRay1[o + 2]).coerceIn(-1.0, 1.0)
            )
        )
        if (a0 > far) r.copyInto(ledRay1, o)
        ledSpreadDeg[led] = maxOf(ledSpreadDeg[led], a0, a1)
    }

    /** The LED a blob track was identified as (null: not identified; negative: conflicting). */
    fun trackLed(trackId: Int): Int? = trackLed[trackId]

    /** Keyframe id -> frame time (ns). */
    fun keyframeTimes(): Map<Long, Long> = stored.associate { it.id to it.timeNs }

    /**
     * Keyframes with identified LEDs in undistorted normalized coordinates; per LED the brightest
     * blob (coded glow on nearby foliage is dimmer than the LED itself).
     */
    fun keyframes(trackOut: MutableMap<Long, IntArray>? = null): List<Triple<Long, IntArray, DoubleArray>> =
        stored.indices.mapNotNull { resolveKeyframe(it, trackOut) }

    /** The [index]-th stored keyframe with the LED labels known now (live use), or null if none. */
    fun resolveKeyframe(index: Int, trackOut: MutableMap<Long, IntArray>? = null): Triple<Long, IntArray, DoubleArray>? {
        val kf = stored[index]
        val best = HashMap<Int, Int>()
        for (i in kf.tracks.indices) {
            val led = trackLed[kf.tracks[i]] ?: continue
            if (led < 0) continue
            val j = best[led]
            if (j == null || kf.flux[i] > kf.flux[j]) best[led] = i
        }
        if (best.isEmpty()) return null
        val leds = best.keys.toIntArray()
        val xn = DoubleArray(2 * leds.size)
        for ((k, led) in leds.withIndex()) {
            val i = best[led]!!
            val p = undistort(kf.u[i].toDouble(), kf.v[i].toDouble(), kf.k)
            xn[2 * k] = p.first
            xn[2 * k + 1] = p.second
        }
        trackOut?.put(kf.id, IntArray(leds.size) { kf.tracks[best[leds[it]]!!] })
        return Triple(kf.id, leds, xn)
    }

    fun keyframeTimeNs(index: Int): Long = stored[index].timeNs

    /**
     * The [index]-th keyframe's blobs whose tracks are not identified (yet): track ids and
     * undistorted normalized coordinates, for geometry-gated decoding ([gate]).
     */
    fun unlabeledBlobs(index: Int): Pair<IntArray, DoubleArray> {
        val kf = stored[index]
        val ids = ArrayList<Int>()
        val xn = ArrayList<Double>()
        for (i in kf.tracks.indices) {
            if (trackLed.containsKey(kf.tracks[i])) continue
            val p = undistort(kf.u[i].toDouble(), kf.v[i].toDouble(), kf.k)
            ids.add(kf.tracks[i])
            xn.add(p.first)
            xn.add(p.second)
        }
        return ids.toIntArray() to xn.toDoubleArray()
    }

    /** Tracks identified by [gate]. */
    var gatedTracks = 0
        private set

    /**
     * Geometry-gated decoding of a track ([ColorCodeDecoder.decodeGated]) against the LEDs that
     * can be where it was seen. Returns its LED: the label it already has if it was identified
     * meanwhile, the gated identification, or -1.
     */
    fun gate(trackId: Int, candidates: IntArray): Int {
        trackLed[trackId]?.let { return it }
        val id = decoder.decodeGated(trackId, candidates) ?: return -1
        trackLed[trackId] = id.led
        identifiedWindows[id.led]++
        gatedTracks++
        if (config.logIdentifications) identLog.add(longArrayOf(frameCount, id.trackId.toLong(), id.led.toLong(), id.firstStep, id.lastStep, 1L))
        return id.led
    }

    /** Camera -> world rotation (row-major; world z up) of the [index]-th keyframe, if known. */
    fun keyframeWorldFromCamera(index: Int): DoubleArray? = stored[index].worldFromCamera?.copyOf()

    /** Up (unit, camera coordinates) at the [index]-th keyframe from its orientation, if known. */
    fun keyframeGravityUpCam(index: Int): DoubleArray? =
        stored[index].worldFromCamera?.let { w -> doubleArrayOf(w[6], w[7], w[8]) }

    companion object {
        const val CONFLICT = -2
        const val UNSEEN = 0
        const val WEAK = 1
        const val CAPTURED = 2

        /** Pixel -> undistorted normalized coordinates (fixed-point inverse of Brown-Conrady). */
        fun undistort(u: Double, v: Double, k: Intrinsics): Pair<Double, Double> {
            val xd = (u - k.cx) / k.fx
            val yd = (v - k.cy) / k.fy
            val (k1, k2, p1, p2, k3) = k.dist.toList()
            var x = xd
            var y = yd
            repeat(10) {
                val r2 = x * x + y * y
                val radial = 1 + r2 * (k1 + r2 * (k2 + r2 * k3))
                val dx = 2 * p1 * x * y + p2 * (r2 + 2 * x * x)
                val dy = p1 * (r2 + 2 * y * y) + 2 * p2 * x * y
                x = (xd - dx) / radial
                y = (yd - dy) / radial
            }
            return x to y
        }
    }
}
