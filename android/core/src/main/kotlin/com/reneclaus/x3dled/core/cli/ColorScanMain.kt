package com.reneclaus.x3dled.core.cli

import com.reneclaus.x3dled.core.colorscan.ColorCalibration
import com.reneclaus.x3dled.core.colorscan.ColorCodeDecoder
import com.reneclaus.x3dled.core.colorscan.ColorScanSession
import com.reneclaus.x3dled.core.colorscan.ColorScanSolve
import com.reneclaus.x3dled.core.colorscan.ColorScanTreeFrame
import com.reneclaus.x3dled.core.colorscan.LiveMapper
import com.reneclaus.x3dled.core.colorscan.ScanKeyframes
import com.reneclaus.x3dled.core.colorscan.TakeReplay
import com.reneclaus.x3dled.core.colorscan.TreeSolve
import java.io.File
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * Runs the Kotlin color-scan pipeline on recorded scan takes (several are merged into one
 * reconstruction) and writes `{led: [x, y, z]}` JSON in the SfM frame (arbitrary scale), for
 * parity checks against `python -m sim.colorscan`.
 *
 * `./gradlew :core:runColorScan --args="<take_dir> [<take_dir> ...] --out positions.json [--tree-out cloud.json] [--dump diag.json]
 * [--keyframes-in tree.kfs] [--keyframes-out tree.kfs] [--max-keyframes N] [--live] [--live-out live.json] [--anchor-stride N]"`
 * (`--dump` writes keyframe observations, poses, track ids and accepted windows for offline
 * diagnosis; `--tree-out` writes the tree-frame [com.reneclaus.x3dled.core.model.LedCloud]: meters, z up, gaps filled;
 * `--keyframes-in` adds the takes to a tree's stored [ScanKeyframes] like a rescan on the phone,
 * and `--keyframes-out` writes the combined keyframes; `--live` runs the [LiveMapper] during the
 * replay as the phone does, reports its cost and lag and seeds the final solve from it, and
 * `--live-out` writes when and where each LED was localized; `--simulate-off` replays the take as if
 * localized LEDs other than every `--anchor-stride`-th had been turned off; `--prior-cloud tree.json`
 * starts a rescan's live map from the tree's map as the phone does; `--no-gate` turns off geometry-gated
 * decoding in the live map)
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
        var live = false
        var liveOut: File? = null
        var anchorStride = LiveMapper.Config().anchorStride
        var simulateOff = false
        var latencyMs: Double? = null
        var priorCloud: File? = null
        var gate = true
        var extraLatencyMs = 0.0
        var fitColors = false
        var i = 0
        while (i < args.size) {
            if (args[i] == "--live") {
                live = true
                i++
            } else if (args[i] == "--live-out") {
                live = true
                liveOut = File(args[i + 1])
                i += 2
            } else if (args[i] == "--simulate-off") {
                live = true
                simulateOff = true
                i++
            } else if (args[i] == "--fit-colors") {
                fitColors = true
                i++
            } else if (args[i] == "--extra-latency-ms") {
                extraLatencyMs = args[i + 1].toDouble()
                i += 2
            } else if (args[i] == "--no-gate") {
                gate = false
                i++
            } else if (args[i] == "--prior-cloud") {
                priorCloud = File(args[i + 1])
                i += 2
            } else if (args[i] == "--latency-ms") {
                latencyMs = args[i + 1].toDouble()
                i += 2
            } else if (args[i] == "--anchor-stride") {
                anchorStride = args[i + 1].toInt()
                i += 2
            } else if (args[i] == "--keyframes-in") {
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
        require(extraLatencyMs == 0.0 || !simulateOff) { "--extra-latency-ms does not work with --simulate-off" }
        val t0 = System.nanoTime()
        val noImu = System.getProperty("colorscan.noImu") != null
        var kfs: ScanKeyframes? = keyframesIn?.let { ScanKeyframes.read(it) }
        kfs?.let { println("${keyframesIn!!.name}: ${it.takes} takes, ${it.keyframes.size} keyframes, ${it.needViews.size} LEDs need views") }
        val firstTake = kfs?.takes ?: 0
        val kfTracks = HashMap<Long, IntArray>()
        val kfTimes = HashMap<Long, Long>()
        val identLogs = ArrayList<List<LongArray>>()
        val scoredLogs = ArrayList<Map<Int, Int>>()
        var seed: ColorScanSolve.Seed? = null
        var seedMinPoints = 0
        val liveJson = StringBuilder()
        for ((ti, dir) in takes.withIndex()) {
            val replay = TakeReplay(dir)
            val ledCount = TakeReplay.ledCount(dir)
            kfs?.let { require(it.ledCount == ledCount) { "${dir.name} has $ledCount LEDs, the keyframes ${it.ledCount}" } }
            val prior = kfs?.let { k -> (0 until k.ledCount).toSet() - k.needViews }.orEmpty()
            // The take's own calibrated model, or one fitted from its blobs (--fit-colors).
            val colorModel = if (fitColors) ColorCalibration.fitModel(replay.colorSamples()) else replay.colorModel
            if (ti == 0 && colorModel != null) println("${dir.name}: color model mu ${colorModel.mu.map { "%.3f".format(it) }}")
            fun newSession() = ColorScanSession(
                ledCount,
                ColorScanSession.Config(
                    colorModel = colorModel,
                    decoder = ColorCodeDecoder.Config.forCode(replay.code).copy(countTrackWindows = dump != null, frameHeight = replay.height).let { c ->
                        latencyMs?.let { c.copy(latencyCandidatesMs = doubleArrayOf(it), defaultLatencyMs = it) } ?: c
                    },
                    logIdentifications = dump != null,
                    priorCaptured = prior
                )
            )
            val session = newSession()
            val base = (firstTake + ti) * ScanKeyframes.TAKE_ID_STRIDE
            val mapper = if (live) {
                // A rescan on the phone has the tree's LEDs dark from the start (recorded in the
                // take) and its map as the live map's start.
                val priorPts = priorCloud?.let { readCloudPoints(it) }?.filterKeys { it in prior }.orEmpty()
                LiveMapper(
                    ledCount, replay.fxPixels(), LiveMapper.Config(anchorStride = anchorStride, gate = gate), base,
                    if (simulateOff || priorCloud != null) prior else emptySet(), priorPts
                )
            } else {
                null
            }
            val liveStats = LiveStats()
            if (simulateOff) {
                val sim = OffSimulation.label(replay, newSession(), !noImu)
                println("${dir.name}: simulating LEDs off (anchor stride $anchorStride, display latency ${sim.latencyMs} ms)")
                replay.run(
                    session,
                    useImu = !noImu,
                    symbolsHook = { _, sendNs, sym -> for (l in 0 until ledCount) if (mapper!!.offSinceNs[l] <= sendNs) sym[l] = 0 },
                    frameFilter = { fi, f -> sim.filter(fi, f, mapper!!) }
                ) { now, _ -> liveStats.step(mapper!!, session, now) }
                println("  frames' blobs removed (LED off): ${sim.removed} of ${sim.total}")
            } else {
                replay.run(session, useImu = !noImu, sendShiftNs = (extraLatencyMs * 1e6).toLong()) { now, _ ->
                    if (mapper != null) liveStats.step(mapper, session, now)
                }
            }
            if (mapper != null) {
                liveStats.finish(mapper, session)
                liveStats.report(dir.name, mapper)
                // as on the phone: the final solve of one take (a scan or a rescan) starts from its live map
                if (takes.size == 1) {
                    seed = mapper.seedOrNull()
                    seedMinPoints = mapper.expectedPoints
                    if (seed == null) println("  live map too weak to seed the final solve")
                }
                if (liveJson.isNotEmpty()) liveJson.append(",")
                liveJson.append(liveStats.json(dir.name, mapper))
            }
            val tr = HashMap<Long, IntArray>()
            val take = session.keyframes(tr)
            for ((id, t) in tr) kfTracks[base + id] = t
            for ((id, t) in session.keyframeTimes()) kfTimes[base + id] = t
            identLogs.add(session.identLog)
            scoredLogs.add(session.decoder.trackWindowsScored)
            println(
                "${dir.name}: identified ${session.identifiedLedCount} LEDs, latency " +
                    "${session.decoder.latencyMs} ms (locked ${session.decoder.latencyLocked}), " +
                    "windows ${session.decoder.windowsAccepted}/${session.decoder.windowsScored} (steady ${session.decoder.windowsSteady}), " +
                    "code ${replay.code}, gated tracks ${session.gatedTracks} (${session.decoder.gateAccepted}/${session.decoder.gateAttempts} attempts" +
                    (mapper?.let { ", ${it.gateRequestsMade} blob requests, ${it.gateObservations} observations" } ?: "") + "), " +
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
        val solved = TreeSolve.solve(all, seed = seed, seedMinPoints = seedMinPoints)
        liveOut?.writeText("[$liveJson]")
        val r = solved.result
        val keyframes = all.solveInput()
        println("not reconstructed: ${(0 until ledCount).filter { it !in r.points }}")
        println("strand-assisted: ${r.strandAssisted.sorted()}")
        println("strand outliers (dropped): ${r.strandOutliers.sorted()}")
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
            // Keyframe observations (normalized coordinates), poses and points, for offline diagnosis.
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
                        l.map { "[${(firstTake + ti) * ScanKeyframes.TAKE_ID_STRIDE + it[0]},${it[1]},${it[2]},${it[3]},${it[4]},${it.getOrElse(5) { 0L }}]" }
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
            treeOut?.writeText(com.reneclaus.x3dled.core.model.LedCloud.jsonFormat.encodeToString(com.reneclaus.x3dled.core.model.LedCloud.serializer(), cloud))
        }
        println("need views: ${solved.keyframes.needViews.sorted()}")
        keyframesOut?.let {
            solved.keyframes.write(it)
            println("keyframes: ${solved.keyframes.takes} takes, ${solved.keyframes.keyframes.size} keyframes -> $it (${it.length() / 1024} KiB)")
        }
    }
}

/** Measured LED positions from a tree-frame LedCloud JSON or a tree profile JSON (`cloud`). */
private fun readCloudPoints(f: File): Map<Int, DoubleArray> {
    val root = kotlinx.serialization.json.Json.parseToJsonElement(f.readText()).jsonObject
    val cloud = root["cloud"]?.jsonObject ?: root
    return cloud["leds"]!!.jsonArray.map { it.jsonObject }
        .filter { it["status"]?.jsonPrimitive?.content == "MEASURED" }
        .associate { o ->
            o["index"]!!.jsonPrimitive.content.toInt() to
                doubleArrayOf(o["x"]!!.jsonPrimitive.content.toDouble(), o["y"]!!.jsonPrimitive.content.toDouble(), o["z"]!!.jsonPrimitive.content.toDouble())
        }
}

/** Replays the phone's live-mapping loop: one SfM update whenever new keyframes are due. */
private class LiveStats {
    val updateMs = ArrayList<Double>()
    val lagMs = ArrayList<Double>()
    var startNs = -1L
    var lastNs = 0L
    var firstPoseNs = -1L
    val events = ArrayList<String>()
    val countAt = ArrayList<Pair<Double, Int>>()

    /** Scan time (s) at which the decoder locked its latency, or NaN. */
    var lockedAtSec = Double.NaN

    fun step(mapper: LiveMapper, session: ColorScanSession, now: Long) {
        if (startNs < 0) startNs = now
        lastNs = now
        if (lockedAtSec.isNaN() && session.decoder.latencyLocked) lockedAtSec = (now - startNs) / 1e9
        val kfs = mapper.takeKeyframes(session, now)
        if (kfs.isEmpty()) return
        kfs.forEach { mapper.addKeyframe(it) }
        run(mapper, now)
        gate(mapper, session)
    }

    /** Geometry-gated decoding of the newly registered keyframes' unidentified blobs (DECISIONS.md S6). */
    private fun gate(mapper: LiveMapper, session: ColorScanSession) {
        val res = mapper.gateRequests().mapNotNull { q ->
            session.gate(q.trackId, q.candidates).takeIf { it >= 0 }?.let { LiveMapper.GateResult(q.keyframeId, it, q.x, q.y) }
        }
        mapper.addGateResults(res)
    }

    fun run(mapper: LiveMapper, now: Long) {
        val t0 = System.nanoTime()
        val newly = mapper.update(now)
        updateMs.add((System.nanoTime() - t0) / 1e6)
        if (mapper.registeredCount > 0) {
            if (firstPoseNs < 0) firstPoseNs = now
            lagMs.add((now - mapper.latestKeyframeNs) / 1e6)
        }
        for (led in newly) {
            val p = mapper.point(led) ?: continue
            events.add("[$led, ${(now - startNs) / 1e9}, ${p[0]}, ${p[1]}, ${p[2]}]")
        }
        countAt.add((now - startNs) / 1e9 to mapper.localizedCount)
    }

    /** At stop the remaining keyframes (newer than the label lag) go in with the final labels. */
    fun finish(mapper: LiveMapper, session: ColorScanSession) {
        val kfs = mapper.takeKeyframes(session, Long.MAX_VALUE)
        kfs.forEach { mapper.addKeyframe(it) }
        if (kfs.isNotEmpty()) run(mapper, lastNs)
    }

    fun report(name: String, mapper: LiveMapper) {
        val u = updateMs.sorted()
        fun q(l: List<Double>, f: Double) = if (l.isEmpty()) Double.NaN else l[((l.size - 1) * f).toInt()]
        val dur = (lastNs - startNs) / 1e9
        val l = lagMs.sorted()
        println(
            "$name live: ${updateMs.size} updates, ms p50 %.1f p95 %.1f max %.1f, total %.1f s over %.1f s scan; ".format(
                q(u, 0.5), q(u, 0.95), u.lastOrNull() ?: Double.NaN, u.sum() / 1e3, dur
            ) + "first pose at %.1f s, keyframe lag p50 %.0f ms p95 %.0f ms; registered %d/%d, localized %d; latency locked at %.1f s".format(
                (firstPoseNs - startNs) / 1e9, q(l, 0.5), q(l, 0.95), mapper.registeredCount, mapper.keyframeCount, mapper.localizedCount,
                lockedAtSec
            )
        )
        val marks = listOf(0.25, 0.5, 0.75, 1.0).map { f ->
            val t = f * dur
            "%.0f s: %d".format(t, countAt.lastOrNull { it.first <= t }?.second ?: 0)
        }
        println("  localized over time: ${marks.joinToString(", ")}")
    }

    fun json(name: String, mapper: LiveMapper) =
        "{\"take\": \"$name\", \"metersPerUnit\": ${mapper.metersPerUnit}, \"events\": [${events.joinToString(",")}], " +
            "\"updateMs\": ${updateMs.joinToString(",", "[", "]")}}"
}

/**
 * Simulates the LED-off policy on a recorded take: a first replay labels every blob with its LED
 * (final track labels); the second replay then drops the blobs of LEDs the [LiveMapper] has
 * turned off, from one code step plus the display latency after the decision.
 */
private class OffSimulation(
    private val labels: List<IntArray>,
    val latencyMs: Double
) {
    var removed = 0L
    var total = 0L

    fun filter(fi: Int, f: ColorScanSession.Frame, mapper: LiveMapper): ColorScanSession.Frame {
        val lab = labels[fi]
        val delay = (latencyMs * 1e6).toLong() + STEP_NS
        val dark = BooleanArray(f.n) { i ->
            val l = lab[i]
            l >= 0 && mapper.offSinceNs[l] != Long.MAX_VALUE && f.timeNs >= mapper.offSinceNs[l] + delay
        }
        // An off LED's glow on nearby foliage (unlabeled blobs) goes dark with it.
        val glowR2 = GLOW_PX * GLOW_PX
        val keep = (0 until f.n).filter { i ->
            !dark[i] && (lab[i] >= 0 || (0 until f.n).none { j -> dark[j] && sq(f.u[i] - f.u[j]) + sq(f.v[i] - f.v[j]) < glowR2 })
        }
        total += f.n
        removed += f.n - keep.size
        if (keep.size == f.n) return f
        fun sel(a: FloatArray) = FloatArray(keep.size) { a[keep[it]] }
        return ColorScanSession.Frame(
            f.timeNs, f.exposureNs, f.rollingSkewNs, keep.size, sel(f.u), sel(f.v), sel(f.r), sel(f.g), sel(f.b),
            f.intrinsics, f.worldFromCamera
        )
    }

    companion object {
        const val STEP_NS = 33_333_333L
        const val GLOW_PX = 30f

        private fun sq(x: Float) = x * x

        fun label(replay: TakeReplay, session: ColorScanSession, useImu: Boolean): OffSimulation {
            val tracks = ArrayList<IntArray>()
            replay.run(session, useImu = useImu) { _, res -> tracks.add(res.trackIds) }
            val labels = tracks.map { ids -> IntArray(ids.size) { session.trackLed(ids[it])?.takeIf { l -> l >= 0 } ?: -1 } }
            return OffSimulation(labels, session.decoder.latencyMs)
        }
    }
}
