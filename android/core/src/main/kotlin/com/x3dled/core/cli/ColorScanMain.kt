package com.x3dled.core.cli

import com.x3dled.core.colorscan.ColorCodeDecoder
import com.x3dled.core.colorscan.ColorScanSession
import com.x3dled.core.colorscan.ColorScanSolve
import com.x3dled.core.colorscan.ColorScanTreeFrame
import com.x3dled.core.colorscan.LabTakeReplay
import java.io.File

/**
 * Runs the Kotlin colour-scan pipeline on capture-lab takes (several are merged into one
 * reconstruction) and writes `{led: [x, y, z]}` JSON in the SfM frame (arbitrary scale), for
 * parity checks against `python -m sim.colorscan`.
 *
 * `./gradlew :core:runColorScan --args="<take_dir> [<take_dir> ...] --out positions.json [--tree-out cloud.json] [--dump diag.json]"`
 * (`--dump` writes keyframe observations, poses, track ids and accepted windows for offline
 * diagnosis; `--tree-out` writes the tree-frame [com.x3dled.core.model.LedCloud]: metres, z up, gaps filled)
 */
object ColorScanMain {
    @JvmStatic
    fun main(args: Array<String>) {
        val takes = ArrayList<File>()
        var out: File? = null
        var treeOut: File? = null
        var dump: File? = null
        var i = 0
        while (i < args.size) {
            if (args[i] == "--out") {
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
        val fxs = ArrayList<Double>()
        var sensorOrientation = 90
        var ledCount = 0
        val gravity = HashMap<Long, DoubleArray>()
        val keyframes = ArrayList<Triple<Long, IntArray, DoubleArray>>()
        val kfTracks = HashMap<Long, IntArray>()
        val kfTimes = HashMap<Long, Long>()
        val identLogs = ArrayList<List<LongArray>>()
        val scoredLogs = ArrayList<Map<Int, Int>>()
        for ((ti, dir) in takes.withIndex()) {
            val replay = LabTakeReplay(dir)
            sensorOrientation = replay.sensorOrientation
            ledCount = maxOf(ledCount, LabTakeReplay.ledCount(dir))
            val session = ColorScanSession(
                LabTakeReplay.ledCount(dir),
                ColorScanSession.Config(
                    decoder = ColorCodeDecoder.Config(countTrackWindows = dump != null),
                    trackerMaxGap = if (replay.highSpeed) 6 else 3,
                    logIdentifications = dump != null
                )
            )
            replay.run(session, useImu = System.getProperty("colorscan.noImu") == null)
            fxs.add(replay.fxPixels())
            val tr = HashMap<Long, IntArray>()
            val kfs = session.keyframes(tr)
            for ((id, t) in tr) kfTracks[ti * 1_000_000L + id] = t
            for ((id, t) in session.keyframeTimes()) kfTimes[ti * 1_000_000L + id] = t
            identLogs.add(session.identLog)
            scoredLogs.add(session.decoder.trackWindowsScored)
            println(
                "${dir.name}: identified ${session.identifiedLedCount} LEDs, latency " +
                    "${session.decoder.latencyMs} ms (locked ${session.decoder.latencyLocked}), " +
                    "windows ${session.decoder.windowsAccepted}/${session.decoder.windowsScored}, " +
                    "keyframes ${kfs.size}"
            )
            val cov = session.coverageCounts()
            println(
                "  coverage: captured ${cov[ColorScanSession.CAPTURED]}, weak ${cov[ColorScanSession.WEAK]}, " +
                    "unseen ${cov[ColorScanSession.UNSEEN]}; not captured: " +
                    (0 until session.ledCount).filter { session.coverage(it) != ColorScanSession.CAPTURED }
                        .map { "$it(%.0f)".format(session.viewSpreadDeg(it)) }
            )
            for ((id, leds, xn) in kfs) keyframes.add(Triple(ti * 1_000_000L + id, leds, xn))
            val grv = replay.gameRotationVectors()
            if (grv.isNotEmpty()) {
                val ts = LongArray(grv.size) { grv[it].first }
                for ((id, t) in session.keyframeTimes()) {
                    var j = java.util.Arrays.binarySearch(ts, t).let { if (it < 0) -it - 1 else it }.coerceIn(0, ts.size - 1)
                    if (j > 0 && kotlin.math.abs(ts[j - 1] - t) < kotlin.math.abs(ts[j] - t)) j--
                    if (kotlin.math.abs(ts[j] - t) < 50_000_000L) {
                        gravity[ti * 1_000_000L + id] = ColorScanTreeFrame.gravityUpCamera(grv[j].second, replay.sensorOrientation)
                    }
                }
            }
        }
        val t1 = System.nanoTime()
        val r = ColorScanSolve.solve(keyframes, fxs.sorted()[fxs.size / 2])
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
                w.print("{\"fx\": ${fxs.sorted()[fxs.size / 2]}, \"keyframes\": [")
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
                        l.map { "[${ti * 1_000_000L + it[0]},${it[1]},${it[2]},${it[3]},${it[4]}]" }
                    }.joinToString(",")
                )
                w.print("], \"trackScored\": [")
                w.print(scoredLogs.joinToString(",") { m -> m.entries.joinToString(",", "{", "}") { "\"${it.key}\": ${it.value}" } })
                w.print("]}")
            }
        }
        if (treeOut != null && r.ok) {
            val upCam = doubleArrayOf(if (sensorOrientation == 270) 1.0 else -1.0, 0.0, 0.0)
            val noImu = System.getProperty("colorscan.noImu") != null
            val al = ColorScanTreeFrame.align(r, upCam, gravityUpCam = if (noImu) emptyMap() else gravity)
            println(
                "tree frame: up ${al.up.toList()} by ${al.upMethod} (vs previous estimate ${al.upDisagreementDeg} deg), " +
                    "scale ${al.scale} m/unit by ${al.scaleMethod}"
            )
            val cloud = ColorScanTreeFrame.toLedCloud(r, al, ledCount, "colorscan")
            println("cloud: measured ${cloud.measuredCount}, interpolated ${cloud.interpolatedCount}, unseen ${cloud.unseenCount}")
            treeOut.writeText(com.x3dled.core.model.LedCloud.jsonFormat.encodeToString(com.x3dled.core.model.LedCloud.serializer(), cloud))
        }
    }
}
