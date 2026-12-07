package com.x3dled.core.recon

import com.x3dled.core.model.CameraIntrinsics
import com.x3dled.core.model.CameraPose
import com.x3dled.core.model.GrayscaleFrame
import com.x3dled.core.model.LedPoint
import com.x3dled.core.model.LedStatus
import com.x3dled.core.model.ScanFrameMeta
import com.x3dled.core.model.Vec3
import com.x3dled.core.scan.DetectedBlob
import com.x3dled.core.scan.LedObservation
import com.x3dled.core.scan.ShortWindowTracker
import com.x3dled.core.scan.SparseEccCodec
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.sqrt

/**
 * Pass 2 Top-Down Strand-Guided Recovery:
 * Uses the bundle-adjusted poses and Pass-1 strand-interpolated 3D priors for any LEDs still
 * marked INTERPOLATED/UNSEEN, locates candidate blobs within a tight 24px search window around the
 * projected prior, verifies their temporal intensity profile directly against the LED's known
 * 16-slot binary signature `C(i)`, and triangulates with strict spatial consistency (`<= 18 cm`).
 */
object GuidedLedMatcher {
    fun recoverMissing(
        ledCount: Int,
        groupCount: Int,
        strandPointsPass1: List<LedPoint>,
        existingMeasured: Map<Int, TriangulatedLed>,
        cycles: List<ShortWindowTracker.CycleData>,
        frameLoader: (ScanFrameMeta) -> GrayscaleFrame?,
        refinedPoses: Map<Int, CameraPose>,
        intrinsics: CameraIntrinsics,
        approxDepthMeters: Double
    ): Map<Int, TriangulatedLed> {
        val missingByGroup = HashMap<Int, MutableList<Pair<Int, Vec3>>>()
        for (ledIdx in 0 until ledCount) {
            if (ledIdx in existingMeasured) continue
            val priorPt = strandPointsPass1.getOrNull(ledIdx) ?: continue
            if (priorPt.status == LedStatus.UNSEEN) continue
            missingByGroup.getOrPut(ledIdx % groupCount) { ArrayList() }
                .add(ledIdx to priorPt.position())
        }
        if (missingByGroup.isEmpty()) return emptyMap()

        val guidedObsByLed = HashMap<Int, MutableList<LedObservation>>()
        for (cycle in cycles) {
            if (cycle.orderedFrames.size < 8) continue
            val cycleLeds = cycle.cycleLeds
            val candidates: List<Triple<Int, Vec3, Int?>> =
                if (cycleLeds != null) {
                    val list = ArrayList<Triple<Int, Vec3, Int?>>()
                    for (localIdx in cycleLeds.indices) {
                        val ledIdx = cycleLeds[localIdx]
                        if (ledIdx in existingMeasured || ledIdx !in 0 until ledCount) continue
                        val priorPt = strandPointsPass1.getOrNull(ledIdx) ?: continue
                        if (priorPt.status == LedStatus.UNSEEN) continue
                        list.add(Triple(ledIdx, priorPt.position(), localIdx))
                    }
                    list
                } else {
                    missingByGroup[cycle.groupIndex].orEmpty()
                        .map { (ledIdx, pos) -> Triple(ledIdx, pos, null) }
                }
            if (candidates.isEmpty()) continue
            val loadedImages = HashMap<Int, GrayscaleFrame>(cycle.orderedFrames.size)
            for (sf in cycle.orderedFrames) {
                val img = frameLoader(sf.frameMeta) ?: continue
                loadedImages[sf.frameMeta.frameIndex] = img
            }
            if (loadedImages.isEmpty()) continue
            val blankImg = cycle.blankFrame?.let { bf ->
                loadedImages[bf.frameIndex] ?: frameLoader(bf)
            }

            for ((ledIdx, xPrior, localIdxOverride) in candidates) {
                val cycleObs =
                    matchInCycle(
                        ledIndex = ledIdx,
                        groupIndex = cycle.groupIndex,
                        groupCount = groupCount,
                        localIdxOverride = localIdxOverride,
                        xPrior = xPrior,
                        cycle = cycle,
                        loadedImages = loadedImages,
                        blankImage = blankImg,
                        refinedPoses = refinedPoses,
                        intrinsics = intrinsics,
                        approxDepthMeters = approxDepthMeters
                    )
                if (cycleObs.isNotEmpty()) {
                    guidedObsByLed.getOrPut(ledIdx) { ArrayList() }.addAll(cycleObs)
                }
            }
        }

        val recovered = HashMap<Int, TriangulatedLed>()
        for ((ledIdx, guidedObs) in guidedObsByLed) {
            if (guidedObs.size < 3) continue
            val priorPt = strandPointsPass1.getOrNull(ledIdx) ?: continue
            val xPrior = priorPt.position()
            val tri =
                Triangulator.triangulateSingle(
                    ledIndex = ledIdx,
                    observations = guidedObs,
                    posesByFrame = refinedPoses,
                    intrinsics = intrinsics,
                    minParallaxDeg = 4.5,
                    ransacThreshPx = 5.0,
                    maxReprojPx = 4.0
                ) ?: continue

            if ((tri.position - xPrior).norm() <= 0.11) {
                recovered[ledIdx] = tri
            }
        }
        return recovered
    }

    private fun slotExpectedOn(
        ledIndex: Int,
        slotInCycle: Int,
        groupIndex: Int,
        groupCount: Int,
        localIdxOverride: Int?
    ): Boolean = if (localIdxOverride != null) {
        SparseEccCodec.localSlotState(localIdxOverride, slotInCycle)
    } else {
        SparseEccCodec.ledSlotState(ledIndex, slotInCycle, groupIndex, groupCount)
    }

    private fun matchInCycle(
        ledIndex: Int,
        groupIndex: Int,
        groupCount: Int,
        localIdxOverride: Int?,
        xPrior: Vec3,
        cycle: ShortWindowTracker.CycleData,
        loadedImages: Map<Int, GrayscaleFrame>,
        blankImage: GrayscaleFrame?,
        refinedPoses: Map<Int, CameraPose>,
        intrinsics: CameraIntrinsics,
        approxDepthMeters: Double
    ): List<LedObservation> {
        val frames = cycle.orderedFrames
        if (frames.size < 8) return emptyList()

        // Find candidate blobs within 24px of projected prior on expected-ON slots
        val candidateSpots = ArrayList<Pair<ShortWindowTracker.SlotFrame, DetectedBlob>>()
        for (sf in frames) {
            if (sf.slotInCycle == 0) continue
            if (!slotExpectedOn(
                    ledIndex,
                    sf.slotInCycle,
                    groupIndex,
                    groupCount,
                    localIdxOverride
                )
            ) {
                continue
            }
            val pose = refinedPoses[sf.frameMeta.frameIndex] ?: sf.frameMeta.pose
            val proj = pose.projectWorldPoint(xPrior, intrinsics) ?: continue
            if (!intrinsics.contains(proj.u, proj.v)) continue
            val blobs = cycle.blobsByFrame[sf.frameMeta.frameIndex].orEmpty()
            for (b in blobs) {
                if (hypot(b.u - proj.u, b.v - proj.v) <= 30.0) {
                    candidateSpots.add(sf to b)
                }
            }
        }
        if (candidateSpots.isEmpty()) return emptyList()

        // Build candidate 3D hypotheses around xPrior:
        // 1) Epipolar pairs from widely separated ON slots near xPrior
        // 2) Ray projection at xPrior depth
        val hypotheses = ArrayList<Vec3>()
        val firstSpot = candidateSpots.first()
        val lastSpot = candidateSpots.last()
        val sampleSpots =
            if (candidateSpots.size <= 6) {
                candidateSpots
            } else {
                listOf(
                    firstSpot,
                    candidateSpots[candidateSpots.size / 3],
                    candidateSpots[(2 * candidateSpots.size) / 3],
                    lastSpot
                )
            }

        for (i in sampleSpots.indices) {
            val (sfA, bA) = sampleSpots[i]
            val pA = refinedPoses[sfA.frameMeta.frameIndex] ?: sfA.frameMeta.pose
            val rayA = pA.backProjectRay(bA.u, bA.v, intrinsics)
            // Depth-pinned hypothesis at xPrior distance
            val depthPrior = (xPrior - rayA.origin).dot(rayA.direction).coerceIn(0.6, 5.0)
            val atPriorDepth = rayA.origin + rayA.direction * depthPrior
            if ((atPriorDepth - xPrior).norm() <= 0.22) {
                hypotheses.add(atPriorDepth)
            }
            for (j in i + 1 until sampleSpots.size) {
                val (sfB, bB) = sampleSpots[j]
                if (abs(sfB.slotInCycle - sfA.slotInCycle) < 4) continue
                val pB = refinedPoses[sfB.frameMeta.frameIndex] ?: sfB.frameMeta.pose
                val rayB = pB.backProjectRay(bB.u, bB.v, intrinsics)
                val mid =
                    closestMidpointNear(rayA.origin, rayA.direction, rayB.origin, rayB.direction)
                        ?: continue
                if ((mid - xPrior).norm() <= 0.22) {
                    hypotheses.add(mid)
                }
            }
        }
        if (hypotheses.isEmpty()) {
            hypotheses.add(xPrior)
        }

        var bestCorr = -1.0
        var bestObs: List<LedObservation> = emptyList()

        for (cand in hypotheses.take(10)) {
            val eval =
                verifySignature(
                    ledIndex = ledIndex,
                    groupIndex = groupIndex,
                    groupCount = groupCount,
                    localIdxOverride = localIdxOverride,
                    ptWorld = cand,
                    cycle = cycle,
                    loadedImages = loadedImages,
                    blankImage = blankImage,
                    refinedPoses = refinedPoses,
                    intrinsics = intrinsics,
                    approxDepthMeters = approxDepthMeters
                ) ?: continue
            if (eval.first > bestCorr) {
                bestCorr = eval.first
                bestObs = eval.second
            }
        }
        return bestObs
    }

    private fun verifySignature(
        ledIndex: Int,
        groupIndex: Int,
        groupCount: Int,
        localIdxOverride: Int?,
        ptWorld: Vec3,
        cycle: ShortWindowTracker.CycleData,
        loadedImages: Map<Int, GrayscaleFrame>,
        blankImage: GrayscaleFrame?,
        refinedPoses: Map<Int, CameraPose>,
        intrinsics: CameraIntrinsics,
        approxDepthMeters: Double
    ): Pair<Double, List<LedObservation>>? {
        val codeLength = SparseEccCodec.CODE_LENGTH
        val signalsBySlot = HashMap<Int, MutableList<Double>>()
        val matchedOnSlots = HashSet<Int>()
        val expectedOnSlots = HashSet<Int>()
        val offBlobFrames = ArrayList<Pair<Int, Double>>() // (slot, signal)
        val obsList = ArrayList<LedObservation>()

        for (sf in cycle.orderedFrames) {
            val img = loadedImages[sf.frameMeta.frameIndex] ?: continue
            val pose = refinedPoses[sf.frameMeta.frameIndex] ?: sf.frameMeta.pose
            val proj = pose.projectWorldPoint(ptWorld, intrinsics) ?: continue
            if (!intrinsics.contains(proj.u, proj.v)) continue

            val blobs = cycle.blobsByFrame[sf.frameMeta.frameIndex].orEmpty()
            val match = findNearestBlob(proj.u, proj.v, blobs, 5.2)
            val su = match?.u ?: proj.u
            val sv = match?.v ?: proj.v
            val bg =
                sampleBackgroundAt(
                    u = su,
                    v = sv,
                    currPose = pose,
                    currImage = img,
                    blankFrame = cycle.blankFrame,
                    blankImage = blankImage,
                    intrinsics = intrinsics,
                    depthMeters = approxDepthMeters
                )
            val peak =
                if (match != null) {
                    sampleMaxPatch3x3(img, match.u, match.v)
                } else {
                    sampleBilinear(img, proj.u, proj.v)
                }
            val sig = (peak - bg).coerceAtLeast(0.0)
            signalsBySlot.getOrPut(sf.slotInCycle) { ArrayList() }.add(sig)

            if (sf.slotInCycle == 0) continue
            val expectedOn =
                slotExpectedOn(ledIndex, sf.slotInCycle, groupIndex, groupCount, localIdxOverride)
            if (expectedOn) {
                expectedOnSlots.add(sf.slotInCycle)
                if (match != null) {
                    matchedOnSlots.add(sf.slotInCycle)
                    val slotW = if (sf.slotInCycle == 1 || sf.slotInCycle == 15) 1.0 else 0.9
                    obsList.add(
                        LedObservation(
                            ledIndex = ledIndex,
                            frameIndex = sf.frameMeta.frameIndex,
                            u = match.u,
                            v = match.v,
                            weight = 0.88 * slotW
                        )
                    )
                }
            } else if (match != null && hypot(match.u - proj.u, match.v - proj.v) <= 3.0) {
                offBlobFrames.add(sf.slotInCycle to sig)
            }
        }

        if (matchedOnSlots.size < 4 || expectedOnSlots.isEmpty()) return null
        if (matchedOnSlots.size.toDouble() / expectedOnSlots.size.toDouble() < 0.50) return null

        // Compute per-slot median intensities and Pearson correlation with expected binary vector C(i)
        val slotMedians = ArrayList<Double>(codeLength)
        val expectedBits = ArrayList<Double>(codeLength)
        val onVals = ArrayList<Double>()
        val offVals = ArrayList<Double>()

        for (s in 0 until codeLength) {
            val vals = signalsBySlot[s] ?: continue
            vals.sort()
            val med = vals[vals.size / 2]
            val expOn = slotExpectedOn(ledIndex, s, groupIndex, groupCount, localIdxOverride)
            slotMedians.add(med)
            expectedBits.add(if (expOn) 1.0 else 0.0)
            if (expOn) onVals.add(med) else offVals.add(med)
        }
        if (slotMedians.size < 10 || onVals.size < 4 || offVals.size < 4) return null

        val sortedOn = onVals.sorted()
        val upperOnMean = sortedOn.subList(sortedOn.size / 3, sortedOn.size).average()
        val meanOff = offVals.average()
        if (upperOnMean < meanOff * 2.5 + 18.0) return null

        // Reject if multiple distinct OFF slots had bright blobs on the exact predicted pixel
        val unexpectedOffSlots =
            offBlobFrames
                .filter { (_, sig) -> sig > 0.55 * upperOnMean }
                .map { it.first }
                .toSet()
        if (unexpectedOffSlots.size > 1) return null

        val corr = pearsonCorrelation(slotMedians, expectedBits)
        if (corr < 0.64) return null
        if (obsList.size < 4 && corr < 0.78) return null

        return corr to obsList
    }

    private fun pearsonCorrelation(a: List<Double>, b: List<Double>): Double {
        val ma = a.average()
        val mb = b.average()
        var num = 0.0
        var da2 = 0.0
        var db2 = 0.0
        for (i in a.indices) {
            val da = a[i] - ma
            val db = b[i] - mb
            num += da * db
            da2 += da * da
            db2 += db * db
        }
        val denom = sqrt(da2 * db2)
        return if (denom > 1e-9) num / denom else 0.0
    }

    private fun closestMidpointNear(o1: Vec3, d1: Vec3, o2: Vec3, d2: Vec3): Vec3? {
        val w0 = o1 - o2
        val b = d1.dot(d2)
        val denom = 1.0 - b * b
        if (abs(denom) < 1e-6) return null
        val d = d1.dot(w0)
        val e = d2.dot(w0)
        val s = (b * e - d) / denom
        val t = (e - b * d) / denom
        if (s < 0.5 || s > 5.0 || t < 0.5 || t > 5.0) return null
        val p1 = o1 + d1 * s
        val p2 = o2 + d2 * t
        if ((p1 - p2).norm() > 0.14) return null
        return (p1 + p2) * 0.5
    }

    private fun findNearestBlob(
        u: Double,
        v: Double,
        blobs: List<DetectedBlob>,
        maxDistPx: Double
    ): DetectedBlob? {
        var best: DetectedBlob? = null
        var bestD2 = maxDistPx * maxDistPx
        for (b in blobs) {
            val du = b.u - u
            val dv = b.v - v
            val d2 = du * du + dv * dv
            if (d2 <= bestD2) {
                bestD2 = d2
                best = b
            }
        }
        return best
    }

    private fun sampleBilinear(img: GrayscaleFrame, u: Double, v: Double): Double {
        val x0 = u.toInt().coerceIn(0, img.width - 2)
        val y0 = v.toInt().coerceIn(0, img.height - 2)
        val fx = (u - x0).coerceIn(0.0, 1.0)
        val fy = (v - y0).coerceIn(0.0, 1.0)
        val c00 = img.getLuma(x0, y0).toDouble()
        val c10 = img.getLuma(x0 + 1, y0).toDouble()
        val c01 = img.getLuma(x0, y0 + 1).toDouble()
        val c11 = img.getLuma(x0 + 1, y0 + 1).toDouble()
        return (1.0 - fy) * ((1.0 - fx) * c00 + fx * c10) +
            fy * ((1.0 - fx) * c01 + fx * c11)
    }

    private fun sampleMaxPatch3x3(img: GrayscaleFrame, u: Double, v: Double): Double {
        val x0 = (u + 0.5).toInt().coerceIn(0, img.width - 1)
        val y0 = (v + 0.5).toInt().coerceIn(0, img.height - 1)
        var peak = 0
        for (dy in -1..1) {
            val yy = (y0 + dy).coerceIn(0, img.height - 1)
            for (dx in -1..1) {
                val xx = (x0 + dx).coerceIn(0, img.width - 1)
                val valPx = img.getLuma(xx, yy)
                if (valPx > peak) peak = valPx
            }
        }
        return peak.toDouble()
    }

    private fun sampleBackgroundAt(
        u: Double,
        v: Double,
        currPose: CameraPose,
        currImage: GrayscaleFrame,
        blankFrame: ScanFrameMeta?,
        blankImage: GrayscaleFrame?,
        intrinsics: CameraIntrinsics,
        depthMeters: Double
    ): Double {
        if (blankFrame != null && blankImage != null) {
            val warped = currPose.warpPixelTo(u, v, intrinsics, blankFrame.pose, depthMeters)
            if (warped != null && intrinsics.contains(warped.u, warped.v)) {
                val bx = (warped.u + 0.5).toInt().coerceIn(0, blankImage.width - 1)
                val by = (warped.v + 0.5).toInt().coerceIn(0, blankImage.height - 1)
                return blankImage.getLuma(bx, by).toDouble()
            }
        }
        val cx = (u + 0.5).toInt().coerceIn(0, currImage.width - 1)
        val cy = (v + 0.5).toInt().coerceIn(0, currImage.height - 1)
        var minVal = 255
        for (dy in -4..4 step 2) {
            val yy = (cy + dy).coerceIn(0, currImage.height - 1)
            for (dx in -4..4 step 2) {
                if (abs(dx) <= 1 && abs(dy) <= 1) continue
                val xx = (cx + dx).coerceIn(0, currImage.width - 1)
                val pv = currImage.getLuma(xx, yy)
                if (pv < minVal) minVal = pv
            }
        }
        return minVal.toDouble()
    }
}
