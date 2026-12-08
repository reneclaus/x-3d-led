package com.x3dled.core.recon

import com.x3dled.core.model.GrayscaleFrame
import com.x3dled.core.model.LedCloud
import com.x3dled.core.model.LedStatus
import com.x3dled.core.model.ScanFrameMeta
import com.x3dled.core.model.ScanSession
import com.x3dled.core.model.Vec3
import com.x3dled.core.scan.DecoderTuning
import com.x3dled.core.scan.FrameBlobExtractor
import com.x3dled.core.scan.LedObservation
import com.x3dled.core.scan.ShortWindowTracker
import com.x3dled.core.scan.SyncCalibrationResult
import com.x3dled.core.scan.SyncLatencyCalibrator

data class ReconstructionStats(
    val syncDelayMs: Double,
    val syncConfidence: Double,
    val observationCount: Int,
    val uniqueDecodedCount: Int,
    val initialTriangulatedCount: Int,
    val postBaTriangulatedCount: Int,
    val measuredCount: Int,
    val interpolatedCount: Int,
    val unseenCount: Int,
    val meanReprojectionErrorPx: Double
)

data class ReconstructionResult(
    val cloud: LedCloud,
    val syncCalibration: SyncCalibrationResult,
    val stats: ReconstructionStats
)

enum class ReconstructionStage(val label: String) {
    SAVING_RECORDING("Saving recorded frames"),
    SYNC_CALIBRATION("Calibrating WLED sync delay"),
    DECODING("Detecting & decoding LEDs"),
    TRIANGULATION("Triangulating 3D rays"),
    BUNDLE_ADJUSTMENT("Refining camera drift"),
    STRAND_PRIOR("Applying physical strand prior"),
    NORMALIZATION("Normalizing tree coordinates")
}

/**
 * End-to-end 3D LED reconstruction pipeline from a [ScanSession] + frame loader to [LedCloud].
 */
object ReconstructionPipeline {
    fun run(
        session: ScanSession,
        treeId: String = "reconstructed-tree",
        baIterations: Int = 8,
        frameLoader: (ScanFrameMeta) -> GrayscaleFrame?,
        blobExtractor: FrameBlobExtractor? = null,
        sparseRescanMode: Boolean = false,
        rescanBaseCloud: LedCloud? = null,
        decodeParallelism: Int = ShortWindowTracker.defaultParallelism(),
        decoderTuning: DecoderTuning = DecoderTuning.DEFAULT,
        debugStages: ((stage: String, points: Map<Int, Vec3>) -> Unit)? = null,
        debugObservations: ((List<LedObservation>) -> Unit)? = null,
        onProgress: (ReconstructionStage, Float) -> Unit = { _, _ -> }
    ): ReconstructionResult {
        onProgress(ReconstructionStage.SYNC_CALIBRATION, 0.05f)
        val syncResult =
            SyncLatencyCalibrator.calibrate(
                events = session.wledEvents,
                frames = session.frames,
                slotDurationMs = session.codec.calibrationSlotDurationMs,
                frameLoader = frameLoader
            )

        onProgress(ReconstructionStage.DECODING, 0.15f)
        val validFrames = session.frames.filter { it.trackingValid }.ifEmpty { session.frames }
        val treeCenterEst = estimateOrbitCenterDistance(validFrames)
        val extraction =
            ShortWindowTracker.extractWithCache(
                session = session,
                syncDelayMs = syncResult.estimatedDelayMs,
                frameLoader = frameLoader,
                approxTreeDepthMeters = treeCenterEst,
                blobExtractor = blobExtractor,
                parallelism = decodeParallelism,
                tuning = decoderTuning,
                onCycleProgress = { done, total ->
                    val frac = 0.15f + 0.40f * (done.toFloat() / total.coerceAtLeast(1))
                    onProgress(ReconstructionStage.DECODING, frac)
                }
            )
        val observations = extraction.observations
        debugObservations?.invoke(observations)

        val uniqueDecoded = observations.map { it.ledIndex }.toSet().size

        onProgress(ReconstructionStage.TRIANGULATION, 0.55f)
        val initialPoses = validFrames.associate { it.frameIndex to it.pose }
        val initialTri =
            Triangulator.triangulateAll(
                ledCount = session.ledCount,
                observations = observations,
                posesByFrame = initialPoses,
                intrinsics = session.intrinsics,
                minParallaxDeg = 4.0,
                ransacThreshPx = 18.0,
                maxReprojPx = 15.0
            )

        debugStages?.invoke("initialTri", initialTri.mapValues { it.value.position })
        onProgress(ReconstructionStage.BUNDLE_ADJUSTMENT, 0.72f)
        val anchorPriorPoints =
            rescanBaseCloud?.leds
                ?.filter { it.status == LedStatus.MEASURED }
                ?.associate { it.index to it.position() }
                .orEmpty()
        val baResult =
            BundleAdjuster.refine(
                initialPoses = initialPoses,
                initialPoints = initialTri,
                observations = observations,
                intrinsics = session.intrinsics,
                outerIterations = baIterations,
                frameTimestampsMs = validFrames.associate { it.frameIndex to it.timestampMs },
                anchorPriorPoints = anchorPriorPoints
            )

        debugStages?.invoke("postBA", baResult.refinedPoints.mapValues { it.value.position })
        onProgress(ReconstructionStage.STRAND_PRIOR, 0.85f)
        val pass1Strand =
            StrandPriorProcessor.process(
                session.ledCount,
                baResult.refinedPoints,
                sparseMode = sparseRescanMode
            )
        val pass1CleanMap =
            baResult.refinedPoints.filterKeys { idx ->
                pass1Strand.getOrNull(idx)?.status == com.x3dled.core.model.LedStatus.MEASURED
            }

        // 2a. Post-BA clean re-triangulation of previously rejected/unmeasured LEDs
        val obsByLed = observations.groupBy { it.ledIndex }
        val workingMeasured = HashMap(pass1CleanMap)
        for (ledIdx in 0 until session.ledCount) {
            if (ledIdx in workingMeasured) continue
            val priorPt = pass1Strand.getOrNull(ledIdx) ?: continue
            if (priorPt.status == com.x3dled.core.model.LedStatus.UNSEEN) continue
            val ledObs = obsByLed[ledIdx] ?: continue
            if (ledObs.size < 4) continue
            val retri =
                Triangulator.triangulateSingle(
                    ledIndex = ledIdx,
                    observations = ledObs,
                    posesByFrame = baResult.refinedPoses,
                    intrinsics = session.intrinsics,
                    minParallaxDeg = 4.5,
                    ransacThreshPx = 4.5,
                    maxReprojPx = 3.5
                ) ?: continue
            if ((retri.position - priorPt.position()).norm() <= 0.16) {
                workingMeasured[ledIdx] = retri
            }
        }
        var workingStrand =
            StrandPriorProcessor.process(
                session.ledCount,
                workingMeasured,
                sparseMode = sparseRescanMode
            )
        var workingCleanMap =
            HashMap(
                workingMeasured.filterKeys { idx ->
                    workingStrand.getOrNull(idx)?.status == com.x3dled.core.model.LedStatus.MEASURED
                }
            )

        // 2b. 2-pass inward-closing GuidedLedMatcher recovery
        repeat(2) {
            val guidedRecovered =
                GuidedLedMatcher.recoverMissing(
                    ledCount = session.ledCount,
                    groupCount = session.codec.groupCount,
                    strandPointsPass1 = workingStrand,
                    existingMeasured = workingCleanMap,
                    cycles = extraction.cycles,
                    frameLoader = frameLoader,
                    refinedPoses = baResult.refinedPoses,
                    intrinsics = session.intrinsics,
                    approxDepthMeters = treeCenterEst
                )
            if (guidedRecovered.isEmpty()) return@repeat
            workingCleanMap.putAll(guidedRecovered)
            workingStrand =
                StrandPriorProcessor.process(
                    session.ledCount,
                    workingCleanMap,
                    sparseMode = sparseRescanMode
                )
            workingCleanMap =
                HashMap(
                    workingCleanMap.filterKeys { idx ->
                        workingStrand.getOrNull(idx)?.status ==
                            com.x3dled.core.model.LedStatus.MEASURED
                    }
                )
        }
        val strandPoints = workingStrand
        debugStages?.invoke("finalMeasured", workingCleanMap.mapValues { it.value.position })

        onProgress(ReconstructionStage.NORMALIZATION, 0.96f)
        val cloud =
            TreeNormalizer.normalize(
                treeId = treeId,
                points = strandPoints,
                roomPlanes = session.roomPlanes
            )

        val measuredErrors =
            cloud.leds.filter {
                it.status == com.x3dled.core.model.LedStatus.MEASURED
            }.map { it.reprojectionErrorPx }
        val meanReproj = if (measuredErrors.isNotEmpty()) measuredErrors.average() else 0.0

        onProgress(ReconstructionStage.NORMALIZATION, 1.0f)
        return ReconstructionResult(
            cloud = cloud,
            syncCalibration = syncResult,
            stats =
            ReconstructionStats(
                syncDelayMs = syncResult.estimatedDelayMs,
                syncConfidence = syncResult.confidence,
                observationCount = observations.size,
                uniqueDecodedCount = uniqueDecoded,
                initialTriangulatedCount = initialTri.size,
                postBaTriangulatedCount = baResult.refinedPoints.size,
                measuredCount = cloud.measuredCount,
                interpolatedCount = cloud.interpolatedCount,
                unseenCount = cloud.unseenCount,
                meanReprojectionErrorPx = meanReproj
            )
        )
    }

    private fun estimateOrbitCenterDistance(frames: List<ScanFrameMeta>): Double {
        if (frames.size < 4) return 2.15
        // Intersect sampled camera optical forward axes in 3D via least squares so both full 360
        // and partial wall-adjacent arcs estimate scene distance accurately.
        val step = kotlin.math.max(1, frames.size / 32)
        var a00 = 0.0
        var a01 = 0.0
        var a02 = 0.0
        var a11 = 0.0
        var a12 = 0.0
        var a22 = 0.0
        var b0 = 0.0
        var b1 = 0.0
        var b2 = 0.0
        var count = 0
        for (i in frames.indices step step) {
            val pose = frames[i].pose
            val o = pose.position()
            val d = pose.orientation().rotate(
                com.x3dled.core.model.Vec3(0.0, 0.0, 1.0)
            ).normalized()
            val p00 = 1.0 - d.x * d.x
            val p01 = -d.x * d.y
            val p02 = -d.x * d.z
            val p11 = 1.0 - d.y * d.y
            val p12 = -d.y * d.z
            val p22 = 1.0 - d.z * d.z
            a00 += p00
            a01 += p01
            a02 += p02
            a11 += p11
            a12 += p12
            a22 += p22
            b0 += p00 * o.x + p01 * o.y + p02 * o.z
            b1 += p01 * o.x + p11 * o.y + p12 * o.z
            b2 += p02 * o.x + p12 * o.y + p22 * o.z
            count++
        }
        val solved =
            if (count >= 4) solveSymmetric3x3(a00, a01, a02, a11, a12, a22, b0, b1, b2) else null
        if (solved != null) {
            val dists = frames.map { (it.pose.position() - solved).norm() }
            val avgDist = dists.average()
            if (avgDist in 0.8..5.5) {
                return avgDist.coerceIn(1.0, 4.5)
            }
        }
        val cx = frames.map { it.pose.tx }.average()
        val cy = frames.map { it.pose.ty }.average()
        val avgR = frames.map { kotlin.math.hypot(it.pose.tx - cx, it.pose.ty - cy) }.average()
        return avgR.coerceIn(1.0, 4.5)
    }

    private fun solveSymmetric3x3(
        a00: Double,
        a01: Double,
        a02: Double,
        a11: Double,
        a12: Double,
        a22: Double,
        b0: Double,
        b1: Double,
        b2: Double
    ): com.x3dled.core.model.Vec3? {
        val m =
            arrayOf(
                doubleArrayOf(a00, a01, a02, b0),
                doubleArrayOf(a01, a11, a12, b1),
                doubleArrayOf(a02, a12, a22, b2)
            )
        for (col in 0 until 3) {
            var piv = col
            for (row in col + 1 until 3) {
                if (kotlin.math.abs(m[row][col]) > kotlin.math.abs(m[piv][col])) piv = row
            }
            if (kotlin.math.abs(m[piv][col]) < 1e-6) return null
            if (piv != col) {
                val tmp = m[col]
                m[col] = m[piv]
                m[piv] = tmp
            }
            val inv = 1.0 / m[col][col]
            for (j in col until 4) m[col][j] *= inv
            for (r in 0 until 3) {
                if (r == col) continue
                val f = m[r][col]
                for (j in col until 4) m[r][j] -= f * m[col][j]
            }
        }
        return com.x3dled.core.model.Vec3(m[0][3], m[1][3], m[2][3])
    }
}
