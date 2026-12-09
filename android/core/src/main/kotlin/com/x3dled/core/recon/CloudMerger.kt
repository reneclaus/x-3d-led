package com.x3dled.core.recon

import com.x3dled.core.model.LedCloud
import com.x3dled.core.model.LedPoint
import com.x3dled.core.model.LedStatus
import com.x3dled.core.model.Quaternion
import com.x3dled.core.model.RoomPlane
import com.x3dled.core.model.Vec3
import java.util.TreeMap
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Aligns a supplementary (rescan) [LedCloud] into an existing base [LedCloud] coordinate frame via
 * robust 3D similarity alignment (Horn's quaternion method + Jacobi eigensolver), then merges:
 * - LEDs both scans agree on are fused; base-only LEDs are kept.
 * - LEDs both scans measured but disagree on keep whichever position better fits the strand-length
 *   bound against rescanned neighbours (ties go to the rescan), so rescanned gap brackets can
 *   correct a wrong base position.
 * - Rescan-only LEDs are accepted by the strand-length bound alone (`spacing * index gap`), never
 *   by distance to an interpolated position.
 * [StrandPriorProcessor] then only interpolates what is still missing, and [TreeNormalizer]
 * re-normalizes.
 */
object CloudMerger {
    data class MergeResult(
        val mergedCloud: LedCloud,
        val newlyMeasuredCount: Int,
        val commonAnchorCount: Int,
        val alignmentRmsCm: Double,
        /** Base `MEASURED` LEDs whose position was replaced by a more strand-consistent rescan. */
        val correctedBaseCount: Int = 0
    )

    internal data class Similarity3(
        val scale: Double,
        val rotation: Quaternion,
        val translation: Vec3
    ) {
        fun transform(p: Vec3): Vec3 = rotation.rotate(p) * scale + translation
    }

    /**
     * Fits a robust 3D similarity transform (`dst ~= scale * R * src + t`, scale clamped
     * `0.94..1.06`) using deterministic 3-point RANSAC rigid consensus followed by 4-iteration
     * Huber IRLS refinement.
     */
    internal fun fitRobustSimilarity(src: List<Vec3>, dst: List<Vec3>): Similarity3 {
        require(src.size == dst.size && src.isNotEmpty()) {
            "Expected matching non-empty point lists, got ${src.size} vs ${dst.size}"
        }
        val m = src.size
        var transform =
            if (m >= 8) {
                ransacRigidInit(src.toTypedArray(), dst.toTypedArray())
            } else {
                fitWeightedSimilarity(
                    src = src,
                    dst = dst,
                    weights = DoubleArray(m) { 1.0 },
                    allowScale = m >= 4
                )
            }
        repeat(4) {
            val weights =
                DoubleArray(m) { k ->
                    val err = (transform.transform(src[k]) - dst[k]).norm()
                    when {
                        err <= 0.025 -> 1.0
                        err <= 0.055 -> 0.025 / err
                        else -> 1e-4
                    }
                }
            transform =
                fitWeightedSimilarity(
                    src = src,
                    dst = dst,
                    weights = weights,
                    allowScale = m >= 4
                )
        }
        return transform
    }

    fun merge(base: LedCloud, supplement: LedCloud): Result<MergeResult> {
        val count = minOf(base.ledCount, supplement.ledCount, base.leds.size, supplement.leds.size)
        if (count <= 0) {
            return Result.failure(IllegalArgumentException("Cannot merge empty LED clouds"))
        }

        val baseByIdx = base.leds.associateBy { it.index }
        val suppByIdx = supplement.leds.associateBy { it.index }

        val commonIndices =
            (0 until count).filter { idx ->
                baseByIdx[idx]?.status == LedStatus.MEASURED &&
                    suppByIdx[idx]?.status == LedStatus.MEASURED
            }
        if (commonIndices.size < 6) {
            return Result.failure(
                IllegalStateException(
                    "Need at least 6 overlapping measured LEDs to align rescanned tree " +
                        "(found ${commonIndices.size})"
                )
            )
        }

        val srcAll = commonIndices.map { suppByIdx[it]!!.position() }
        val dstAll = commonIndices.map { baseByIdx[it]!!.position() }
        val transform = fitRobustSimilarity(srcAll, dstAll)

        var inliers =
            commonIndices.filter { idx ->
                (transform.transform(suppByIdx[idx]!!.position()) - baseByIdx[idx]!!.position())
                    .norm() <= 0.06
            }
        if (inliers.size < 6) {
            inliers =
                commonIndices.filter { idx ->
                    (transform.transform(suppByIdx[idx]!!.position()) - baseByIdx[idx]!!.position())
                        .norm() <= 0.10
                }
        }
        if (inliers.size < 6) inliers = commonIndices

        val consensus =
            commonIndices.filter { idx ->
                (transform.transform(suppByIdx[idx]!!.position()) - baseByIdx[idx]!!.position())
                    .norm() <= 0.06
            }.ifEmpty { inliers }
        val finalInliers = if (consensus.size >= 6) consensus else commonIndices

        val residualsSq =
            finalInliers.map { idx ->
                val d =
                    transform.transform(suppByIdx[idx]!!.position()) - baseByIdx[idx]!!.position()
                d.normSq()
            }
        val rmsCm = sqrt(residualsSq.average()) * 100.0

        val baseMeasuredIndices =
            base.leds.filter { it.status == LedStatus.MEASURED }.mapTo(HashSet()) { it.index }
        val suppPositions = HashMap<Int, Vec3>()
        for (idx in 0 until count) {
            val sPt = suppByIdx[idx] ?: continue
            if (sPt.status == LedStatus.MEASURED) {
                suppPositions[idx] = transform.transform(sPt.position())
            }
        }
        val chain =
            StrandChain(
                spacing = estimateWireSpacing(count, baseByIdx, suppPositions),
                tolerance = max(MIN_CHAIN_TOLERANCE_M, 3.0 * rmsCm / 100.0)
            )

        // 1. Sort every index into: agreed (both scans, fused), base-only, conflict (both scans
        //    measured it but disagree), or new (supplement only).
        val resolved = HashMap<Int, TriangulatedLed>(count)
        val conflicts = ArrayList<Int>()
        val newCandidates = HashMap<Int, TriangulatedLed>()
        for (idx in 0 until count) {
            val bPt = baseByIdx[idx]
            val sPt = suppByIdx[idx]
            val bMeas = bPt?.status == LedStatus.MEASURED
            val pSupp = suppPositions[idx]
            when {
                bMeas && pSupp != null -> {
                    val pBase = bPt!!.position()
                    if ((pBase - pSupp).norm() <= AGREE_DISTANCE_M) {
                        // Slight preference for newer scan geometry if a branch shifted slightly.
                        val wBase = scoreQuality(bPt)
                        val wSupp = scoreQuality(sPt!!) * 1.15
                        resolved[idx] =
                            TriangulatedLed(
                                ledIndex = idx,
                                position = (pBase * wBase + pSupp * wSupp) / (wBase + wSupp),
                                observationCount = bPt.observationCount + sPt.observationCount,
                                inlierCount = bPt.observationCount + sPt.observationCount,
                                maxParallaxDeg = 20.0,
                                reprojectionErrorPx =
                                minOf(bPt.reprojectionErrorPx, sPt.reprojectionErrorPx),
                                confidence = maxOf(bPt.confidence, sPt.confidence)
                            )
                    } else {
                        conflicts.add(idx)
                    }
                }
                bMeas -> resolved[idx] = toTriangulated(bPt!!)
                pSupp != null -> newCandidates[idx] = toTriangulated(sPt!!, posOverride = pSupp)
            }
        }

        // 2. Conflicts: keep whichever position is more consistent with the strand around it.
        //    Gap brackets are rescanned precisely so that a wrong base position can be replaced.
        //    Only LEDs the rescan measured serve as references here: base-only LEDs next to a
        //    conflict are usually just as unreliable (wrong base positions come in runs), and
        //    would vote for the wrong base position.
        val references = TreeMap<Int, Vec3>()
        for ((idx, led) in resolved) {
            if (idx in suppPositions) references[idx] = led.position
        }
        for ((idx, led) in newCandidates) references[idx] = led.position
        var correctedBase = 0
        for (idx in conflicts) {
            val bPt = baseByIdx[idx]!!
            val sPt = suppByIdx[idx]!!
            val pBase = bPt.position()
            val pSupp = suppPositions[idx]!!
            val vBase = chain.violations(idx, pBase, references)
            val vSupp = chain.violations(idx, pSupp, references)
            // When equally consistent, trust the rescan: it targeted this region with far fewer
            // LEDs lit per cycle, and on real data the base was the wrong one in 26 of 27 checked
            // disagreements.
            val useSupp = vSupp <= vBase
            resolved[idx] =
                if (useSupp) {
                    correctedBase++
                    toTriangulated(sPt, posOverride = pSupp)
                } else {
                    toTriangulated(bPt)
                }
            references[idx] = resolved[idx]!!.position
        }

        // 3. New LEDs: strand-length prior only (all resolved LEDs now act as references). Repeatedly drop the new LED that is least
        //    consistent with its nearest strand neighbours (reflections, mis-decodes) until every
        //    remaining one fits. No comparison against interpolated positions: across a gap those
        //    are straight chords, while the real wire can wander far from them.
        for ((idx, led) in resolved) references[idx] = led.position
        val tentative = HashMap(newCandidates)
        while (true) {
            var worstIdx = -1
            var worstViolations = 0
            var worstQuality = Double.POSITIVE_INFINITY
            for ((idx, led) in tentative) {
                val check = chain.check(idx, led.position, references)
                if (!check.reject) continue
                val q = led.observationCount / (0.5 + led.reprojectionErrorPx.coerceAtLeast(0.1))
                if (check.violations > worstViolations ||
                    (check.violations == worstViolations && q < worstQuality)
                ) {
                    worstIdx = idx
                    worstViolations = check.violations
                    worstQuality = q
                }
            }
            if (worstIdx < 0) break
            tentative.remove(worstIdx)
            references.remove(worstIdx)
        }

        val mergedMeasured = HashMap<Int, TriangulatedLed>(resolved.size + tentative.size)
        mergedMeasured.putAll(resolved)
        mergedMeasured.putAll(tentative)

        // Everything kept has passed the checks above; the strand prior only interpolates the
        // remaining gaps here.
        val processed =
            StrandPriorProcessor.process(
                ledCount = count,
                measured = mergedMeasured,
                protectedIndices = mergedMeasured.keys,
                sparseMode = true
            )
        val actualNewlyMeasured =
            processed.count { it.status == LedStatus.MEASURED && it.index !in baseMeasuredIndices }
        val combinedPlanes = ArrayList<RoomPlane>(12)
        combinedPlanes.addAll(base.roomPlanes.take(8))
        for (sp in supplement.roomPlanes) {
            if (combinedPlanes.size >= 12) break
            combinedPlanes.add(sp.copy(polygon = sp.polygon.map { transform.transform(it) }))
        }
        val normalized =
            TreeNormalizer.normalize(
                treeId = base.treeId,
                points = processed,
                roomPlanes = combinedPlanes
            )

        return Result.success(
            MergeResult(
                mergedCloud = normalized,
                newlyMeasuredCount = actualNewlyMeasured,
                commonAnchorCount = finalInliers.size,
                alignmentRmsCm = rmsCm,
                correctedBaseCount = correctedBase
            )
        )
    }

    /** Two candidate positions closer than this are the same measurement (fused). */
    private const val AGREE_DISTANCE_M = 0.10

    /** Minimum slack added to the strand-length bound for alignment and measurement noise. */
    private const val MIN_CHAIN_TOLERANCE_M = 0.05

    private const val DEFAULT_WIRE_SPACING_M = 0.15

    /** Strand references checked on each side of an LED. */
    private const val CHAIN_REFS_PER_SIDE = 2

    /**
     * Upper bound on the straight-line distance between consecutive LEDs: a high percentile of
     * measured consecutive pairs from both scans, with margin. The wire between LEDs `i` and `j`
     * cannot span more than `spacing * |i - j|`.
     */
    internal fun estimateWireSpacing(
        count: Int,
        baseByIdx: Map<Int, LedPoint>,
        suppPositions: Map<Int, Vec3>
    ): Double {
        val dists = ArrayList<Double>()
        for (i in 0 until count - 1) {
            val a = baseByIdx[i]
            val b = baseByIdx[i + 1]
            if (a?.status == LedStatus.MEASURED && b?.status == LedStatus.MEASURED) {
                dists.add((a.position() - b.position()).norm())
            }
            val sa = suppPositions[i]
            val sb = suppPositions[i + 1]
            if (sa != null && sb != null) dists.add((sa - sb).norm())
        }
        val clean = dists.filter { it < 0.30 }.sorted()
        if (clean.size < 8) return DEFAULT_WIRE_SPACING_M
        val p90 = clean[((clean.size - 1) * 0.9).toInt()]
        return (p90 * 1.15).coerceIn(0.05, 0.25)
    }

    internal class StrandChain(val spacing: Double, val tolerance: Double) {
        data class Check(val violations: Int, val checked: Int, val reject: Boolean)

        fun fits(p: Vec3, q: Vec3, gap: Int): Boolean = (p - q).norm() <= spacing * gap + tolerance

        /** Number of nearest strand references (per side) that [pos] at [idx] cannot reach. */
        fun violations(idx: Int, pos: Vec3, refs: java.util.NavigableMap<Int, Vec3>): Int =
            check(idx, pos, refs).violations

        /**
         * Checks [pos] against up to [CHAIN_REFS_PER_SIDE] nearest references on each side.
         * Rejects when the nearest reference on every available side is violated, or when most
         * checked references are.
         */
        fun check(idx: Int, pos: Vec3, refs: java.util.NavigableMap<Int, Vec3>): Check {
            var violations = 0
            var checked = 0
            var nearestSides = 0
            var nearestViolated = 0
            for (side in 0..1) {
                val view = if (side ==
                    0
                ) {
                    refs.headMap(idx, false).descendingMap()
                } else {
                    refs.tailMap(idx, false)
                }
                var k = 0
                for ((j, q) in view) {
                    if (k >= CHAIN_REFS_PER_SIDE) break
                    val ok = fits(pos, q, abs(j - idx))
                    checked++
                    if (!ok) violations++
                    if (k == 0) {
                        nearestSides++
                        if (!ok) nearestViolated++
                    }
                    k++
                }
            }
            val reject =
                checked > 0 &&
                    (
                        (nearestSides > 0 && nearestViolated == nearestSides) ||
                            violations * 2 > checked
                        )
            return Check(violations, checked, reject)
        }
    }

    private fun ransacRigidInit(srcPts: Array<Vec3>, dstPts: Array<Vec3>): Similarity3 {
        val m = srcPts.size
        val truncSq = 0.025 * 0.025
        var bestLoss = Double.POSITIVE_INFINITY
        var bestModel =
            fitWeightedSimilarity(
                src = srcPts.toList(),
                dst = dstPts.toList(),
                weights = DoubleArray(m) { 1.0 },
                allowScale = false
            )

        var seed = 0x5DEECE66DL
        fun nextInt(bound: Int): Int {
            seed = (seed * 25214903917L + 11L) and ((1L shl 48) - 1L)
            return ((seed ushr 17) % bound.toLong()).toInt()
        }

        val unitWeights = DoubleArray(3) { 1.0 }
        repeat(120) {
            val i0 = nextInt(m)
            var i1 = nextInt(m)
            var i2 = nextInt(m)
            if (i1 == i0) i1 = (i0 + 1) % m
            if (i2 == i0 || i2 == i1) i2 = (i1 + 1) % m
            if (i2 == i0) i2 = (i0 + 2) % m

            val a = srcPts[i1] - srcPts[i0]
            val b = srcPts[i2] - srcPts[i0]
            val crossArea = 0.5 * a.cross(b).norm()
            if (crossArea < 0.005) return@repeat

            val cand =
                fitWeightedSimilarity(
                    src = listOf(srcPts[i0], srcPts[i1], srcPts[i2]),
                    dst = listOf(dstPts[i0], dstPts[i1], dstPts[i2]),
                    weights = unitWeights,
                    allowScale = false
                )
            var loss = 0.0
            for (k in 0 until m) {
                val errSq = (cand.transform(srcPts[k]) - dstPts[k]).normSq()
                loss += min(errSq, truncSq)
            }
            if (loss < bestLoss) {
                bestLoss = loss
                bestModel = cand
            }
        }
        return bestModel
    }

    private fun scoreQuality(pt: LedPoint): Double =
        (pt.observationCount.coerceAtLeast(1) / (0.5 + pt.reprojectionErrorPx.coerceAtLeast(0.1)))

    private fun toTriangulated(pt: LedPoint, posOverride: Vec3? = null): TriangulatedLed =
        TriangulatedLed(
            ledIndex = pt.index,
            position = posOverride ?: pt.position(),
            observationCount = pt.observationCount.coerceAtLeast(1),
            inlierCount = pt.observationCount.coerceAtLeast(1),
            maxParallaxDeg = 15.0,
            reprojectionErrorPx = pt.reprojectionErrorPx,
            confidence = pt.confidence
        )

    /**
     * Weighted Horn closed-form quaternion alignment for `dst ~= scale * R * src + t`.
     */
    private fun fitWeightedSimilarity(
        src: List<Vec3>,
        dst: List<Vec3>,
        weights: DoubleArray,
        allowScale: Boolean
    ): Similarity3 {
        var wSum = 0.0
        var mx = 0.0
        var my = 0.0
        var mz = 0.0
        var dx = 0.0
        var dy = 0.0
        var dz = 0.0
        for (i in src.indices) {
            val w = weights[i].coerceAtLeast(1e-6)
            wSum += w
            mx += w * src[i].x
            my += w * src[i].y
            mz += w * src[i].z
            dx += w * dst[i].x
            dy += w * dst[i].y
            dz += w * dst[i].z
        }
        val meanSrc = Vec3(mx / wSum, my / wSum, mz / wSum)
        val meanDst = Vec3(dx / wSum, dy / wSum, dz / wSum)

        var sxx = 0.0
        var sxy = 0.0
        var sxz = 0.0
        var syx = 0.0
        var syy = 0.0
        var syz = 0.0
        var szx = 0.0
        var szy = 0.0
        var szz = 0.0
        var srcVar = 0.0

        for (i in src.indices) {
            val w = weights[i].coerceAtLeast(1e-6)
            val a = src[i] - meanSrc
            val b = dst[i] - meanDst
            srcVar += w * a.normSq()
            sxx += w * a.x * b.x
            sxy += w * a.x * b.y
            sxz += w * a.x * b.z
            syx += w * a.y * b.x
            syy += w * a.y * b.y
            syz += w * a.y * b.z
            szx += w * a.z * b.x
            szy += w * a.z * b.y
            szz += w * a.z * b.z
        }

        // Horn's 4x4 symmetric N matrix for [qw, qx, qy, qz]
        val nMat =
            arrayOf(
                doubleArrayOf(sxx + syy + szz, syz - szy, szx - sxz, sxy - syx),
                doubleArrayOf(syz - szy, sxx - syy - szz, sxy + syx, szx + sxz),
                doubleArrayOf(szx - sxz, sxy + syx, -sxx + syy - szz, syz + szy),
                doubleArrayOf(sxy - syx, szx + sxz, syz + szy, -sxx - syy + szz)
            )
        val qVec = largestEigenvector4x4(nMat)
        val rot = Quaternion(qx = qVec[1], qy = qVec[2], qz = qVec[3], qw = qVec[0]).normalized()

        val scale =
            if (!allowScale) {
                1.0
            } else {
                var crossSum = 0.0
                for (i in src.indices) {
                    val w = weights[i].coerceAtLeast(1e-6)
                    val ra = rot.rotate(src[i] - meanSrc)
                    crossSum += w * ra.dot(dst[i] - meanDst)
                }
                val rawScale = if (srcVar > 1e-9) crossSum / srcVar else 1.0
                rawScale.coerceIn(0.94, 1.06)
            }
        val trans = meanDst - rot.rotate(meanSrc) * scale
        return Similarity3(scale, rot, trans)
    }

    private fun largestEigenvector4x4(aIn: Array<DoubleArray>): DoubleArray {
        val a = Array(4) { r -> aIn[r].clone() }
        val v = Array(4) { r -> DoubleArray(4) { c -> if (r == c) 1.0 else 0.0 } }
        repeat(32) {
            var p = 0
            var q = 1
            var maxVal = abs(a[0][1])
            for (r in 0 until 4) {
                for (c in (r + 1) until 4) {
                    val vAbs = abs(a[r][c])
                    if (vAbs > maxVal) {
                        maxVal = vAbs
                        p = r
                        q = c
                    }
                }
            }
            if (maxVal < 1e-12) return@repeat
            val diff = a[q][q] - a[p][p]
            val phi =
                if (abs(diff) < 1e-15) {
                    kotlin.math.PI * 0.25
                } else {
                    0.5 * atan2(2.0 * a[p][q], diff)
                }
            val c = cos(phi)
            val s = sin(phi)
            val app = a[p][p]
            val aqq = a[q][q]
            val apq = a[p][q]
            a[p][p] = c * c * app - 2.0 * s * c * apq + s * s * aqq
            a[q][q] = s * s * app + 2.0 * s * c * apq + c * c * aqq
            a[p][q] = 0.0
            a[q][p] = 0.0
            for (k in 0 until 4) {
                if (k != p && k != q) {
                    val akp = a[k][p]
                    val akq = a[k][q]
                    a[k][p] = c * akp - s * akq
                    a[p][k] = a[k][p]
                    a[k][q] = s * akp + c * akq
                    a[q][k] = a[k][q]
                }
                val vkp = v[k][p]
                val vkq = v[k][q]
                v[k][p] = c * vkp - s * vkq
                v[k][q] = s * vkp + c * vkq
            }
        }
        var bestCol = 0
        for (c in 1 until 4) {
            if (a[c][c] > a[bestCol][bestCol]) bestCol = c
        }
        return doubleArrayOf(v[0][bestCol], v[1][bestCol], v[2][bestCol], v[3][bestCol])
    }
}
