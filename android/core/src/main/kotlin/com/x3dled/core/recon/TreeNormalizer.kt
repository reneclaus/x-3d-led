package com.x3dled.core.recon

import com.x3dled.core.model.LedCloud
import com.x3dled.core.model.LedPoint
import com.x3dled.core.model.LedStatus
import com.x3dled.core.model.RoomPlane
import com.x3dled.core.model.Vec3
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.max

/**
 * Normalizes a reconstructed tree point cloud (and optional detected [RoomPlane]s) into
 * `NORMALIZED_TREE_METERS`:
 * - Shifts Z so the 2nd percentile height sits at `z = 0.0` (with floor clamp).
 * - Centers `(x, y)` on the median of the upper 70% of LEDs (trunk axis).
 * - Populates cylindrical coordinates `(r, theta, zNorm)`.
 */
object TreeNormalizer {
    fun normalize(
        treeId: String,
        points: List<LedPoint>,
        roomPlanes: List<RoomPlane> = emptyList()
    ): LedCloud {
        val active = points.filter { it.status != LedStatus.UNSEEN }
        if (active.isEmpty()) {
            return LedCloud(
                treeId = treeId,
                ledCount = points.size,
                leds = points,
                roomPlanes = roomPlanes
            )
        }

        val sortedZ = active.map { it.z }.sorted()
        val zLow = sortedZ[(sortedZ.size * 0.02).toInt().coerceIn(0, sortedZ.lastIndex)]
        val zHigh = sortedZ[(sortedZ.size * 0.99).toInt().coerceIn(0, sortedZ.lastIndex)]
        val zSpan = max(zHigh - zLow, 1e-4)

        val zCutoff = zLow + 0.30 * zSpan
        val upper = active.filter { it.z >= zCutoff }.ifEmpty { active }
        val cx = median(upper.map { it.x })
        val cy = median(upper.map { it.y })

        val normalized =
            points.map { p ->
                if (p.status == LedStatus.UNSEEN) {
                    p
                } else {
                    val nx = p.x - cx
                    val ny = p.y - cy
                    val nz = p.z - zLow
                    val r = hypot(nx, ny)
                    val theta = atan2(ny, nx)
                    val zNorm = (nz / zSpan).coerceIn(0.0, 1.0)
                    p.copy(
                        x = nx,
                        y = ny,
                        z = nz,
                        r = r,
                        theta = theta,
                        zNorm = zNorm
                    )
                }
            }

        val normalizedPlanes =
            roomPlanes.mapNotNull { plane ->
                val shifted = plane.polygon.map { v -> Vec3(v.x - cx, v.y - cy, v.z - zLow) }
                if (shifted.size < 3) return@mapNotNull null
                val pCx = shifted.map { it.x }.average()
                val pCy = shifted.map { it.y }.average()
                val pCz = shifted.map { it.z }.average()
                val distFromTree = hypot(pCx, pCy)
                if (distFromTree > 4.0 || pCz < -1.2 || pCz > 4.0) {
                    null
                } else {
                    plane.copy(polygon = shifted)
                }
            }

        return LedCloud(
            schemaVersion = 1,
            treeId = treeId,
            ledCount = points.size,
            coordinateFrame = "NORMALIZED_TREE_METERS",
            leds = normalized,
            roomPlanes = normalizedPlanes
        )
    }

    private fun median(values: List<Double>): Double {
        if (values.isEmpty()) return 0.0
        val sorted = values.sorted()
        val mid = sorted.size / 2
        return if (sorted.size % 2 == 1) sorted[mid] else 0.5 * (sorted[mid - 1] + sorted[mid])
    }
}
