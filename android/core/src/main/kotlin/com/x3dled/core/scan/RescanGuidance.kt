package com.x3dled.core.scan

import com.x3dled.core.model.LedCloud
import com.x3dled.core.model.LedStatus
import com.x3dled.core.model.ScanFrameMeta
import com.x3dled.core.model.Vec3

enum class RescanLedRole {
    TARGET,
    ANCHOR,
    IGNORED
}

/**
 * Per-LED emission state using deeply saturated, unmistakable colors for actionable targets
 * (`Red` unseen, `Purple` needs parallax, `Green` locked) and softer neutral white for anchors so
 * missing LEDs stand out immediately while remaining bright enough (`Y >= 76`) for detection.
 */
enum class LiveLedState(val packedRgb: Int) {
    IGNORED(0x000000),
    ANCHOR_NEEDED(0x696969),
    ANCHOR_LOCKED(0x202430),
    TARGET_UNSEEN(0xFF0000),
    TARGET_PARTIAL(0xE600FF),
    TARGET_LOCKED(0x00DC00),
    TARGET_SATURATED(0x003700)
}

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
    val totalLockedLeds: Int = 0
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
}

/**
 * Thread-safe incremental tracker updated cycle-by-cycle during live scans and read by the WLED
 * pattern driver to color LEDs dynamically according to accumulated 3D observation sufficiency.
 */
class LiveScanProgressTracker(val ledCount: Int, baseCloud: LedCloud?, maxAnchors: Int = 48) {
    val isRescanMode: Boolean = baseCloud != null && baseCloud.measuredCount > 0
    val roles: Array<RescanLedRole>

    private val expectedMissingMask: BooleanArray = BooleanArray(ledCount)
    private val expectedMissingTotal: Int
    private val anchorsTotal: Int

    private val seenCycles: Array<MutableSet<Int>> = Array(ledCount) { HashSet(4) }
    private val obsCounts: IntArray = IntArray(ledCount)
    private val camPositions: Array<ArrayList<Vec3>> = Array(ledCount) { ArrayList(6) }
    private val maxBaselineM: DoubleArray = DoubleArray(ledCount)
    private val anchorIndividuallyLocked: BooleanArray = BooleanArray(ledCount)
    private val states: Array<LiveLedState>
    private val packedColors: IntArray

    private var liveSyncLocked: Boolean = false
    private var syncDelayMs: Double? = null
    private var decodedCycles: Int = 0

    init {
        val anchorSet =
            if (isRescanMode) {
                RescanGuidance.selectAnchors(baseCloud!!, maxAnchors)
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
        packedColors =
            IntArray(ledCount) { idx ->
                if (!isRescanMode) 0xFFFFFF else states[idx].packedRgb
            }
    }

    fun setSyncLocked(delayMs: Double): LiveScanProgressSnapshot = synchronized(this) {
        liveSyncLocked = true
        syncDelayMs = delayMs
        buildSnapshotLocked()
    }

    fun ingestCycle(
        cycleIndex: Int,
        observations: List<LedObservation>,
        framesByIndex: Map<Int, ScanFrameMeta>
    ): LiveScanProgressSnapshot = synchronized(this) {
        decodedCycles++
        for (obs in observations) {
            val idx = obs.ledIndex
            if (idx !in 0 until ledCount) continue
            seenCycles[idx].add(cycleIndex)
            obsCounts[idx]++
            val camPos = framesByIndex[obs.frameIndex]?.pose?.position()
            if (camPos != null) {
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

        recomputeStatesLocked()
        buildSnapshotLocked()
    }

    fun stateOf(ledIndex: Int): LiveLedState = synchronized(this) {
        states[ledIndex]
    }

    fun snapshotRgbColors(): IntArray = synchronized(this) {
        packedColors.copyOf()
    }

    fun snapshot(): LiveScanProgressSnapshot = synchronized(this) {
        buildSnapshotLocked()
    }

    private fun recomputeStatesLocked() {
        var anchorsLocked = 0
        for (idx in 0 until ledCount) {
            if (roles[idx] == RescanLedRole.ANCHOR) {
                val locked =
                    seenCycles[idx].size >= 2 &&
                        obsCounts[idx] >= 4 &&
                        maxBaselineM[idx] >= 0.18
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
                        if (canDimAnchors && anchorIndividuallyLocked[idx]) {
                            LiveLedState.ANCHOR_LOCKED
                        } else {
                            LiveLedState.ANCHOR_NEEDED
                        }
                    RescanLedRole.TARGET ->
                        when {
                            cycles >= 4 && obs >= 8 && baseline >= 0.25 ->
                                LiveLedState.TARGET_SATURATED
                            cycles >= 2 && obs >= 4 && baseline >= 0.18 ->
                                LiveLedState.TARGET_LOCKED
                            cycles >= 1 || obs >= 1 ->
                                LiveLedState.TARGET_PARTIAL
                            else -> LiveLedState.TARGET_UNSEEN
                        }
                }
            states[idx] = nextState
            packedColors[idx] =
                if (!isRescanMode) {
                    0xFFFFFF
                } else {
                    nextState.packedRgb
                }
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
                        st == LiveLedState.TARGET_LOCKED || st == LiveLedState.TARGET_SATURATED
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
            totalLockedLeds = totalLocked
        )
    }
}
