package com.x3dled.core.scan

import com.x3dled.core.model.GrayscaleFrame
import com.x3dled.core.model.ScanFrameMeta
import com.x3dled.core.model.ScanPhase
import com.x3dled.core.model.WledEvent
import kotlin.math.sqrt

data class SyncCalibrationResult(
    val estimatedDelayMs: Double,
    val confidence: Double,
    val peakCorrelation: Double
)

/**
 * Estimates constant WLED-to-camera latency `deltaT` by cross-correlating per-frame luminance
 * against the known calibration PRBS preamble over `[0, 400]` ms.
 *
 * When [frameLoader] is supplied, uses a high-pass point-source energy score (`c - ringAvg - 25`)
 * that ignores bright room walls, ceiling/floor tilt, and auto-exposure drift.
 */
object SyncLatencyCalibrator {
    fun calibrate(
        events: List<WledEvent>,
        frames: List<ScanFrameMeta>,
        preamble: IntArray = SparseEccCodec.CALIBRATION_PREAMBLE,
        slotDurationMs: Int = SparseEccCodec.CALIBRATION_SLOT_DURATION_MS,
        minDelayMs: Double = 0.0,
        maxDelayMs: Double = 400.0,
        stepMs: Double = 2.0,
        frameLoader: ((ScanFrameMeta) -> GrayscaleFrame?)? = null
    ): SyncCalibrationResult {
        val calibEvents = events.filter {
            it.phase == ScanPhase.CALIBRATION
        }.sortedBy { it.sentTimestampMs }
        if (calibEvents.isEmpty() || frames.size < 6) {
            return SyncCalibrationResult(
                estimatedDelayMs = 0.0,
                confidence = 0.0,
                peakCorrelation = 0.0
            )
        }

        val tStart = calibEvents.first().sentTimestampMs
        val tEnd = calibEvents.last().sentTimestampMs + slotDurationMs + maxDelayMs + 50.0
        val calibFrames = frames.filter { it.timestampMs in (tStart - 50.0)..tEnd }
        if (calibFrames.size < 6) {
            return SyncCalibrationResult(
                estimatedDelayMs = 0.0,
                confidence = 0.0,
                peakCorrelation = 0.0
            )
        }

        val lumas =
            run {
                if (frameLoader != null) {
                    val loaded = calibFrames.map { frameLoader(it) }
                    if (loaded.count { it != null } >= 6) {
                        val hp =
                            DoubleArray(calibFrames.size) { i ->
                                loaded[i]?.let(::computePointEnergy) ?: 0.0
                            }
                        val hpMean = hp.average()
                        var hpVar = 0.0
                        for (v in hp) {
                            val d = v - hpMean
                            hpVar += d * d
                        }
                        if (hpVar > 1e-4) {
                            hp
                        } else {
                            DoubleArray(calibFrames.size) { calibFrames[it].meanLuma }
                        }
                    } else {
                        DoubleArray(calibFrames.size) { calibFrames[it].meanLuma }
                    }
                } else {
                    DoubleArray(calibFrames.size) { calibFrames[it].meanLuma }
                }
            }
        val meanL = lumas.average()
        val centeredL = DoubleArray(lumas.size) { lumas[it] - meanL }
        var normLSq = 0.0
        for (v in centeredL) normLSq += v * v
        val normL = sqrt(normLSq)
        if (normL < 1e-6) {
            return SyncCalibrationResult(
                estimatedDelayMs = 0.0,
                confidence = 0.0,
                peakCorrelation = 0.0
            )
        }

        val numSteps = ((maxDelayMs - minDelayMs) / stepMs).toInt() + 1
        val delays = DoubleArray(numSteps)
        val corrs = DoubleArray(numSteps)
        val expected = DoubleArray(calibFrames.size)

        var bestIdx = 0
        var bestCorr = Double.NEGATIVE_INFINITY
        var secondPeak = Double.NEGATIVE_INFINITY

        for (step in 0 until numSteps) {
            val d = minDelayMs + step * stepMs
            delays[step] = d
            var sumE = 0.0
            for (fIdx in calibFrames.indices) {
                val tQuery = calibFrames[fIdx].timestampMs - d
                val evVal = sampleCalibrationSignal(tQuery, calibEvents, preamble, slotDurationMs)
                expected[fIdx] = evVal
                sumE += evVal
            }
            val meanE = sumE / calibFrames.size
            var dot = 0.0
            var normESq = 0.0
            for (fIdx in calibFrames.indices) {
                val ec = expected[fIdx] - meanE
                dot += centeredL[fIdx] * ec
                normESq += ec * ec
            }
            val denom = normL * sqrt(normESq)
            val corr = if (denom > 1e-9) dot / denom else 0.0
            corrs[step] = corr
            if (corr > bestCorr) {
                bestCorr = corr
                bestIdx = step
            }
        }

        // Parabolic peak refinement
        var refinedDelay = delays[bestIdx]
        if (bestIdx in 1 until (numSteps - 1)) {
            val y1 = corrs[bestIdx - 1]
            val y2 = corrs[bestIdx]
            val y3 = corrs[bestIdx + 1]
            val denom = y1 - 2.0 * y2 + y3
            if (denom < -1e-9) {
                val deltaSteps = 0.5 * (y1 - y3) / denom
                refinedDelay += deltaSteps.coerceIn(-0.6, 0.6) * stepMs
            }
        }

        // Measure separation from out-of-window secondary peaks (> 35 ms away)
        for (step in 0 until numSteps) {
            if (kotlin.math.abs(delays[step] - refinedDelay) > 35.0 && corrs[step] > secondPeak) {
                secondPeak = corrs[step]
            }
        }
        val margin = (bestCorr - secondPeak).coerceAtLeast(0.0)
        val confidence = (
            bestCorr.coerceIn(
                0.0,
                1.0
            ) * 0.6 + (margin * 2.0).coerceIn(0.0, 0.4)
            ).coerceIn(0.0, 1.0)

        return SyncCalibrationResult(
            estimatedDelayMs = refinedDelay.coerceIn(minDelayMs, maxDelayMs),
            confidence = confidence,
            peakCorrelation = bestCorr
        )
    }

    private fun sampleCalibrationSignal(
        tQueryMs: Double,
        calibEvents: List<WledEvent>,
        preamble: IntArray,
        slotDurationMs: Int
    ): Double {
        if (tQueryMs < calibEvents.first().sentTimestampMs) return 0.0
        val lastEnd = calibEvents.last().sentTimestampMs + slotDurationMs
        if (tQueryMs >= lastEnd) return 0.0

        // Binary search last event with sentTimestampMs <= tQueryMs
        var lo = 0
        var hi = calibEvents.lastIndex
        var ans = 0
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            if (calibEvents[mid].sentTimestampMs <= tQueryMs) {
                ans = mid
                lo = mid + 1
            } else {
                hi = mid - 1
            }
        }
        val slot = calibEvents[ans].slotIndex
        return if (slot in preamble.indices) preamble[slot].toDouble() else 0.0
    }

    /**
     * High-pass localized point-source energy (`c - neighborAvg - 25`) sampled on a 2x2 grid,
     * rejecting smooth wall/ceiling luminance swings caused by handheld shake or auto-exposure.
     */
    fun computePointEnergy(frame: GrayscaleFrame): Double {
        val w = frame.width
        val h = frame.height
        if (w < 10 || h < 10) return 0.0
        val luma = frame.luma
        var sum = 0.0
        var count = 0
        var y = 4
        while (y < h - 4) {
            val row = y * w
            val rowM4 = (y - 4) * w
            val rowP4 = (y + 4) * w
            var x = 4
            while (x < w - 4) {
                val c = luma[row + x].toInt() and 0xFF
                val bg =
                    0.25 * (
                        (luma[row + x - 4].toInt() and 0xFF) +
                            (luma[row + x + 4].toInt() and 0xFF) +
                            (luma[rowM4 + x].toInt() and 0xFF) +
                            (luma[rowP4 + x].toInt() and 0xFF)
                        )
                val hp = c - bg - 25.0
                if (hp > 0.0) sum += hp
                count++
                x += 2
            }
            y += 2
        }
        return if (count > 0) sum / count else 0.0
    }
}
