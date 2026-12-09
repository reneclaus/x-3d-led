package com.x3dled.core.scan

/**
 * Tunable parameters of the [ShortWindowTracker] seed/hypothesis decoder.
 *
 * [LEGACY] reproduces the decoder exactly as it behaved before the spatial-grid optimization and
 * is pinned by `ShortWindowTrackerParityTest` against a frozen reference copy. [DEFAULT] is what
 * production uses; retune it freely, but never change [LEGACY].
 */
data class DecoderTuning(
    /** Depth samples along the seed ray when epipolar pairing fails (`fastLiveMode`). */
    val fallbackDepthCountLive: Int = 7,
    /** Depth samples along the seed ray when epipolar pairing fails (full reconstruction). */
    val fallbackDepthCountFull: Int = 17,
    /** Stop collecting epipolar hypotheses once this many exist (checked per partner frame). */
    val maxEpipolarHypotheses: Int = 8,
    /** Max seed/partner reprojection error for an epipolar midpoint hypothesis. */
    val epipolarReprojPx: Double = 6.0,
    /** Blob association radius when evaluating epipolar hypotheses. */
    val epipolarMatchRadiusPx: Double = 6.0,
    /** Blob association radius when evaluating fallback depth-sweep hypotheses. */
    val fallbackMatchRadiusPx: Double = 5.5,
    /** Min distinct matched ON slots for a fallback depth-sweep decode. */
    val fallbackMinMatchedSlots: Int = 5,
    /** Min matched/expected ON-slot ratio for a fallback depth-sweep decode. */
    val fallbackMinSlotRatio: Double = 0.78,
    /** Full mode: accept Hamming-distance-1 (single-bit corrected) epipolar decodes at all. */
    val allowHammingOneFull: Boolean = true,
    /** Full mode: extra gates on Hamming-1 decodes (LEGACY values are implied by base checks). */
    val hammingOneMinMatchedSlots: Int = 4,
    val hammingOneMinSlotRatio: Double = 0.62,
    val hammingOneMaxUnexpectedOff: Int = 1,
    /** Observation weight multiplier for Hamming-1 decodes (Hamming-0 decodes use 1.0). */
    val hammingOneWeight: Double = 0.72,
    /** Full mode: max erased (ambiguous) code slots in an epipolar decode (decoder caps at 2). */
    val maxErasuresFull: Int = 2,
    /**
     * Full mode only. Resolve claims per cycle after all seeds are decoded instead of first-come
     * merging: keep only the best-ranked candidate track per LED (LEGACY merges every candidate's
     * frames for an LED, so a wrong early track can shadow or mix with the right one).
     */
    val bestTrackPerLed: Boolean = false,
    /**
     * With [bestTrackPerLed]: a blob may back only one LED per frame. Lower-ranked candidates lose
     * their observations on blobs already taken by a better-ranked LED.
     */
    val exclusiveBlobs: Boolean = false,
    /** With [exclusiveBlobs]: drop a candidate whose surviving observation fraction is below this. */
    val exclusiveMinKeepRatio: Double = 0.0,
    /**
     * Reject a decoded track whose observations do not meet in one 3D point: RMS reprojection
     * error (px, unrefined poses) against their least-squares ray intersection. Full decoding
     * only: live decoding sees one frame per slot, and the live tracker's cross-cycle confirmation
     * already rejects wrong tracks there. Infinite (LEGACY) disables the check.
     */
    val maxTrackSelfResidualPx: Double = Double.POSITIVE_INFINITY,
    /**
     * Full mode with [bestTrackPerLed]: decode [selfResidualPilotCycles] evenly spaced cycles
     * without the gate first, then cap [maxTrackSelfResidualPx] at
     * `max(selfResidualGateFloorPx, relativeSelfResidualGate * q)`, where `q` is the
     * [selfResidualPilotQuantile] quantile of the pilot candidates' self-residuals.
     * 0 (LEGACY) disables the pilot.
     */
    val relativeSelfResidualGate: Double = 0.0,
    val selfResidualGateFloorPx: Double = 2.0,
    val selfResidualPilotCycles: Int = 4,
    val selfResidualPilotQuantile: Double = 0.5
) {
    companion object {
        val LEGACY: DecoderTuning = DecoderTuning()
        /**
         * Production settings: per-cycle best-track-per-LED with exclusive blobs (sim retune,
         * DECISIONS.md 6.17) and the pilot-scaled track self-residual gate (real Tree7/Tree8
         * scans, DECISIONS.md 6.20). Other knobs stay at LEGACY values (no robust gain).
         */
        val DEFAULT: DecoderTuning =
            LEGACY.copy(
                bestTrackPerLed = true,
                exclusiveBlobs = true,
                exclusiveMinKeepRatio = 0.6,
                relativeSelfResidualGate = 1.5,
                selfResidualPilotQuantile = 0.1,
                selfResidualGateFloorPx = 2.5
            )
    }
}
