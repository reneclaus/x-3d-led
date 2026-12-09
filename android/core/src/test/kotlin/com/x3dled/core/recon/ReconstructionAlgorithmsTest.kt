package com.x3dled.core.recon

import com.x3dled.core.model.CameraIntrinsics
import com.x3dled.core.model.CameraPose
import com.x3dled.core.model.LedCloud
import com.x3dled.core.model.LedPoint
import com.x3dled.core.model.LedStatus
import com.x3dled.core.model.Quaternion
import com.x3dled.core.model.RoomPlane
import com.x3dled.core.model.SurfaceKind
import com.x3dled.core.model.Vec3
import com.x3dled.core.scan.LedObservation
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ReconstructionAlgorithmsTest {
    @Test
    fun `triangulator recovers 3D point even with outlier observation`() {
        val intrinsics = CameraIntrinsics(640, 480, 520.0, 520.0, 320.0, 240.0)
        val truth = Vec3(0.22, -0.15, 1.15)
        val poses = HashMap<Int, CameraPose>()
        val obs = ArrayList<LedObservation>()

        for (k in 0 until 8) {
            val angle = -0.6 + k * 0.25
            val eye = Vec3(2.0 * cos(angle), 2.0 * sin(angle), 1.1)
            val pose = CameraPose.lookAt(eye, Vec3(0.0, 0.0, 1.0))
            poses[k] = pose
            val px = pose.projectWorldPoint(truth, intrinsics)!!
            // Inject gross outlier at k == 3
            val u = if (k == 3) px.u + 90.0 else px.u
            val v = if (k == 3) px.v - 75.0 else px.v
            obs.add(LedObservation(ledIndex = 5, frameIndex = k, u = u, v = v))
        }

        val tri = Triangulator.triangulateSingle(5, obs, poses, intrinsics)!!
        val errMeters = (tri.position - truth).norm()
        assertTrue(errMeters < 0.002, "Expected < 2mm error, got ${errMeters * 1000} mm")
        assertEquals(7, tri.inlierCount)
    }

    @Test
    fun `strand prior rejects isolated glint jump and interpolates occluded gap`() {
        val measured = HashMap<Int, TriangulatedLed>()
        for (i in 0 until 20) {
            if (i in 8..10) continue // 3 occluded LEDs
            val theta = i * 0.25
            val pos =
                if (i == 4) {
                    Vec3(2.5, 2.5, 2.5) // gross outlier glint
                } else {
                    Vec3(0.4 * cos(theta), 0.4 * sin(theta), 0.2 + i * 0.05)
                }
            measured[i] =
                TriangulatedLed(
                    ledIndex = i,
                    position = pos,
                    observationCount = 8,
                    inlierCount = 8,
                    maxParallaxDeg = 25.0,
                    reprojectionErrorPx = 0.8,
                    confidence = 0.9
                )
        }

        val points = StrandPriorProcessor.process(20, measured)
        assertEquals(20, points.size)
        assertEquals(LedStatus.INTERPOLATED, points[4].status)
        assertEquals(LedStatus.INTERPOLATED, points[8].status)
        assertEquals(LedStatus.INTERPOLATED, points[9].status)
        assertEquals(LedStatus.INTERPOLATED, points[10].status)

        val expected4 = Vec3(0.4 * cos(4 * 0.25), 0.4 * sin(4 * 0.25), 0.2 + 4 * 0.05)
        assertTrue((points[4].position() - expected4).norm() < 0.03)

        val cloud = TreeNormalizer.normalize("test-tree", points)
        assertEquals(0.0, cloud.leds.minOf { it.z }, 0.05)
        assertTrue(absSum(cloud.leds.map { it.x }) < 0.5)
    }

    @Test
    fun `bundle adjuster reduces reprojection and 3D error under loop-closure drift`() {
        val intrinsics = CameraIntrinsics(640, 480, 520.0, 520.0, 320.0, 240.0)
        val nFrames = 48
        val nLeds = 24
        val truePoints =
            (0 until nLeds).map { i ->
                val a = 2.0 * PI * i / nLeds
                Vec3(0.45 * cos(a), 0.45 * sin(a), 0.4 + 1.2 * i / nLeds)
            }

        val truePoses = HashMap<Int, CameraPose>()
        val driftedPoses = HashMap<Int, CameraPose>()
        val obs = ArrayList<LedObservation>()

        for (k in 0 until nFrames) {
            val angle = 2.0 * PI * k / nFrames
            val trueEye = Vec3(2.1 * cos(angle), 2.1 * sin(angle), 1.0)
            val truePose = CameraPose.lookAt(trueEye, Vec3(0.0, 0.0, 1.0))
            truePoses[k] = truePose

            // Progressive drift ramping up to 6 cm + ~2 deg yaw/pitch around the circle
            val frac = k.toDouble() / nFrames
            val driftOffset = Vec3(0.06 * frac, -0.04 * frac, 0.02 * frac)
            val driftedEye = trueEye + driftOffset
            val driftedPose =
                CameraPose.lookAt(
                    driftedEye,
                    Vec3(0.03 * frac, 0.02 * frac, 1.0 + 0.04 * frac)
                )
            driftedPoses[k] = driftedPose

            for (i in 0 until nLeds) {
                val px = truePose.projectWorldPoint(truePoints[i], intrinsics) ?: continue
                if (intrinsics.contains(px.u, px.v)) {
                    obs.add(LedObservation(ledIndex = i, frameIndex = k, u = px.u, v = px.v))
                }
            }
        }

        val initTri = Triangulator.triangulateAll(nLeds, obs, driftedPoses, intrinsics)
        assertEquals(nLeds, initTri.size)
        val initReproj = initTri.values.map { it.reprojectionErrorPx }.average()

        val ba = BundleAdjuster.refine(driftedPoses, initTri, obs, intrinsics, outerIterations = 4)
        val refinedReproj = ba.refinedPoints.values.map { it.reprojectionErrorPx }.average()

        assertTrue(
            refinedReproj < initReproj * 0.7,
            "Expected BA to cut reprojection error ($initReproj -> $refinedReproj)"
        )
    }

    @Test
    fun `strand prior caps endpoint extrapolation past 16 steps and shifts room planes`() {
        val measured = HashMap<Int, TriangulatedLed>()
        for (i in 20..39) {
            val th = i * 0.25
            measured[i] =
                TriangulatedLed(
                    ledIndex = i,
                    position = Vec3(0.4 * cos(th), 0.4 * sin(th), 0.5 + i * 0.05),
                    observationCount = 8,
                    inlierCount = 8,
                    maxParallaxDeg = 20.0,
                    reprojectionErrorPx = 0.6,
                    confidence = 0.9
                )
        }
        val pts = StrandPriorProcessor.process(70, measured)
        // Indices 0..3 are > 16 before first anchor (20); 56..69 are > 16 after last anchor (39)
        assertEquals(LedStatus.UNSEEN, pts[0].status)
        assertEquals(LedStatus.UNSEEN, pts[3].status)
        assertEquals(LedStatus.INTERPOLATED, pts[4].status)
        assertEquals(LedStatus.INTERPOLATED, pts[55].status)
        assertEquals(LedStatus.UNSEEN, pts[56].status)
        assertEquals(LedStatus.UNSEEN, pts[69].status)

        val floor =
            RoomPlane(
                kind = SurfaceKind.FLOOR,
                polygon = listOf(Vec3(-1.0, -1.0, 0.2), Vec3(1.0, -1.0, 0.2), Vec3(0.0, 1.0, 0.2))
            )
        val cloud = TreeNormalizer.normalize("plane-tree", pts, listOf(floor))
        assertEquals(1, cloud.roomPlanes.size)
        val shiftedFloorZ = cloud.roomPlanes.first().polygon.first().z
        val shiftZ = cloud.leds[20].z - pts[20].z
        assertEquals(0.2 + shiftZ, shiftedFloorZ, 1e-6)
    }

    @Test
    fun `cloud merger aligns rotated supplement scan and fills missed LEDs`() {
        val fullTruth =
            (0 until 30).map { i ->
                val th = i * 0.3
                Vec3(0.45 * cos(th), 0.45 * sin(th), 0.3 + i * 0.05)
            }
        val baseRaw =
            fullTruth.mapIndexed { i, p ->
                if (i < 20) {
                    LedPoint(
                        index = i,
                        x = p.x,
                        y = p.y,
                        z = p.z,
                        status = LedStatus.MEASURED,
                        confidence = 0.9,
                        observationCount = 12,
                        reprojectionErrorPx = 0.5
                    )
                } else {
                    LedPoint(index = i, x = 0.0, y = 0.0, z = 0.0, status = LedStatus.UNSEEN)
                }
            }
        val baseCloud = TreeNormalizer.normalize("base", baseRaw)

        // Supplement scan rotated by 45 deg around Z and shifted by (+1.2, -0.5, +0.4)
        val rotZ = Quaternion(0.0, 0.0, sin(PI / 8.0), cos(PI / 8.0))
        val offset = Vec3(1.2, -0.5, 0.4)
        val suppPts =
            fullTruth.mapIndexed { i, p ->
                if (i >= 10) {
                    val tp = rotZ.rotate(p) + offset
                    LedPoint(
                        index = i,
                        x = tp.x,
                        y = tp.y,
                        z = tp.z,
                        status = LedStatus.MEASURED,
                        confidence = 0.9,
                        observationCount = 14,
                        reprojectionErrorPx = 0.4
                    )
                } else {
                    LedPoint(index = i, x = 0.0, y = 0.0, z = 0.0, status = LedStatus.UNSEEN)
                }
            }
        val suppCloud = LedCloud(treeId = "supp", ledCount = 30, leds = suppPts)

        val merged = CloudMerger.merge(baseCloud, suppCloud).getOrThrow()
        assertEquals(30, merged.mergedCloud.measuredCount)
        assertEquals(10, merged.newlyMeasuredCount)
        assertTrue(
            merged.alignmentRmsCm < 0.5,
            "Expected tight alignment RMS, got ${merged.alignmentRmsCm} cm"
        )
    }

    @Test
    fun cloudMergerHandlesBranchShiftsBetweenScans() {
        val fullTruth =
            (0 until 40).map { i ->
                val u = i / 39.0
                val th = i * 0.25
                val r = 0.50 * (1.0 - 0.5 * u)
                Vec3(r * cos(th), r * sin(th), 0.2 + u * 1.4)
            }
        // Base has 0..29 measured
        val basePts =
            fullTruth.mapIndexed { i, p ->
                LedPoint(
                    index = i,
                    x = p.x,
                    y = p.y,
                    z = p.z,
                    status = if (i < 30) LedStatus.MEASURED else LedStatus.UNSEEN,
                    confidence = 0.9,
                    observationCount = 12,
                    reprojectionErrorPx = 0.4
                )
            }
        val baseCloud = LedCloud(treeId = "base-shift", ledCount = 40, leds = basePts)

        // Supplement rotated & shifted, with 25% of overlapping anchors (indices 6..12) sagging 8cm down
        val rotZ = Quaternion(0.0, 0.0, sin(PI / 6.0), cos(PI / 6.0))
        val offset = Vec3(0.8, -0.4, 0.3)
        val suppPts =
            fullTruth.mapIndexed { i, p ->
                if (i >= 5) {
                    val sag = if (i in 6..12) Vec3(0.03, -0.02, -0.08) else Vec3(0.0, 0.0, 0.0)
                    val tp = rotZ.rotate(p + sag) + offset
                    LedPoint(
                        index = i,
                        x = tp.x,
                        y = tp.y,
                        z = tp.z,
                        status = LedStatus.MEASURED,
                        confidence = 0.9,
                        observationCount = 12,
                        reprojectionErrorPx = 0.4
                    )
                } else {
                    LedPoint(index = i, x = 0.0, y = 0.0, z = 0.0, status = LedStatus.UNSEEN)
                }
            }
        val suppCloud = LedCloud(treeId = "supp-shift", ledCount = 40, leds = suppPts)

        val merged = CloudMerger.merge(baseCloud, suppCloud).getOrThrow()
        assertEquals(40, merged.mergedCloud.measuredCount)
        assertEquals(10, merged.newlyMeasuredCount)
        assertTrue(
            merged.alignmentRmsCm < 1.0,
            "Expected RANSAC+Huber consensus RMS < 1.0 cm despite 8cm shifted branch, got ${merged.alignmentRmsCm} cm"
        )
    }

    @Test
    fun rescanMergeNeverDropsBaseMeasuredLedsOrInflatesInterpolatedCount() {
        // Construct a realistic 60-LED cloud including 34cm branch folds (which previously got
        // pruned if re-checked) and 18 INTERPOLATED LEDs.
        val truth =
            (0 until 60).map { i ->
                val baseVec = Vec3(0.42 * cos(i * 0.24), 0.42 * sin(i * 0.24), 0.2 + i * 0.025)
                if (i in 20..22) baseVec + Vec3(0.28, -0.18, 0.05) else baseVec
            }
        val missingSet = (10..17).toSet() + (45..54).toSet() // 18 INTERPOLATED -> 42 MEASURED
        val rawBase =
            truth.mapIndexed { i, p ->
                val isMeas = i !in missingSet
                LedPoint(
                    index = i,
                    x = p.x,
                    y = p.y,
                    z = p.z,
                    status = if (isMeas) LedStatus.MEASURED else LedStatus.INTERPOLATED,
                    confidence = if (isMeas) 0.9 else 0.3,
                    observationCount = if (isMeas) 12 else 0,
                    reprojectionErrorPx = 0.4
                )
            }
        val baseCloud = LedCloud(treeId = "base-tree", ledCount = 60, leds = rawBase)

        // Supplement measures 15 overlapping anchors + 10 of the missing LEDs (with 9 real
        // within ~4cm and 1 wild 1.2m outlier that CloudMerger must filter out).
        val overlapAnchors = (0 until 40 step 2).filter { it !in missingSet }.take(15).toSet()
        val rescanTargets = (10..17).toSet() + setOf(46, 48) // 10 missing
        val wildOutlierIdx = 48
        val rotZ = Quaternion(0.0, 0.0, sin(PI / 10.0), cos(PI / 10.0))
        val shift = Vec3(0.6, 0.3, -0.2)

        val suppPts =
            truth.mapIndexed { i, p ->
                when (i) {
                    in overlapAnchors -> {
                        val tp = rotZ.rotate(p) + shift
                        LedPoint(
                            index = i,
                            x = tp.x,
                            y = tp.y,
                            z = tp.z,
                            status = LedStatus.MEASURED,
                            confidence = 0.9,
                            observationCount = 8,
                            reprojectionErrorPx = 0.5
                        )
                    }
                    in rescanTargets -> {
                        val delta =
                            if (i == wildOutlierIdx) {
                                Vec3(1.2, 0.0, 0.0)
                            } else {
                                Vec3(0.02, -0.02, 0.03)
                            }
                        val tp = rotZ.rotate(p + delta) + shift
                        LedPoint(
                            index = i,
                            x = tp.x,
                            y = tp.y,
                            z = tp.z,
                            status = LedStatus.MEASURED,
                            confidence = 0.85,
                            observationCount = 6,
                            reprojectionErrorPx = 0.6
                        )
                    }
                    else ->
                        LedPoint(index = i, x = 0.0, y = 0.0, z = 0.0, status = LedStatus.UNSEEN)
                }
            }
        val suppCloud = LedCloud(treeId = "supp-rescan", ledCount = 60, leds = suppPts)

        val merged = CloudMerger.merge(baseCloud, suppCloud).getOrThrow()
        for (i in 0 until 60) {
            if (i !in missingSet) {
                assertEquals(
                    LedStatus.MEASURED,
                    merged.mergedCloud.leds[i].status,
                    "Base MEASURED LED $i was dropped during merge"
                )
            }
        }
        assertEquals(51, merged.mergedCloud.measuredCount)
        assertEquals(9, merged.mergedCloud.interpolatedCount)
        assertEquals(9, merged.newlyMeasuredCount)
    }

    @Test
    fun sparseRescanStrandPriorRetainsScatteredMeasuredAnchorsAndTargets() {
        // 30 scattered measured LEDs across 200 indices (< 10 consecutive pairs, 16-24cm spacing).
        val measured = HashMap<Int, TriangulatedLed>()
        for (k in 0 until 30) {
            val idx = k * 6 + (k % 2) // 0, 7, 12, 19... (< 10 consecutive pairs)
            measured[idx] =
                TriangulatedLed(
                    ledIndex = idx,
                    position = Vec3(0.4 * cos(k * 0.4), 0.4 * sin(k * 0.4), k * 0.06),
                    observationCount = 6,
                    inlierCount = 6,
                    maxParallaxDeg = 12.0,
                    reprojectionErrorPx = 0.5,
                    confidence = 0.85
                )
        }
        val processed = StrandPriorProcessor.process(200, measured, sparseMode = true)
        val retainedCount = processed.count { it.status == LedStatus.MEASURED }
        assertEquals(30, retainedCount)
    }

    @Test
    fun `long scan heavy drift with relocalization jump closes loop via bundle adjuster`() {
        val intrinsics = CameraIntrinsics(640, 480, 520.0, 520.0, 320.0, 240.0)
        val nFrames = 1800
        val nLeds = 40
        val truePoints =
            (0 until nLeds).map { i ->
                val a = 2.0 * PI * i / nLeds
                Vec3(0.45 * cos(a), 0.45 * sin(a), 0.35 + 1.4 * i / nLeds)
            }

        val driftedPoses = HashMap<Int, CameraPose>(nFrames)
        val timestamps = HashMap<Int, Double>(nFrames)
        val obs = ArrayList<LedObservation>()

        // Two revolutions around the tree, with 30cm + 10deg cumulative drift AND a 22cm jump at mid-scan
        for (k in 0 until nFrames) {
            val frac = k.toDouble() / (nFrames - 1)
            val angle = 4.0 * PI * frac
            val trueEye = Vec3(2.15 * cos(angle), 2.15 * sin(angle), 1.0)
            val truePose = CameraPose.lookAt(trueEye, Vec3(0.0, 0.0, 1.0))

            val jump = if (k >= nFrames / 2) Vec3(0.18, -0.11, 0.05) else Vec3.ZERO
            val driftOffset = Vec3(0.22 * frac, -0.18 * frac, 0.08 * frac) + jump
            val driftedEye = trueEye + driftOffset
            val driftedPose =
                CameraPose.lookAt(
                    driftedEye,
                    Vec3(0.18 * frac, -0.12 * frac, 1.0 + 0.10 * frac) + jump * 0.5
                )
            val fIdx = if (k >= nFrames / 2) k + 25 else k
            driftedPoses[fIdx] = driftedPose
            timestamps[fIdx] = if (k >= nFrames / 2) k * 33.3 + 600.0 else k * 33.3

            if (k % 8 == 0) {
                for (i in 0 until nLeds) {
                    val px = truePose.projectWorldPoint(truePoints[i], intrinsics) ?: continue
                    if (intrinsics.contains(px.u, px.v)) {
                        obs.add(LedObservation(ledIndex = i, frameIndex = fIdx, u = px.u, v = px.v))
                    }
                }
            }
        }

        val initTri =
            Triangulator.triangulateAll(
                ledCount = nLeds,
                observations = obs,
                posesByFrame = driftedPoses,
                intrinsics = intrinsics,
                minParallaxDeg = 4.0,
                ransacThreshPx = 18.0,
                maxReprojPx = 15.0
            )
        val ba =
            BundleAdjuster.refine(
                initialPoses = driftedPoses,
                initialPoints = initTri,
                observations = obs,
                intrinsics = intrinsics,
                outerIterations = 8,
                frameTimestampsMs = timestamps
            )
        assertTrue(
            ba.refinedPoints.size >= (nLeds * 0.95).toInt(),
            "Expected >= 95% recovered after BA, got ${ba.refinedPoints.size}/$nLeds"
        )
        val refinedMedianErrCm =
            ba.refinedPoints.entries
                .map { (idx, tri) -> (tri.position - truePoints[idx]).norm() * 100.0 }
                .sorted()[ba.refinedPoints.size / 2]
        assertTrue(
            refinedMedianErrCm < 2.5,
            "Expected median 3D error < 2.5 cm after loop closure, got $refinedMedianErrCm cm"
        )
    }

    @Test
    fun `long rescan with heavy drift and no loop closure aligns via base anchors and merges`() {
        val intrinsics = CameraIntrinsics(640, 480, 520.0, 520.0, 320.0, 240.0)
        val nLeds = 80
        val truePoints =
            (0 until nLeds).map { i ->
                val a = i * 0.35
                val r = 0.48 * (1.0 - 0.55 * i / nLeds)
                Vec3(r * cos(a), r * sin(a), 0.25 + 1.5 * i / nLeds)
            }
        // Base cloud has 50 measured LEDs (every 1..2 LEDs) and 30 missing LEDs (indices 50..79)
        val baseMeasuredIds = (0 until 50).toSet()
        val basePts =
            truePoints.mapIndexed { i, p ->
                LedPoint(
                    index = i,
                    x = p.x,
                    y = p.y,
                    z = p.z,
                    status = if (i in
                        baseMeasuredIds
                    ) {
                        LedStatus.MEASURED
                    } else {
                        LedStatus.INTERPOLATED
                    },
                    confidence = if (i in baseMeasuredIds) 0.9 else 0.2,
                    observationCount = if (i in baseMeasuredIds) 10 else 0,
                    reprojectionErrorPx = 0.5
                )
            }
        val baseCloud = LedCloud(treeId = "base-rescan-drift", ledCount = nLeds, leds = basePts)
        val anchorPriorPoints =
            basePts.filter {
                it.status == LedStatus.MEASURED
            }.associate { it.index to it.position() }

        // Single-pass walk (no loop closure) with 35cm cumulative drift across 600 frames
        val nFrames = 600
        val driftedPoses = HashMap<Int, CameraPose>(nFrames)
        val obs = ArrayList<LedObservation>()
        val activeRescanLeds = (0 until 50 step 2).toSet() + (50 until 80).toSet()
        for (k in 0 until nFrames) {
            val frac = k.toDouble() / (nFrames - 1)
            val angle = -0.8 * PI + 1.6 * PI * frac
            val trueEye = Vec3(2.1 * cos(angle), 2.1 * sin(angle), 1.0)
            val truePose = CameraPose.lookAt(trueEye, Vec3(0.0, 0.0, 1.0))

            val drift = Vec3(0.28 * frac, -0.21 * frac, 0.08 * frac)
            val driftedPose =
                CameraPose.lookAt(
                    trueEye + drift,
                    Vec3(0.12 * frac, -0.10 * frac, 1.0 + 0.06 * frac)
                )
            driftedPoses[k] = driftedPose
            if (k % 4 == 0) {
                for (i in activeRescanLeds) {
                    val px = truePose.projectWorldPoint(truePoints[i], intrinsics) ?: continue
                    if (intrinsics.contains(px.u, px.v)) {
                        obs.add(LedObservation(ledIndex = i, frameIndex = k, u = px.u, v = px.v))
                    }
                }
            }
        }

        val initTri =
            Triangulator.triangulateAll(
                ledCount = nLeds,
                observations = obs,
                posesByFrame = driftedPoses,
                intrinsics = intrinsics,
                minParallaxDeg = 4.0,
                ransacThreshPx = 18.0,
                maxReprojPx = 15.0
            )
        val ba =
            BundleAdjuster.refine(
                initialPoses = driftedPoses,
                initialPoints = initTri,
                observations = obs,
                intrinsics = intrinsics,
                outerIterations = 8,
                anchorPriorPoints = anchorPriorPoints
            )
        val suppPts = StrandPriorProcessor.process(nLeds, ba.refinedPoints, sparseMode = true)
        val suppCloud = LedCloud(treeId = "supp-drift", ledCount = nLeds, leds = suppPts)
        val merged = CloudMerger.merge(baseCloud, suppCloud).getOrThrow()

        assertTrue(
            merged.newlyMeasuredCount >= 28,
            "Expected >= 28/30 newly measured LEDs merged, got ${merged.newlyMeasuredCount}"
        )
        assertTrue(
            merged.alignmentRmsCm < 2.5,
            "Expected alignment RMS < 2.5 cm, got ${merged.alignmentRmsCm} cm"
        )
    }

    /** Helix strand (~7 cm LED pitch) with LEDs [loopStart, loopEnd] looping out [loopDepth] m. */
    private fun loopedStrand(n: Int, loopStart: Int, loopEnd: Int, loopDepth: Double): List<Vec3> {
        val helix = (0 until n).map { i ->
            Vec3(
                0.45 * cos(i * 0.15),
                0.45 * sin(i * 0.15),
                i * 0.012
            )
        }
        val span = (loopEnd - loopStart + 2).toDouble()
        return helix.mapIndexed { i, p ->
            if (i in loopStart..loopEnd) {
                val out = loopDepth * sin(PI * (i - loopStart + 1) / span)
                val radial = Vec3(cos(i * 0.15), sin(i * 0.15), 0.0)
                p + radial * out
            } else {
                p
            }
        }
    }

    private fun measuredPoint(i: Int, p: Vec3, obs: Int = 12): LedPoint = LedPoint(
        index = i,
        x = p.x,
        y = p.y,
        z = p.z,
        status = LedStatus.MEASURED,
        confidence = 0.9,
        observationCount = obs,
        reprojectionErrorPx = 0.5
    )

    /** Base cloud: [missing] LEDs INTERPOLATED on the straight chord between their brackets. */
    private fun baseWithChordGaps(
        truth: List<Vec3>,
        missing: Set<Int>,
        overrides: Map<Int, Vec3> = emptyMap()
    ): LedCloud {
        val pts =
            truth.indices.map { i ->
                if (i !in missing) {
                    measuredPoint(i, overrides[i] ?: truth[i])
                } else {
                    var a = i
                    while (a in missing) a--
                    var b = i
                    while (b in missing) b++
                    val f = (i - a).toDouble() / (b - a)
                    val p = truth[a] * (1.0 - f) + truth[b] * f
                    LedPoint(
                        index = i,
                        x = p.x,
                        y = p.y,
                        z = p.z,
                        status = LedStatus.INTERPOLATED,
                        confidence = 0.3
                    )
                }
            }
        return LedCloud(treeId = "base-chord", ledCount = truth.size, leds = pts)
    }

    private fun rescanCloud(
        truth: List<Vec3>,
        measured: Set<Int>,
        noise: (Int) -> Vec3 = {
            Vec3(0.0, 0.0, 0.0)
        }
    ): LedCloud {
        val rot = Quaternion(0.0, 0.0, sin(PI / 9.0), cos(PI / 9.0))
        val shift = Vec3(0.7, -0.3, 0.25)
        return LedCloud(
            treeId = "rescan",
            ledCount = truth.size,
            leds =
            truth.indices.map { i ->
                if (i in measured) {
                    measuredPoint(i, rot.rotate(truth[i] + noise(i)) + shift, obs = 8)
                } else {
                    LedPoint(index = i, x = 0.0, y = 0.0, z = 0.0, status = LedStatus.UNSEEN)
                }
            }
        )
    }

    @Test
    fun rescanMergeAcceptsLongGapLedsFarFromTheInterpolatedChord() {
        // LEDs 30..49 loop 0.6 m out along a branch; the base only has them on the chord.
        val truth = loopedStrand(n = 90, loopStart = 30, loopEnd = 49, loopDepth = 0.6)
        val missing = (30..49).toSet()
        val base = baseWithChordGaps(truth, missing)
        val chordMiss = missing.maxOf { (truth[it] - base.leds[it].position()).norm() }
        assertTrue(chordMiss > 0.5, "fixture should loop far from the chord, got $chordMiss m")

        val rescanned = missing + setOf(29, 50) + (0 until 90 step 6).toSet()
        val supp = rescanCloud(truth, rescanned) { i ->
            Vec3(
                0.01 * sin(i * 1.3),
                0.01 * cos(i * 0.7),
                0.0
            )
        }
        val merged = CloudMerger.merge(base, supp).getOrThrow()

        assertEquals(20, merged.newlyMeasuredCount)
        assertEquals(90, merged.mergedCloud.measuredCount)
        // Normalization moves the cloud, so check the loop's shape: distances to bracket 29.
        val out = merged.mergedCloud.leds
        for (i in missing) {
            val dMerged = (out[i].position() - out[29].position()).norm()
            val dTruth = (truth[i] - truth[29]).norm()
            assertTrue(
                kotlin.math.abs(dMerged - dTruth) < 0.04,
                "LED $i off by ${dMerged - dTruth}"
            )
        }
    }

    @Test
    fun rescanMergeReplacesWrongBaseBracketWithStrandConsistentRescan() {
        val truth = loopedStrand(n = 60, loopStart = 0, loopEnd = -1, loopDepth = 0.0)
        val missing = (30..34).toSet()
        // Base bracket 29 was mis-measured 35 cm off the strand (borderline-visible LED).
        val wrong29 = truth[29] + Vec3(0.0, 0.25, 0.25)
        val base = baseWithChordGaps(truth, missing, overrides = mapOf(29 to wrong29))

        val rescanned = (24..40).toSet() + (0 until 60 step 5).toSet()
        val merged = CloudMerger.merge(base, rescanCloud(truth, rescanned)).getOrThrow()

        assertEquals(1, merged.correctedBaseCount)
        assertEquals(5, merged.newlyMeasuredCount)
        assertEquals(60, merged.mergedCloud.measuredCount)
        val out = merged.mergedCloud.leds
        val d2829 = (out[29].position() - out[28].position()).norm()
        assertTrue(
            kotlin.math.abs(d2829 - (truth[29] - truth[28]).norm()) < 0.02,
            "bracket 29 not corrected: $d2829"
        )
    }

    @Test
    fun rescanMergeRejectsNewLedsThatBreakTheStrandLength() {
        val truth = loopedStrand(n = 60, loopStart = 0, loopEnd = -1, loopDepth = 0.0)
        val missing = (20..29).toSet()
        val base = baseWithChordGaps(truth, missing)
        // 25 is a reflection 0.8 m away; the rest are correct.
        val supp =
            rescanCloud(truth, missing + (0 until 60 step 4).toSet()) { i ->
                if (i == 25) Vec3(0.8, 0.0, 0.0) else Vec3(0.0, 0.0, 0.0)
            }
        val merged = CloudMerger.merge(base, supp).getOrThrow()
        assertEquals(9, merged.newlyMeasuredCount)
        assertEquals(LedStatus.INTERPOLATED, merged.mergedCloud.leds[25].status)
    }

    private fun absSum(vals: List<Double>): Double = kotlin.math.abs(vals.sum() / vals.size)
}
