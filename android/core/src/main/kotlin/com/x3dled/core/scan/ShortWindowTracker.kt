package com.x3dled.core.scan

import com.x3dled.core.model.CameraIntrinsics
import com.x3dled.core.model.CameraPose
import com.x3dled.core.model.GrayscaleFrame
import com.x3dled.core.model.ScanFrameMeta
import com.x3dled.core.model.ScanPhase
import com.x3dled.core.model.ScanSession
import com.x3dled.core.model.Vec3
import com.x3dled.core.model.WledEvent
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.min

/**
 * Decoded 2D observation of LED [ledIndex] in frame [frameIndex] at sub-pixel `(u, v)`.
 */
data class LedObservation(
    val ledIndex: Int,
    val frameIndex: Int,
    val u: Double,
    val v: Double,
    val weight: Double = 1.0
)

/**
 * Tracks detected LED blobs across short 16-slot group cycles using 1D epipolar / depth-parameterized
 * 3D ray hypotheses, preventing front/back crossing LEDs from hijacking tracks across OFF slots.
 */
object ShortWindowTracker {
    data class SlotFrame(
        val frameMeta: ScanFrameMeta,
        val cycleIndex: Int,
        val groupIndex: Int,
        val slotInCycle: Int,
        val isInterior: Boolean,
        val offsetFromCenterMs: Double = 0.0
    )

    private data class TrackSample(
        val frameIndex: Int,
        val slotInCycle: Int,
        val predU: Double,
        val predV: Double,
        val matchedBlob: DetectedBlob?,
        val signalAboveBg: Double
    )

    private data class CandidateDecode(
        val ledIndex: Int,
        val hammingDist: Int,
        val erasureCount: Int,
        val matchedOnCount: Int,
        val matchedDistinctOnSlots: Int,
        val matchedSlotRatio: Double,
        val unexpectedOffSlots: Int,
        val contrastScore: Double,
        val observations: List<LedObservation>,
        val claimedEndKeys: Set<Pair<Int, Int>>
    )

    data class CycleData(
        val cycleIndex: Int,
        val groupIndex: Int,
        val orderedFrames: List<SlotFrame>,
        val blobsByFrame: Map<Int, List<DetectedBlob>>,
        val blankFrame: ScanFrameMeta?,
        val cycleLeds: IntArray? = null
    )

    data class ExtractionResult(val observations: List<LedObservation>, val cycles: List<CycleData>)

    fun extractObservations(
        session: ScanSession,
        syncDelayMs: Double,
        frameLoader: (ScanFrameMeta) -> GrayscaleFrame?,
        approxTreeDepthMeters: Double = 2.15,
        fastLiveMode: Boolean = false,
        blobExtractor: FrameBlobExtractor? = null
    ): List<LedObservation> = extractWithCache(
        session = session,
        syncDelayMs = syncDelayMs,
        frameLoader = frameLoader,
        approxTreeDepthMeters = approxTreeDepthMeters,
        fastLiveMode = fastLiveMode,
        blobExtractor = blobExtractor
    ).observations

    fun extractWithCache(
        session: ScanSession,
        syncDelayMs: Double,
        frameLoader: (ScanFrameMeta) -> GrayscaleFrame?,
        approxTreeDepthMeters: Double = 2.15,
        onCycleProgress: (completed: Int, total: Int) -> Unit = { _, _ -> },
        fastLiveMode: Boolean = false,
        blobExtractor: FrameBlobExtractor? = null
    ): ExtractionResult {
        val encodingEvents =
            session.wledEvents
                .filter { it.phase == ScanPhase.ENCODING }
                .sortedBy { it.sentTimestampMs }
        if (encodingEvents.isEmpty() || session.frames.isEmpty()) {
            return ExtractionResult(emptyList(), emptyList())
        }

        val slotDurationMs = session.codec.slotDurationMs.toDouble()
        val guardBandMs = min(32.0, slotDurationMs * 0.27)
        val groupCount = session.codec.groupCount
        val codeLength = session.codec.codeLength

        val slotFrames = ArrayList<SlotFrame>(session.frames.size)
        for (frameMeta in session.frames) {
            val tLed = frameMeta.timestampMs - syncDelayMs
            val evIdx = findEventIndex(tLed, encodingEvents) ?: continue
            val ev = encodingEvents[evIdx]
            val offsetInSlot = tLed - ev.sentTimestampMs
            if (offsetInSlot < 6.0 || offsetInSlot > slotDurationMs - 6.0) continue
            val isInterior = offsetInSlot in guardBandMs..(slotDurationMs - guardBandMs)
            slotFrames.add(
                SlotFrame(
                    frameMeta = frameMeta,
                    cycleIndex = ev.cycleIndex,
                    groupIndex = ev.groupIndex,
                    slotInCycle = ev.slotIndex,
                    isInterior = isInterior,
                    offsetFromCenterMs = abs(offsetInSlot - slotDurationMs * 0.5)
                )
            )
        }

        val byCycle = slotFrames.groupBy { it.cycleIndex }
        val totalCycles = byCycle.size
        var completedCycles = 0
        val allObservations = ArrayList<LedObservation>()
        val cycles = ArrayList<CycleData>(totalCycles)
        val nPixels = session.intrinsics.width * session.intrinsics.height
        val scratchBg = if (blobExtractor == null) FloatArray(nPixels) else null
        val scratchFg = if (blobExtractor == null) FloatArray(nPixels) else null
        val scratchSmooth = if (blobExtractor == null) FloatArray(nPixels) else null

        for ((cycleIdx, cycleFrames) in byCycle) {
            val groupIdx = cycleFrames.first().groupIndex
            val cycleLeds = session.cycleLedMap[cycleIdx]?.takeIf { it.isNotEmpty() }?.toIntArray()
            val framesBySlot = cycleFrames.groupBy { it.slotInCycle }

            val selectedBySlot = HashMap<Int, List<SlotFrame>>()
            for ((slot, list) in framesBySlot) {
                val interior = list.filter { it.isInterior }
                val pool = interior.ifEmpty { list }
                selectedBySlot[slot] =
                    if (fastLiveMode) {
                        listOfNotNull(pool.minByOrNull { it.offsetFromCenterMs })
                    } else {
                        pool
                    }
            }

            val blankSlotFrame = selectedBySlot[0]?.firstOrNull()
            val blankImage = blankSlotFrame?.let { frameLoader(it.frameMeta) }

            val loadedImages = HashMap<Int, GrayscaleFrame>()
            val blobsByFrame = HashMap<Int, List<DetectedBlob>>()
            val orderedFrames =
                selectedBySlot.entries
                    .sortedBy { it.key }
                    .flatMap { it.value }
                    .sortedBy { it.frameMeta.timestampMs }

            for (sf in orderedFrames) {
                val img = frameLoader(sf.frameMeta) ?: continue
                loadedImages[sf.frameMeta.frameIndex] = img
                if (sf.slotInCycle != 0) {
                    blobsByFrame[sf.frameMeta.frameIndex] =
                        if (blobExtractor != null) {
                            blobExtractor.detect(
                                frame = img,
                                pose = sf.frameMeta.pose,
                                blankFrame = blankImage,
                                blankPose = blankSlotFrame?.frameMeta?.pose,
                                intrinsics = session.intrinsics,
                                depthMeters = approxTreeDepthMeters,
                                minPeakAboveBg = 20.0,
                                maxBlobs = 280
                            )
                        } else {
                            val warpedBg =
                                if (blankImage != null && blankSlotFrame != null) {
                                    warpBackground(
                                        blankImage = blankImage,
                                        blankPose = blankSlotFrame.frameMeta.pose,
                                        targetPose = sf.frameMeta.pose,
                                        intrinsics = session.intrinsics,
                                        depthMeters = approxTreeDepthMeters,
                                        outBuf = scratchBg
                                    )
                                } else {
                                    null
                                }
                            BlobDetector.detect(
                                frame = img,
                                background = warpedBg,
                                minPeakAboveBg = 20.0,
                                fgBuf = scratchFg,
                                smoothBuf = scratchSmooth
                            )
                        }
                }
            }

            cycles.add(
                CycleData(
                    cycleIndex = cycleIdx,
                    groupIndex = groupIdx,
                    orderedFrames = orderedFrames,
                    blobsByFrame = blobsByFrame,
                    blankFrame = blankSlotFrame?.frameMeta,
                    cycleLeds = cycleLeds
                )
            )

            val cycleObs =
                decodeCycle(
                    orderedFrames = orderedFrames,
                    loadedImages = loadedImages,
                    blobsByFrame = blobsByFrame,
                    blankFrame = blankSlotFrame?.frameMeta,
                    blankImage = blankImage,
                    intrinsics = session.intrinsics,
                    ledCount = session.ledCount,
                    groupIndex = groupIdx,
                    groupCount = groupCount,
                    codeLength = codeLength,
                    approxDepthMeters = approxTreeDepthMeters,
                    fastLiveMode = fastLiveMode,
                    cycleLeds = cycleLeds
                )
            allObservations.addAll(cycleObs)
            completedCycles++
            onCycleProgress(completedCycles, totalCycles)
        }

        return ExtractionResult(allObservations, cycles)
    }

    private fun decodeCycle(
        orderedFrames: List<SlotFrame>,
        loadedImages: Map<Int, GrayscaleFrame>,
        blobsByFrame: Map<Int, List<DetectedBlob>>,
        blankFrame: ScanFrameMeta?,
        blankImage: GrayscaleFrame?,
        intrinsics: CameraIntrinsics,
        ledCount: Int,
        groupIndex: Int,
        groupCount: Int,
        codeLength: Int,
        approxDepthMeters: Double,
        fastLiveMode: Boolean = false,
        cycleLeds: IntArray? = null
    ): List<LedObservation> {
        val decodedObs = ArrayList<LedObservation>()
        val usedSamples = HashSet<Pair<Int, Int>>() // (ledIndex, frameIndex)
        val claimedEndKeys = HashSet<Pair<Int, Int>>()

        val minDepth = (approxDepthMeters - 0.95).coerceAtLeast(0.8)
        val maxDepth = approxDepthMeters + 1.25
        val depthCount = if (fastLiveMode) 7 else 17
        val fallbackDepths =
            DoubleArray(depthCount) { i ->
                minDepth + i * (maxDepth - minDepth) / (depthCount - 1).toDouble()
            }

        val startCandidates =
            listOfNotNull(
                orderedFrames.firstOrNull { it.slotInCycle == 1 },
                orderedFrames.firstOrNull { it.slotInCycle == 2 },
                orderedFrames.firstOrNull { it.slotInCycle == 3 }
            ).distinctBy { it.frameMeta.frameIndex }
        val endCandidates =
            listOfNotNull(
                orderedFrames.lastOrNull { it.slotInCycle == 15 },
                orderedFrames.lastOrNull { it.slotInCycle == 14 },
                orderedFrames.lastOrNull { it.slotInCycle == 13 }
            ).distinctBy { it.frameMeta.frameIndex }
        val anchorTake = if (fastLiveMode) 1 else 2

        // Pass 1: Seed from start anchor frames and pair epipolarly with end anchor candidates
        for (startFrame in startCandidates.take(anchorTake)) {
            val startBlobs = blobsByFrame[startFrame.frameMeta.frameIndex].orEmpty()
            for (seedBlob in startBlobs) {
                if (isAlreadyClaimed(
                        startFrame.frameMeta.frameIndex,
                        seedBlob,
                        claimedEndKeys
                    )
                ) {
                    continue
                }
                val cand =
                    solveSeedBlob(
                        seedFrame = startFrame,
                        seedBlob = seedBlob,
                        partnerFrames = endCandidates,
                        fallbackDepths = fallbackDepths,
                        minDepth = minDepth,
                        maxDepth = maxDepth,
                        orderedFrames = orderedFrames,
                        loadedImages = loadedImages,
                        blobsByFrame = blobsByFrame,
                        blankFrame = blankFrame,
                        blankImage = blankImage,
                        intrinsics = intrinsics,
                        ledCount = ledCount,
                        groupIndex = groupIndex,
                        groupCount = groupCount,
                        codeLength = codeLength,
                        approxDepthMeters = approxDepthMeters,
                        cycleLeds = cycleLeds
                    )
                if (cand != null) {
                    for (obs in cand.observations) {
                        if (usedSamples.add(obs.ledIndex to obs.frameIndex)) {
                            decodedObs.add(obs)
                            if (cand.hammingDist == 0 && cand.erasureCount == 0) {
                                claimedEndKeys.add(obs.frameIndex to packCoord(obs.u, obs.v))
                            }
                        }
                    }
                    if (cand.hammingDist == 0 && cand.erasureCount == 0) {
                        claimedEndKeys.addAll(cand.claimedEndKeys)
                    }
                }
            }
        }

        // Pass 2: Seed from unclaimed end anchor blobs (recovers LEDs occluded at start)
        for (endFrame in endCandidates.take(anchorTake)) {
            val endBlobs = blobsByFrame[endFrame.frameMeta.frameIndex].orEmpty()
            for (endBlob in endBlobs) {
                if (isAlreadyClaimed(
                        endFrame.frameMeta.frameIndex,
                        endBlob,
                        claimedEndKeys
                    )
                ) {
                    continue
                }
                val cand =
                    solveSeedBlob(
                        seedFrame = endFrame,
                        seedBlob = endBlob,
                        partnerFrames = startCandidates,
                        fallbackDepths = fallbackDepths,
                        minDepth = minDepth,
                        maxDepth = maxDepth,
                        orderedFrames = orderedFrames,
                        loadedImages = loadedImages,
                        blobsByFrame = blobsByFrame,
                        blankFrame = blankFrame,
                        blankImage = blankImage,
                        intrinsics = intrinsics,
                        ledCount = ledCount,
                        groupIndex = groupIndex,
                        groupCount = groupCount,
                        codeLength = codeLength,
                        approxDepthMeters = approxDepthMeters,
                        cycleLeds = cycleLeds
                    )
                if (cand != null) {
                    for (obs in cand.observations) {
                        if (usedSamples.add(obs.ledIndex to obs.frameIndex)) {
                            decodedObs.add(obs)
                            if (cand.hammingDist == 0 && cand.erasureCount == 0) {
                                claimedEndKeys.add(obs.frameIndex to packCoord(obs.u, obs.v))
                            }
                        }
                    }
                }
            }
        }

        // Pass 3: Seed from mid-cycle slots (5, 7, 8, 10) for LEDs occluded at both start and end
        if (!fastLiveMode) {
            val midCandidates =
                listOfNotNull(
                    orderedFrames.firstOrNull { it.slotInCycle == 5 },
                    orderedFrames.firstOrNull { it.slotInCycle == 7 },
                    orderedFrames.firstOrNull { it.slotInCycle == 8 },
                    orderedFrames.firstOrNull { it.slotInCycle == 10 }
                ).distinctBy { it.frameMeta.frameIndex }
            val allAnchors =
                (startCandidates + endCandidates + midCandidates)
                    .distinctBy { it.frameMeta.frameIndex }
            for (midFrame in midCandidates) {
                val midBlobs = blobsByFrame[midFrame.frameMeta.frameIndex].orEmpty()
                for (midBlob in midBlobs) {
                    if (isAlreadyClaimed(
                            midFrame.frameMeta.frameIndex,
                            midBlob,
                            claimedEndKeys
                        )
                    ) {
                        continue
                    }
                    val cand =
                        solveSeedBlob(
                            seedFrame = midFrame,
                            seedBlob = midBlob,
                            partnerFrames = allAnchors,
                            fallbackDepths = fallbackDepths,
                            minDepth = minDepth,
                            maxDepth = maxDepth,
                            orderedFrames = orderedFrames,
                            loadedImages = loadedImages,
                            blobsByFrame = blobsByFrame,
                            blankFrame = blankFrame,
                            blankImage = blankImage,
                            intrinsics = intrinsics,
                            ledCount = ledCount,
                            groupIndex = groupIndex,
                            groupCount = groupCount,
                            codeLength = codeLength,
                            approxDepthMeters = approxDepthMeters,
                            minSlotDelta = 4,
                            cycleLeds = cycleLeds
                        )
                    if (cand != null) {
                        for (obs in cand.observations) {
                            if (usedSamples.add(obs.ledIndex to obs.frameIndex)) {
                                decodedObs.add(obs)
                                if (cand.hammingDist == 0 && cand.erasureCount == 0) {
                                    claimedEndKeys.add(obs.frameIndex to packCoord(obs.u, obs.v))
                                }
                            }
                        }
                    }
                }
            }
        }

        return decodedObs
    }

    private fun packCoord(u: Double, v: Double): Int =
        (((u + 0.5).toInt() shl 16) or ((v + 0.5).toInt() and 0xFFFF))

    private fun isAlreadyClaimed(
        frameIndex: Int,
        blob: DetectedBlob,
        claimed: Set<Pair<Int, Int>>
    ): Boolean = (frameIndex to packCoord(blob.u, blob.v)) in claimed

    private fun solveSeedBlob(
        seedFrame: SlotFrame,
        seedBlob: DetectedBlob,
        partnerFrames: List<SlotFrame>,
        fallbackDepths: DoubleArray,
        minDepth: Double,
        maxDepth: Double,
        orderedFrames: List<SlotFrame>,
        loadedImages: Map<Int, GrayscaleFrame>,
        blobsByFrame: Map<Int, List<DetectedBlob>>,
        blankFrame: ScanFrameMeta?,
        blankImage: GrayscaleFrame?,
        intrinsics: CameraIntrinsics,
        ledCount: Int,
        groupIndex: Int,
        groupCount: Int,
        codeLength: Int,
        approxDepthMeters: Double,
        minSlotDelta: Int = 6,
        cycleLeds: IntArray? = null
    ): CandidateDecode? {
        val seedRay = seedFrame.frameMeta.pose.backProjectRay(seedBlob.u, seedBlob.v, intrinsics)
        val hypotheses = ArrayList<Vec3>()

        // 1. Epipolar pairing across candidate partner anchor frames
        for (partnerFrame in partnerFrames) {
            if (abs(partnerFrame.slotInCycle - seedFrame.slotInCycle) < minSlotDelta) continue
            val partnerPose = partnerFrame.frameMeta.pose
            val partnerBlobs = blobsByFrame[partnerFrame.frameMeta.frameIndex].orEmpty()
            for (pb in partnerBlobs) {
                val pRay = partnerPose.backProjectRay(pb.u, pb.v, intrinsics)
                val mid =
                    closestMidpoint(
                        seedRay.origin,
                        seedRay.direction,
                        pRay.origin,
                        pRay.direction,
                        minDepth,
                        maxDepth
                    )
                        ?: continue
                val projSeed =
                    seedFrame.frameMeta.pose.projectWorldPoint(mid, intrinsics) ?: continue
                val projPartner = partnerPose.projectWorldPoint(mid, intrinsics) ?: continue
                val errS = hypot(projSeed.u - seedBlob.u, projSeed.v - seedBlob.v)
                val errP = hypot(projPartner.u - pb.u, projPartner.v - pb.v)
                if (errS <= 6.0 && errP <= 6.0) {
                    hypotheses.add(mid)
                }
            }
            if (hypotheses.size >= 8) break
        }

        var best: CandidateDecode? = null
        for (h in hypotheses) {
            val dec =
                evaluate3DHypothesis(
                    ptWorld = h,
                    orderedFrames = orderedFrames,
                    loadedImages = loadedImages,
                    blobsByFrame = blobsByFrame,
                    blankFrame = blankFrame,
                    blankImage = blankImage,
                    intrinsics = intrinsics,
                    ledCount = ledCount,
                    groupIndex = groupIndex,
                    groupCount = groupCount,
                    codeLength = codeLength,
                    approxDepthMeters = approxDepthMeters,
                    matchRadiusPx = 6.0,
                    cycleLeds = cycleLeds
                )
            if (dec != null && isBetterCandidate(dec, best)) {
                best = dec
            }
        }

        // If epipolar anchor pair yielded a zero-distance clean decode, return immediately!
        if (best != null && best.hammingDist == 0 && best.matchedOnCount >= 5) {
            return best
        }

        // 2. Fallback depth sweep along seedRay (recovers LEDs when partner anchor was occluded)
        for (d in fallbackDepths) {
            val h = seedRay.origin + seedRay.direction * d
            val dec =
                evaluate3DHypothesis(
                    ptWorld = h,
                    orderedFrames = orderedFrames,
                    loadedImages = loadedImages,
                    blobsByFrame = blobsByFrame,
                    blankFrame = blankFrame,
                    blankImage = blankImage,
                    intrinsics = intrinsics,
                    ledCount = ledCount,
                    groupIndex = groupIndex,
                    groupCount = groupCount,
                    codeLength = codeLength,
                    approxDepthMeters = approxDepthMeters,
                    matchRadiusPx = 5.5,
                    cycleLeds = cycleLeds
                )
            if (dec != null &&
                dec.hammingDist == 0 &&
                dec.erasureCount == 0 &&
                dec.unexpectedOffSlots == 0 &&
                dec.matchedDistinctOnSlots >= 5 &&
                dec.matchedSlotRatio >= 0.78 &&
                isBetterCandidate(dec, best)
            ) {
                best = dec
            }
        }

        return best
    }

    private fun isBetterCandidate(cand: CandidateDecode, currentBest: CandidateDecode?): Boolean {
        if (currentBest == null) return true
        if (cand.hammingDist != currentBest.hammingDist) {
            return cand.hammingDist < currentBest.hammingDist
        }
        if (cand.matchedOnCount != currentBest.matchedOnCount) {
            return cand.matchedOnCount > currentBest.matchedOnCount
        }
        return cand.contrastScore > currentBest.contrastScore
    }

    private fun evaluate3DHypothesis(
        ptWorld: Vec3,
        orderedFrames: List<SlotFrame>,
        loadedImages: Map<Int, GrayscaleFrame>,
        blobsByFrame: Map<Int, List<DetectedBlob>>,
        blankFrame: ScanFrameMeta?,
        blankImage: GrayscaleFrame?,
        intrinsics: CameraIntrinsics,
        ledCount: Int,
        groupIndex: Int,
        groupCount: Int,
        codeLength: Int,
        approxDepthMeters: Double,
        matchRadiusPx: Double,
        cycleLeds: IntArray? = null
    ): CandidateDecode? {
        val samples = ArrayList<TrackSample>(orderedFrames.size)
        for (sf in orderedFrames) {
            val img = loadedImages[sf.frameMeta.frameIndex] ?: continue
            val proj = sf.frameMeta.pose.projectWorldPoint(ptWorld, intrinsics) ?: continue
            if (!intrinsics.contains(proj.u, proj.v)) continue

            val frameBlobs = blobsByFrame[sf.frameMeta.frameIndex].orEmpty()
            val match = findNearestBlob(proj.u, proj.v, frameBlobs, maxDistPx = matchRadiusPx)
            val sampleU = match?.u ?: proj.u
            val sampleV = match?.v ?: proj.v
            val bgVal =
                sampleBackgroundAt(
                    u = sampleU,
                    v = sampleV,
                    currPose = sf.frameMeta.pose,
                    currImage = img,
                    blankFrame = blankFrame,
                    blankImage = blankImage,
                    intrinsics = intrinsics,
                    depthMeters = approxDepthMeters
                )
            val peakVal =
                if (match != null) {
                    sampleMaxPatch3x3(img, match.u, match.v)
                } else {
                    sampleBilinear(img, proj.u, proj.v)
                }
            val signal = (peakVal - bgVal).coerceAtLeast(0.0)
            samples.add(
                TrackSample(
                    frameIndex = sf.frameMeta.frameIndex,
                    slotInCycle = sf.slotInCycle,
                    predU = proj.u,
                    predV = proj.v,
                    matchedBlob = match,
                    signalAboveBg = signal
                )
            )
        }

        if (samples.size < 10) return null

        val slotSignals = DoubleArray(codeLength) { Double.NaN }
        val samplesBySlot = samples.groupBy { it.slotInCycle }
        for (s in 0 until codeLength) {
            val slotSamples = samplesBySlot[s] ?: continue
            val vals = slotSamples.map { it.signalAboveBg }.sorted()
            slotSignals[s] = vals[vals.size / 2]
        }

        val codeVals = (2..14).mapNotNull { s -> slotSignals[s].takeIf { !it.isNaN() } }
        if (codeVals.size < 10) return null

        val sortedCode = codeVals.sorted()
        val blankSignal = slotSignals[0].takeIf { !it.isNaN() } ?: 0.0
        val anchorPeak =
            maxOf(
                slotSignals[1].takeIf { !it.isNaN() } ?: 0.0,
                slotSignals[15].takeIf { !it.isNaN() } ?: 0.0,
                sortedCode[sortedCode.size - 2]
            )
        if (anchorPeak < 22.0) return null

        val lowRef = minOf(blankSignal, sortedCode.first())
        // Use 2nd-highest codeword value (capped by 1.35 * median upper half) so a single 255 bloom
        // spike does not raise the threshold above valid ~90-intensity partially occluded ON slots
        val robustHigh = sortedCode[sortedCode.size - 2]
        val highRef = maxOf(robustHigh, minOf(anchorPeak, robustHigh * 1.35 + 15.0))
        val span = highRef - lowRef
        if (span < 22.0) return null

        // Also locate largest gap inside sortedCode for adaptive 2-cluster separation
        var bestGap = -1.0
        var gapMid = lowRef + 0.38 * span
        val allRefs = (listOf(lowRef) + sortedCode).sorted()
        for (k in 0 until allRefs.lastIndex) {
            val g = allRefs[k + 1] - allRefs[k]
            if (g > bestGap && allRefs[k] < highRef * 0.7) {
                bestGap = g
                gapMid = 0.5 * (allRefs[k] + allRefs[k + 1])
            }
        }
        val midThresh =
            if (bestGap > span * 0.24) {
                gapMid
            } else {
                lowRef + 0.38 * span
            }
        val lowThresh = (midThresh - 0.10 * span).coerceAtLeast(lowRef + 0.16 * span)
        val highThresh = (midThresh + 0.10 * span).coerceAtMost(highRef - 0.12 * span)

        var receivedWord = 0
        var erasureMask = 0
        var onSum = 0.0
        var onCount = 0
        var offSum = 0.0
        var offCount = 0

        for (bitIdx in 0 until 13) {
            val slot = bitIdx + 2
            val v = slotSignals[slot]
            if (v.isNaN()) {
                erasureMask = erasureMask or (1 shl bitIdx)
            } else if (v >= highThresh) {
                receivedWord = receivedWord or (1 shl bitIdx)
                onSum += v
                onCount++
            } else if (v <= lowThresh) {
                offSum += v
                offCount++
            } else {
                if (v >= 0.5 * (lowThresh + highThresh)) {
                    receivedWord = receivedWord or (1 shl bitIdx)
                }
                erasureMask = erasureMask or (1 shl bitIdx)
            }
        }

        val erasureCount = Integer.bitCount(erasureMask)
        if (erasureCount > 2) return null
        val dec = SparseEccCodec.decode13x8(receivedWord, erasureMask)
        val localIdx = dec.localIndex ?: return null
        val ledIndex =
            if (cycleLeds != null) {
                if (localIdx in cycleLeds.indices) cycleLeds[localIdx] else return null
            } else {
                localIdx * groupCount + groupIndex
            }
        if (ledIndex !in 0 until ledCount) return null

        val meanOn = if (onCount > 0) onSum / onCount else anchorPeak
        val meanOff = if (offCount > 0) offSum / offCount else blankSignal
        if (meanOn < meanOff * 2.5 + 16.0) return null

        val decodeQuality = if (dec.hammingDistance == 0) 1.0 else 0.72
        val obsList = ArrayList<LedObservation>()
        val claimedEnd = HashSet<Pair<Int, Int>>()
        val expectedOnSlotSet = HashSet<Int>()
        val matchedOnSlotSet = HashSet<Int>()
        val unexpectedOffSlotSet = HashSet<Int>()

        for (sample in samples) {
            if (sample.slotInCycle == 0) continue
            val expectedOn =
                if (cycleLeds != null) {
                    SparseEccCodec.localSlotState(localIdx, sample.slotInCycle)
                } else {
                    SparseEccCodec.ledSlotState(
                        ledIndex,
                        sample.slotInCycle,
                        groupIndex,
                        groupCount
                    )
                }
            if (!expectedOn) {
                val offBlob = sample.matchedBlob
                if (offBlob != null &&
                    hypot(offBlob.u - sample.predU, offBlob.v - sample.predV) <= 3.2 &&
                    slotSignals[sample.slotInCycle] >= highThresh
                ) {
                    unexpectedOffSlotSet.add(sample.slotInCycle)
                }
                continue
            }
            expectedOnSlotSet.add(sample.slotInCycle)
            val blob = sample.matchedBlob ?: continue
            val distPx = hypot(blob.u - sample.predU, blob.v - sample.predV)
            if (distPx > matchRadiusPx) continue
            matchedOnSlotSet.add(sample.slotInCycle)
            if (sample.slotInCycle == 15) {
                claimedEnd.add(blobKey(sample.frameIndex, blob))
            }
            val slotWeight = if (sample.slotInCycle == 1 || sample.slotInCycle == 15) 1.0 else 0.9
            obsList.add(
                LedObservation(
                    ledIndex = ledIndex,
                    frameIndex = sample.frameIndex,
                    u = blob.u,
                    v = blob.v,
                    weight = decodeQuality * slotWeight
                )
            )
        }

        if (obsList.size < 4 || expectedOnSlotSet.isEmpty()) return null
        if (unexpectedOffSlotSet.size > 1) return null
        val matchedSlotRatio = matchedOnSlotSet.size.toDouble() / expectedOnSlotSet.size.toDouble()
        if (matchedOnSlotSet.size < 4 || matchedSlotRatio < 0.62) return null
        if (erasureCount >= 1 && dec.hammingDistance >= 1) {
            if (matchedOnSlotSet.size < 5 ||
                matchedSlotRatio < 0.72 ||
                unexpectedOffSlotSet.isNotEmpty()
            ) {
                return null
            }
        }

        return CandidateDecode(
            ledIndex = ledIndex,
            hammingDist = dec.hammingDistance,
            erasureCount = erasureCount,
            matchedOnCount = obsList.size,
            matchedDistinctOnSlots = matchedOnSlotSet.size,
            matchedSlotRatio = matchedSlotRatio,
            unexpectedOffSlots = unexpectedOffSlotSet.size,
            contrastScore = meanOn - meanOff,
            observations = obsList,
            claimedEndKeys = claimedEnd
        )
    }

    private fun blobKey(frameIndex: Int, blob: DetectedBlob): Pair<Int, Int> =
        frameIndex to (((blob.u + 0.5).toInt() shl 16) or ((blob.v + 0.5).toInt() and 0xFFFF))

    private fun closestMidpoint(
        o1: Vec3,
        d1: Vec3,
        o2: Vec3,
        d2: Vec3,
        minDist: Double,
        maxDist: Double
    ): Vec3? {
        val w0 = o1 - o2
        val b = d1.dot(d2)
        val denom = 1.0 - b * b
        if (abs(denom) < 1e-6) return null
        val d = d1.dot(w0)
        val e = d2.dot(w0)
        val s = (b * e - d) / denom
        val t = (e - b * d) / denom
        if (s < minDist || s > maxDist || t < minDist || t > maxDist) return null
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

    private fun warpBackground(
        blankImage: GrayscaleFrame,
        blankPose: CameraPose,
        targetPose: CameraPose,
        intrinsics: CameraIntrinsics,
        depthMeters: Double,
        outBuf: FloatArray? = null
    ): FloatArray {
        val w = intrinsics.width
        val h = intrinsics.height
        val out = if (outBuf != null && outBuf.size >= w * h) outBuf else FloatArray(w * h)
        if (outBuf != null) out.fill(0f, 0, w * h)
        val rTarget = targetPose.orientation().toRotationMatrix()
        val rBlank = blankPose.orientation().toRotationMatrix()
        val r00 = rBlank[0] * rTarget[0] + rBlank[3] * rTarget[3] + rBlank[6] * rTarget[6]
        val r01 = rBlank[0] * rTarget[1] + rBlank[3] * rTarget[4] + rBlank[6] * rTarget[7]
        val r02 = rBlank[0] * rTarget[2] + rBlank[3] * rTarget[5] + rBlank[6] * rTarget[8]
        val r10 = rBlank[1] * rTarget[0] + rBlank[4] * rTarget[3] + rBlank[7] * rTarget[6]
        val r11 = rBlank[1] * rTarget[1] + rBlank[4] * rTarget[4] + rBlank[7] * rTarget[7]
        val r12 = rBlank[1] * rTarget[2] + rBlank[4] * rTarget[5] + rBlank[7] * rTarget[8]
        val r20 = rBlank[2] * rTarget[0] + rBlank[5] * rTarget[3] + rBlank[8] * rTarget[6]
        val r21 = rBlank[2] * rTarget[1] + rBlank[5] * rTarget[4] + rBlank[8] * rTarget[7]
        val r22 = rBlank[2] * rTarget[2] + rBlank[5] * rTarget[5] + rBlank[8] * rTarget[8]

        val dt = targetPose.position() - blankPose.position()
        val tx = (rBlank[0] * dt.x + rBlank[3] * dt.y + rBlank[6] * dt.z) / depthMeters
        val ty = (rBlank[1] * dt.x + rBlank[4] * dt.y + rBlank[7] * dt.z) / depthMeters
        val tz = (rBlank[2] * dt.x + rBlank[5] * dt.y + rBlank[8] * dt.z) / depthMeters

        val invFx = 1.0 / intrinsics.fx
        val invFy = 1.0 / intrinsics.fy
        val cx = intrinsics.cx
        val cy = intrinsics.cy
        val fx = intrinsics.fx
        val fy = intrinsics.fy
        val bw = blankImage.width
        val bh = blankImage.height
        val bLuma = blankImage.luma

        for (y in 0 until h) {
            val ny = (y - cy) * invFy
            val rowOff = y * w
            val bxBase = r01 * ny + r02 + tx
            val byBase = r11 * ny + r12 + ty
            val bzBase = r21 * ny + r22 + tz
            for (x in 0 until w) {
                val nx = (x - cx) * invFx
                val bz = r20 * nx + bzBase
                if (bz > 0.1) {
                    val invZ = 1.0 / bz
                    val bu = (fx * (r00 * nx + bxBase) * invZ + cx + 0.5).toInt()
                    val bv = (fy * (r10 * nx + byBase) * invZ + cy + 0.5).toInt()
                    if (bu in 0 until bw && bv in 0 until bh) {
                        out[rowOff + x] = (bLuma[bv * bw + bu].toInt() and 0xFF).toFloat()
                    }
                }
            }
        }
        return out
    }

    private fun findEventIndex(tLedMs: Double, events: List<WledEvent>): Int? {
        if (events.isEmpty() || tLedMs < events.first().sentTimestampMs) return null
        var lo = 0
        var hi = events.lastIndex
        var ans = 0
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            if (events[mid].sentTimestampMs <= tLedMs) {
                ans = mid
                lo = mid + 1
            } else {
                hi = mid - 1
            }
        }
        return ans
    }
}
