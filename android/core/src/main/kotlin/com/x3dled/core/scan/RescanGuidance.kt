package com.x3dled.core.scan

import com.x3dled.core.model.CameraIntrinsics
import com.x3dled.core.model.CameraPose
import com.x3dled.core.model.LedCloud
import com.x3dled.core.model.LedStatus
import com.x3dled.core.model.ScanFrameMeta
import com.x3dled.core.model.Vec3
import com.x3dled.core.recon.Triangulator
import kotlin.math.ceil

enum class RescanLedRole {
    TARGET,
    ANCHOR,
    IGNORED
}

/**
 * Per-LED emission state: high-luminance active flashes whose color shows progress (`Orange`
 * unseen, `Magenta` seen in one cycle, `Green` confirmed by two agreeing cycles), softer white for
 * rescan alignment anchors, [DRIFT_ANCHOR] for sparse fresh-scan bundle-adjustment tie points,
 * and completely off (`0x000000`) once saturated.
 *
 * [idleRgb] is emitted on ALL slots (`0..15`) of cycles the LED is not scheduled in (and ALL slots
 * when [steadyAlways] is `true`). Every state now idles dark: on camera the old dim status glows
 * were about half as bright as an active flash and, with camera motion, survived blank-slot
 * subtraction as clutter that the decoder stitched into false tracks (DECISIONS.md 6.20).
 */
enum class LiveLedState(
    val activeRgb: Int,
    val idleRgb: Int = 0x000000,
    val steadyAlways: Boolean = false
) {
    IGNORED(activeRgb = 0x000000, idleRgb = 0x000000),
    ANCHOR_NEEDED(activeRgb = 0x808080, idleRgb = 0x000000),
    ANCHOR_LOCKED(activeRgb = 0x686868, idleRgb = 0x000000),
    TARGET_UNSEEN(activeRgb = 0xFF7018),
    TARGET_PARTIAL(activeRgb = 0xFF55FF),
    TARGET_LOCKED(activeRgb = 0x18B818),
    DRIFT_ANCHOR(activeRgb = 0x20B820, idleRgb = 0x000000),
    TARGET_SATURATED(activeRgb = 0x000000, idleRgb = 0x000000, steadyAlways = true);

    val packedRgb: Int get() = activeRgb
}

data class RescanColorPalette(
    val activeRgb: IntArray,
    val idleRgb: IntArray,
    val steadyAlways: BooleanArray
)

data class LiveScanProgressSnapshot(
    val isRescanMode: Boolean = false,
    val liveSyncLocked: Boolean = false,
    val syncDelayMs: Double? = null,
    val decodedCycles: Int = 0,
    val expectedMissingCount: Int = 0,
    val missingPartialCount: Int = 0,
    val missingLockedCount: Int = 0,
    val anchorsTotalCount: Int = 0,
    val anchorsLockedCount: Int = 0,
    val totalDecodedLeds: Int = 0,
    val totalLockedLeds: Int = 0,
    val activeGroupCount: Int = 4,
    val usingGpuAcceleration: Boolean = false
)

/**
 * Helpers for selective rescan illumination and spatially spread alignment anchor selection.
 */
object RescanGuidance {
    /**
     * Selects up to [maxAnchors] high-quality `MEASURED` LEDs from [baseCloud] via deterministic
     * 3D farthest-point sampling so rescan alignment stays rigid even across partial views.
     */
    fun selectAnchors(baseCloud: LedCloud, maxAnchors: Int = 48): Set<Int> {
        val candidates = baseCloud.leds.filter { it.status == LedStatus.MEASURED }
        if (candidates.isEmpty() || maxAnchors <= 0) return emptySet()
        if (candidates.size <= maxAnchors) return candidates.mapTo(HashSet()) { it.index }

        fun quality(idx: Int): Double {
            val pt = candidates[idx]
            return pt.observationCount.coerceAtLeast(1) /
                (0.5 + pt.reprojectionErrorPx.coerceAtLeast(0.1))
        }

        val chosen = HashSet<Int>(maxAnchors)
        var bestStart = 0
        var bestQ = -1.0
        for (i in candidates.indices) {
            val q = quality(i)
            if (q > bestQ) {
                bestQ = q
                bestStart = i
            }
        }
        chosen.add(bestStart)

        val minDistSq = DoubleArray(candidates.size) { i ->
            (candidates[i].position() - candidates[bestStart].position()).normSq()
        }

        while (chosen.size < maxAnchors) {
            var nextIdx = -1
            var bestScore = -1.0
            for (i in candidates.indices) {
                if (i in chosen) continue
                // Break ties within ~1mm using measurement quality.
                val score = minDistSq[i] + quality(i) * 1e-6
                if (score > bestScore) {
                    bestScore = score
                    nextIdx = i
                }
            }
            if (nextIdx < 0) break
            chosen.add(nextIdx)
            val newPos = candidates[nextIdx].position()
            for (i in candidates.indices) {
                if (i in chosen) continue
                val dSq = (candidates[i].position() - newPos).normSq()
                if (dSq < minDistSq[i]) minDistSq[i] = dSq
            }
        }

        return chosen.mapTo(HashSet(chosen.size)) { candidates[it].index }
    }

    /**
     * Gap brackets: the `MEASURED` LEDs immediately before and after every run of non-`MEASURED`
     * LEDs in strand order (a run touching either strip end has a single bracket).
     *
     * Rescanning brackets gives each gap reference points measured in the same session as the
     * newly found LEDs, so `CloudMerger` can check those LEDs against the strand-length bound
     * without alignment error. It also re-verifies the bracket itself: LEDs bordering a hard to
     * see stretch are often only borderline visible, and their base positions are wrong far more
     * often than average.
     */
    fun selectGapBrackets(baseCloud: LedCloud): Set<Int> {
        val n = baseCloud.ledCount
        if (n <= 0) return emptySet()
        val measured = BooleanArray(n)
        for (pt in baseCloud.leds) {
            if (pt.index in 0 until n && pt.status == LedStatus.MEASURED) measured[pt.index] = true
        }
        if (measured.none { it }) return emptySet()
        val brackets = HashSet<Int>()
        var i = 0
        while (i < n) {
            if (measured[i]) {
                i++
                continue
            }
            val start = i
            while (i < n && !measured[i]) i++
            val end = i - 1
            if (start - 1 >= 0) brackets.add(start - 1)
            if (end + 1 < n) brackets.add(end + 1)
        }
        return brackets
    }
}

/**
 * Thread-safe incremental tracker updated cycle-by-cycle during live scans and read by the WLED
 * pattern driver to color LEDs dynamically according to accumulated 3D localizability.
 */
class LiveScanProgressTracker(val ledCount: Int, baseCloud: LedCloud?, maxAnchors: Int = 48) {
    val isRescanMode: Boolean = baseCloud != null && baseCloud.measuredCount > 0
    val roles: Array<RescanLedRole>

    private val expectedMissingMask: BooleanArray = BooleanArray(ledCount)
    private val expectedMissingTotal: Int
    private val anchorsTotal: Int
    private val persistentRescanAnchors: Set<Int>

    /**
     * Rescan gap brackets ([RescanGuidance.selectGapBrackets]). They use the [RescanLedRole.ANCHOR]
     * role but stay lit until individually saturated (not merely localizable), because the merge
     * uses their rescanned positions as strand references.
     */
    private val gapBrackets: Set<Int>

    private val seenCycles: Array<MutableSet<Int>> = Array(ledCount) { HashSet(4) }
    private val obsCounts: IntArray = IntArray(ledCount)
    private val ledObservations: Array<ArrayList<LedObservation>> =
        Array(ledCount) { ArrayList(12) }
    private val ledObsCycles: Array<ArrayList<Int>> = Array(ledCount) { ArrayList(12) }
    private val posesByFrame: HashMap<Int, CameraPose> = HashMap()
    private val camPositions: Array<ArrayList<Vec3>> = Array(ledCount) { ArrayList(6) }
    private val maxBaselineM: DoubleArray = DoubleArray(ledCount)
    private val localizableByTri: BooleanArray = BooleanArray(ledCount)
    private val saturatedByTri: BooleanArray = BooleanArray(ledCount)

    /**
     * Triangulated with inliers from at least two decode cycles. A single cycle's track
     * triangulates cleanly even when it carries the wrong ID (it is another real LED), so only
     * cross-cycle agreement counts as located (`TARGET_LOCKED`).
     */
    private val confirmedByTri: BooleanArray = BooleanArray(ledCount)
    private val anchorIndividuallyLocked: BooleanArray = BooleanArray(ledCount)
    private val triangulatedPositions: Array<Vec3?> = Array(ledCount) { null }
    private val freshDriftAnchors: MutableSet<Int> = LinkedHashSet()
    private val states: Array<LiveLedState>
    private val activeRgbColors: IntArray
    private val idleRgbColors: IntArray
    private val steadyAlwaysMask: BooleanArray
    private val basePositions: Array<Vec3?>

    private var liveSyncLocked: Boolean = false
    private var syncDelayMs: Double? = null
    private var decodedCycles: Int = 0
    private var activeGroupCount: Int = 4
    private var usingGpuAcceleration: Boolean = false

    init {
        gapBrackets =
            if (isRescanMode) {
                RescanGuidance.selectGapBrackets(baseCloud!!).filterTo(HashSet()) {
                    it in 0 until ledCount
                }
            } else {
                emptySet()
            }
        // Brackets already spread references around every gap, so farthest-point anchors only top
        // up coverage elsewhere (keeps the first rotation near one group). Farthest-point sampling
        // is greedy, so the persistent set is a prefix of (and contained in) the top-up set.
        val topUpCount =
            (maxAnchors - gapBrackets.size).coerceIn(
                minOf(maxAnchors, MIN_RESCAN_TOP_UP_ANCHORS),
                maxAnchors
            )
        val anchorSet =
            if (isRescanMode) {
                RescanGuidance.selectAnchors(baseCloud!!, topUpCount) + gapBrackets
            } else {
                emptySet()
            }
        persistentRescanAnchors =
            if (isRescanMode) {
                RescanGuidance.selectAnchors(
                    baseCloud!!,
                    minOf(topUpCount, MAX_RESCAN_PERSISTENT_ANCHORS)
                )
            } else {
                emptySet()
            }
        val byIdx =
            if (isRescanMode) {
                baseCloud!!.leds.associateBy { it.index }
            } else {
                emptyMap()
            }
        val lastMeasuredIdx =
            if (isRescanMode) {
                baseCloud!!.leds.filter { it.status == LedStatus.MEASURED }.maxOfOrNull { it.index }
                    ?: -1
            } else {
                -1
            }

        var missingExpect = 0
        var anchorCount = 0
        roles =
            Array(ledCount) { idx ->
                if (!isRescanMode) {
                    expectedMissingMask[idx] = true
                    missingExpect++
                    RescanLedRole.TARGET
                } else {
                    val pt = byIdx[idx]
                    when {
                        idx in anchorSet -> {
                            anchorCount++
                            RescanLedRole.ANCHOR
                        }
                        pt?.status == LedStatus.MEASURED -> RescanLedRole.IGNORED
                        else -> {
                            val withinExpectedRange =
                                pt?.status == LedStatus.INTERPOLATED || idx <= lastMeasuredIdx + 16
                            if (withinExpectedRange) {
                                expectedMissingMask[idx] = true
                                missingExpect++
                            }
                            RescanLedRole.TARGET
                        }
                    }
                }
            }

        expectedMissingTotal = missingExpect
        anchorsTotal = anchorCount

        states =
            Array(ledCount) { idx ->
                when (roles[idx]) {
                    RescanLedRole.IGNORED -> LiveLedState.IGNORED
                    RescanLedRole.ANCHOR -> LiveLedState.ANCHOR_NEEDED
                    RescanLedRole.TARGET -> LiveLedState.TARGET_UNSEEN
                }
            }
        activeRgbColors = IntArray(ledCount) { idx -> states[idx].activeRgb }
        idleRgbColors = IntArray(ledCount) { idx -> states[idx].idleRgb }
        steadyAlwaysMask = BooleanArray(ledCount) { idx -> states[idx].steadyAlways }
        basePositions =
            Array(ledCount) { idx ->
                byIdx[idx]?.takeIf { it.status != LedStatus.UNSEEN }?.position()
            }
    }

    fun setSyncLocked(delayMs: Double): LiveScanProgressSnapshot = synchronized(this) {
        liveSyncLocked = true
        syncDelayMs = delayMs
        buildSnapshotLocked()
    }

    fun setGpuAcceleration(enabled: Boolean): LiveScanProgressSnapshot = synchronized(this) {
        usingGpuAcceleration = enabled
        buildSnapshotLocked()
    }

    fun setActiveGroupCount(groups: Int): LiveScanProgressSnapshot = synchronized(this) {
        activeGroupCount = groups.coerceIn(1, 4)
        buildSnapshotLocked()
    }

    /**
     * Builds the dynamic per-cycle LED membership for the next rotation:
     * - Drops already-saturated targets (and locked anchors once sufficient anchors are locked) so
     *   remaining LEDs flash 2x-4x more frequently (`4 -> 2 -> 1` groups as pool shrinks).
     * - Re-shuffles LED order across rotations and greedily separates spatially close missing
     *   LEDs into distinct groups when 3D priors are available so blooming neighbors don't collide.
     */
    fun buildNextRotationCycles(rotationIndex: Int, maxPerCycle: Int = 240): List<IntArray> =
        synchronized(this) {
            if (ledCount <= 0) return emptyList()
            val clampedMax = maxPerCycle.coerceIn(16, 256)
            val active = ArrayList<Int>(ledCount)
            for (idx in 0 until ledCount) {
                when (roles[idx]) {
                    RescanLedRole.IGNORED -> Unit
                    RescanLedRole.ANCHOR ->
                        if (states[idx] != LiveLedState.ANCHOR_LOCKED ||
                            idx in persistentRescanAnchors
                        ) {
                            active.add(idx)
                        }
                    RescanLedRole.TARGET ->
                        if (states[idx] != LiveLedState.TARGET_SATURATED) active.add(idx)
                }
            }
            if (active.isEmpty()) {
                for (idx in 0 until ledCount) {
                    if (roles[idx] != RescanLedRole.IGNORED) active.add(idx)
                }
            }
            if (active.isEmpty()) return emptyList()

            val groupCount = ceil(active.size / clampedMax.toDouble()).toInt().coerceIn(1, 4)
            activeGroupCount = groupCount
            if (groupCount == 1) {
                val sorted = active.sortedBy { mixHash(it, rotationIndex) }
                return listOf(sorted.toIntArray())
            }

            val shuffled = active.sortedBy { mixHash(it, rotationIndex) }
            val buckets = Array(groupCount) { ArrayList<Int>(clampedMax) }
            val cap = ceil(shuffled.size / groupCount.toDouble()).toInt().coerceAtLeast(1)

            if (isRescanMode) {
                val bucketPos = Array(groupCount) { ArrayList<Vec3>(cap) }
                for (ledIdx in shuffled) {
                    val pos = basePositions[ledIdx]
                    if (pos == null) {
                        var bestG = 0
                        for (g in 1 until groupCount) {
                            if (buckets[g].size < buckets[bestG].size) bestG = g
                        }
                        buckets[bestG].add(ledIdx)
                    } else {
                        var bestG = -1
                        var bestMinD2 = -1.0
                        for (g in 0 until groupCount) {
                            if (buckets[g].size >= cap) continue
                            val pts = bucketPos[g]
                            val minD2 =
                                if (pts.isEmpty()) {
                                    Double.POSITIVE_INFINITY
                                } else {
                                    var m = Double.POSITIVE_INFINITY
                                    for (p in pts) {
                                        val d2 = (p - pos).normSq()
                                        if (d2 < m) m = d2
                                    }
                                    m
                                }
                            if (minD2 > bestMinD2) {
                                bestMinD2 = minD2
                                bestG = g
                            }
                        }
                        if (bestG < 0) bestG = 0
                        buckets[bestG].add(ledIdx)
                        bucketPos[bestG].add(pos)
                    }
                }
            } else {
                for (k in shuffled.indices) {
                    buckets[k % groupCount].add(shuffled[k])
                }
            }

            return buckets.mapNotNull { list -> if (list.isEmpty()) null else list.toIntArray() }
        }

    private fun mixHash(ledIndex: Int, rotationIndex: Int): Int {
        var h = ledIndex * 0x9E3779B9.toInt() xor (rotationIndex * 0x85EBCA6B.toInt())
        h = (h xor (h ushr 16)) * 0x7FEB352D
        h = (h xor (h ushr 15)) * 0x846CA68B.toInt()
        return h xor (h ushr 16)
    }

    fun ingestCycle(
        cycleIndex: Int,
        observations: List<LedObservation>,
        framesByIndex: Map<Int, ScanFrameMeta>,
        intrinsics: CameraIntrinsics? = null
    ): LiveScanProgressSnapshot = synchronized(this) {
        decodedCycles++
        val touchedLeds = HashSet<Int>()
        for (obs in observations) {
            if (obs.weight < 0.85) continue
            val idx = obs.ledIndex
            if (idx !in 0 until ledCount) continue
            seenCycles[idx].add(cycleIndex)
            obsCounts[idx]++
            touchedLeds.add(idx)

            val obsList = ledObservations[idx]
            if (obsList.size < 64) {
                obsList.add(obs)
                ledObsCycles[idx].add(cycleIndex)
            }
            val meta = framesByIndex[obs.frameIndex]
            if (meta != null) {
                posesByFrame[obs.frameIndex] = meta.pose
                val camPos = meta.pose.position()
                val list = camPositions[idx]
                val farEnough = list.isEmpty() || (camPos - list.last()).normSq() > 1e-4
                if (farEnough && list.size < 16) {
                    var best = maxBaselineM[idx]
                    for (prev in list) {
                        val d = (camPos - prev).norm()
                        if (d > best) best = d
                    }
                    maxBaselineM[idx] = best
                    list.add(camPos)
                }
            }
        }

        if (intrinsics != null) {
            for (idx in touchedLeds) {
                val obsList = ledObservations[idx]
                val obsCycles = ledObsCycles[idx]
                if (obsList.size >= 3 && (!saturatedByTri[idx] || !confirmedByTri[idx])) {
                    val tri =
                        Triangulator.triangulateSingle(
                            ledIndex = idx,
                            observations = obsList,
                            posesByFrame = posesByFrame,
                            intrinsics = intrinsics,
                            minParallaxDeg = 4.5,
                            ransacThreshPx = 4.0,
                            maxReprojPx = 2.8
                        )
                    if (tri != null && tri.inlierCount >= 3 && tri.maxParallaxDeg >= 4.5) {
                        triangulatedPositions[idx] = tri.position
                        localizableByTri[idx] = true
                        val inlierCycles = HashSet<Int>(4)
                        for (k in obsList.indices) {
                            val o = obsList[k]
                            val pose = posesByFrame[o.frameIndex] ?: continue
                            val proj = pose.projectWorldPoint(tri.position, intrinsics) ?: continue
                            val err = kotlin.math.hypot(proj.u - o.u, proj.v - o.v)
                            if (err <= 4.0) {
                                inlierCycles.add(obsCycles[k])
                            }
                        }
                        if (inlierCycles.size >= 2) confirmedByTri[idx] = true
                        val justSaturated =
                            inlierCycles.size >= 2 &&
                                tri.inlierCount >= 6 &&
                                tri.maxParallaxDeg >= 6.5
                        if (justSaturated) {
                            saturatedByTri[idx] = true
                            if (!isRescanMode &&
                                idx !in freshDriftAnchors &&
                                freshDriftAnchors.size < MAX_FRESH_DRIFT_ANCHORS
                            ) {
                                val minSq =
                                    MIN_DRIFT_ANCHOR_SPACING_M * MIN_DRIFT_ANCHOR_SPACING_M
                                val farEnough =
                                    freshDriftAnchors.all { existingIdx ->
                                        val p = triangulatedPositions[existingIdx]
                                        p == null || (p - tri.position).normSq() >= minSq
                                    }
                                if (farEnough) {
                                    freshDriftAnchors.add(idx)
                                }
                            }
                        }
                    }
                }
            }
        }

        recomputeStatesLocked(useTriangulation = intrinsics != null)
        buildSnapshotLocked()
    }

    fun stateOf(ledIndex: Int): LiveLedState = synchronized(this) {
        states[ledIndex]
    }

    fun snapshotRgbColors(): IntArray = synchronized(this) {
        activeRgbColors.copyOf()
    }

    fun snapshotColorPalette(): RescanColorPalette = synchronized(this) {
        RescanColorPalette(
            activeRgb = activeRgbColors.copyOf(),
            idleRgb = idleRgbColors.copyOf(),
            steadyAlways = steadyAlwaysMask.copyOf()
        )
    }

    fun snapshot(): LiveScanProgressSnapshot = synchronized(this) {
        buildSnapshotLocked()
    }

    private fun recomputeStatesLocked(useTriangulation: Boolean) {
        var anchorsLocked = 0
        for (idx in 0 until ledCount) {
            if (roles[idx] == RescanLedRole.ANCHOR) {
                val heuristicLocked =
                    seenCycles[idx].size >= 2 &&
                        obsCounts[idx] >= 4 &&
                        maxBaselineM[idx] >= 0.18
                val locked =
                    if (idx in gapBrackets) {
                        saturatedByTri[idx] ||
                            (
                                !useTriangulation &&
                                    seenCycles[idx].size >= 4 &&
                                    obsCounts[idx] >= 8 &&
                                    maxBaselineM[idx] >= 0.25
                                )
                    } else {
                        localizableByTri[idx] || (!useTriangulation && heuristicLocked)
                    }
                anchorIndividuallyLocked[idx] = locked
                if (locked) anchorsLocked++
            }
        }
        val canDimAnchors = anchorsLocked >= minOf(16, anchorsTotal)

        for (idx in 0 until ledCount) {
            val cycles = seenCycles[idx].size
            val obs = obsCounts[idx]
            val baseline = maxBaselineM[idx]
            val nextState =
                when (roles[idx]) {
                    RescanLedRole.IGNORED -> LiveLedState.IGNORED
                    RescanLedRole.ANCHOR ->
                        if (anchorIndividuallyLocked[idx] &&
                            (canDimAnchors || idx in gapBrackets)
                        ) {
                            LiveLedState.ANCHOR_LOCKED
                        } else {
                            LiveLedState.ANCHOR_NEEDED
                        }
                    RescanLedRole.TARGET -> {
                        val isSat =
                            saturatedByTri[idx] ||
                                (!useTriangulation && cycles >= 4 && obs >= 8 && baseline >= 0.25)
                        val isLock =
                            confirmedByTri[idx] ||
                                (!useTriangulation && cycles >= 2 && obs >= 4 && baseline >= 0.18)
                        when {
                            isSat ->
                                if (!isRescanMode && idx in freshDriftAnchors) {
                                    LiveLedState.DRIFT_ANCHOR
                                } else {
                                    LiveLedState.TARGET_SATURATED
                                }
                            isLock -> LiveLedState.TARGET_LOCKED
                            cycles >= 1 || obs >= 1 -> LiveLedState.TARGET_PARTIAL
                            else -> LiveLedState.TARGET_UNSEEN
                        }
                    }
                }
            states[idx] = nextState
            activeRgbColors[idx] = nextState.activeRgb
            idleRgbColors[idx] = nextState.idleRgb
            steadyAlwaysMask[idx] = nextState.steadyAlways
        }
    }

    private fun buildSnapshotLocked(): LiveScanProgressSnapshot {
        var missingPartial = 0
        var missingLocked = 0
        var anchorsLocked = 0
        var totalDecoded = 0
        var totalLocked = 0

        for (idx in 0 until ledCount) {
            if (obsCounts[idx] > 0) totalDecoded++
            when (roles[idx]) {
                RescanLedRole.IGNORED -> Unit
                RescanLedRole.ANCHOR -> {
                    if (anchorIndividuallyLocked[idx]) {
                        anchorsLocked++
                        totalLocked++
                    }
                }
                RescanLedRole.TARGET -> {
                    val st = states[idx]
                    val locked =
                        st == LiveLedState.TARGET_LOCKED ||
                            st == LiveLedState.TARGET_SATURATED ||
                            st == LiveLedState.DRIFT_ANCHOR
                    if (locked) totalLocked++
                    if (expectedMissingMask[idx]) {
                        if (locked) {
                            missingLocked++
                        } else if (st == LiveLedState.TARGET_PARTIAL) {
                            missingPartial++
                        }
                    }
                }
            }
        }

        return LiveScanProgressSnapshot(
            isRescanMode = isRescanMode,
            liveSyncLocked = liveSyncLocked,
            syncDelayMs = syncDelayMs,
            decodedCycles = decodedCycles,
            expectedMissingCount = expectedMissingTotal,
            missingPartialCount = missingPartial,
            missingLockedCount = missingLocked,
            anchorsTotalCount = anchorsTotal,
            anchorsLockedCount = anchorsLocked,
            totalDecodedLeds = totalDecoded,
            totalLockedLeds = totalLocked,
            activeGroupCount = activeGroupCount,
            usingGpuAcceleration = usingGpuAcceleration
        )
    }

    companion object {
        private const val MAX_FRESH_DRIFT_ANCHORS: Int = 48
        private const val MIN_DRIFT_ANCHOR_SPACING_M: Double = 0.20
        private const val MAX_RESCAN_PERSISTENT_ANCHORS: Int = 32

        /** Minimum farthest-point anchors kept alongside gap brackets for global coverage. */
        private const val MIN_RESCAN_TOP_UP_ANCHORS: Int = 24
    }
}
