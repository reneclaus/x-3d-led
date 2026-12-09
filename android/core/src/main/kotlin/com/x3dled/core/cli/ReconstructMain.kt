package com.x3dled.core.cli

import com.x3dled.core.model.GrayscaleFrame
import com.x3dled.core.model.LedCloud
import com.x3dled.core.model.ScanSession
import com.x3dled.core.recon.ReconstructionPipeline
import java.io.File
import javax.imageio.ImageIO

/**
 * Pure-JVM CLI running the Kotlin `:core` [ReconstructionPipeline] on a `ScanSession` directory
 * produced by `sim/camera_sim.py` (or pulled from an Android device recording).
 */
object ReconstructMain {
    @JvmStatic
    fun main(args: Array<String>) {
        var sessionDirPath: String? = null
        var outCloudPath: String? = null
        var inspectLed: Int? = null
        var baIters = 6
        var tuning = com.x3dled.core.scan.DecoderTuning.DEFAULT
        var debugStagesPath: String? = null
        var debugObsPath: String? = null
        var i = 0
        while (i < args.size) {
            when (args[i]) {
                "--session" -> {
                    sessionDirPath = args.getOrNull(i + 1)
                    i += 2
                }
                "--out" -> {
                    outCloudPath = args.getOrNull(i + 1)
                    i += 2
                }
                "--inspect-led" -> {
                    inspectLed = args.getOrNull(i + 1)?.toIntOrNull()
                    i += 2
                }
                "--tuning" -> {
                    tuning = parseTuning(tuning, args.getOrNull(i + 1).orEmpty())
                    i += 2
                }
                "--debug-obs" -> {
                    debugObsPath = args.getOrNull(i + 1)
                    i += 2
                }
                "--debug-stages" -> {
                    debugStagesPath = args.getOrNull(i + 1)
                    i += 2
                }
                "--ba-iters" -> {
                    baIters = args.getOrNull(i + 1)?.toIntOrNull() ?: 3
                    i += 2
                }
                else -> i++
            }
        }
        requireNotNull(sessionDirPath) { "Missing --session <dir>" }
        requireNotNull(outCloudPath) { "Missing --out <cloud.json>" }

        val sessionDir = File(sessionDirPath)
        val sessionFile = File(sessionDir, "session.json")
        val session = ScanSession.jsonFormat.decodeFromString(
            ScanSession.serializer(),
            sessionFile.readText()
        )

        val stageDump = java.util.LinkedHashMap<String, Map<Int, com.x3dled.core.model.Vec3>>()
        val result =
            ReconstructionPipeline.run(
                session = session,
                treeId = sessionDir.name,
                baIterations = baIters,
                decoderTuning = tuning,
                debugObservations =
                debugObsPath?.let { path ->
                    { obs: List<com.x3dled.core.scan.LedObservation> ->
                        File(path).printWriter().use { w ->
                            w.println("led,frame,u,v,weight")
                            for (o in obs) w.println("${o.ledIndex},${o.frameIndex},${o.u},${o.v},${o.weight}")
                        }
                    }
                },
                debugStages =
                if (debugStagesPath != null) {
                    { stage, pts -> stageDump[stage] = pts }
                } else {
                    null
                },
                frameLoader = { meta ->
                    val imgFile = File(sessionDir, meta.imagePath)
                    if (!imgFile.exists()) return@run null
                    loadGrayscalePng(imgFile)
                }
            )

        if (inspectLed != null) {
            val poses = session.frames.associate { it.frameIndex to it.pose }
            val obs =
                com.x3dled.core.scan.ShortWindowTracker.extractObservations(
                    session = session,
                    syncDelayMs = result.syncCalibration.estimatedDelayMs,
                    frameLoader = { meta ->
                        val imgFile = File(sessionDir, meta.imagePath)
                        if (!imgFile.exists()) null else loadGrayscalePng(imgFile)
                    }
                ).filter { it.ledIndex == inspectLed }.sortedBy { it.frameIndex }
            println("Inspect LED $inspectLed: ${obs.size} observations")
            for (o in obs.take(20)) {
                println(
                    "  frame=${o.frameIndex} u=${"%.1f".format(
                        o.u
                    )} v=${"%.1f".format(o.v)} w=${"%.2f".format(o.weight)}"
                )
            }
            val tri =
                com.x3dled.core.recon.Triangulator.triangulateSingle(
                    inspectLed,
                    obs,
                    poses,
                    session.intrinsics,
                    minParallaxDeg = 4.0,
                    ransacThreshPx = 18.0,
                    maxReprojPx = 15.0
                )
            println("  pre-BA tri = $tri")
        }

        debugStagesPath?.let { path ->
            val json =
                stageDump.entries.joinToString(",\n", "{\n", "\n}\n") { (stage, pts) ->
                    "\"$stage\": {" +
                        pts.entries.sortedBy { it.key }.joinToString(",") { (idx, p) ->
                            "\"$idx\": [${p.x}, ${p.y}, ${p.z}]"
                        } + "}"
                }
            File(path).writeText(json)
        }

        val outFile = File(outCloudPath)
        outFile.parentFile?.mkdirs()
        outFile.writeText(LedCloud.jsonFormat.encodeToString(LedCloud.serializer(), result.cloud))

        println(
            "Reconstructed ${result.cloud.ledCount} LEDs: " +
                "decoded=${result.stats.uniqueDecodedCount}, " +
                "tri0=${result.stats.initialTriangulatedCount}, " +
                "postBA=${result.stats.postBaTriangulatedCount}, " +
                "measured=${result.stats.measuredCount}, " +
                "interpolated=${result.stats.interpolatedCount}, " +
                "syncDelayMs=${"%.1f".format(result.stats.syncDelayMs)} " +
                "(conf=${"%.2f".format(result.stats.syncConfidence)}), " +
                "obs=${result.stats.observationCount}, " +
                "meanReprojPx=${"%.2f".format(result.stats.meanReprojectionErrorPx)}"
        )
    }

    /** Parses `key=value,...` overrides of [com.x3dled.core.scan.DecoderTuning] fields. */
    private fun parseTuning(
        base: com.x3dled.core.scan.DecoderTuning,
        spec: String
    ): com.x3dled.core.scan.DecoderTuning {
        var t = base
        for (part in spec.split(',').map { it.trim() }.filter { it.isNotEmpty() }) {
            val (key, value) = part.split('=', limit = 2).let { it[0] to it.getOrElse(1) { "" } }
            t =
                when (key) {
                    "fallbackDepthCountLive" -> t.copy(fallbackDepthCountLive = value.toInt())
                    "fallbackDepthCountFull" -> t.copy(fallbackDepthCountFull = value.toInt())
                    "maxEpipolarHypotheses" -> t.copy(maxEpipolarHypotheses = value.toInt())
                    "epipolarReprojPx" -> t.copy(epipolarReprojPx = value.toDouble())
                    "epipolarMatchRadiusPx" -> t.copy(epipolarMatchRadiusPx = value.toDouble())
                    "fallbackMatchRadiusPx" -> t.copy(fallbackMatchRadiusPx = value.toDouble())
                    "fallbackMinMatchedSlots" -> t.copy(fallbackMinMatchedSlots = value.toInt())
                    "fallbackMinSlotRatio" -> t.copy(fallbackMinSlotRatio = value.toDouble())
                    "allowHammingOneFull" -> t.copy(allowHammingOneFull = value.toBoolean())
                    "hammingOneMinMatchedSlots" -> t.copy(hammingOneMinMatchedSlots = value.toInt())
                    "hammingOneMinSlotRatio" -> t.copy(hammingOneMinSlotRatio = value.toDouble())
                    "hammingOneMaxUnexpectedOff" -> t.copy(hammingOneMaxUnexpectedOff = value.toInt())
                    "hammingOneWeight" -> t.copy(hammingOneWeight = value.toDouble())
                    "maxErasuresFull" -> t.copy(maxErasuresFull = value.toInt())
                    "bestTrackPerLed" -> t.copy(bestTrackPerLed = value.toBoolean())
                    "exclusiveBlobs" -> t.copy(exclusiveBlobs = value.toBoolean())
                    "exclusiveMinKeepRatio" -> t.copy(exclusiveMinKeepRatio = value.toDouble())
                    "maxTrackSelfResidualPx" -> t.copy(maxTrackSelfResidualPx = value.toDouble())
                    "relativeSelfResidualGate" -> t.copy(relativeSelfResidualGate = value.toDouble())
                    "selfResidualGateFloorPx" -> t.copy(selfResidualGateFloorPx = value.toDouble())
                    "selfResidualPilotQuantile" -> t.copy(selfResidualPilotQuantile = value.toDouble())
                    else -> error("Unknown tuning key: $key")
                }
        }
        return t
    }

    private fun loadGrayscalePng(file: File): GrayscaleFrame {
        val buffered = ImageIO.read(file) ?: error("Failed to decode image: ${file.absolutePath}")
        val w = buffered.width
        val h = buffered.height
        val luma = ByteArray(w * h)
        val raster = buffered.raster
        if (buffered.type == java.awt.image.BufferedImage.TYPE_BYTE_GRAY && raster.numBands == 1) {
            val data = (raster.dataBuffer as java.awt.image.DataBufferByte).data
            data.copyInto(luma, endIndex = minOf(data.size, luma.size))
        } else {
            val rgb = buffered.getRGB(0, 0, w, h, null, 0, w)
            for (idx in rgb.indices) {
                val px = rgb[idx]
                val r = (px ushr 16) and 0xFF
                val g = (px ushr 8) and 0xFF
                val b = px and 0xFF
                luma[idx] = ((77 * r + 150 * g + 29 * b) ushr 8).toByte()
            }
        }
        return GrayscaleFrame(w, h, luma)
    }
}
