package com.x3dled.app.bench

import com.x3dled.app.playback.GlPoseScorer
import com.x3dled.core.cli.FlashlightReplayMain
import com.x3dled.core.flashlight.CpuPoseScorer
import com.x3dled.core.flashlight.HoughCheck
import com.x3dled.core.flashlight.HybridPoseScorer

/**
 * Replays a flashlight recording on the phone with the GPU scorer and Hough voter, as the app
 * runs them. Debug builds only:
 * `adb shell CLASSPATH=/data/local/tmp/app-debug.apk app_process / com.x3dled.app.bench.HoughBench [--check] <rec> [replay args]`
 * `--check` also votes on the CPU and counts the cells where the two differ.
 */
object HoughBench {
    @JvmStatic
    fun main(args: Array<String>) {
        val check = args.contains("--check")
        val minBig = args.indexOf("--min-big").takeIf { it >= 0 }?.let { args[it + 1].toInt() } ?: 300
        val rest = args.filterIndexed { i, a -> a != "--check" && a != "--min-big" && (i == 0 || args[i - 1] != "--min-big") }.toTypedArray()
        val gpu = GlPoseScorer.create() ?: error("no GPU scorer")
        HoughCheck.enabled = check
        FlashlightReplayMain.run(rest, HybridPoseScorer(gpu, CpuPoseScorer(1), minBig))
        // The last search's vote again, back to back: GPU against CPU once the clocks are up.
        HoughCheck.lastJob?.let { job ->
            // The replay closed its scorer.
            val gpu = GlPoseScorer.create() ?: error("no GPU scorer")
            val out = com.x3dled.core.flashlight.HoughResult(job.cells)
            val cpu = com.x3dled.core.flashlight.CpuHoughVoter()
            fun timeMin(n: Int, f: () -> Unit): Double {
                var best = Double.MAX_VALUE
                repeat(n) {
                    val t = System.nanoTime()
                    f()
                    best = minOf(best, (System.nanoTime() - t) / 1e6)
                }
                return best
            }
            repeat(2) {
                val g1 = timeMin(40) { gpu.vote(job, out) }
                val c1 = timeMin(10) { cpu.vote(job, out) }
                println("vote x${job.cells} cells (hint ${job.hintBin}, len ${job.len}) min: gpu %.2f ms, cpu %.2f ms".format(g1, c1))
            }
            // A full search of the same frame, with its heading window.
            val wide = com.x3dled.core.flashlight.HoughJob(
                job.nSpots, job.te, job.bs, job.nLeds, job.leds, DoubleArray(120) { it * 3.0 * Math.PI / 180 }, job.dists, job.firstRow,
                job.nH, job.hMin, job.hStep, job.nY, job.yawStep, job.hintBin, 10, job.nbr, job.backM
            )
            val outW = com.x3dled.core.flashlight.HoughResult(wide.cells)
            repeat(2) {
                val g1 = timeMin(20) { gpu.vote(wide, outW) }
                val c1 = timeMin(5) { cpu.vote(wide, outW) }
                println("vote x${wide.cells} cells (hint ${wide.hintBin}, len ${wide.len}) min: gpu %.2f ms, cpu %.2f ms".format(g1, c1))
            }
            // An open search of the same frame.
            val open = com.x3dled.core.flashlight.HoughJob(
                job.nSpots, job.te, job.bs, job.nLeds, job.leds, DoubleArray(120) { it * 3.0 * Math.PI / 180 }, job.dists, job.firstRow,
                job.nH, job.hMin, job.hStep, job.nY, job.yawStep, -1, job.nY, job.nbr, job.backM
            )
            val out2 = com.x3dled.core.flashlight.HoughResult(open.cells)
            println("spots ${job.nSpots} leds ${job.nLeds}")
            for (round in 0 until 3) {
                val tg = System.nanoTime()
                repeat(10) { gpu.vote(open, out2) }
                val tc = System.nanoTime()
                repeat(3) { cpu.vote(open, out2) }
                val te = System.nanoTime()
                println("open vote x${open.cells} cells: gpu %.1f ms, cpu %.1f ms".format((tc - tg) / 10e6, (te - tc) / 3e6))
            }
        }
        if (check) {
            val s = HoughCheck.stats
            println("hough check: ${s[0]} cells, ${s[1]} scores off by more than 1, ${s[2]} best bins different")
        }
    }
}
