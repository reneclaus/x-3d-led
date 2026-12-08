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
    val fallbackMatchRadiusPx: Double = 5.5
) {
    companion object {
        val LEGACY: DecoderTuning = DecoderTuning()
        val DEFAULT: DecoderTuning = LEGACY
    }
}
