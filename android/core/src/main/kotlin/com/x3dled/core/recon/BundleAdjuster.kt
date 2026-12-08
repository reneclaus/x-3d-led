package com.x3dled.core.recon

import com.x3dled.core.model.CameraIntrinsics
import com.x3dled.core.model.CameraPose
import com.x3dled.core.model.Quaternion
import com.x3dled.core.model.Vec3
import com.x3dled.core.scan.LedObservation
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Schur-Complement Levenberg-Marquardt Bundle Adjustment over keyframe-spline pose drift
 * corrections and 3D LED landmarks simultaneously, achieving quadratic loop-closure convergence.
 */
object BundleAdjuster {
    data class Result(
        val refinedPoses: Map<Int, CameraPose>,
        val refinedPoints: Map<Int, TriangulatedLed>
    )

    private data class ObsTerm(
        val c0: Int,
        val c1: Int,
        val alpha: Double,
        val jp: Array<DoubleArray>, // 2x6
        val jl: Array<DoubleArray>, // 2x3
        val eu: Double,
        val ev: Double,
        val w: Double
    )

    private data class ScheduleStep(
        val obsGatePx: Double,
        val huberDelta: Double,
        val stepR: Double,
        val stepT: Double
    )

    private data class SchurSystem(
        val sMat: Array<DoubleArray>,
        val gPose: DoubleArray,
        val activeLandmarks: ArrayList<Int>,
        val hllInvs: ArrayList<Array<DoubleArray>>,
        val glVecs: ArrayList<DoubleArray>,
        val bMaps: ArrayList<Map<Int, Array<DoubleArray>>>,
        val cost: Double
    )

    fun refine(
        initialPoses: Map<Int, CameraPose>,
        initialPoints: Map<Int, TriangulatedLed>,
        observations: List<LedObservation>,
        intrinsics: CameraIntrinsics,
        outerIterations: Int = 8,
        keyframeStride: Int = 20,
        frameTimestampsMs: Map<Int, Double> = emptyMap(),
        anchorPriorPoints: Map<Int, Vec3> = emptyMap()
    ): Result {
        if (initialPoints.size < 8 || initialPoses.size < 4 || outerIterations <= 0) {
            return Result(initialPoses, initialPoints)
        }

        val frameOrder = initialPoses.keys.sorted()
        val numFrames = frameOrder.size
        val frameIdxToPos = HashMap<Int, Int>(numFrames)
        for (p in frameOrder.indices) frameIdxToPos[frameOrder[p]] = p

        val effectiveStride = kotlin.math.max(keyframeStride, (numFrames + 94) / 95)
        val gapPosSet = HashSet<Int>()
        for (pos in 0 until numFrames - 1) {
            val f0 = frameOrder[pos]
            val f1 = frameOrder[pos + 1]
            val hasTimeGap =
                if (frameTimestampsMs.containsKey(f0) && frameTimestampsMs.containsKey(f1)) {
                    (frameTimestampsMs[f1]!! - frameTimestampsMs[f0]!!) > 350.0
                } else {
                    false
                }
            if (hasTimeGap || (f1 - f0) > 12) {
                gapPosSet.add(pos)
            }
        }

        val ctrlSet = java.util.TreeSet<Int>()
        ctrlSet.add(0)
        var p = effectiveStride
        while (p < numFrames - 1) {
            ctrlSet.add(p)
            p += effectiveStride
        }
        ctrlSet.add(numFrames - 1)
        for (gp in gapPosSet) {
            if (ctrlSet.size >= 110) break
            ctrlSet.add(gp)
            ctrlSet.add(gp + 1)
        }
        val ctrlPositions = ctrlSet.toList()
        val numCtrl = ctrlPositions.size
        val dimP = 6 * numCtrl

        val isGapSegment = BooleanArray((numCtrl - 1).coerceAtLeast(1)) { c ->
            c < numCtrl - 1 &&
                ctrlPositions[c + 1] - ctrlPositions[c] <= 2 &&
                ctrlPositions[c] in gapPosSet
        }

        val frameCtrl0 = IntArray(numFrames)
        val frameCtrl1 = IntArray(numFrames)
        val frameAlpha = DoubleArray(numFrames)
        var seg = 0
        for (pos in 0 until numFrames) {
            while (seg + 1 < numCtrl && pos > ctrlPositions[seg + 1]) {
                seg++
            }
            val p0 = ctrlPositions[seg]
            val p1 = if (seg + 1 < numCtrl) ctrlPositions[seg + 1] else p0
            frameCtrl0[pos] = seg
            frameCtrl1[pos] = if (seg + 1 < numCtrl) seg + 1 else seg
            frameAlpha[pos] = if (p1 > p0) (pos - p0).toDouble() / (p1 - p0).toDouble() else 0.0
        }

        var ctrlRot = Array(numCtrl) { Vec3.ZERO }
        var ctrlTrans = Array(numCtrl) { Vec3.ZERO }
        var currPoses =
            computePoses(
                initialPoses,
                frameOrder,
                frameCtrl0,
                frameCtrl1,
                frameAlpha,
                ctrlRot,
                ctrlTrans
            )
        val currCoords = HashMap<Int, Vec3>(initialPoints.size)
        for ((k, v) in initialPoints) currCoords[k] = v.position

        val obsByLed = observations.groupBy { it.ledIndex }
        val maxLed = (observations.maxOfOrNull { it.ledIndex } ?: -1) + 1
        val hasAnchorPriors = anchorPriorPoints.size >= 6
        val anchorR0 = if (hasAnchorPriors) 50.0 else 100_000.0
        val anchorT0 = if (hasAnchorPriors) 25.0 else 50_000.0

        val eligibleLandmarkIds = ArrayList<Int>(initialPoints.size + anchorPriorPoints.size)
        val seenIds = HashSet<Int>()
        for ((ledIdx, initLed) in initialPoints) {
            val isAnchor = ledIdx in anchorPriorPoints
            if (isAnchor || (initLed.inlierCount >= 4 && initLed.maxParallaxDeg >= 8.0)) {
                if (seenIds.add(ledIdx)) eligibleLandmarkIds.add(ledIdx)
            }
        }
        if (hasAnchorPriors) {
            for (ledIdx in anchorPriorPoints.keys) {
                if (obsByLed[ledIdx].orEmpty().size >= 2 && seenIds.add(ledIdx)) {
                    eligibleLandmarkIds.add(ledIdx)
                }
            }
        }

        val densityScale = (eligibleLandmarkIds.size / 150.0).coerceIn(0.25, 1.0)
        val segSmoothR = DoubleArray((numCtrl - 1).coerceAtLeast(1))
        val segSmoothT = DoubleArray((numCtrl - 1).coerceAtLeast(1))
        for (c in 0 until (numCtrl - 1)) {
            val deltaFrames = (ctrlPositions[c + 1] - ctrlPositions[c]).coerceAtLeast(1)
            val strideScale = (20.0 / deltaFrames.toDouble()).coerceIn(0.15, 1.0)
            val gapScale = if (isGapSegment[c]) 0.02 else 1.0
            segSmoothR[c] = 45_000.0 * strideScale * densityScale * gapScale
            segSmoothT[c] = 20_000.0 * strideScale * densityScale * gapScale
        }

        val initErrs = ArrayList<Double>()
        for (ledIdx in eligibleLandmarkIds) {
            val pt = currCoords[ledIdx] ?: continue
            for (obs in obsByLed[ledIdx].orEmpty()) {
                val pose = currPoses[obs.frameIndex] ?: continue
                val pCam = pose.worldToCamera(pt)
                if (pCam.z <= 0.25) continue
                val invZ = 1.0 / pCam.z
                val eu = intrinsics.fx * pCam.x * invZ + intrinsics.cx - obs.u
                val ev = intrinsics.fy * pCam.y * invZ + intrinsics.cy - obs.v
                val err = hypot(eu, ev)
                if (err <= 140.0) initErrs.add(err)
            }
        }
        val p75InitErrPx =
            if (initErrs.isEmpty()) {
                0.0
            } else {
                initErrs.sort()
                initErrs[(initErrs.size * 0.75).toInt().coerceIn(0, initErrs.lastIndex)]
            }
        val needsWideWarmup = hasAnchorPriors || gapPosSet.isNotEmpty() || p75InitErrPx > 15.0

        var anchorTargets: Map<Int, Vec3> = emptyMap()
        val refreshIters = setOf(0, outerIterations / 3, (2 * outerIterations) / 3)
        var lambda = 1e-2

        for (iter in 0 until outerIterations) {
            if (hasAnchorPriors && iter in refreshIters) {
                val common =
                    anchorPriorPoints.keys.filter { it in currCoords }.sorted()
                if (common.size >= 6) {
                    val sim =
                        CloudMerger.fitRobustSimilarity(
                            src = common.map { anchorPriorPoints[it]!! },
                            dst = common.map { currCoords[it]!! }
                        )
                    val targets = HashMap<Int, Vec3>(anchorPriorPoints.size)
                    for ((k, v) in anchorPriorPoints) {
                        val tv = sim.transform(v)
                        targets[k] = tv
                        if (k !in currCoords && obsByLed[k].orEmpty().size >= 2) {
                            currCoords[k] = tv
                        }
                    }
                    anchorTargets = targets
                }
            }

            val sched =
                if (!needsWideWarmup) {
                    if (iter == 0) {
                        ScheduleStep(obsGatePx = 22.0, huberDelta = 4.0, stepR = 0.08, stepT = 0.06)
                    } else {
                        ScheduleStep(obsGatePx = 7.5, huberDelta = 2.5, stepR = 0.08, stepT = 0.06)
                    }
                } else if (outerIterations <= 4) {
                    when (iter) {
                        0 -> ScheduleStep(obsGatePx = 100.0, huberDelta = 10.0, stepR = 0.16, stepT = 0.16)
                        1 -> ScheduleStep(obsGatePx = 35.0, huberDelta = 5.0, stepR = 0.12, stepT = 0.12)
                        else -> ScheduleStep(obsGatePx = 7.5, huberDelta = 2.5, stepR = 0.08, stepT = 0.08)
                    }
                } else {
                    when (iter) {
                        0 -> ScheduleStep(obsGatePx = 120.0, huberDelta = 12.0, stepR = 0.16, stepT = 0.16)
                        1 -> ScheduleStep(obsGatePx = 55.0, huberDelta = 7.0, stepR = 0.14, stepT = 0.14)
                        2 -> ScheduleStep(obsGatePx = 24.0, huberDelta = 4.0, stepR = 0.10, stepT = 0.10)
                        else -> ScheduleStep(obsGatePx = 7.5, huberDelta = 2.5, stepR = 0.08, stepT = 0.08)
                    }
                }

            var accepted = false
            var trialLambda = lambda
            for (attempt in 0 until 4) {
                val sys =
                    buildSchurSystem(
                        dimP = dimP,
                        numCtrl = numCtrl,
                        eligibleLandmarkIds = eligibleLandmarkIds,
                        currCoords = currCoords,
                        currPoses = currPoses,
                        obsByLed = obsByLed,
                        frameIdxToPos = frameIdxToPos,
                        frameCtrl0 = frameCtrl0,
                        frameCtrl1 = frameCtrl1,
                        frameAlpha = frameAlpha,
                        intrinsics = intrinsics,
                        ctrlRot = ctrlRot,
                        ctrlTrans = ctrlTrans,
                        segSmoothR = segSmoothR,
                        segSmoothT = segSmoothT,
                        anchorR0 = anchorR0,
                        anchorT0 = anchorT0,
                        anchorTargets = anchorTargets,
                        obsGatePx = sched.obsGatePx,
                        huberDelta = sched.huberDelta,
                        lambda = trialLambda
                    )
                if (sys.activeLandmarks.isEmpty()) break

                val dPose =
                    solveSpdCholesky(sys.sMat, sys.gPose)
                        ?: solveLinearSystem(sys.sMat, sys.gPose)
                        ?: break

                val nextRot =
                    Array(numCtrl) { c ->
                        val o = c * 6
                        Vec3(
                            (ctrlRot[c].x + dPose[o + 0].coerceIn(-sched.stepR, sched.stepR))
                                .coerceIn(-0.85, 0.85),
                            (ctrlRot[c].y + dPose[o + 1].coerceIn(-sched.stepR, sched.stepR))
                                .coerceIn(-0.85, 0.85),
                            (ctrlRot[c].z + dPose[o + 2].coerceIn(-sched.stepR, sched.stepR))
                                .coerceIn(-0.85, 0.85)
                        )
                    }
                val nextTrans =
                    Array(numCtrl) { c ->
                        val o = c * 6
                        Vec3(
                            (ctrlTrans[c].x + dPose[o + 3].coerceIn(-sched.stepT, sched.stepT))
                                .coerceIn(-1.50, 1.50),
                            (ctrlTrans[c].y + dPose[o + 4].coerceIn(-sched.stepT, sched.stepT))
                                .coerceIn(-1.50, 1.50),
                            (ctrlTrans[c].z + dPose[o + 5].coerceIn(-sched.stepT, sched.stepT))
                                .coerceIn(-1.50, 1.50)
                        )
                    }

                val nextCoords = HashMap(currCoords)
                for (idx in sys.activeLandmarks.indices) {
                    val ledIdx = sys.activeLandmarks[idx]
                    val hInv = sys.hllInvs[idx]
                    val gl = sys.glVecs[idx]
                    val bMap = sys.bMaps[idx]
                    val rhs = gl.copyOf()
                    for ((ci, bi) in bMap) {
                        val off = ci * 6
                        for (r in 0 until 6) {
                            val dp = dPose[off + r]
                            rhs[0] += bi[r][0] * dp
                            rhs[1] += bi[r][1] * dp
                            rhs[2] += bi[r][2] * dp
                        }
                    }
                    val dx = -(hInv[0][0] * rhs[0] + hInv[0][1] * rhs[1] + hInv[0][2] * rhs[2])
                    val dy = -(hInv[1][0] * rhs[0] + hInv[1][1] * rhs[1] + hInv[1][2] * rhs[2])
                    val dz = -(hInv[2][0] * rhs[0] + hInv[2][1] * rhs[1] + hInv[2][2] * rhs[2])
                    val prevPt = currCoords[ledIdx]!!
                    nextCoords[ledIdx] =
                        prevPt + Vec3(
                            dx.coerceIn(-0.30, 0.30),
                            dy.coerceIn(-0.30, 0.30),
                            dz.coerceIn(-0.30, 0.30)
                        )
                }

                val nextPoses =
                    computePoses(
                        initialPoses,
                        frameOrder,
                        frameCtrl0,
                        frameCtrl1,
                        frameAlpha,
                        nextRot,
                        nextTrans
                    )
                val nextCost =
                    evaluateCost(
                        activeLandmarks = sys.activeLandmarks,
                        coords = nextCoords,
                        poses = nextPoses,
                        obsByLed = obsByLed,
                        intrinsics = intrinsics,
                        ctrlRot = nextRot,
                        ctrlTrans = nextTrans,
                        segSmoothR = segSmoothR,
                        segSmoothT = segSmoothT,
                        anchorR0 = anchorR0,
                        anchorT0 = anchorT0,
                        anchorTargets = anchorTargets,
                        obsGatePx = sched.obsGatePx,
                        huberDelta = sched.huberDelta
                    )

                if (nextCost <= sys.cost || attempt == 3) {
                    if (nextCost <= sys.cost) {
                        ctrlRot = nextRot
                        ctrlTrans = nextTrans
                        currPoses = nextPoses
                        currCoords.clear()
                        currCoords.putAll(nextCoords)
                        lambda = (trialLambda * 0.5).coerceAtLeast(1e-4)
                    } else {
                        lambda = (trialLambda * 5.0).coerceAtMost(1e3)
                    }
                    accepted = true
                    break
                } else {
                    trialLambda = (trialLambda * 5.0).coerceAtMost(1e3)
                }
            }
            if (!accepted) break
        }

        // Final re-triangulation under Schur-refined poses
        val finalTri =
            Triangulator.triangulateAll(
                ledCount = maxLed,
                observations = observations,
                posesByFrame = currPoses,
                intrinsics = intrinsics,
                minParallaxDeg = 4.0,
                ransacThreshPx = 6.5,
                maxReprojPx = 4.8
            )
        return if (finalTri.size >= (initialPoints.size * 0.85).toInt()) {
            Result(currPoses, finalTri)
        } else {
            Result(initialPoses, initialPoints)
        }
    }

    private fun buildSchurSystem(
        dimP: Int,
        numCtrl: Int,
        eligibleLandmarkIds: List<Int>,
        currCoords: Map<Int, Vec3>,
        currPoses: Map<Int, CameraPose>,
        obsByLed: Map<Int, List<LedObservation>>,
        frameIdxToPos: Map<Int, Int>,
        frameCtrl0: IntArray,
        frameCtrl1: IntArray,
        frameAlpha: DoubleArray,
        intrinsics: CameraIntrinsics,
        ctrlRot: Array<Vec3>,
        ctrlTrans: Array<Vec3>,
        segSmoothR: DoubleArray,
        segSmoothT: DoubleArray,
        anchorR0: Double,
        anchorT0: Double,
        anchorTargets: Map<Int, Vec3>,
        obsGatePx: Double,
        huberDelta: Double,
        lambda: Double
    ): SchurSystem {
        val sMat = Array(dimP) { DoubleArray(dimP) }
        val gPose = DoubleArray(dimP)
        val activeLandmarks = ArrayList<Int>()
        val hllInvs = ArrayList<Array<DoubleArray>>()
        val glVecs = ArrayList<DoubleArray>()
        val bMaps = ArrayList<Map<Int, Array<DoubleArray>>>()
        var currentCost = 0.0

        for (ledIdx in eligibleLandmarkIds) {
            val pt = currCoords[ledIdx] ?: continue
            val ledObs = obsByLed[ledIdx] ?: continue
            val target3D = anchorTargets[ledIdx]

            val terms = ArrayList<ObsTerm>(ledObs.size)
            var ledObsCost = 0.0
            for (obs in ledObs) {
                val pos = frameIdxToPos[obs.frameIndex] ?: continue
                val pose = currPoses[obs.frameIndex] ?: continue
                val pCam = pose.worldToCamera(pt)
                if (pCam.z <= 0.25) continue

                val invZ = 1.0 / pCam.z
                val invZ2 = invZ * invZ
                val eu = intrinsics.fx * pCam.x * invZ + intrinsics.cx - obs.u
                val ev = intrinsics.fy * pCam.y * invZ + intrinsics.cy - obs.v
                val err = hypot(eu, ev)
                if (err > obsGatePx) {
                    ledObsCost += obs.weight * 0.44 * huberDelta * (obsGatePx - 0.5 * huberDelta)
                    continue
                }

                val huberW = if (err <= huberDelta) 1.0 else huberDelta / err
                val w = obs.weight * 0.44 * huberW
                ledObsCost +=
                    if (err <= huberDelta) {
                        0.5 * obs.weight * 0.44 * err * err
                    } else {
                        obs.weight * 0.44 * huberDelta * (err - 0.5 * huberDelta)
                    }

                val rot = pose.orientation().toRotationMatrix()
                val d = pt - pose.position()
                val m00 = rot[3] * d.z - rot[6] * d.y
                val m01 = -rot[0] * d.z + rot[6] * d.x
                val m02 = rot[0] * d.y - rot[3] * d.x
                val m10 = rot[4] * d.z - rot[7] * d.y
                val m11 = -rot[1] * d.z + rot[7] * d.x
                val m12 = rot[1] * d.y - rot[4] * d.x
                val m20 = rot[5] * d.z - rot[8] * d.y
                val m21 = -rot[2] * d.z + rot[8] * d.x
                val m22 = rot[2] * d.y - rot[5] * d.x

                val a0 = intrinsics.fx * invZ
                val a2 = -intrinsics.fx * pCam.x * invZ2
                val b1 = intrinsics.fy * invZ
                val b2 = -intrinsics.fy * pCam.y * invZ2

                val jp =
                    arrayOf(
                        doubleArrayOf(
                            a0 * m00 + a2 * m20,
                            a0 * m01 + a2 * m21,
                            a0 * m02 + a2 * m22,
                            -(a0 * rot[0] + a2 * rot[2]),
                            -(a0 * rot[3] + a2 * rot[5]),
                            -(a0 * rot[6] + a2 * rot[8])
                        ),
                        doubleArrayOf(
                            b1 * m10 + b2 * m20,
                            b1 * m11 + b2 * m21,
                            b1 * m12 + b2 * m22,
                            -(b1 * rot[1] + b2 * rot[2]),
                            -(b1 * rot[4] + b2 * rot[5]),
                            -(b1 * rot[7] + b2 * rot[8])
                        )
                    )
                val jl =
                    arrayOf(
                        doubleArrayOf(
                            a0 * rot[0] + a2 * rot[2],
                            a0 * rot[3] + a2 * rot[5],
                            a0 * rot[6] + a2 * rot[8]
                        ),
                        doubleArrayOf(
                            b1 * rot[1] + b2 * rot[2],
                            b1 * rot[4] + b2 * rot[5],
                            b1 * rot[7] + b2 * rot[8]
                        )
                    )
                terms.add(
                    ObsTerm(
                        frameCtrl0[pos],
                        frameCtrl1[pos],
                        frameAlpha[pos],
                        jp,
                        jl,
                        eu,
                        ev,
                        w
                    )
                )
            }

            if (terms.size < 2 || (target3D == null && terms.size < 3)) continue

            val hll = Array(3) { DoubleArray(3) }
            val gl = DoubleArray(3)
            val bMap = HashMap<Int, Array<DoubleArray>>()

            for (t in terms) {
                for (r in 0 until 3) {
                    gl[r] += t.w * (t.jl[0][r] * t.eu + t.jl[1][r] * t.ev)
                    for (c in 0 until 3) {
                        hll[r][c] += t.w * (t.jl[0][r] * t.jl[0][c] + t.jl[1][r] * t.jl[1][c])
                    }
                }

                val contribs =
                    if (t.c0 == t.c1) {
                        listOf(t.c0 to 1.0)
                    } else {
                        listOf(t.c0 to (1.0 - t.alpha), t.c1 to t.alpha)
                    }
                for ((ci, wi) in contribs) {
                    if (wi < 1e-6) continue
                    val offI = ci * 6
                    for (r in 0 until 6) {
                        gPose[offI + r] += t.w * wi * (t.jp[0][r] * t.eu + t.jp[1][r] * t.ev)
                    }
                    val bBlock = bMap.getOrPut(ci) { Array(6) { DoubleArray(3) } }
                    for (r in 0 until 6) {
                        for (c in 0 until 3) {
                            bBlock[r][c] +=
                                t.w * wi * (t.jp[0][r] * t.jl[0][c] + t.jp[1][r] * t.jl[1][c])
                        }
                    }
                    for ((cj, wj) in contribs) {
                        if (wj < 1e-6) continue
                        val offJ = cj * 6
                        val ww = t.w * wi * wj
                        for (r in 0 until 6) {
                            for (c in 0 until 6) {
                                sMat[offI + r][offJ + c] +=
                                    ww * (t.jp[0][r] * t.jp[0][c] + t.jp[1][r] * t.jp[1][c])
                            }
                        }
                    }
                }
            }

            if (target3D != null) {
                val diff = pt - target3D
                val dNorm = diff.norm()
                val wPrior =
                    if (dNorm <= PRIOR_HUBER_DELTA_M) {
                        PRIOR_BASE_WEIGHT
                    } else {
                        PRIOR_BASE_WEIGHT * PRIOR_HUBER_DELTA_M / dNorm
                    }
                for (k in 0 until 3) hll[k][k] += wPrior
                gl[0] += wPrior * diff.x
                gl[1] += wPrior * diff.y
                gl[2] += wPrior * diff.z
                currentCost +=
                    if (dNorm <= PRIOR_HUBER_DELTA_M) {
                        0.5 * PRIOR_BASE_WEIGHT * dNorm * dNorm
                    } else {
                        PRIOR_BASE_WEIGHT * PRIOR_HUBER_DELTA_M * (dNorm - 0.5 * PRIOR_HUBER_DELTA_M)
                    }
            }

            for (k in 0 until 3) hll[k][k] += 1e-2 + lambda
            val hllInv = invert3x3(hll) ?: continue

            val hllInvGl = DoubleArray(3)
            for (r in 0 until 3) {
                hllInvGl[r] = hllInv[r][0] * gl[0] + hllInv[r][1] * gl[1] + hllInv[r][2] * gl[2]
            }

            val bKeys = bMap.keys.toList()
            for (ci in bKeys) {
                val bi = bMap[ci]!!
                val offI = ci * 6
                val biHinv = Array(6) { r ->
                    DoubleArray(3) { c ->
                        bi[r][0] * hllInv[0][c] + bi[r][1] * hllInv[1][c] +
                            bi[r][2] * hllInv[2][c]
                    }
                }
                for (r in 0 until 6) {
                    gPose[offI + r] -=
                        bi[r][0] * hllInvGl[0] + bi[r][1] * hllInvGl[1] + bi[r][2] * hllInvGl[2]
                }
                for (cj in bKeys) {
                    val bj = bMap[cj]!!
                    val offJ = cj * 6
                    for (r in 0 until 6) {
                        for (c in 0 until 6) {
                            sMat[offI + r][offJ + c] -=
                                biHinv[r][0] * bj[c][0] + biHinv[r][1] * bj[c][1] +
                                biHinv[r][2] * bj[c][2]
                        }
                    }
                }
            }

            currentCost += ledObsCost
            activeLandmarks.add(ledIdx)
            hllInvs.add(hllInv)
            glVecs.add(gl)
            bMaps.add(bMap)
        }

        for (k in 0 until 3) {
            sMat[k][k] += anchorR0
            sMat[3 + k][3 + k] += anchorT0
        }
        gPose[0] += anchorR0 * ctrlRot[0].x
        gPose[1] += anchorR0 * ctrlRot[0].y
        gPose[2] += anchorR0 * ctrlRot[0].z
        gPose[3] += anchorT0 * ctrlTrans[0].x
        gPose[4] += anchorT0 * ctrlTrans[0].y
        gPose[5] += anchorT0 * ctrlTrans[0].z
        currentCost +=
            0.5 * anchorR0 * ctrlRot[0].normSq() + 0.5 * anchorT0 * ctrlTrans[0].normSq()

        for (c in 0 until (numCtrl - 1)) {
            val smoothR = segSmoothR[c]
            val smoothT = segSmoothT[c]
            val o0 = c * 6
            val o1 = (c + 1) * 6
            val dr = ctrlRot[c] - ctrlRot[c + 1]
            val dt = ctrlTrans[c] - ctrlTrans[c + 1]
            for (k in 0 until 3) {
                sMat[o0 + k][o0 + k] += smoothR
                sMat[o1 + k][o1 + k] += smoothR
                sMat[o0 + k][o1 + k] -= smoothR
                sMat[o1 + k][o0 + k] -= smoothR

                sMat[o0 + 3 + k][o0 + 3 + k] += smoothT
                sMat[o1 + 3 + k][o1 + 3 + k] += smoothT
                sMat[o0 + 3 + k][o1 + 3 + k] -= smoothT
                sMat[o1 + 3 + k][o0 + 3 + k] -= smoothT
            }
            gPose[o0 + 0] += smoothR * dr.x
            gPose[o0 + 1] += smoothR * dr.y
            gPose[o0 + 2] += smoothR * dr.z
            gPose[o1 + 0] -= smoothR * dr.x
            gPose[o1 + 1] -= smoothR * dr.y
            gPose[o1 + 2] -= smoothR * dr.z

            gPose[o0 + 3] += smoothT * dt.x
            gPose[o0 + 4] += smoothT * dt.y
            gPose[o0 + 5] += smoothT * dt.z
            gPose[o1 + 3] -= smoothT * dt.x
            gPose[o1 + 4] -= smoothT * dt.y
            gPose[o1 + 5] -= smoothT * dt.z

            currentCost += 0.5 * smoothR * dr.normSq() + 0.5 * smoothT * dt.normSq()
        }

        for (i in 0 until dimP) {
            sMat[i][i] += 1e-2 + lambda * 100.0
        }

        return SchurSystem(
            sMat = sMat,
            gPose = gPose,
            activeLandmarks = activeLandmarks,
            hllInvs = hllInvs,
            glVecs = glVecs,
            bMaps = bMaps,
            cost = currentCost
        )
    }

    private fun evaluateCost(
        activeLandmarks: List<Int>,
        coords: Map<Int, Vec3>,
        poses: Map<Int, CameraPose>,
        obsByLed: Map<Int, List<LedObservation>>,
        intrinsics: CameraIntrinsics,
        ctrlRot: Array<Vec3>,
        ctrlTrans: Array<Vec3>,
        segSmoothR: DoubleArray,
        segSmoothT: DoubleArray,
        anchorR0: Double,
        anchorT0: Double,
        anchorTargets: Map<Int, Vec3>,
        obsGatePx: Double,
        huberDelta: Double
    ): Double {
        var cost = 0.0
        for (ledIdx in activeLandmarks) {
            val pt = coords[ledIdx] ?: continue
            val ledObs = obsByLed[ledIdx] ?: continue
            for (obs in ledObs) {
                val pose = poses[obs.frameIndex] ?: continue
                val pCam = pose.worldToCamera(pt)
                if (pCam.z <= 0.25) continue
                val invZ = 1.0 / pCam.z
                val eu = intrinsics.fx * pCam.x * invZ + intrinsics.cx - obs.u
                val ev = intrinsics.fy * pCam.y * invZ + intrinsics.cy - obs.v
                val err = hypot(eu, ev)
                if (err > obsGatePx) {
                    cost += obs.weight * 0.44 * huberDelta * (obsGatePx - 0.5 * huberDelta)
                    continue
                }
                cost +=
                    if (err <= huberDelta) {
                        0.5 * obs.weight * 0.44 * err * err
                    } else {
                        obs.weight * 0.44 * huberDelta * (err - 0.5 * huberDelta)
                    }
            }
            val target3D = anchorTargets[ledIdx]
            if (target3D != null) {
                val dNorm = (pt - target3D).norm()
                cost +=
                    if (dNorm <= PRIOR_HUBER_DELTA_M) {
                        0.5 * PRIOR_BASE_WEIGHT * dNorm * dNorm
                    } else {
                        PRIOR_BASE_WEIGHT * PRIOR_HUBER_DELTA_M * (dNorm - 0.5 * PRIOR_HUBER_DELTA_M)
                    }
            }
        }
        cost += 0.5 * anchorR0 * ctrlRot[0].normSq() + 0.5 * anchorT0 * ctrlTrans[0].normSq()
        for (c in 0 until (ctrlRot.size - 1)) {
            val dr = ctrlRot[c] - ctrlRot[c + 1]
            val dt = ctrlTrans[c] - ctrlTrans[c + 1]
            cost += 0.5 * segSmoothR[c] * dr.normSq() + 0.5 * segSmoothT[c] * dt.normSq()
        }
        return cost
    }

    private fun solveSpdCholesky(aMat: Array<DoubleArray>, bVec: DoubleArray): DoubleArray? {
        val n = bVec.size
        val l = Array(n) { DoubleArray(n) }
        for (i in 0 until n) {
            val rowI = l[i]
            for (j in 0..i) {
                var sum = 0.5 * (aMat[i][j] + aMat[j][i])
                val rowJ = l[j]
                for (k in 0 until j) {
                    sum -= rowI[k] * rowJ[k]
                }
                if (i == j) {
                    if (sum <= 1e-12) return null
                    rowI[j] = sqrt(sum)
                } else {
                    rowI[j] = sum / rowJ[j]
                }
            }
        }
        val y = DoubleArray(n)
        for (i in 0 until n) {
            var sum = -bVec[i]
            val rowI = l[i]
            for (k in 0 until i) {
                sum -= rowI[k] * y[k]
            }
            y[i] = sum / rowI[i]
        }
        val x = DoubleArray(n)
        for (i in (n - 1) downTo 0) {
            var sum = y[i]
            for (k in (i + 1) until n) {
                sum -= l[k][i] * x[k]
            }
            x[i] = sum / l[i][i]
        }
        return x
    }

    private const val PRIOR_BASE_WEIGHT = 1200.0
    private const val PRIOR_HUBER_DELTA_M = 0.04

    private fun computePoses(
        initialPoses: Map<Int, CameraPose>,
        frameOrder: List<Int>,
        frameCtrl0: IntArray,
        frameCtrl1: IntArray,
        frameAlpha: DoubleArray,
        ctrlRot: Array<Vec3>,
        ctrlTrans: Array<Vec3>
    ): Map<Int, CameraPose> {
        val out = HashMap<Int, CameraPose>(frameOrder.size)
        for (pos in frameOrder.indices) {
            val fIdx = frameOrder[pos]
            val orig = initialPoses[fIdx]!!
            val c0 = frameCtrl0[pos]
            val c1 = frameCtrl1[pos]
            val a = frameAlpha[pos]
            val rVec = ctrlRot[c0] * (1.0 - a) + ctrlRot[c1] * a
            val tOff = ctrlTrans[c0] * (1.0 - a) + ctrlTrans[c1] * a
            val qNew = (expSO3(rVec) * orig.orientation()).normalized()
            out[fIdx] = CameraPose.fromPositionAndOrientation(orig.position() + tOff, qNew)
        }
        return out
    }

    private fun expSO3(v: Vec3): Quaternion {
        val theta = v.norm()
        if (theta < 1e-9) {
            return Quaternion(0.5 * v.x, 0.5 * v.y, 0.5 * v.z, 1.0).normalized()
        }
        val half = 0.5 * theta
        val s = sin(half) / theta
        return Quaternion(v.x * s, v.y * s, v.z * s, cos(half)).normalized()
    }

    private fun invert3x3(m: Array<DoubleArray>): Array<DoubleArray>? {
        val a00 = m[0][0]
        val a01 = m[0][1]
        val a02 = m[0][2]
        val a10 = m[1][0]
        val a11 = m[1][1]
        val a12 = m[1][2]
        val a20 = m[2][0]
        val a21 = m[2][1]
        val a22 = m[2][2]

        val c00 = a11 * a22 - a12 * a21
        val c01 = -(a10 * a22 - a12 * a20)
        val c02 = a10 * a21 - a11 * a20
        val det = a00 * c00 + a01 * c01 + a02 * c02
        if (abs(det) < 1e-12) return null
        val invDet = 1.0 / det
        return arrayOf(
            doubleArrayOf(
                c00 * invDet,
                -(a01 * a22 - a02 * a21) * invDet,
                (a01 * a12 - a02 * a11) * invDet
            ),
            doubleArrayOf(
                c01 * invDet,
                (a00 * a22 - a02 * a20) * invDet,
                -(a00 * a12 - a02 * a10) * invDet
            ),
            doubleArrayOf(
                c02 * invDet,
                -(a00 * a21 - a01 * a20) * invDet,
                (a00 * a11 - a01 * a10) * invDet
            )
        )
    }

    private fun solveLinearSystem(aMat: Array<DoubleArray>, bVec: DoubleArray): DoubleArray? {
        val n = bVec.size
        val aug = Array(n) { r -> DoubleArray(n + 1) { c -> if (c < n) aMat[r][c] else -bVec[r] } }
        for (col in 0 until n) {
            var pivot = col
            var bestVal = abs(aug[col][col])
            for (r in col + 1 until n) {
                val v = abs(aug[r][col])
                if (v > bestVal) {
                    bestVal = v
                    pivot = r
                }
            }
            if (bestVal < 1e-12) return null
            if (pivot != col) {
                val tmp = aug[col]
                aug[col] = aug[pivot]
                aug[pivot] = tmp
            }
            val invP = 1.0 / aug[col][col]
            val pRow = aug[col]
            for (j in col until (n + 1)) pRow[j] *= invP
            for (r in 0 until n) {
                if (r == col) continue
                val row = aug[r]
                val f = row[col]
                if (abs(f) < 1e-15) continue
                for (j in col until (n + 1)) row[j] -= f * pRow[j]
            }
        }
        return DoubleArray(n) { aug[it][n] }
    }
}
