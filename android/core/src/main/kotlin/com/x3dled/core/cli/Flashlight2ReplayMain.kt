package com.x3dled.core.cli

import com.x3dled.core.flashlight.CpuPoseScorer
import com.x3dled.core.flashlight2.Flashlight2Engine
import com.x3dled.core.flashlight2.Flashlight2Recording
import com.x3dled.core.flashlight2.InlineSearchRunner
import com.x3dled.core.flashlight2.LocalSearch
import java.io.File

/**
 * Replays a Flashlight2 recording from the phone (`files/flashlight/rec2_*`, made with the Play
 * page's Record switch) through the engine on this machine: the same spots, rotation readings
 * and sent frames, so tracking changes can be tried on real sessions. Prints a line per second
 * and a summary; the phone's own outcomes are in the recording's `outcomes.csv`.
 *
 * Usage: `<recordingDir> [--orientation 90] [--search-delay ms] [--verbose]`
 */
object Flashlight2ReplayMain {
    @JvmStatic
    fun main(args: Array<String>) {
        if (args.isEmpty()) {
            System.err.println("usage: Flashlight2ReplayMain <recordingDir> [--orientation 90] [--search-delay ms] [--verbose]")
            return
        }
        val dir = File(args[0])
        var orientation = 90
        var delayMs = 100.0
        var verbose = false
        var i = 1
        while (i < args.size) {
            when (args[i]) {
                "--orientation" -> orientation = args[++i].toInt()
                "--search-delay" -> delayMs = args[++i].toDouble()
                "--verbose" -> verbose = true
                else -> error("unknown option ${args[i]}")
            }
            i++
        }
        val cloud = Flashlight2Recording.readTree(dir)
        val shown = Flashlight2Recording.readShown(dir)
        val inline = InlineSearchRunner(LocalSearch(cloud, orientation) { CpuPoseScorer(1) }, (delayMs * 1e6).toLong())
        val engine = Flashlight2Engine(cloud, orientation, inline)
        var frames = 0
        var fixes = 0
        var tracked = 0
        var inliers = 0L
        var ms = 0.0
        var t0 = 0L
        var lastPrint = 0L
        val modes = HashMap<Flashlight2Engine.Mode, Int>()
        val reasons = HashMap<String, Int>()
        Flashlight2Recording.forEachFrame(dir) { fr ->
            val f = fr.toSpotFrame()
            if (t0 == 0L) t0 = f.timeNs
            val out = engine.onFrame(f, shown)
            frames++
            ms += out.ms
            modes[out.mode] = (modes[out.mode] ?: 0) + 1
            if (out.fixed) fixes++
            out.track?.let { tr ->
                if (tr.accepted) {
                    tracked++
                    inliers += tr.inliers
                } else {
                    reasons[tr.reason] = (reasons[tr.reason] ?: 0) + 1
                }
            }
            if (verbose && f.timeNs - lastPrint > 1_000_000_000L) {
                lastPrint = f.timeNs
                val e = out.eye
                println(
                    "t=%.1f spots=%d mode=%s inl=%d carried=%d rms=%.2f eye=%s latency=%.0f gate=%s".format(
                        (f.timeNs - t0) / 1e9, f.n, out.mode, out.track?.inliers ?: 0, out.track?.carried ?: 0, out.track?.rmsPx ?: 0.0,
                        e?.joinToString(",") { "%.2f".format(it) } ?: "-", engine.latency.latencyNs / 1e6, engine.gate.active
                    )
                )
            }
        }
        println(
            "%s: frames %d, fixes %d (%.0f%%), tracked %d, mean inliers %.0f, searches %d, latency %.0f ms, colour gate %s, track %.2f ms/frame".format(
                dir.name, frames, fixes, 100.0 * fixes / frames.coerceAtLeast(1), tracked, inliers.toDouble() / tracked.coerceAtLeast(1),
                inline.searches, engine.latency.latencyNs / 1e6, engine.gate.active, ms / frames.coerceAtLeast(1)
            )
        )
        println("modes: $modes")
        println("rejected: $reasons")
        engine.close()
    }
}
