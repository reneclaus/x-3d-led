package com.x3dled.core.cli

import com.x3dled.core.colorscan.ColorCodeDecoder
import com.x3dled.core.colorscan.ColorScanSession
import com.x3dled.core.colorscan.ColorScanSolve
import com.x3dled.core.colorscan.ColorScanTreeFrame
import com.x3dled.core.colorscan.ScanKeyframes
import com.x3dled.core.colorscan.TakeReplay
import com.x3dled.core.colorscan.TreeSolve
import java.io.File

/**
 * Runs the Kotlin colour-scan pipeline on recorded scan takes (several are merged into one
 * reconstruction) and writes `{led: [x, y, z]}` JSON in the SfM frame (arbitrary scale), for
 * parity checks against `python -m sim.colorscan`.
 *
 * `./gradlew :core:runColorScan --args="<take_dir> [<take_dir> ...] --out positions.json [--tree-out cloud.json] [--dump diag.json]
 * [--keyframes-in tree.kfs] [--keyframes-out tree.kfs] [--max-keyframes N]"`
 * (`--dump` writes keyframe observations, poses, track ids and accepted windows for offline
 * diagnosis; `--tree-out` writes the tree-frame [com.x3dled.core.model.LedCloud]: metres, z up, gaps filled;
 * `--keyframes-in` adds the takes to a tree's stored [ScanKeyframes] like a rescan on the phone,
 * and `--keyframes-out` writes the combined keyframes)
 */
object ColorScanMain {
    @JvmStatic
    fun main(args: Array<String>) {
        val takes = ArrayList<File>()
        var out: File? = null
        var treeOut: File? = null
        var dump: File? = null
        var keyframesIn: File? = null
        var keyframesOut: File? = null
        var maxKeyframes = ScanKeyframes.MAX_KEYFRAMES
        var i = 0
        while (i < args.size) {
            if (args[i] == "--keyframes-in") {
                keyframesIn = File(args[i + 1])
                i += 2
            } else if (args[i] == "--keyframes-out") {
                keyframesOut = File(args[i + 1])
                i += 2
            } else if (args[i] == "--max-keyframes") {
                maxKeyframes = args[i + 1].toInt()
                i += 2
            } else if (args[i] == "--out") {
                out = File(args[i + 1])
                i += 2
            } else if (args[i] == "--dump") {
                dump = File(args[i + 1])
                i += 2
            } else if (args[i] == "--tree-out") {
                treeOut = File(args[i + 1])
                i += 2
            } else {
                takes.add(File(args[i]))
                i++
            }
        }
        require(takes.isNotEmpty()) { "usage: ColorScanMain <take_dir>... [--out file]" }
        val t0 = System.nanoTime()
        val noImu = System.getProperty("colorscan.noImu") != null
        var kfs: ScanKeyframes? = keyframesIn?.let { ScanKeyframes.read(it) }
        kfs?.let { println("${keyframesIn!!.name}: ${it.takes} takes, ${it.keyframes.size} keyframes, ${it.needViews.size} LEDs need views") }
        val firstTake = kfs?.takes ?: 0
        val kfTracks = HashMap<Long, IntArray>()
        val kfTimes = HashMap<Long, Long>()
        val identLogs = ArrayList<List<LongArray>>()
        val scoredLogs = ArrayList<Map<Int, Int>>()
        for ((ti, dir) in takes.withIndex()) {
            val replay = TakeReplay(dir)
            val ledCount = TakeReplay.ledCount(dir)
            kfs?.let { require(it.ledCount == ledCount) { "${dir.name} has $ledCount LEDs, the keyframes ${it.ledCount}" } }
            val session = ColorScanSession(
                ledCount,
                ColorScanSession.Config(
                    decoder = ColorCodeDecoder.Config(countTrackWindows = dump != null),
                    logIdentifications = dump != null,
                    priorCaptured = kfs?.let { k -> (0 until k.ledCount).toSet() - k.needViews }.orEmpty()
                )
            )
            replay.run(session, useImu = !noImu)
            val base = (firstTake + ti) * ScanKeyframes.TAKE_ID_STRIDE
            val tr = HashMap<Long, IntArray>()
            val take = session.keyframes(tr)
            for ((id, t) in tr) kfTracks[base + id] = t
            for ((id, t) in session.keyframeTimes()) kfTimes[base + id] = t
            identLogs.add(session.identLog)
            scoredLogs.add(session.decoder.trackWindowsScored)
            println(
                "${dir.name}: identified ${session.identifiedLedCount} LEDs, latency " +
                    "${session.decoder.latencyMs} ms (locked ${session.decoder.latencyLocked}), " +
                    "windows ${session.decoder.windowsAccepted}/${session.decoder.windowsScored}, " +
                    "keyframes ${take.size}"
            )
            val cov = session.coverageCounts()
            println(
                "  coverage: captured ${cov[ColorScanSession.CAPTURED]}, weak ${cov[ColorScanSession.WEAK]}, " +
                    "unseen ${cov[ColorScanSession.UNSEEN]}; not captured: " +
                    (0 until session.ledCount).filter { session.coverage(it) != ColorScanSession.CAPTURED }
                        .map { "$it(%.0f)".format(session.viewSpreadDeg(it)) }
            )
            val gravity = HashMap<Long, DoubleArray>()
            val grv = replay.gameRotationVectors()
            if (grv.isNotEmpty() && !noImu) {
                val ts = LongArray(grv.size) { grv[it].first }
                for ((id, t) in session.keyframeTimes()) {
                    var j = java.util.Arrays.binarySearch(ts, t).let { if (it < 0) -it - 1 else it }.coerceIn(0, ts.size - 1)
                    if (j > 0 && kotlin.math.abs(ts[j - 1] - t) < kotlin.math.abs(ts[j] - t)) j--
                    if (kotlin.math.abs(ts[j] - t) < 50_000_000L) {
                        gravity[id] = ColorScanTreeFrame.gravityUpCamera(grv[j].second, replay.sensorOrientation)
                    }
                }
            }
            kfs = kfs?.plusTake(take, gravity, replay.fxPixels(), maxKeyframes)
                ?: ScanKeyframes.firstTake(ledCount, replay.sensorOrientation, take, gravity, replay.fxPixels())
        }
        val all = kfs!!
        val ledCount = all.ledCount
        val t1 = System.nanoTime()
        val solved = TreeSolve.solve(all)
        val r = solved.result
        val keyframes = all.solveInput()
        println("not reconstructed: ${(0 until ledCount).filter { it !in r.points }}")
        println("strand-assisted: ${r.strandAssisted.sorted()}")
        println(
            "sfm: ok=${r.ok} registered ${r.registered}/${r.keyframes} keyframes, " +
                "${r.points.size} LEDs, residual px p50 ${r.residualP50Px}; " +
                "decode ${(t1 - t0) / 1e9} s, sfm ${r.seconds} s"
        )
        out?.writeText(
            r.points.entries.sortedBy { it.key }.joinToString(",", "{", "}") { (k, v) ->
                "\"$k\": [${v[0]}, ${v[1]}, ${v[2]}]"
            }
        )
        if (dump != null) {
            // Keyframe observations (normalised coordinates), poses and points, for offline diagnosis.
            dump.printWriter().use { w ->
                w.print("{\"fx\": ${all.fxPixels}, \"keyframes\": [")
                keyframes.forEachIndexed { k, (id, leds, xn) ->
                    if (k > 0) w.print(",")
                    w.print("{\"id\": $id, \"leds\": ${leds.joinToString(",", "[", "]")}, \"xn\": ${xn.joinToString(",", "[", "]")}")
                    w.print(", \"tNs\": ${kfTimes[id]}")
                    kfTracks[id]?.let { w.print(", \"tracks\": ${it.joinToString(",", "[", "]")}") }
                    r.poses[id]?.let { p -> w.print(", \"r\": ${p.r.joinToString(",", "[", "]")}, \"t\": ${p.t.joinToString(",", "[", "]")}") }
                    w.print("}")
                }
                w.print("], \"points\": {")
                w.print(r.points.entries.joinToString(",") { (k, v) -> "\"$k\": [${v[0]}, ${v[1]}, ${v[2]}]" })
                w.print("}, \"identifications\": [")
                w.print(
                    identLogs.withIndex().flatMap { (ti, l) ->
                        l.map { "[${(firstTake + ti) * ScanKeyframes.TAKE_ID_STRIDE + it[0]},${it[1]},${it[2]},${it[3]},${it[4]}]" }
                    }.joinToString(",")
                )
                w.print("], \"trackScored\": [")
                w.print(scoredLogs.joinToString(",") { m -> m.entries.joinToString(",", "{", "}") { "\"${it.key}\": ${it.value}" } })
                w.print("]}")
            }
        }
        val al = solved.alignment
        if (al != null) {
            println(
                "tree frame: up ${al.up.toList()} by ${al.upMethod} (vs previous estimate ${al.upDisagreementDeg} deg), " +
                    "scale ${al.scale} m/unit by ${al.scaleMethod}"
            )
        }
        val cloud = solved.cloud
        if (cloud != null) {
            println("cloud: measured ${cloud.measuredCount}, interpolated ${cloud.interpolatedCount}, unseen ${cloud.unseenCount}")
            treeOut?.writeText(com.x3dled.core.model.LedCloud.jsonFormat.encodeToString(com.x3dled.core.model.LedCloud.serializer(), cloud))
        }
        println("need views: ${solved.keyframes.needViews.sorted()}")
        keyframesOut?.let {
            solved.keyframes.write(it)
            println("keyframes: ${solved.keyframes.takes} takes, ${solved.keyframes.keyframes.size} keyframes -> $it (${it.length() / 1024} KiB)")
        }
    }
}
