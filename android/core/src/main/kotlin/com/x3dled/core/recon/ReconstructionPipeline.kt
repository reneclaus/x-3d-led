package com.x3dled.core.recon

import com.x3dled.core.model.GrayscaleFrame
import com.x3dled.core.model.LedCloud
import com.x3dled.core.model.ScanFrameMeta
import com.x3dled.core.model.ScanSession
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
        baIterations: Int = 6,
        frameLoader: (ScanFrameMeta) -> GrayscaleFrame?,
        onProgress: (ReconstructionStage, Float) -> Unit = { _, _ -> }
    ): ReconstructionResult {
        onProgress(ReconstructionStage.SYNC_CALIBRATION, 0.05f)
        val syncResult =
            SyncLatencyCalibrator.calibrate(
                events = session.wledEvents,
                frames = session.frames,
                slotDurationMs = session.codec.calibrationSlotDurationMs
            )

        onProgress(ReconstructionStage.DECODING, 0.25f)
        val treeCenterEst = estimateOrbitCenterDistance(session.frames)
        val extraction =
            ShortWindowTracker.extractWithCache(
                session = session,
                syncDelayMs = syncResult.estimatedDelayMs,
                frameLoader = frameLoader,
                approxTreeDepthMeters = treeCenterEst
            )
        val observations = extraction.observations

        val uniqueDecoded = observations.map { it.ledIndex }.toSet().size

        onProgress(ReconstructionStage.TRIANGULATION, 0.55f)
        val initialPoses = session.frames.associate { it.frameIndex to it.pose }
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

        onProgress(ReconstructionStage.BUNDLE_ADJUSTMENT, 0.72f)
        val baResult =
            BundleAdjuster.refine(
                initialPoses = initialPoses,
                initialPoints = initialTri,
                observations = observations,
                intrinsics = session.intrinsics,
                outerIterations = baIterations
            )

        onProgress(ReconstructionStage.STRAND_PRIOR, 0.85f)
        val pass1Strand = StrandPriorProcessor.process(session.ledCount, baResult.refinedPoints)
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
        var workingStrand = StrandPriorProcessor.process(session.ledCount, workingMeasured)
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
                    refinedPoses = baResult.refinedPoses,
                    intrinsics = session.intrinsics,
                    approxDepthMeters = treeCenterEst
                )
            if (guidedRecovered.isEmpty()) return@repeat
            workingCleanMap.putAll(guidedRecovered)
            workingStrand = StrandPriorProcessor.process(session.ledCount, workingCleanMap)
            workingCleanMap =
                HashMap(
                    workingCleanMap.filterKeys { idx ->
                        workingStrand.getOrNull(idx)?.status ==
                            com.x3dled.core.model.LedStatus.MEASURED
                    }
                )
        }
        val strandPoints = workingStrand

        onProgress(ReconstructionStage.NORMALIZATION, 0.96f)
        val cloud = TreeNormalizer.normalize(treeId = treeId, points = strandPoints)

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
        // Average XY radius of camera poses around centroid
        val cx = frames.map { it.pose.tx }.average()
        val cy = frames.map { it.pose.ty }.average()
        val avgR = frames.map { kotlin.math.hypot(it.pose.tx - cx, it.pose.ty - cy) }.average()
        return avgR.coerceIn(1.0, 4.5)
    }
}
