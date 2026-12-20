package com.reneclaus.x3dled.core.model

import kotlin.math.sqrt

/** What a (re)scan did to one LED, compared with the tree's map before it. */
enum class LedChange {
    /** Measured before and now, at (nearly) the same place; or, for a first scan, simply found. */
    KEPT,

    /** Not measured before, measured now. */
    NEW,

    /** Measured before and now, but at a different place. */
    MOVED,

    /** Not measured now (an estimate from its neighbors, or not seen at all). */
    MISSING
}

/** Per-LED [LedChange]s of a scan's result, and their counts. */
class ScanComparison(val changes: List<LedChange>, val hadPrevious: Boolean) {
    fun count(change: LedChange): Int = changes.count { it == change }

    val missing: Int get() = count(LedChange.MISSING)

    companion object {
        /** Distance (meters) above which a re-measured LED counts as moved. */
        const val MOVED_THRESHOLD_M = 0.05

        /**
         * Compares [now] with the tree's map [before] (null for a first scan). The two are
         * matched by LED index.
         */
        fun compare(before: LedCloud?, now: LedCloud, movedThresholdM: Double = MOVED_THRESHOLD_M): ScanComparison {
            val prev = before?.leds?.associateBy { it.index }.orEmpty()
            val changes =
                now.leds.sortedBy { it.index }.map { p ->
                    if (p.status != LedStatus.MEASURED) {
                        LedChange.MISSING
                    } else if (before == null) {
                        LedChange.KEPT
                    } else {
                        val old = prev[p.index]
                        when {
                            old == null || old.status != LedStatus.MEASURED -> LedChange.NEW
                            distance(old, p) > movedThresholdM -> LedChange.MOVED
                            else -> LedChange.KEPT
                        }
                    }
                }
            return ScanComparison(changes, before != null)
        }

        private fun distance(a: LedPoint, b: LedPoint): Double {
            val dx = a.x - b.x
            val dy = a.y - b.y
            val dz = a.z - b.z
            return sqrt(dx * dx + dy * dy + dz * dz)
        }
    }
}
