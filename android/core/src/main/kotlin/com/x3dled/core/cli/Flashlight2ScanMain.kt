package com.x3dled.core.cli

import com.x3dled.core.colorscan.ColorScanSession
import com.x3dled.core.colorscan.CsMath
import com.x3dled.core.colorscan.TakeIo
import com.x3dled.core.flashlight.CamPose
import com.x3dled.core.flashlight.CameraModel
import com.x3dled.core.flashlight.CpuPoseScorer
import com.x3dled.core.flashlight.PassiveTracker
import com.x3dled.core.flashlight.Pnp
import com.x3dled.core.flashlight.Spots
import com.x3dled.core.flashlight2.Flashlight2Engine
import com.x3dled.core.flashlight2.InlineSearchRunner
import com.x3dled.core.flashlight2.ListShownFrames
import com.x3dled.core.flashlight2.LocalSearch
import com.x3dled.core.flashlight2.RawSpots
import com.x3dled.core.flashlight2.SpotFrame
import com.x3dled.core.model.LedCloud
import com.x3dled.core.model.LedStatus
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.acos
import kotlin.math.sqrt
import kotlin.random.Random

/**
 * Replays a recorded colour-scan take through Flashlight2 (and, with `--old`, through the original
 * Flashlight): real camera spots (the scan's GPU detector), the real rotation sensor, lens and
 * per-frame focal length, and what was sent to the tree. The LEDs blink the scan's colour code
 * rather than show a glow and beam, which is a harder test of the lit-LED bookkeeping and gives
 * the latency estimator plenty to learn from.
 *
 * Truth: each keyframe of a scan dump (`ColorScanMain --dump`) is registered to the tree map by
 * PnP over the LEDs the scan identified in it; the tracker's position on that frame is compared
 * with it. Distortions test robustness: `--drop` spots, `--clutter` false spots per frame,
 * `--map-err` metres of noise added to the map, `--every` k-th frame only, `--tilt` degrees of
 * sensor tilt error.
 *
 * Usage: `<takeDir> [dump.json] [--seconds s] [--drop p] [--clutter n] [--map-err m] [--every k]
 * [--tilt deg] [--rot-delay ms] [--old] [--seed n] [--verbose]`
 */
object Flashlight2ScanMain {
    private class Capture(val exposureNs: Long, val skewNs: Long, val fx: Double, val fy: Double, val cx: Double, val cy: Double)

    @JvmStatic
    fun main(args: Array<String>) {
        if (args.isEmpty()) {
            System.err.println("usage: Flashlight2ScanMain <takeDir> [dump.json] [--seconds s] [--drop p] [--clutter n] [--map-err m] [--every k] [--tilt deg] [--rot-delay ms] [--old] [--seed n]")
            return
        }
        val dir = File(args[0])
        var dump: File? = null
        var seconds = Double.MAX_VALUE
        var drop = 0.0
        var clutter = 0
        var mapErr = 0.0
        var every = 1
        var tiltDeg = 0.0
        var rotDelayMs = 0.0
        var old = false
        var seed = 1
        var verbose = false
        var trackerConfig = com.x3dled.core.flashlight2.IdentityTracker.Config()
        var i = 1
        while (i < args.size) {
            when (val a = args[i]) {
                "--seconds" -> seconds = args[++i].toDouble()
                "--drop" -> drop = args[++i].toDouble()
                "--clutter" -> clutter = args[++i].toInt()
                "--map-err" -> mapErr = args[++i].toDouble()
                "--every" -> every = args[++i].toInt()
                "--tilt" -> tiltDeg = args[++i].toDouble()
                "--rot-delay" -> rotDelayMs = args[++i].toDouble()
                "--old" -> old = true
                "--seed" -> seed = args[++i].toInt()
                "--verbose" -> verbose = true
                "--min-share" -> trackerConfig = trackerConfig.copy(minShare = args[++i].toDouble())
                else -> if (!a.startsWith("--")) dump = File(a) else error("unknown option $a")
            }
            i++
        }
        val rnd = Random(seed)

        // The tree, the take's camera, and what it recorded.
        val cloudTrue = LedCloud.jsonFormat.decodeFromString(LedCloud.serializer(), File(dir, "colorscan_cloud.json").readText())
        val cloud = if (mapErr > 0) perturb(cloudTrue, mapErr, rnd) else cloudTrue
        val meta = Json.parseToJsonElement(File(dir, "meta.json").readText()).jsonObject
        val cam = meta["camera"]!!.jsonObject
        val w = cam["streamWidth"]!!.jsonPrimitive.int
        val h = cam["streamHeight"]!!.jsonPrimitive.int
        val orientation = cam["sensorOrientation"]!!.jsonPrimitive.int
        val (activeW, activeH) = cam["pixelArray"]!!.jsonPrimitive.content.split("x").map { it.toDouble() }
        val dist = cam["distortion"]?.jsonArray?.map { it.jsonPrimitive.double }?.toDoubleArray()
        val captures = readCaptures(File(dir, "capture.csv"))
        val (grvT, grv) = readGrv(File(dir, "imu.csv"))
        val shown = readWled(File(dir, "wled.bin"))
        val (dims, blobFrames) = File(dir, "blobs.bin").inputStream().use { TakeIo.readBlobs(it) }
        val fpb = dims[3]
        val tilt = CsMath.rodrigues(doubleArrayOf(Math.toRadians(tiltDeg), 0.0, 0.0))
        fun rotAt(t: Long): DoubleArray? {
            var j = java.util.Arrays.binarySearch(grvT, t).let { if (it < 0) -it - 1 else it }.coerceIn(0, grvT.size - 1)
            if (j > 0 && kotlin.math.abs(grvT[j - 1] - t) < kotlin.math.abs(grvT[j] - t)) j--
            if (kotlin.math.abs(grvT[j] - t) > 50_000_000L) return null
            val q = grv[j]
            return CsMath.mul3(tilt, quatToRot(q[0], q[1], q[2], q[3]))
        }

        // Truth at the dump's keyframes.
        val truth = HashMap<Long, DoubleArray>()
        dump?.let { loadTruth(it, cloudTrue, truth) }
        System.err.println("take ${dir.name}: ${blobFrames.size} frames ${w}x$h, ${shown.size} sent frames, ${truth.size} truth keyframes")

        val inline = InlineSearchRunner(LocalSearch(cloud, orientation) { CpuPoseScorer(1) }, 100_000_000L)
        val engine = if (!old) Flashlight2Engine(cloud, orientation, inline, trackerConfig) else null
        val t0 = blobFrames.first().timestampNs
        var frames = 0
        var fixes = 0
        var trackMs = 0.0
        val errs = ArrayList<Double>()
        val angErrs = ArrayList<Double>()
        var wrong = 0
        var truthSeen = 0
        var truthFixed = 0
        val reasons = HashMap<String, Int>()
        var inlierSum = 0L

        // The original: its own camera model (no undistortion), 30 fps, lit levels over a window.
        var oldTracker: PassiveTracker? = null
        var oldNext = 0L
        var oldBusyUntil = 0L
        var oldSearches = 0

        for ((fi, bf) in blobFrames.withIndex()) {
            if (fi % every != 0) continue
            val ts = bf.timestampNs
            if ((ts - t0) / 1e9 > seconds) break
            val cap = captures[ts] ?: continue
            val k = ColorScanSession.Intrinsics.fromActiveArray(cap.fx, cap.fy, cap.cx, cap.cy, activeW, activeH, w, h, dist)
            val rot = rotAt(ts + cap.exposureNs / 2 + (rotDelayMs * 1e6).toLong()) ?: continue
            val raw = toSpots(bf.blobs, fpb, drop, clutter, w, h, rnd)
            frames++
            val tr = truth[ts]
            if (tr != null) truthSeen++
            if (!old) {
                val f = SpotFrame.of(ts + cap.exposureNs / 2 + cap.skewNs / 2, cap.exposureNs, cap.skewNs, rot, raw, k, w, h)
                val out = engine!!.onFrame(f, shown)
                trackMs += out.ms
                out.track?.let { if (!it.accepted) reasons[it.reason] = (reasons[it.reason] ?: 0) + 1 }
                val acc = out.track?.accepted == true
                if (out.fixed) fixes++
                if (acc) inlierSum += out.track!!.inliers
                if (tr != null && acc) {
                    truthFixed++
                    val pose = out.track!!.pose!!
                    val e = pose.centre()
                    val d = sqrt((0 until 3).sumOf { (e[it] - tr[it]) * (e[it] - tr[it]) })
                    errs.add(d * 100)
                    if (d > 0.25) wrong++
                    angErrs.add(Math.toDegrees(angle(pose.r, tr.copyOfRange(3, 12))))
                }
                if (verbose && fi % 30 == 0) {
                    println(
                        "t=%.2f n=%d mode=%s inl=%d carried=%d rms=%.2f latency=%.0f gate=%s %s".format(
                            (ts - t0) / 1e9, f.n, out.mode, out.track?.inliers ?: 0, out.track?.carried ?: 0, out.track?.rmsPx ?: 0.0,
                            engine.latency.latencyNs / 1e6, engine.gate.active, out.track?.reason ?: ""
                        )
                    )
                }
            } else {
                if (ts < oldNext || ts < oldBusyUntil) continue
                oldNext = ts + 33_333_333L
                val ot = oldTracker ?: PassiveTracker(cloud, CameraModel(w / 2.0 / k.fx, h / 2.0 / k.fy, orientation), w, h, 1, CpuPoseScorer(1)).also { oldTracker = it }
                val lv = IntArray(cloud.ledCount)
                val buf = ByteArray(cloud.ledCount * 3)
                if (shown.maxOver(ts - 500_000_000L, ts - 30_000_000L, buf)) {
                    for (j in lv.indices) lv[j] = maxOf(buf[3 * j].toInt() and 0xFF, buf[3 * j + 1].toInt() and 0xFF, buf[3 * j + 2].toInt() and 0xFF)
                }
                val c0 = System.nanoTime()
                val step = ot.processSpots(Spots(raw.n, raw.px, raw.py, raw.peak), ts, rot, lv)
                val ms = (System.nanoTime() - c0) / 1e6
                trackMs += ms
                if (step.outcome.searched) {
                    oldSearches++
                    oldBusyUntil = ts + 80_000_000L
                } else {
                    oldBusyUntil = ts + 8_000_000L
                }
                if (step.accepted) fixes++
                val e = ot.eye
                if (tr != null && step.accepted && e != null) {
                    truthFixed++
                    val d = sqrt((0 until 3).sumOf { (e[it] - tr[it]) * (e[it] - tr[it]) })
                    errs.add(d * 100)
                    if (d > 0.25) wrong++
                }
            }
        }
        errs.sort()
        angErrs.sort()
        fun pct(l: List<Double>, p: Double) = if (l.isEmpty()) Double.NaN else l[((l.size - 1) * p).toInt()]
        val secs = (blobFrames.last().timestampNs - t0) / 1e9
        println(
            "%s %s: frames %d, fixes %d (%.0f%%), keyframes fixed %d/%d, eye err median %.1f cm p90 %.1f cm, rot err median %.2f° p90 %.2f°, wrong %d, mean inliers %.0f, latency %s, gate %s, track %.2f ms/frame, searches %d"
                .format(
                    if (old) "Flashlight" else "Flashlight2", dir.name, frames, fixes, 100.0 * fixes / frames.coerceAtLeast(1),
                    truthFixed, truthSeen, pct(errs, 0.5), pct(errs, 0.9), pct(angErrs, 0.5), pct(angErrs, 0.9), wrong,
                    inlierSum.toDouble() / fixes.coerceAtLeast(1),
                    engine?.let { "%.0f ms".format(it.latency.latencyNs / 1e6) } ?: "-",
                    engine?.gate?.active ?: "-", trackMs / frames.coerceAtLeast(1),
                    if (old) oldSearches else inline.searches
                )
        )
        if (!old) println("rejected: $reasons")
        engine?.close()
        oldTracker?.close()
        System.err.println("take length %.1f s".format(secs))
    }

    private fun angle(a: DoubleArray, b: DoubleArray): Double {
        val m = CsMath.mul3(a, CsMath.transpose3(b))
        return acos(((m[0] + m[4] + m[8] - 1) / 2).coerceIn(-1.0, 1.0))
    }

    /** Blob records as spots: halo colour where there is one, strength = blurred peak over background. */
    private fun toSpots(b: FloatArray, fpb: Int, drop: Double, clutter: Int, w: Int, h: Int, rnd: Random): RawSpots {
        val n0 = b.size / fpb
        val keep = (0 until n0).filter { drop <= 0 || rnd.nextDouble() >= drop }
        val n = keep.size + clutter
        val px = FloatArray(n)
        val py = FloatArray(n)
        val pk = FloatArray(n)
        val st = FloatArray(n)
        val r = FloatArray(n)
        val g = FloatArray(n)
        val bl = FloatArray(n)
        for ((j, i) in keep.withIndex()) {
            val o = i * fpb
            px[j] = b[o]
            py[j] = b[o + 1]
            pk[j] = b[o + 2]
            st[j] = b[o + 3] - b[o + 4]
            val halo = fpb >= 13 && (b[o + 10] + b[o + 11] + b[o + 12]) > 0f
            r[j] = if (halo) b[o + 10] else b[o + 5]
            g[j] = if (halo) b[o + 11] else b[o + 6]
            bl[j] = if (halo) b[o + 12] else b[o + 7]
        }
        for (c in 0 until clutter) {
            val j = keep.size + c
            px[j] = rnd.nextDouble(8.0, w - 8.0).toFloat()
            py[j] = rnd.nextDouble(8.0, h - 8.0).toFloat()
            pk[j] = rnd.nextDouble(40.0, 220.0).toFloat()
            st[j] = pk[j] * 0.5f
            r[j] = pk[j]
            g[j] = pk[j] * rnd.nextDouble(0.5, 1.0).toFloat()
            bl[j] = pk[j] * rnd.nextDouble(0.3, 1.0).toFloat()
        }
        val order = (0 until n).sortedByDescending { st[it] }
        fun pick(a: FloatArray) = FloatArray(n) { a[order[it]] }
        return RawSpots(n, pick(px), pick(py), pick(pk), pick(st), pick(r), pick(g), pick(bl))
    }

    private fun perturb(c: LedCloud, sigma: Double, rnd: Random): LedCloud {
        fun gauss(): Double {
            val u = rnd.nextDouble().coerceAtLeast(1e-12)
            return sqrt(-2 * kotlin.math.ln(u)) * kotlin.math.cos(2 * Math.PI * rnd.nextDouble())
        }
        return c.copy(leds = c.leds.map { it.copy(x = it.x + sigma * gauss(), y = it.y + sigma * gauss(), z = it.z + sigma * gauss()) })
    }

    private fun readCaptures(f: File): Map<Long, Capture> {
        val lines = f.readLines()
        val head = lines.first().split(",")
        fun col(n: String) = head.indexOf(n).also { require(it >= 0) { "capture.csv has no $n" } }
        val cT = col("tNs")
        val cE = col("exposureNs")
        val cS = col("rollingShutterSkewNs")
        val cFx = col("fx")
        val cFy = col("fy")
        val cCx = col("cx")
        val cCy = col("cy")
        val out = HashMap<Long, Capture>()
        for (l in lines.drop(1)) {
            val p = l.split(",")
            if (p.size < head.size) continue
            out[p[cT].toLong()] = Capture(p[cE].toLong(), p[cS].toLong(), p[cFx].toDouble(), p[cFy].toDouble(), p[cCx].toDouble(), p[cCy].toDouble())
        }
        return out
    }

    private fun readGrv(f: File): Pair<LongArray, List<DoubleArray>> {
        val ts = ArrayList<Long>()
        val qs = ArrayList<DoubleArray>()
        f.forEachLine { l ->
            if (!l.startsWith("grv,")) return@forEachLine
            val p = l.split(",")
            ts.add(p[1].toLong())
            qs.add(doubleArrayOf(p[2].toDouble(), p[3].toDouble(), p[4].toDouble(), p[5].toDouble()))
        }
        val order = ts.indices.sortedBy { ts[it] }
        return LongArray(order.size) { ts[order[it]] } to order.map { qs[it] }
    }

    /** Rotation matrix from a rotation-vector quaternion (as SensorManager.getRotationMatrixFromVector). */
    private fun quatToRot(x: Double, y: Double, z: Double, w0: Double): DoubleArray {
        val w = if (w0 != 0.0) w0 else sqrt((1 - x * x - y * y - z * z).coerceAtLeast(0.0))
        return doubleArrayOf(
            1 - 2 * (y * y + z * z), 2 * (x * y - z * w), 2 * (x * z + y * w),
            2 * (x * y + z * w), 1 - 2 * (x * x + z * z), 2 * (y * z - x * w),
            2 * (x * z - y * w), 2 * (y * z + x * w), 1 - 2 * (x * x + y * y)
        )
    }

    private fun readWled(f: File): ListShownFrames {
        val bytes = f.readBytes()
        val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val magic = ByteArray(8).also { bb.get(it) }.toString(Charsets.US_ASCII)
        require(magic == TakeIo.WLED_MAGIC) { "bad wled.bin" }
        bb.getInt()
        val ledCount = bb.getInt()
        val shown = ListShownFrames()
        val rec = 40 + ledCount * 3
        while (bb.remaining() >= rec) {
            val start = bb.getLong()
            bb.getLong()
            bb.getLong()
            bb.getInt()
            bb.getInt()
            bb.getFloat()
            bb.getFloat()
            val rgb = ByteArray(ledCount * 3).also { bb.get(it) }
            shown.add(start, rgb)
        }
        return shown
    }

    /**
     * Registers each dump keyframe to the tree: PnP over its identified LEDs (normalised
     * observations) against the map. Keeps the eye and rotation (12 values) by frame timestamp.
     */
    private fun loadTruth(f: File, cloud: LedCloud, out: MutableMap<Long, DoubleArray>) {
        val d = Json.parseToJsonElement(f.readText()).jsonObject
        val kfs = d["keyframes"]!!.jsonArray
        var kept = 0
        for (e in kfs) {
            val kf = e as JsonObject
            val leds = kf["leds"]!!.jsonArray.map { it.jsonPrimitive.int }
            val xn = kf["xn"]!!.jsonArray.map { it.jsonPrimitive.double }
            val t = kf["tNs"]!!.jsonPrimitive.long
            val use = leds.indices.filter { leds[it] in cloud.leds.indices && cloud.leds[leds[it]].status != LedStatus.UNSEEN }
            if (use.size < 30) continue
            val obj = Array(use.size) { cloud.leds[leds[use[it]]].let { l -> doubleArrayOf(l.x, l.y, l.z) } }
            val img = DoubleArray(2 * use.size) { xn[2 * use[it / 2] + it % 2] }
            val res = Pnp.solve(obj, img, 3.0 / 1400) ?: continue
            if (res.inliers.size < 30 || res.rmsNorm * 1400 > 2.0) continue
            val p: CamPose = res.pose
            out[t] = p.centre() + p.r
            kept++
        }
        if (kfs is JsonArray) System.err.println("truth: $kept of ${kfs.size} keyframes registered")
    }
}
