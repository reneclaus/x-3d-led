package com.x3dled.core.recon

import com.x3dled.core.model.LedCloud
import com.x3dled.core.model.LedPoint
import com.x3dled.core.model.LedStatus
import com.x3dled.core.model.Quaternion
import com.x3dled.core.model.RoomPlane
import com.x3dled.core.model.Vec3
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Aligns a supplementary [LedCloud] scan into an existing base [LedCloud] coordinate frame via
 * robust 3D similarity alignment (Horn's quaternion method + Jacobi eigensolver) and merges
 * measured LEDs before re-applying [StrandPriorProcessor] and [TreeNormalizer].
 */
object CloudMerger {
    data class MergeResult(
        val mergedCloud: LedCloud,
        val newlyMeasuredCount: Int,
        val commonAnchorCount: Int,
        val alignmentRmsCm: Double
    )

    private data class Similarity3(
        val scale: Double,
        val rotation: Quaternion,
        val translation: Vec3
    ) {
        fun transform(p: Vec3): Vec3 = rotation.rotate(p) * scale + translation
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

        // Robust 2-round similarity fit (Horn's quaternion eigensolver)
        var inliers = commonIndices
        var transform =
            fitSimilarity(
                src = inliers.map { suppByIdx[it]!!.position() },
                dst = inliers.map { baseByIdx[it]!!.position() }
            )
        repeat(2) {
            val filtered =
                commonIndices.filter { idx ->
                    val aligned = transform.transform(suppByIdx[idx]!!.position())
                    (aligned - baseByIdx[idx]!!.position()).norm() <= 0.12
                }
            if (filtered.size >= 6) {
                inliers = filtered
                transform =
                    fitSimilarity(
                        src = inliers.map { suppByIdx[it]!!.position() },
                        dst = inliers.map { baseByIdx[it]!!.position() }
                    )
            }
        }

        val residualsSq =
            inliers.map { idx ->
                val d =
                    transform.transform(suppByIdx[idx]!!.position()) - baseByIdx[idx]!!.position()
                d.normSq()
            }
        val rmsCm = sqrt(residualsSq.average()) * 100.0

        val mergedMeasured = HashMap<Int, TriangulatedLed>(count)
        var newlyMeasured = 0

        for (idx in 0 until count) {
            val bPt = baseByIdx[idx]
            val sPt = suppByIdx[idx]
            val bMeas = bPt?.status == LedStatus.MEASURED
            val sMeas = sPt?.status == LedStatus.MEASURED

            when {
                bMeas && sMeas -> {
                    val pBase = bPt!!.position()
                    val pSupp = transform.transform(sPt!!.position())
                    val qBase = scoreQuality(bPt)
                    val qSupp = scoreQuality(sPt)
                    val dist = (pBase - pSupp).norm()
                    val fusedPos =
                        if (dist <= 0.12) {
                            (pBase * qBase + pSupp * qSupp) / (qBase + qSupp)
                        } else if (qBase >= qSupp) {
                            pBase
                        } else {
                            pSupp
                        }
                    mergedMeasured[idx] =
                        TriangulatedLed(
                            ledIndex = idx,
                            position = fusedPos,
                            observationCount = bPt.observationCount + sPt.observationCount,
                            inlierCount = bPt.observationCount + sPt.observationCount,
                            maxParallaxDeg = 20.0,
                            reprojectionErrorPx =
                            minOf(bPt.reprojectionErrorPx, sPt.reprojectionErrorPx),
                            confidence = maxOf(bPt.confidence, sPt.confidence)
                        )
                }
                bMeas -> mergedMeasured[idx] = toTriangulated(bPt!!)
                sMeas -> {
                    val transformed = transform.transform(sPt!!.position())
                    mergedMeasured[idx] = toTriangulated(sPt, posOverride = transformed)
                    newlyMeasured++
                }
            }
        }

        val processed = StrandPriorProcessor.process(count, mergedMeasured)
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
                newlyMeasuredCount = newlyMeasured,
                commonAnchorCount = inliers.size,
                alignmentRmsCm = rmsCm
            )
        )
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
     * Horn's closed-form quaternion alignment for `dst ~= scale * R * src + t`.
     */
    private fun fitSimilarity(src: List<Vec3>, dst: List<Vec3>): Similarity3 {
        val n = src.size.toDouble()
        var mx = 0.0
        var my = 0.0
        var mz = 0.0
        var dx = 0.0
        var dy = 0.0
        var dz = 0.0
        for (i in src.indices) {
            mx += src[i].x
            my += src[i].y
            mz += src[i].z
            dx += dst[i].x
            dy += dst[i].y
            dz += dst[i].z
        }
        val meanSrc = Vec3(mx / n, my / n, mz / n)
        val meanDst = Vec3(dx / n, dy / n, dz / n)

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
        var dstVar = 0.0

        for (i in src.indices) {
            val a = src[i] - meanSrc
            val b = dst[i] - meanDst
            srcVar += a.normSq()
            dstVar += b.normSq()
            sxx += a.x * b.x
            sxy += a.x * b.y
            sxz += a.x * b.z
            syx += a.y * b.x
            syy += a.y * b.y
            syz += a.y * b.z
            szx += a.z * b.x
            szy += a.z * b.y
            szz += a.z * b.z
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

        var crossSum = 0.0
        for (i in src.indices) {
            val ra = rot.rotate(src[i] - meanSrc)
            crossSum += ra.dot(dst[i] - meanDst)
        }
        val rawScale = if (srcVar > 1e-9) crossSum / srcVar else 1.0
        val scale = rawScale.coerceIn(0.85, 1.15)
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
