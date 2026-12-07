package com.x3dled.app.scan

import com.x3dled.core.model.CameraIntrinsics
import com.x3dled.core.model.CameraPose
import com.x3dled.core.model.CodecConfig
import com.x3dled.core.model.GrayscaleFrame
import com.x3dled.core.model.ScanFrameMeta
import com.x3dled.core.model.ScanPhase
import com.x3dled.core.model.ScanSession
import com.x3dled.core.model.Vec3
import com.x3dled.core.model.WledEvent
import com.x3dled.core.scan.SparseEccCodec
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.sin

data class DemoScanBundle(val session: ScanSession, val framesByPath: Map<String, GrayscaleFrame>)

/**
 * Generates an in-memory synthetic scan session with calibration preamble and 8 interleaved
 * `SPARSE_ECC_V1` group cycles across two camera orbits so Demo Scan and unit tests run
 * end-to-end without physical camera or WLED hardware.
 */
object DemoScanSessionGenerator {
    fun generate(
        ledCount: Int = 64,
        cycleCount: Int = 8,
        syncDelayMs: Double = 60.0
    ): DemoScanBundle {
        val intrinsics =
            CameraIntrinsics(
                width = 160,
                height = 120,
                fx = 150.0,
                fy = 150.0,
                cx = 80.0,
                cy = 60.0
            )
        val codec =
            CodecConfig(
                type = "SPARSE_ECC_V1",
                slotDurationMs = 90,
                codeLength = SparseEccCodec.CODE_LENGTH,
                groupCount = SparseEccCodec.DEFAULT_GROUP_COUNT,
                calibrationSlotDurationMs = SparseEccCodec.CALIBRATION_SLOT_DURATION_MS,
                calibrationSlotCount = SparseEccCodec.CALIBRATION_PREAMBLE.size
            )

        // Generate 3D conical tree LEDs centered near (0, 0, 0.58)
        val treeHeight = 1.15
        val baseRadius = 0.42
        val leds =
            List(ledCount) { idx ->
                val u = idx.toDouble() / (ledCount - 1).coerceAtLeast(1)
                val r = (1.0 - 0.88 * u) * baseRadius
                val theta = u * 4.5 * 2.0 * PI
                Vec3(r * cos(theta), r * sin(theta), u * treeHeight + 0.15)
            }
        val treeCenter = Vec3(0.0, 0.0, 0.65)

        val events = ArrayList<WledEvent>()
        val framesMeta = ArrayList<ScanFrameMeta>()
        val framesByPath = LinkedHashMap<String, GrayscaleFrame>()

        var frameIdx = 0
        var tMs = 0.0
        val totalCalib = codec.calibrationSlotCount
        val totalEncFrames = cycleCount * codec.codeLength
        val totalFrames = totalCalib + totalEncFrames

        fun poseAtProgress(progress: Double): CameraPose {
            val angle = progress * 2.0 * PI
            val radius = 1.95
            val eyeZ = 0.72 + 0.15 * sin(progress * 4.0 * PI)
            val eye = Vec3(radius * cos(angle), radius * sin(angle), eyeZ)
            return CameraPose.lookAt(eye, treeCenter)
        }

        // Calibration preamble
        for (slot in 0 until totalCalib) {
            events.add(
                WledEvent(
                    sentTimestampMs = tMs,
                    slotIndex = slot,
                    phase = ScanPhase.CALIBRATION,
                    groupIndex = 0,
                    cycleIndex = 0
                )
            )
            val captureTs = tMs + syncDelayMs + codec.calibrationSlotDurationMs * 0.5
            val pose = poseAtProgress(frameIdx.toDouble() / totalFrames.toDouble())
            val allOn = SparseEccCodec.CALIBRATION_PREAMBLE[slot] == 1
            val activeLeds = if (allOn) leds else emptyList()
            val gray = renderFrame(intrinsics, pose, activeLeds, ambientLevel = 12)
            val path = "calib_%04d.gray".format(frameIdx)
            framesByPath[path] = gray
            framesMeta.add(
                ScanFrameMeta(
                    frameIndex = frameIdx,
                    timestampMs = captureTs,
                    pose = pose,
                    imagePath = path,
                    meanLuma = computeMeanLuma(gray)
                )
            )
            frameIdx++
            tMs += codec.calibrationSlotDurationMs
        }

        // Encoding cycles across all 4 groups
        for (cycleIdx in 0 until cycleCount) {
            val groupIdx = cycleIdx % codec.groupCount
            for (slotInCycle in 0 until codec.codeLength) {
                events.add(
                    WledEvent(
                        sentTimestampMs = tMs,
                        slotIndex = slotInCycle,
                        phase = ScanPhase.ENCODING,
                        groupIndex = groupIdx,
                        cycleIndex = cycleIdx
                    )
                )
                val captureTs = tMs + syncDelayMs + codec.slotDurationMs * 0.5
                val pose = poseAtProgress(frameIdx.toDouble() / totalFrames.toDouble())
                val litLeds = ArrayList<Vec3>()
                for (ledIdx in 0 until ledCount) {
                    if (SparseEccCodec.ledSlotState(
                            ledIndex = ledIdx,
                            slotInCycle = slotInCycle,
                            activeGroup = groupIdx,
                            groupCount = codec.groupCount
                        )
                    ) {
                        litLeds.add(leds[ledIdx])
                    }
                }
                val gray = renderFrame(intrinsics, pose, litLeds, ambientLevel = 12)
                val path = "enc_%04d.gray".format(frameIdx)
                framesByPath[path] = gray
                framesMeta.add(
                    ScanFrameMeta(
                        frameIndex = frameIdx,
                        timestampMs = captureTs,
                        pose = pose,
                        imagePath = path,
                        meanLuma = computeMeanLuma(gray)
                    )
                )
                frameIdx++
                tMs += codec.slotDurationMs
            }
        }

        return DemoScanBundle(
            session =
            ScanSession(
                ledCount = ledCount,
                intrinsics = intrinsics,
                codec = codec,
                wledEvents = events,
                frames = framesMeta
            ),
            framesByPath = framesByPath
        )
    }

    private fun renderFrame(
        intrinsics: CameraIntrinsics,
        pose: CameraPose,
        litLeds: List<Vec3>,
        ambientLevel: Int
    ): GrayscaleFrame {
        val w = intrinsics.width
        val h = intrinsics.height
        val buf = FloatArray(w * h) { ambientLevel.toFloat() }
        val sigmaSq2 = 2.0 * 1.15 * 1.15
        for (led in litLeds) {
            val p = pose.projectWorldPoint(led, intrinsics) ?: continue
            if (!intrinsics.contains(p.u, p.v)) continue
            val u0 = p.u.toInt()
            val v0 = p.v.toInt()
            for (dy in -3..3) {
                val py = v0 + dy
                if (py !in 0 until h) continue
                val rowOff = py * w
                for (dx in -3..3) {
                    val px = u0 + dx
                    if (px !in 0 until w) continue
                    val du = px - p.u
                    val dv = py - p.v
                    val g = 235.0 * exp(-(du * du + dv * dv) / sigmaSq2)
                    val idx = rowOff + px
                    buf[idx] = (buf[idx] + g.toFloat()).coerceAtMost(255f)
                }
            }
        }
        val luma = ByteArray(w * h) { i -> buf[i].toInt().coerceIn(0, 255).toByte() }
        return GrayscaleFrame(w, h, luma)
    }

    private fun computeMeanLuma(frame: GrayscaleFrame): Double {
        var sum = 0L
        for (b in frame.luma) sum += (b.toInt() and 0xFF)
        return sum.toDouble() / frame.luma.size.coerceAtLeast(1)
    }
}
