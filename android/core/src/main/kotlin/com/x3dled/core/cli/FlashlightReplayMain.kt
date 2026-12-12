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
    fun main(args: Array<String>) {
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
                cloud, meta.camera, meta.fullWidth, meta.fullHeight, meta.step, CpuPoseScorer(threads),
                localizerConfig = com.x3dled.core.flashlight.PassiveLocalizer.Config(houghThreads = houghThreads)
            )
        val diag by lazy { com.x3dled.core.flashlight.PassiveLocalizer(cloud, com.x3dled.core.flashlight.CameraGeometry(meta.camera), meta.fullWidth, meta.fullHeight) }
        val csv = out?.printWriter()?.also { it.println(FlashlightRecording.OUTCOME_HEADER) }
        var n = 0
        var fixes = 0
        var searched = 0
        var totalMs = 0.0
        var wallMs = 0.0
        var t0 = 0L
        FlashlightRecording.forEachFrame(d) { f ->
            if (t0 == 0L) t0 = f.timeNs
            if (n++ % every != 0 || n - 1 < first || n - 1 > last) return@forEachFrame
            val rot = f.rot ?: return@forEachFrame
            com.x3dled.core.flashlight.PassiveLocalizer.debugTruth =
                truth[n - 1]?.let { t -> doubleArrayOf(t[0], t[1], t[2], Math.toRadians(t[3])) }
            com.x3dled.core.flashlight.PassiveLocalizer.debugRanks = null
            val tw = System.nanoTime()
            val step = tracker.process(f.image, f.width, f.height, f.timeNs, rot, ::levels)
            wallMs += (System.nanoTime() - tw) / 1e6
            com.x3dled.core.flashlight.PassiveLocalizer.debugRanks?.let { r ->
                if (truth.containsKey(n - 1) && !step.accepted) {
                    seedRanks.merge(r[0], 1, Int::plus)
                    polRanks.merge(r[1], 1, Int::plus)
                }
            }
            if (TILT_SCAN && !step.accepted) tiltScan(diag, tracker.lastSpots, rot, lit(f.timeNs - 500_000_000L, f.timeNs - 30_000_000L))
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
        if (truth.isNotEmpty()) println("missed truth frames: seed rank $seedRanks, polished rank $polRanks")
        tracker.scorer.close()
    }

    private val TILT_SCAN = System.getenv("PL_TILTSCAN") != null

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
