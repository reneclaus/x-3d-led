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
    val exclusiveMinKeepRatio: Double = 0.0
) {
    companion object {
        val LEGACY: DecoderTuning = DecoderTuning()
        /**
         * Sim-retuned production settings (DECISIONS.md 6.17): per-cycle best-track-per-LED with
         * exclusive blobs. The other knobs were swept and left at LEGACY values (no robust gain).
         */
        val DEFAULT: DecoderTuning =
            LEGACY.copy(bestTrackPerLed = true, exclusiveBlobs = true, exclusiveMinKeepRatio = 0.6)
    }
}
