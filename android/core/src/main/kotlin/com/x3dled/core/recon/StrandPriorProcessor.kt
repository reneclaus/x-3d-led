package com.x3dled.core.recon

import com.x3dled.core.model.LedPoint
import com.x3dled.core.model.LedStatus
import com.x3dled.core.model.Vec3
import kotlin.math.max
import kotlin.math.pow

/**
 * Applies physical 1D wire-strand continuity priors:
 * 1. Estimates typical neighbor wire spacing `s_max`.
 * 2. Rejects physically impossible jumps (`MEASURED` outliers like ornament glints).
 * 3. Interpolates occluded / missing LEDs along the strand using Catmull-Rom / chord interpolation.
 */
object StrandPriorProcessor {
    fun process(
        ledCount: Int,
        measured: Map<Int, TriangulatedLed>,
        protectedIndices: Set<Int> = emptySet(),
        sparseMode: Boolean = false
    ): List<LedPoint> {
        if (ledCount <= 0) return emptyList()
        val working = HashMap(measured)

        // 1. Estimate typical inter-LED spacing from consecutive measured pairs
        val neighborDists = ArrayList<Double>()
        for (i in 0 until (ledCount - 1)) {
            val a = working[i] ?: continue
            val b = working[i + 1] ?: continue
            neighborDists.add((a.position - b.position).norm())
        }
        val cleanDists = neighborDists.filter { it < 0.30 }.ifEmpty { neighborDists }
        val isSparseRescan = sparseMode && cleanDists.size < 10
        val globalP50 =
            if (cleanDists.size >= 10) {
                val sorted = cleanDists.sorted()
                sorted[sorted.size / 2]
            } else if (isSparseRescan) {
                0.12
            } else {
                0.12 / 1.90
            }
        val maxScaleCap =
            (0.145 + (globalP50 - 0.090).coerceAtLeast(0.0) * 4.0).coerceIn(0.145, 0.26)
        val sMax =
            if (cleanDists.size >= 10) {
                (globalP50 * 1.90).coerceIn(0.07, maxScaleCap)
            } else if (isSparseRescan) {
                0.24
            } else {
                0.12
            }

        fun localSMax(idx: Int): Double {
            val lo = kotlin.math.max(0, idx - 25)
            val hi = kotlin.math.min(ledCount - 2, idx + 25)
            val localDists = ArrayList<Double>(hi - lo + 1)
            for (k in lo..hi) {
                val a = working[k] ?: continue
                val b = working[k + 1] ?: continue
                localDists.add((a.position - b.position).norm())
            }
            val localP50 =
                if (localDists.size >= 5) {
                    localDists.sorted()[localDists.size / 2]
                } else {
                    globalP50
                }
            return ((0.5 * localP50 + 0.5 * globalP50) * 1.90).coerceIn(0.065, maxScaleCap)
        }

        if (isSparseRescan) {
            // In sparse rescan mode with few consecutive pairs, retain valid scattered LEDs
            // and only drop extreme jumps (> 0.60 m from both bracketing neighbors).
            val validIndices = working.keys.sorted()
            if (validIndices.size >= 3) {
                val extremeDrops = ArrayList<Int>()
                for (pos in 1 until validIndices.lastIndex) {
                    val idx = validIndices[pos]
                    if (idx in protectedIndices) continue
                    val cur = working[idx]!!.position
                    val dPrev = (cur - working[validIndices[pos - 1]]!!.position).norm()
                    val dNext = (cur - working[validIndices[pos + 1]]!!.position).norm()
                    if (dPrev > 0.60 && dNext > 0.60) {
                        extremeDrops.add(idx)
                    }
                }
                for (rm in extremeDrops) working.remove(rm)
            }
        } else {
            // 2. Local strand-window spatial median filter (only for bracketed interior points)
            val medianCheckIndices = working.keys.sorted()
            if (medianCheckIndices.size >= 9) {
                val toDrop = ArrayList<Int>()
                for (pos in medianCheckIndices.indices) {
                    val idx = medianCheckIndices[pos]
                    if (idx in protectedIndices) continue
                    val cur = working[idx]!!.position
                    val winStart = kotlin.math.max(0, pos - 4)
                    val winEnd = kotlin.math.min(medianCheckIndices.lastIndex, pos + 4)
                    val neighbors = ArrayList<Vec3>(8)
                    var leftCount = 0
                    var rightCount = 0
                    for (k in winStart..winEnd) {
                        if (k == pos) continue
                        val nIdx = medianCheckIndices[k]
                        if (kotlin.math.abs(nIdx - idx) <= 4) {
                            neighbors.add(working[nIdx]!!.position)
                            if (nIdx < idx) leftCount++ else rightCount++
                        }
                    }
                    if (leftCount >= 2 && rightCount >= 2) {
                        val mx = neighbors.map { it.x }.sorted()[neighbors.size / 2]
                        val my = neighbors.map { it.y }.sorted()[neighbors.size / 2]
                        val mz = neighbors.map { it.z }.sorted()[neighbors.size / 2]
                        val distToMedian = (cur - Vec3(mx, my, mz)).norm()
                        if (distToMedian > max(0.21, 2.2 * sMax)) {
                            toDrop.add(idx)
                        }
                    }
                }
                for (rm in toDrop) working.remove(rm)
            }

            // 2b. Endpoint chaining sanity check (walks outward from reliable interior anchors)
            val postMed = working.keys.sorted()
            if (postMed.size >= 20) {
                val headInterior = postMed.firstOrNull { it >= 8 }
                if (headInterior != null) {
                    var anchorIdx: Int = headInterior
                    var anchorPos = working[anchorIdx]!!.position
                    for (idx in postMed.filter { it < headInterior }.reversed()) {
                        val gap = anchorIdx - idx
                        val pos = working[idx]!!.position
                        val ls = localSMax(idx)
                        if (idx !in protectedIndices &&
                            (pos - anchorPos).norm() >
                            max(0.22, 1.45 * ls * gap.toDouble().pow(0.75))
                        ) {
                            working.remove(idx)
                        } else {
                            anchorIdx = idx
                            anchorPos = pos
                        }
                    }
                }
                val tailEdge = ledCount - 9
                val tailInterior = postMed.lastOrNull { it <= tailEdge }
                if (tailInterior != null) {
                    var anchorIdx: Int = tailInterior
                    var anchorPos = working[anchorIdx]!!.position
                    for (idx in postMed.filter { it > tailInterior }) {
                        val gap = idx - anchorIdx
                        val pos = working[idx]!!.position
                        val ls = localSMax(idx)
                        if (idx !in protectedIndices &&
                            (pos - anchorPos).norm() >
                            max(0.22, 1.45 * ls * gap.toDouble().pow(0.75))
                        ) {
                            working.remove(idx)
                        } else {
                            anchorIdx = idx
                            anchorPos = pos
                        }
                    }
                }
            }

            // 3. Three-pass strand-continuity + chord-midpoint outlier rejection
            repeat(3) {
                val validIndices = working.keys.sorted()
                if (validIndices.size >= 5) {
                    val toRemove = ArrayList<Int>()
                    for (pos in validIndices.indices) {
                        val idx = validIndices[pos]
                        if (idx in protectedIndices) continue
                        val ls = localSMax(idx)
                        val cur = working[idx]!!.position
                        val prevIdx = if (pos > 0) validIndices[pos - 1] else null
                        val nextIdx = if (pos <
                            validIndices.lastIndex
                        ) {
                            validIndices[pos + 1]
                        } else {
                            null
                        }

                        if (prevIdx != null && nextIdx != null) {
                            val gapPrev = idx - prevIdx
                            val gapNext = nextIdx - idx
                            val pPrev = working[prevIdx]!!.position
                            val pNext = working[nextIdx]!!.position
                            val dPrev = (cur - pPrev).norm()
                            val dNext = (cur - pNext).norm()
                            val dSpan = (pNext - pPrev).norm()

                            val frac = gapPrev.toDouble() / (gapPrev + gapNext).toDouble()
                            val chordPt = pPrev * (1.0 - frac) + pNext * frac
                            val dChord = (cur - chordPt).norm()

                            val boundSpan =
                                max(0.28, 2.3 * ls * (gapPrev + gapNext).toDouble().pow(0.75))
                            val boundChord =
                                max(0.14, 1.38 * ls * (gapPrev + gapNext - 1).toDouble().pow(0.38))

                            val hardJump = max(0.24, 2.3 * ls)
                            val oneStepPrevJump =
                                gapPrev == 1 &&
                                    dPrev > max(0.28, 2.4 * ls) &&
                                    pos >= 2 &&
                                    (
                                        working[prevIdx]!!.position -
                                            working[validIndices[pos - 2]]!!.position
                                        )
                                        .norm() <= max(0.24, 2.2 * ls)
                            val oneStepNextJump =
                                gapNext == 1 &&
                                    dNext > max(0.28, 2.4 * ls) &&
                                    pos + 2 < validIndices.size &&
                                    (
                                        working[nextIdx]!!.position -
                                            working[validIndices[pos + 2]]!!.position
                                        )
                                        .norm() <= max(0.24, 2.2 * ls)
                            if (oneStepPrevJump ||
                                oneStepNextJump ||
                                (dPrev > hardJump && dNext > hardJump) ||
                                (
                                    dSpan <= boundSpan &&
                                        dChord > boundChord &&
                                        dPrev > 0.65 * boundChord &&
                                        dNext > 0.65 * boundChord
                                    )
                            ) {
                                toRemove.add(idx)
                            }
                        } else if (prevIdx != null) {
                            val gap = idx - prevIdx
                            val dPrev = (cur - working[prevIdx]!!.position).norm()
                            if (dPrev > max(0.22, 2.2 * ls * gap.toDouble().pow(0.8))) {
                                toRemove.add(idx)
                            }
                        } else if (nextIdx != null) {
                            val gap = nextIdx - idx
                            val dNext = (cur - working[nextIdx]!!.position).norm()
                            if (dNext > max(0.22, 2.2 * ls * gap.toDouble().pow(0.8))) {
                                toRemove.add(idx)
                            }
                        }
                    }
                    for (rm in toRemove) working.remove(rm)
                }
            }
        }

        // 3. Interpolate missing/rejected LEDs along physical strand order
        val anchors = working.keys.sorted()
        if (anchors.isEmpty()) {
            return (0 until ledCount).map { idx ->
                LedPoint(index = idx, x = 0.0, y = 0.0, z = 0.0, status = LedStatus.UNSEEN)
            }
        }

        val points = ArrayList<LedPoint>(ledCount)
        for (i in 0 until ledCount) {
            val m = working[i]
            if (m != null) {
                points.add(
                    LedPoint(
                        index = i,
                        x = m.position.x,
                        y = m.position.y,
                        z = m.position.z,
                        status = LedStatus.MEASURED,
                        confidence = m.confidence,
                        observationCount = m.observationCount,
                        reprojectionErrorPx = m.reprojectionErrorPx
                    )
                )
                continue
            }

            // Find bracketing measured anchors a < i < b
            val insertPos = anchors.binarySearch(i).let { if (it >= 0) it else -it - 1 }
            if (insertPos == 0) {
                // Extrapolate smoothly up to 8 steps before first anchor; beyond that mark UNSEEN
                val a0 = anchors[0]
                val gap = a0 - i
                if (gap > MAX_ENDPOINT_EXTRAP_GAP) {
                    points.add(
                        LedPoint(index = i, x = 0.0, y = 0.0, z = 0.0, status = LedStatus.UNSEEN)
                    )
                    continue
                }
                val p0 = working[a0]!!.position
                val stepVec =
                    if (anchors.size >= 2) {
                        val a1 = anchors[1]
                        (working[a1]!!.position - p0) / (a1 - a0).toDouble()
                    } else {
                        Vec3.ZERO
                    }
                val p = p0 - stepVec * gap.toDouble()
                points.add(
                    LedPoint(
                        index = i,
                        x = p.x,
                        y = p.y,
                        z = p.z,
                        status = LedStatus.INTERPOLATED,
                        confidence = (0.75 * 0.88.pow(gap)).coerceIn(0.15, 0.75)
                    )
                )
            } else if (insertPos >= anchors.size) {
                // Extrapolate smoothly up to 8 steps after last anchor; beyond that mark UNSEEN
                // (handles WLED ledCount configured higher than physical LEDs)
                val aLast = anchors.last()
                val gap = i - aLast
                if (gap > MAX_ENDPOINT_EXTRAP_GAP) {
                    points.add(
                        LedPoint(index = i, x = 0.0, y = 0.0, z = 0.0, status = LedStatus.UNSEEN)
                    )
                    continue
                }
                val pLast = working[aLast]!!.position
                val stepVec =
                    if (anchors.size >= 2) {
                        val aPrev = anchors[anchors.lastIndex - 1]
                        (pLast - working[aPrev]!!.position) / (aLast - aPrev).toDouble()
                    } else {
                        Vec3.ZERO
                    }
                val p = pLast + stepVec * gap.toDouble()
                points.add(
                    LedPoint(
                        index = i,
                        x = p.x,
                        y = p.y,
                        z = p.z,
                        status = LedStatus.INTERPOLATED,
                        confidence = (0.75 * 0.88.pow(gap)).coerceIn(0.15, 0.75)
                    )
                )
            } else {
                val aIdx = insertPos - 1
                val bIdx = insertPos
                val a = anchors[aIdx]
                val b = anchors[bIdx]
                val pa = working[a]!!.position
                val pb = working[b]!!.position
                val u = (i - a).toDouble() / (b - a).toDouble()

                val pInterp =
                    if (aIdx > 0 && bIdx < anchors.lastIndex && (b - a) <= 8) {
                        // Catmull-Rom cubic interpolation for smooth strand curvature
                        val pPrev = working[anchors[aIdx - 1]]!!.position
                        val pNext = working[anchors[bIdx + 1]]!!.position
                        catmullRom(pPrev, pa, pb, pNext, u)
                    } else {
                        pa * (1.0 - u) + pb * u
                    }

                val gap = b - a
                val conf = (0.85 * 0.90.pow(gap - 1)).coerceIn(0.15, 0.85)
                points.add(
                    LedPoint(
                        index = i,
                        x = pInterp.x,
                        y = pInterp.y,
                        z = pInterp.z,
                        status = LedStatus.INTERPOLATED,
                        confidence = conf
                    )
                )
            }
        }
        return points
    }

    private const val MAX_ENDPOINT_EXTRAP_GAP = 16

    private fun componentMedian(pts: List<Vec3>): Vec3 {
        val mx = pts.map { it.x }.sorted()[pts.size / 2]
        val my = pts.map { it.y }.sorted()[pts.size / 2]
        val mz = pts.map { it.z }.sorted()[pts.size / 2]
        return Vec3(mx, my, mz)
    }

    private fun catmullRom(p0: Vec3, p1: Vec3, p2: Vec3, p3: Vec3, t: Double): Vec3 {
        val t2 = t * t
        val t3 = t2 * t
        val c0 = p1 * 2.0
        val c1 = (p2 - p0) * t
        val c2 = (p0 * 2.0 - p1 * 5.0 + p2 * 4.0 - p3) * t2
        val c3 = (p1 * 3.0 - p0 - p2 * 3.0 + p3) * t3
        return (c0 + c1 + c2 + c3) * 0.5
    }
}
