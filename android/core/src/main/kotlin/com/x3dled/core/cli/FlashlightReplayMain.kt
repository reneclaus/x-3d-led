package com.x3dled.core.cli

import com.x3dled.core.flashlight.CpuPoseScorer
import com.x3dled.core.flashlight.FlashlightRecording
import com.x3dled.core.flashlight.PassiveTracker
import java.io.File

/**
 * Replays a flashlight recording (see [FlashlightRecording]) through the same [PassiveTracker] the
 * phone runs and prints what it finds per frame, then a summary.
 *
 * `./gradlew :core:runFlashlightReplay --args="<recording_dir> [--every N] [--frames a-b] [--threads N] [--hough-threads N] [--truth truth.json] [--out outcomes.csv] [--dump dir]"`
 */
object FlashlightReplayMain {
    @JvmStatic
    fun main(args: Array<String>) = run(args, null)

    /** The replay, with [scorer] (else the CPU one) for the searches: the app's GPU bench passes its own. */
    fun run(args: Array<String>, scorer: com.x3dled.core.flashlight.PoseScorer?) {
        var dir: File? = null
        var every = 1
        var out: File? = null
        var dump: File? = null
        var truthFile: File? = null
        var threads = 1
        var houghThreads = 1
        var first = 0
        var last = Int.MAX_VALUE
        var i = 0
        while (i < args.size) {
            when (args[i]) {
                "--every" -> every = args[++i].toInt()
                "--out" -> out = File(args[++i])
                "--frames" -> args[++i].split("-").let { p -> first = p[0].toInt(); last = p.getOrElse(1) { p[0] }.toInt() }
                "--truth" -> truthFile = File(args[++i])
                "--threads" -> threads = args[++i].toInt()
                "--hough-threads" -> houghThreads = args[++i].toInt()
                "--dump" -> dump = File(args[++i]).also { it.mkdirs() }
                else -> dir = File(args[i])
            }
            i++
        }
        val d = dir ?: error("usage: <recording_dir> [--every N] [--out outcomes.csv]")
        val meta = FlashlightRecording.readMeta(d)
        val cloud = FlashlightRecording.readTree(d)
        val sent = FlashlightRecording.readSent(d)
        val times = LongArray(sent.size) { sent[it].timeNs }
        println("recording ${d.name}: ${meta.fullWidth}x${meta.fullHeight} step ${meta.step}, ${cloud.ledCount} LEDs, ${sent.size} sent frames")

        fun levels(fromNs: Long, toNs: Long): IntArray? {
            if (sent.isEmpty()) return null
            var hi = java.util.Arrays.binarySearch(times, toNs).let { if (it < 0) -it - 2 else it }
            if (hi < 0) return null
            val out = IntArray(cloud.ledCount)
            while (hi >= 0) {
                val f = sent[hi].rgb
                for (k in 0 until minOf(cloud.ledCount, f.size / 3)) {
                    out[k] = maxOf(out[k], f[3 * k].toInt() and 0xFF, f[3 * k + 1].toInt() and 0xFF, f[3 * k + 2].toInt() and 0xFF)
                }
                if (times[hi] <= fromNs) break
                hi--
            }
            return out
        }

        fun lit(fromNs: Long, toNs: Long): BooleanArray? = levels(fromNs, toNs)?.let { l -> BooleanArray(l.size) { l[it] >= 6 } }

        // Pseudo-truth (frame index -> x, y, z, yawDeg) from earlier, checked runs: report how
        // the search ranks it.
        val truth: Map<Int, DoubleArray> =
            truthFile?.readText()?.trim()?.removePrefix("{")?.removeSuffix("}")?.split("],")?.filter { it.isNotBlank() }?.associate { e ->
                val (k, v) = e.split(":", limit = 2)
                k.trim().trim('"').toInt() to v.trim().trim('[', ']').split(",").map { it.trim().toDouble() }.toDoubleArray()
            } ?: emptyMap()
        val seedRanks = java.util.TreeMap<Int, Int>()
        val polRanks = java.util.TreeMap<Int, Int>()
        val tracker =
            PassiveTracker(
                cloud, meta.camera, meta.fullWidth, meta.fullHeight, meta.step,
                scorer ?: CpuPoseScorer(threads).let { c ->
                    // PL_WIDE=1: search as with the GPU scorer (wider tilt retries).
                    if (System.getenv("PL_WIDE") == null) c else object : com.x3dled.core.flashlight.PoseScorer by c {
                        override val parallel = true
                    }
                },
                config = trackerConfigFromEnv(),
                localizerConfig = locConfigFromEnv(com.x3dled.core.flashlight.PassiveLocalizer.Config(houghThreads = houghThreads))
            )
        val diag by lazy { com.x3dled.core.flashlight.PassiveLocalizer(cloud, com.x3dled.core.flashlight.CameraGeometry(meta.camera), meta.fullWidth, meta.fullHeight) }
        val csv = out?.printWriter()?.also { it.println(FlashlightRecording.OUTCOME_HEADER) }
        var n = 0
        var fixes = 0
        var searched = 0
        var totalMs = 0.0
        var wallMs = 0.0
        val beamErrs = ArrayList<Double>()
        val beamMoves = ArrayList<Double>()
        val stillErrs = ArrayList<Double>()
        val yawSteps = ArrayList<Double>()
        val tiltSteps = ArrayList<Double>()
        var lastRaw: Pair<Double, DoubleArray>? = null
        var prevRot: DoubleArray? = null
        var prevT = 0L
        var turnDegPerSec = 0.0
        var t0 = 0L
        // PL_ROTSHIFT=ms: each frame's rotation moved this far in time (interpolated between frames),
        // to try other camera-to-sensor timings.
        val rotShiftNs = System.getenv("PL_ROTSHIFT")?.toDouble()?.let { (it * 1e6).toLong() }
        val allRot = ArrayList<Pair<Long, DoubleArray?>>()
        if (rotShiftNs != null) FlashlightRecording.forEachFrame(d) { f -> allRot.add(f.timeNs to f.rot) }
        var idx = -1
        FlashlightRecording.forEachFrame(d) { f0 ->
            idx++
            val f = if (rotShiftNs == null || f0.rot == null) f0 else {
                val k = idx
                val (a, b) = if (rotShiftNs >= 0) k to minOf(k + 1, allRot.size - 1) else maxOf(k - 1, 0) to k
                val ra = allRot[a].second
                val rb = allRot[b].second
                val r = if (a == b || ra == null || rb == null) f0.rot else {
                    val s0 = (allRot[k].first + rotShiftNs - allRot[a].first).toDouble() / (allRot[b].first - allRot[a].first)
                    val w = rotLog(mul(rb, transpose(ra)))
                    mul(com.x3dled.core.colorscan.CsMath.rodrigues(DoubleArray(3) { w[it] * s0 }), ra)
                }
                FlashlightRecording.Frame(f0.timeNs, f0.exposureUs, f0.iso, r, f0.width, f0.height, f0.image)
            }
            if (t0 == 0L) t0 = f.timeNs
            if (n++ % every != 0 || n - 1 < first || n - 1 > last) return@forEachFrame
            val rot = f.rot?.let { r0 ->
                ROT_ERR?.let { e -> mul(com.x3dled.core.colorscan.CsMath.rodrigues(doubleArrayOf(Math.toRadians(e[0]), Math.toRadians(e[1]), 0.0)), r0) } ?: r0
            } ?: return@forEachFrame
            com.x3dled.core.flashlight.PassiveLocalizer.debugTruth =
                truth[n - 1]?.let { t -> doubleArrayOf(t[0], t[1], t[2], Math.toRadians(t[3])) }
            com.x3dled.core.flashlight.PassiveLocalizer.debugRanks = null
            turnDegPerSec = prevRot?.let { p -> Math.toDegrees(angleBetween(p, rot)) / ((f.timeNs - prevT) / 1e9).coerceAtLeast(1e-3) } ?: 0.0
            prevRot = rot
            prevT = f.timeNs
            // Where the beam would point now, from the state before this frame (the app's beam).
            val beamBefore = tracker.eye?.let { e -> beamTarget(e, tracker.yawRad, if (BEAM_TILT) tracker.tiltAt(f.timeNs) else null, rot) }
            val tw = System.nanoTime()
            val step = tracker.process(f.image, f.width, f.height, f.timeNs, rot, ::levels)
            wallMs += (System.nanoTime() - tw) / 1e6
            // How far this frame's update moved the beam (with the phone held as it was).
            if (beamBefore != null && step.accepted) {
                val after = beamTarget(tracker.eye!!, tracker.yawRad, if (BEAM_TILT) tracker.tiltAt(f.timeNs) else null, rot)
                val e = tracker.eye!!
                val dist = kotlin.math.sqrt(e[0] * e[0] + e[1] * e[1] + (e[2] - 0.9) * (e[2] - 0.9))
                beamMoves.add(Math.toDegrees(kotlin.math.sqrt((0 until 3).sumOf { (after[it] - beamBefore[it]) * (after[it] - beamBefore[it]) }) / dist))
            }
            // ...against where this frame's own fix says the camera looks.
            val seen = step.outcome.fix?.pose?.let { p ->
                val c = p.centre()
                val dist = kotlin.math.sqrt(c[0] * c[0] + c[1] * c[1] + (c[2] - 0.9) * (c[2] - 0.9))
                DoubleArray(3) { c[it] + dist * p.r[6 + it] }
            }
            if (beamBefore != null && seen != null && step.outcome.fix!!.inliers >= 40) {
                val e = tracker.eye!!
                val dist = kotlin.math.sqrt(e[0] * e[0] + e[1] * e[1] + (e[2] - 0.9) * (e[2] - 0.9))
                val errDeg = Math.toDegrees(kotlin.math.sqrt((0 until 3).sumOf { (beamBefore[it] - seen[it]) * (beamBefore[it] - seen[it]) }) / dist)
                beamErrs.add(errDeg)
                if (turnDegPerSec < 5) stillErrs.add(errDeg)
                if (System.getenv("PL_BEAMLOG") != null) {
                    val t = tracker.tiltAt(f.timeNs)
                    // Sideways: horizontal error across the line of sight (positive to the left as seen from the eye).
                    val hx = seen[0] - e[0]
                    val hy = seen[1] - e[1]
                    val hn = kotlin.math.hypot(hx, hy).coerceAtLeast(1e-6)
                    val side = ((beamBefore[0] - seen[0]) * -hy + (beamBefore[1] - seen[1]) * hx) / hn
                    val c = step.outcome.fix!!.pose.centre()
                    println(
                        "beamlog %.2f err=%.2f up=%+.2f side=%+.2f tilt=%+.2f,%+.2f d=%.2f h=%.2f yaw=%.2f turn=%.1f camh=%.2f camd=%.2f".format(
                            (f.timeNs - t0) / 1e9, errDeg, Math.toDegrees((beamBefore[2] - seen[2]) / dist), Math.toDegrees(side / dist),
                            Math.toDegrees(t[0]), Math.toDegrees(t[1]), kotlin.math.hypot(e[0], e[1]), e[2], Math.toDegrees(tracker.yawRad), turnDegPerSec,
                            c[2], kotlin.math.hypot(c[0], c[1])
                        )
                    )
                }
            }
            com.x3dled.core.flashlight.PassiveLocalizer.debugRanks?.let { r ->
                if (truth.containsKey(n - 1) && !step.accepted) {
                    seedRanks.merge(r[0], 1, Int::plus)
                    polRanks.merge(r[1], 1, Int::plus)
                }
            }
            if (TILT_SCAN && !step.accepted) tiltScan(diag, tracker.lastSpots, rot, lit(f.timeNs - 500_000_000L, f.timeNs - 30_000_000L))
            step.outcome.fix?.takeIf { it.inliers >= 40 }?.let { fx ->
                lastRaw?.let { (ly, lt) ->
                    yawSteps.add(Math.toDegrees(kotlin.math.abs(Math.IEEEremainder(fx.yawRad - ly, 2 * Math.PI))))
                    tiltSteps.add(Math.toDegrees(kotlin.math.hypot(fx.tilt[0] - lt[0], fx.tilt[1] - lt[1])))
                }
                lastRaw = fx.yawRad to fx.tilt
            } ?: run { lastRaw = null }
            dump?.let { dumpFrame(it, n - 1, f, tracker, step, cloud, meta, ::lit) }
            val line = tracker.csv(step, f.exposureUs)
            csv?.println("${f.timeNs},$line")
            if (step.accepted) fixes++
            if (step.outcome.searched) searched++
            totalMs += step.outcome.ms
            println("%7.2fs exp=%5dus %s".format((f.timeNs - t0) / 1e9, f.exposureUs, step.outcome))
        }
        csv?.close()
        val used = (n + every - 1) / every
        println("frames=$n used=$used fixes=$fixes searched=$searched mean=${"%.1f".format(totalMs / used.coerceAtLeast(1))} ms wall=${"%.1f".format(wallMs / used.coerceAtLeast(1))} ms")
        if (beamErrs.isNotEmpty()) {
            val b = beamErrs.sorted()
            println("beam error (deg, state before each fix vs its camera axis): n=${b.size} median=${"%.2f".format(b[b.size / 2])} p90=${"%.2f".format(b[(b.size * 9) / 10])} mean=${"%.2f".format(b.average())}")
            val sb = stillErrs.sorted()
            if (sb.isNotEmpty()) println("beam error while still (<5 deg/s): n=${sb.size} median=${"%.2f".format(sb[sb.size / 2])} p90=${"%.2f".format(sb[(sb.size * 9) / 10])} mean=${"%.2f".format(sb.average())}")
            val mv = beamMoves.sorted()
            println("beam moves per fix (deg): median=${"%.2f".format(mv[mv.size / 2])} p90=${"%.2f".format(mv[(mv.size * 9) / 10])} total=${"%.0f".format(mv.sum())}")
        }
        if (yawSteps.isNotEmpty()) {
            val y = yawSteps.sorted()
            val t = tiltSteps.sorted()
            println("raw fix steps (deg, consecutive fixes): heading median=${"%.2f".format(y[y.size / 2])} p90=${"%.2f".format(y[(y.size * 9) / 10])} mean=${"%.2f".format(y.average())}; tilt median=${"%.2f".format(t[t.size / 2])} p90=${"%.2f".format(t[(t.size * 9) / 10])} mean=${"%.2f".format(t.average())}")
        }
        if (truth.isNotEmpty()) println("missed truth frames: seed rank $seedRanks, polished rank $polRanks")
        tracker.scorer.close()
    }

    private val TILT_SCAN = System.getenv("PL_TILTSCAN") != null
    private val ROT_ERR = System.getenv("PL_ROTERR")?.split(",")?.map { it.toDouble() }

    /** Tuning experiments: PL_CFG="blend=0.3,yawBlend=0.1,..." overrides tracker settings. */
    private fun trackerConfigFromEnv(): com.x3dled.core.flashlight.PassiveTracker.Config {
        var c = com.x3dled.core.flashlight.PassiveTracker.Config()
        System.getenv("PL_CFG")?.split(",")?.filter { it.contains("=") }?.forEach { kv ->
            val (k, v) = kv.split("=")
            val d = v.toDouble()
            c = when (k) {
                "blend" -> c.copy(blend = d)
                "yawBlend" -> c.copy(yawBlend = d)
                "tiltBlend" -> c.copy(tiltBlend = d)
                "tiltFadeSec" -> c.copy(tiltFadeSec = d)
                "minBright" -> c.copy(minBright = d.toInt())
                "cycle" -> c.copy(searchPitchCycle = d > 0)
                "brightShare" -> c.copy(brightShare = d)
                "minBrightRatio" -> c.copy(minBrightRatio = d)
                else -> error("unknown setting $k")
            }
        }
        return c
    }
    private fun locConfigFromEnv(c0: com.x3dled.core.flashlight.PassiveLocalizer.Config): com.x3dled.core.flashlight.PassiveLocalizer.Config {
        var c = c0
        System.getenv("PL_LOC")?.split(",")?.filter { it.contains("=") }?.forEach { kv ->
            val (k, v) = kv.split("=")
            if (k == "refineGates") {
                c = c.copy(refineGatesPx = v.split(":").map { it.toDouble() }.toDoubleArray())
                return@forEach
            }
            val d = v.toDouble()
            c = when (k) {
                "finishTilts" -> c.copy(finishTilts = d.toInt())
                "finishTiltDeg" -> c.copy(finishTiltDeg = d)
                "finishTiltRings" -> c.copy(finishTiltRings = d.toInt())
                "tiltSeeds" -> c.copy(tiltSeeds = d.toInt())
                "minDist" -> c.copy(minDist = d)
                "houghDistMin" -> c.copy(houghDistMin = d)
                "houghBackM" -> c.copy(houghBackM = d)
                "houghSpanMarginDeg" -> c.copy(houghSpanMarginDeg = d)
                "houghInnerFrac" -> c.copy(houghInnerFrac = d)
                "coneMarginM" -> c.copy(coneMarginM = d)
                else -> error("unknown setting $k")
            }
        }
        return c
    }
    private val BEAM_TILT = System.getenv("PL_BEAM_NOTILT") == null

    private fun angleBetween(a: DoubleArray, b: DoubleArray): Double {
        val tr = (0 until 3).sumOf { i -> (0 until 3).sumOf { k -> a[3 * k + i] * b[3 * k + i] } }
        return kotlin.math.acos(((tr - 1) / 2).coerceIn(-1.0, 1.0))
    }

    /**
     * Where the beam's axis meets the tree's distance: from [eye], along the sensor's camera axis
     * ([rot], corrected by [tilt]) turned by [yaw] into the tree frame (as FlashlightPose).
     */
    private fun beamTarget(eye: DoubleArray, yaw: Double, tilt: DoubleArray?, rot: DoubleArray): DoubleArray {
        val r = if (tilt == null) rot else mul(com.x3dled.core.colorscan.CsMath.rodrigues(tilt), rot)
        val gx = -r[2]
        val gy = -r[5]
        val gz = -r[8]
        val dx = kotlin.math.cos(yaw) * gx - kotlin.math.sin(yaw) * gy
        val dy = kotlin.math.sin(yaw) * gx + kotlin.math.cos(yaw) * gy
        val dist = kotlin.math.sqrt(eye[0] * eye[0] + eye[1] * eye[1] + (eye[2] - 0.9) * (eye[2] - 0.9))
        return doubleArrayOf(eye[0] + dist * dx, eye[1] + dist * dy, eye[2] + dist * gz)
    }

    /** Diagnostic: would the frame be found with the sensor's tilt a few degrees off? */
    private fun tiltScan(loc: com.x3dled.core.flashlight.PassiveLocalizer, spots: com.x3dled.core.flashlight.Spots, rot: DoubleArray, lit: BooleanArray?) {
        val res = StringBuilder("  tiltscan:")
        for (ax in doubleArrayOf(-4.0, -2.0, 0.0, 2.0, 4.0)) for (ay in doubleArrayOf(-4.0, -2.0, 0.0, 2.0, 4.0)) {
            val a = Math.toRadians(ax)
            val b = Math.toRadians(ay)
            val rx = doubleArrayOf(1.0, 0.0, 0.0, 0.0, kotlin.math.cos(a), -kotlin.math.sin(a), 0.0, kotlin.math.sin(a), kotlin.math.cos(a))
            val ry = doubleArrayOf(kotlin.math.cos(b), 0.0, kotlin.math.sin(b), 0.0, 1.0, 0.0, -kotlin.math.sin(b), 0.0, kotlin.math.cos(b))
            val r2 = mul(mul(rot, rx), ry)
            val o = loc.locate(spots, r2, lit)
            res.append(" (%+.0f,%+.0f)%d/%d%s".format(ax, ay, o.inliers, o.inTree, o.fix?.let { "*" + it.eye.joinToString(",", "[", "]") { v -> "%.2f".format(v) } + "%.1f".format(Math.toDegrees(it.yawRad)) } ?: ""))
        }
        println(res)
    }

    private fun transpose(a: DoubleArray) = DoubleArray(9) { a[3 * (it % 3) + it / 3] }

    /** Rotation vector of a rotation matrix. */
    private fun rotLog(r: DoubleArray): DoubleArray {
        val c = ((r[0] + r[4] + r[8] - 1) / 2).coerceIn(-1.0, 1.0)
        val th = kotlin.math.acos(c)
        val k = if (th < 1e-9) 0.5 else th / (2 * kotlin.math.sin(th))
        return doubleArrayOf((r[7] - r[5]) * k, (r[2] - r[6]) * k, (r[3] - r[1]) * k)
    }

    private fun mul(a: DoubleArray, b: DoubleArray) = DoubleArray(9) { k -> (0 until 3).sumOf { a[3 * (k / 3) + it] * b[3 * it + k % 3] } }

    /**
     * Writes `<n>.pgm` (the frame), `<n>_spots.csv` (x, y, peak in full-res pixels) and, when the
     * localizer had a best pose, `<n>_proj.csv` (LED index, lit, x, y) for overlays.
     */
    private fun dumpFrame(
        dir: File,
        n: Int,
        f: FlashlightRecording.Frame,
        tracker: PassiveTracker,
        step: PassiveTracker.Step,
        cloud: com.x3dled.core.model.LedCloud,
        meta: FlashlightRecording.Meta,
        lit: (Long, Long) -> BooleanArray?
    ) {
        val tag = "%04d".format(n)
        File(dir, "$tag.pgm").outputStream().use { o ->
            o.write("P5\n${f.width} ${f.height}\n255\n".toByteArray())
            o.write(f.image, 0, f.width * f.height)
        }
        val s = tracker.lastSpots
        File(dir, "${tag}_spots.csv").printWriter().use { w ->
            for (k in 0 until s.count) w.println("${s.x[k]},${s.y[k]},${s.peak[k]}")
        }
        val pose = step.outcome.best ?: return
        File(dir, "${tag}_pose.txt").writeText((pose.r.toList() + pose.t.toList()).joinToString(" ") + "\n")
        val mask = lit(f.timeNs - 500_000_000L, f.timeNs - 30_000_000L)
        val fx = meta.fullWidth / (2.0 * meta.tanHalfX)
        val fy = meta.fullHeight / (2.0 * meta.tanHalfY)
        File(dir, "${tag}_proj.csv").printWriter().use { w ->
            for ((k, led) in cloud.leds.withIndex()) {
                val q = pose.project(doubleArrayOf(led.x, led.y, led.z)) ?: continue
                val on = mask == null || (k < mask.size && mask[k])
                w.println("$k,${if (on) 1 else 0},${q[0] * fx + meta.fullWidth / 2.0},${q[1] * fy + meta.fullHeight / 2.0}")
            }
        }
    }
}
