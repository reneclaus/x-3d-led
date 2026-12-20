package com.reneclaus.x3dled.core.colorscan

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Runs [ColorScanSfm] on decoded keyframes (one or several sessions) and summarizes the result.
 * Points are in the SfM frame: first keyframe's camera at the origin, arbitrary scale.
 */
object ColorScanSolve {
    class Result(
        val ok: Boolean,
        val keyframes: Int,
        val registered: Int,
        val points: Map<Int, DoubleArray>,
        /** Registered keyframe poses (world -> camera). */
        val poses: Map<Long, ColorScanSfm.Pose>,
        /** Per LED: (observing keyframes, median reprojection error px). */
        val ledStats: Map<Int, Pair<Int, Double>>,
        val residualP50Px: Double,
        val residualP90Px: Double,
        val seconds: Double,
        /** LEDs placed or moved with the help of their strand neighbors. */
        val strandAssisted: Set<Int> = emptySet(),
        /** LEDs dropped for being out of wire reach of all their placed strand neighbors. */
        val strandOutliers: Set<Int> = emptySet()
    ) {
        fun summary(): String =
            if (!ok) {
                "3D solve failed ($keyframes keyframes; need a wider walk with more identified LEDs)"
            } else {
                "3D: ${points.size} LEDs (${strandAssisted.size} strand-assisted) from $registered/$keyframes keyframes, " +
                    "residual %.2f px (p90 %.2f), %.0f s".format(residualP50Px, residualP90Px, seconds)
            }

        fun toJson(extra: JsonObject = JsonObject(emptyMap())): JsonObject =
            buildJsonObject {
                put("schema", "x3dled-colorscan-v1")
                put("frame", "sfm (first keyframe camera, arbitrary scale)")
                put("ok", ok)
                put("keyframes", keyframes)
                put("registered", registered)
                // NaN (no residuals) is not valid JSON
                put("residualP50Px", residualP50Px.takeIf { it.isFinite() })
                put("residualP90Px", residualP90Px.takeIf { it.isFinite() })
                put("solveSeconds", seconds)
                put("strandAssisted", buildJsonArray { strandAssisted.sorted().forEach { add(kotlinx.serialization.json.JsonPrimitive(it)) } })
                extra.forEach { (k, v) -> put(k, v) }
                put(
                    "points",
                    buildJsonObject {
                        for ((led, p) in points.entries.sortedBy { it.key }) {
                            put(led.toString(), buildJsonArray { p.forEach { add(kotlinx.serialization.json.JsonPrimitive(it)) } })
                        }
                    }
                )
            }
    }

    /** An earlier solution (e.g. the [LiveMapper]'s) to start from instead of initializing. */
    class Seed(val poses: Map<Long, ColorScanSfm.Pose>, val points: Map<Int, DoubleArray>)

    /** [keyframes] as [ColorScanSession.keyframes] returns them (ids unique across sessions). */
    fun solve(
        keyframes: List<Triple<Long, IntArray, DoubleArray>>,
        fxPixels: Double,
        config: ColorScanSfm.Config = ColorScanSfm.Config(),
        seed: Seed? = null
    ): Result {
        val t0 = System.nanoTime()
        val sfm = ColorScanSfm(fxPixels, config)
        for ((id, leds, xn) in keyframes) sfm.addKeyframe(id, leds, xn)
        if (seed != null && seed.poses.size >= 2) sfm.seed(seed.poses, seed.points)
        val ok = sfm.solve()
        val res = sfm.residualsPx().sorted()
        fun q(f: Double) = if (res.isEmpty()) Double.NaN else res[((res.size - 1) * f).toInt()]
        return Result(
            ok = ok,
            keyframes = sfm.keyframeCount,
            registered = sfm.poses.size,
            points = HashMap(sfm.points),
            poses = HashMap(sfm.poses),
            ledStats = sfm.ledStats(),
            residualP50Px = q(0.5),
            residualP90Px = q(0.9),
            seconds = (System.nanoTime() - t0) / 1e9,
            strandAssisted = HashSet(sfm.strandAssisted),
            strandOutliers = HashSet(sfm.strandOutliers)
        )
    }
}
