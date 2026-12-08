package com.x3dled.core.recon

import com.x3dled.core.model.CameraIntrinsics
import com.x3dled.core.model.CameraPose
import com.x3dled.core.model.Vec3
import com.x3dled.core.scan.LedObservation
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.hypot
import kotlin.math.min

data class TriangulatedLed(
    val ledIndex: Int,
    val position: Vec3,
    val observationCount: Int,
    val inlierCount: Int,
    val maxParallaxDeg: Double,
    val reprojectionErrorPx: Double,
    val confidence: Double
)

/**
 * Multi-view 3D ray triangulation using baseline parallax filtering, pairwise RANSAC,
 * and Huber-loss IRLS Gauss-Newton refinement minimizing 2D reprojection error.
 */
object Triangulator {
    fun triangulateAll(
        ledCount: Int,
        observations: List<LedObservation>,
        posesByFrame: Map<Int, CameraPose>,
        intrinsics: CameraIntrinsics,
        minParallaxDeg: Double = 4.5,
        ransacThreshPx: Double = 7.5,
        maxReprojPx: Double = 5.5
    ): Map<Int, TriangulatedLed> {
        val grouped = observations.groupBy { it.ledIndex }
        val result = HashMap<Int, TriangulatedLed>(grouped.size)
        for (ledIdx in 0 until ledCount) {
            val obs = grouped[ledIdx] ?: continue
            val tri =
                triangulateSingle(
                    ledIndex = ledIdx,
                    observations = obs,
                    posesByFrame = posesByFrame,
                    intrinsics = intrinsics,
                    minParallaxDeg = minParallaxDeg,
                    ransacThreshPx = ransacThreshPx,
                    maxReprojPx = maxReprojPx
                )
            if (tri != null) {
                result[ledIdx] = tri
            }
        }
        return result
    }

    fun triangulateSingle(
        ledIndex: Int,
        observations: List<LedObservation>,
        posesByFrame: Map<Int, CameraPose>,
        intrinsics: CameraIntrinsics,
        minParallaxDeg: Double = 4.5,
        ransacThreshPx: Double = 7.5,
        maxReprojPx: Double = 5.5
    ): TriangulatedLed? {
        if (observations.size < 2) return null

        val rays =
            observations
                .sortedBy { it.frameIndex }
                .mapNotNull { obs ->
                    val pose = posesByFrame[obs.frameIndex] ?: return@mapNotNull null
                    obs to pose.backProjectRay(obs.u, obs.v, intrinsics)
                }
        if (rays.size < 2) return null

        // Check max parallax angle across observations
        var maxCos = 1.0
        for (i in rays.indices) {
            val d1 = rays[i].second.direction
            for (j in i + 1 until rays.size) {
                val dot = d1.dot(rays[j].second.direction).coerceIn(-1.0, 1.0)
                if (dot < maxCos) maxCos = dot
            }
        }
        val maxParallaxDeg = Math.toDegrees(acos(maxCos))
        if (maxParallaxDeg < minParallaxDeg) return null

        // Subsample diverse candidate indices for pairwise RANSAC
        val isLongMultiPass = rays.size > 40
        val maxCands = 28
        val candIdx =
            if (!isLongMultiPass) {
                val step = maxOf(1, rays.size / 14)
                (rays.indices step step).toList()
            } else {
                (0 until maxCands).map { k ->
                    ((k.toLong() * rays.lastIndex) / (maxCands - 1)).toInt()
                }.distinct()
            }

        var bestInit: Vec3? = null
        var bestScore = Double.NEGATIVE_INFINITY
        val minAngleRad = Math.toRadians(minParallaxDeg)

        fun evalPair(i: Int, j: Int, requireBaseline: Boolean) {
            if (i >= j) return
            val r1 = rays[i].second
            val r2 = rays[j].second
            if (requireBaseline && (r1.origin - r2.origin).norm() < 0.05) return
            val dot = r1.direction.dot(r2.direction).coerceIn(-1.0, 1.0)
            if (acos(dot) < minAngleRad) return

            val mid =
                closestMidpoint(r1.origin, r1.direction, r2.origin, r2.direction) ?: return
            // Truncated quadratic RANSAC score
            var score = 0.0
            for ((obs, _) in rays) {
                val pose = posesByFrame[obs.frameIndex]!!
                val proj = pose.projectWorldPoint(mid, intrinsics) ?: continue
                val err = hypot(proj.u - obs.u, proj.v - obs.v)
                if (err < ransacThreshPx) {
                    val ratio = err / ransacThreshPx
                    score += obs.weight * (1.0 - ratio * ratio)
                }
            }
            if (score > bestScore) {
                bestScore = score
                bestInit = mid
            }
        }

        for (ii in candIdx.indices) {
            val i = candIdx[ii]
            for (jj in ii + 1 until candIdx.size) {
                evalPair(i, candIdx[jj], requireBaseline = isLongMultiPass)
            }
        }
        if (isLongMultiPass) {
            val localStep = maxOf(4, rays.size / 30)
            for (k in 0 until rays.lastIndex) {
                val j = minOf(rays.lastIndex, k + localStep)
                if (j > k) evalPair(k, j, requireBaseline = true)
            }
        }

        val initPos = bestInit ?: return null

        // Collect inliers around RANSAC hypothesis
        var inliers =
            rays.mapNotNull { (obs, _) ->
                val pose = posesByFrame[obs.frameIndex]!!
                val proj = pose.projectWorldPoint(initPos, intrinsics) ?: return@mapNotNull null
                val err = hypot(proj.u - obs.u, proj.v - obs.v)
                if (err <= ransacThreshPx) obs else null
            }
        if (inliers.size < 2) return null

        // IRLS Huber-loss Gauss-Newton refinement
        var pt =
            refinePointHuber(
                initPos,
                inliers,
                posesByFrame,
                intrinsics,
                huberDeltaPx = 2.5,
                iterations = 12
            )

        // Prune tightened outliers and refine once more
        val tightInliers =
            inliers.filter { obs ->
                val pose = posesByFrame[obs.frameIndex]!!
                val proj = pose.projectWorldPoint(pt, intrinsics) ?: return@filter false
                hypot(proj.u - obs.u, proj.v - obs.v) <= maxReprojPx * 1.4
            }
        if (tightInliers.size < 2) return null
        inliers = tightInliers
        pt =
            refinePointHuber(
                pt,
                inliers,
                posesByFrame,
                intrinsics,
                huberDeltaPx = 2.0,
                iterations = 8
            )

        // Verify parallax among final inliers
        var inlierMaxCos = 1.0
        val inlierDirs =
            inliers.map { obs ->
                posesByFrame[obs.frameIndex]!!.backProjectRay(obs.u, obs.v, intrinsics).direction
            }
        for (i in inlierDirs.indices) {
            for (j in i + 1 until inlierDirs.size) {
                val dot = inlierDirs[i].dot(inlierDirs[j]).coerceIn(-1.0, 1.0)
                if (dot < inlierMaxCos) inlierMaxCos = dot
            }
        }
        val inlierParallax = Math.toDegrees(acos(inlierMaxCos))
        if (inlierParallax < minParallaxDeg) return null

        val errors =
            inliers.mapNotNull { obs ->
                val pose = posesByFrame[obs.frameIndex]!!
                val pCam = pose.worldToCamera(pt)
                if (pCam.z < 0.25 || pCam.z > 10.0) return@mapNotNull null
                val proj = intrinsics.projectCameraPoint(pCam) ?: return@mapNotNull null
                hypot(proj.u - obs.u, proj.v - obs.v)
            }.sorted()

        if (errors.size < 2) return null
        val medianErr = errors[errors.size / 2]
        if (medianErr > maxReprojPx) return null

        val countScore = min(1.0, inliers.size / 12.0)
        val parallaxScore = min(1.0, inlierParallax / 35.0)
        val errScore = (1.0 - medianErr / (maxReprojPx * 1.5)).coerceIn(0.0, 1.0)
        val confidence = (0.40 * countScore + 0.30 * parallaxScore + 0.30 * errScore).coerceIn(
            0.05,
            1.0
        )

        return TriangulatedLed(
            ledIndex = ledIndex,
            position = pt,
            observationCount = observations.size,
            inlierCount = inliers.size,
            maxParallaxDeg = inlierParallax,
            reprojectionErrorPx = errors.average(),
            confidence = confidence
        )
    }

    fun refinePointHuber(
        initial: Vec3,
        observations: List<LedObservation>,
        posesByFrame: Map<Int, CameraPose>,
        intrinsics: CameraIntrinsics,
        huberDeltaPx: Double = 2.5,
        iterations: Int = 10
    ): Vec3 {
        var x = initial.x
        var y = initial.y
        var z = initial.z

        for (iter in 0 until iterations) {
            var h00 = 1e-4
            var h01 = 0.0
            var h02 = 0.0
            var h11 = 1e-4
            var h12 = 0.0
            var h22 = 1e-4
            var g0 = 0.0
            var g1 = 0.0
            var g2 = 0.0

            val cur = Vec3(x, y, z)
            for (obs in observations) {
                val pose = posesByFrame[obs.frameIndex] ?: continue
                val rot = pose.orientation().toRotationMatrix()
                val pCam = pose.worldToCamera(cur)
                if (pCam.z <= 0.15) continue

                val invZ = 1.0 / pCam.z
                val invZ2 = invZ * invZ
                val uProj = intrinsics.fx * pCam.x * invZ + intrinsics.cx
                val vProj = intrinsics.fy * pCam.y * invZ + intrinsics.cy
                val eu = uProj - obs.u
                val ev = vProj - obs.v
                val err = hypot(eu, ev)

                val huberW = if (err <= huberDeltaPx) 1.0 else huberDeltaPx / err
                val w = obs.weight * huberW

                // J_cam (2x3) * R^T (where R is c2w, so R^T rows are columns of R)
                val a0 = intrinsics.fx * invZ
                val a2 = -intrinsics.fx * pCam.x * invZ2
                val b1 = intrinsics.fy * invZ
                val b2 = -intrinsics.fy * pCam.y * invZ2

                // Row 0 of J_X = a0 * col0(R)^T? Actually R^T * dX: (R^T)_{0,j} = R_{j,0}
                val j00 = a0 * rot[0] + a2 * rot[2]
                val j01 = a0 * rot[3] + a2 * rot[5]
                val j02 = a0 * rot[6] + a2 * rot[8]

                val j10 = b1 * rot[1] + b2 * rot[2]
                val j11 = b1 * rot[4] + b2 * rot[5]
                val j12 = b1 * rot[7] + b2 * rot[8]

                h00 += w * (j00 * j00 + j10 * j10)
                h01 += w * (j00 * j01 + j10 * j11)
                h02 += w * (j00 * j02 + j10 * j12)
                h11 += w * (j01 * j01 + j11 * j11)
                h12 += w * (j01 * j02 + j11 * j12)
                h22 += w * (j02 * j02 + j12 * j12)

                g0 += w * (j00 * eu + j10 * ev)
                g1 += w * (j01 * eu + j11 * ev)
                g2 += w * (j02 * eu + j12 * ev)
            }

            val delta = solveSymmetric3x3(h00, h01, h02, h11, h12, h22, -g0, -g1, -g2) ?: break
            x += delta[0]
            y += delta[1]
            z += delta[2]
            if (delta[0] * delta[0] + delta[1] * delta[1] + delta[2] * delta[2] < 1e-10) break
        }
        return Vec3(x, y, z)
    }

    private fun closestMidpoint(o1: Vec3, d1: Vec3, o2: Vec3, d2: Vec3): Vec3? {
        val w0 = o1 - o2
        val b = d1.dot(d2)
        val denom = 1.0 - b * b
        if (abs(denom) < 1e-6) return null
        val d = d1.dot(w0)
        val e = d2.dot(w0)
        val s = (b * e - d) / denom
        val t = (e - b * d) / denom
        if (s <= 0.25 || t <= 0.25 || s > 10.0 || t > 10.0) return null
        val p1 = o1 + d1 * s
        val p2 = o2 + d2 * t
        return (p1 + p2) * 0.5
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
    ): DoubleArray? {
        val m =
            arrayOf(
                doubleArrayOf(a00, a01, a02, b0),
                doubleArrayOf(a01, a11, a12, b1),
                doubleArrayOf(a02, a12, a22, b2)
            )
        for (col in 0 until 3) {
            var pivot = col
            for (r in col + 1 until 3) {
                if (abs(m[r][col]) > abs(m[pivot][col])) pivot = r
            }
            if (abs(m[pivot][col]) < 1e-12) return null
            if (pivot != col) {
                val tmp = m[col]
                m[col] = m[pivot]
                m[pivot] = tmp
            }
            val invP = 1.0 / m[col][col]
            for (j in col until 4) m[col][j] *= invP
            for (r in 0 until 3) {
                if (r == col) continue
                val f = m[r][col]
                for (j in col until 4) m[r][j] -= f * m[col][j]
            }
        }
        return doubleArrayOf(m[0][3], m[1][3], m[2][3])
    }
}
