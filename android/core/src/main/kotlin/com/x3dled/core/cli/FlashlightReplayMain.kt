package com.x3dled.core.cli

import com.x3dled.core.flashlight.CpuPoseScorer
import com.x3dled.core.flashlight.FlashlightRecording
import com.x3dled.core.flashlight.PassiveTracker
import java.io.File

/**
 * Replays a flashlight recording (see [FlashlightRecording]) through the same [PassiveTracker] the
 * phone runs and prints what it finds per frame, then a summary.
 *
 * `./gradlew :core:runFlashlightReplay --args="<recording_dir> [--every N] [--out outcomes.csv]"`
 */
object FlashlightReplayMain {
    @JvmStatic
    fun main(args: Array<String>) {
        var dir: File? = null
        var every = 1
        var out: File? = null
        var i = 0
        while (i < args.size) {
            when (args[i]) {
                "--every" -> every = args[++i].toInt()
                "--out" -> out = File(args[++i])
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

        fun lit(fromNs: Long, toNs: Long): BooleanArray? {
            if (sent.isEmpty()) return null
            var hi = java.util.Arrays.binarySearch(times, toNs).let { if (it < 0) -it - 2 else it }
            if (hi < 0) return null
            val mask = BooleanArray(cloud.ledCount)
            while (hi >= 0) {
                val f = sent[hi].rgb
                for (k in 0 until minOf(cloud.ledCount, f.size / 3)) {
                    if ((f[3 * k].toInt() and 0xFF) >= 6 || (f[3 * k + 1].toInt() and 0xFF) >= 6 || (f[3 * k + 2].toInt() and 0xFF) >= 6) mask[k] = true
                }
                if (times[hi] <= fromNs) break
                hi--
            }
            return mask
        }

        val tracker = PassiveTracker(cloud, meta.camera, meta.fullWidth, meta.fullHeight, meta.step, CpuPoseScorer())
        val csv = out?.printWriter()?.also { it.println(FlashlightRecording.OUTCOME_HEADER) }
        var n = 0
        var fixes = 0
        var searched = 0
        var totalMs = 0.0
        var t0 = 0L
        FlashlightRecording.forEachFrame(d) { f ->
            if (t0 == 0L) t0 = f.timeNs
            if (n++ % every != 0) return@forEachFrame
            val rot = f.rot ?: return@forEachFrame
            val step = tracker.process(f.image, f.width, f.height, f.timeNs, rot, ::lit)
            val line = tracker.csv(step, f.exposureUs)
            csv?.println("${f.timeNs},$line")
            if (step.accepted) fixes++
            if (step.outcome.searched) searched++
            totalMs += step.outcome.ms
            println("%7.2fs exp=%5dus %s".format((f.timeNs - t0) / 1e9, f.exposureUs, step.outcome))
        }
        csv?.close()
        val used = (n + every - 1) / every
        println("frames=$n used=$used fixes=$fixes searched=$searched mean=${"%.1f".format(totalMs / used.coerceAtLeast(1))} ms")
        tracker.scorer.close()
    }
}
