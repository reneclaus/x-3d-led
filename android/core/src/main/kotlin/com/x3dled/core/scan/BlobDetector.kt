package com.x3dled.core.scan

import com.x3dled.core.model.CameraIntrinsics
import com.x3dled.core.model.CameraPose
import com.x3dled.core.model.GrayscaleFrame
import kotlin.math.max
import kotlin.math.min

data class DetectedBlob(val u: Double, val v: Double, val peakIntensity: Double, val mass: Double)

fun interface FrameBlobExtractor {
    fun detect(
        frame: GrayscaleFrame,
        pose: CameraPose,
        blankFrame: GrayscaleFrame?,
        blankPose: CameraPose?,
        intrinsics: CameraIntrinsics,
        depthMeters: Double,
        minPeakAboveBg: Double,
        maxBlobs: Int
    ): List<DetectedBlob>
}

/**
 * Extracts sub-pixel LED centroids from a [GrayscaleFrame] using background subtraction,
 * light 3x3 smoothing for NMS local-maxima detection (separating closely spaced blooming LEDs),
 * and 5x5 intensity-weighted centroiding.
 */
object BlobDetector {
    fun detect(
        frame: GrayscaleFrame,
        background: FloatArray? = null,
        minPeakAboveBg: Double = 28.0,
        maxBlobs: Int = 280,
        fgBuf: FloatArray? = null,
        smoothBuf: FloatArray? = null
    ): List<DetectedBlob> {
        val w = frame.width
        val h = frame.height
        val n = w * h
        val luma = frame.luma

        // 1. Subtract background (either warped BLANK frame or local 9x9-strided box floor)
        val fg = if (fgBuf != null && fgBuf.size >= n) fgBuf else FloatArray(n)
        if (background != null && background.size >= n) {
            for (i in 0 until n) {
                val raw = (luma[i].toInt() and 0xFF).toFloat()
                val diff = raw - background[i]
                fg[i] = if (diff > 0f) diff else 0f
            }
        } else {
            val localBg = estimateLocalBackground(luma, w, h)
            for (i in 0 until n) {
                val raw = (luma[i].toInt() and 0xFF).toFloat()
                val diff = raw - localBg[i]
                fg[i] = if (diff > 0f) diff else 0f
            }
        }

        // 2. Smooth 3x3 for stable peak detection (zero-out skipped dark pixels so reused
        //    scratch buffers never carry stale values across frames)
        val smooth = if (smoothBuf != null && smoothBuf.size >= n) smoothBuf else FloatArray(n)
        val thresh = minPeakAboveBg.toFloat()
        val fastSkipThresh = thresh * 0.15f
        for (y in 1 until (h - 1)) {
            val row = y * w
            val prev = row - w
            val next = row + w
            for (x in 1 until (w - 1)) {
                val idx = row + x
                val fc = fg[idx]
                if (fc < fastSkipThresh &&
                    fg[idx - 1] < fastSkipThresh &&
                    fg[idx + 1] < fastSkipThresh &&
                    fg[prev + x] < fastSkipThresh &&
                    fg[next + x] < fastSkipThresh
                ) {
                    smooth[idx] = 0f
                    continue
                }
                smooth[idx] =
                    (
                        fg[prev + x - 1] + 2f * fg[prev + x] + fg[prev + x + 1] +
                            2f * fg[idx - 1] + 4f * fg[idx] + 2f * fg[idx + 1] +
                            fg[next + x - 1] + 2f * fg[next + x] + fg[next + x + 1]
                        ) * (1f / 16f)
            }
        }

        // 3. 3x3 NMS peak finding with strict >= tie-break (center >= neighbors, > left/top)
        val candidates = ArrayList<DetectedBlob>(180)
        for (y in 2 until (h - 2)) {
            val row = y * w
            for (x in 2 until (w - 2)) {
                val idx = row + x
                val c = smooth[idx]
                if (c < thresh) continue

                var isMax = true
                for (dy in -1..1) {
                    val rOff = (y + dy) * w
                    for (dx in -1..1) {
                        if (dx == 0 && dy == 0) continue
                        val nb = smooth[rOff + x + dx]
                        if (nb > c || (nb == c && (dy < 0 || (dy == 0 && dx < 0)))) {
                            isMax = false
                            break
                        }
                    }
                    if (!isMax) break
                }
                if (!isMax) continue

                // 4. 5x5 intensity-weighted centroid on foreground image (capped around peak)
                var sumW = 0.0
                var sumX = 0.0
                var sumY = 0.0
                var peakRaw = 0.0
                val floorVal = c * 0.15f
                for (dy in -2..2) {
                    val py = y + dy
                    val rOff = py * w
                    for (dx in -2..2) {
                        val px = x + dx
                        val v = fg[rOff + px]
                        if (v > peakRaw) peakRaw = v.toDouble()
                        val wVal = (v - floorVal).coerceAtLeast(0f).toDouble()
                        if (wVal > 0.0) {
                            sumW += wVal
                            sumX += wVal * px
                            sumY += wVal * py
                        }
                    }
                }
                if (sumW <= 1e-6) continue
                candidates.add(
                    DetectedBlob(
                        u = sumX / sumW,
                        v = sumY / sumW,
                        peakIntensity = peakRaw,
                        mass = sumW
                    )
                )
            }
        }

        if (candidates.size <= maxBlobs) return candidates
        candidates.sortByDescending { it.peakIntensity }
        return candidates.subList(0, maxBlobs)
    }

    /**
     * Fast separable box-minimum/percentile background floor over 11x11 neighborhoods.
     */
    fun estimateLocalBackground(luma: ByteArray, w: Int, h: Int): FloatArray {
        val radius = 6
        val horizMin = FloatArray(w * h)
        for (y in 0 until h) {
            val row = y * w
            for (x in 0 until w) {
                var m = 255f
                val x0 = max(0, x - radius)
                val x1 = min(w - 1, x + radius)
                var xi = x0
                while (xi <= x1) {
                    val v = (luma[row + xi].toInt() and 0xFF).toFloat()
                    if (v < m) m = v
                    xi += 2
                }
                horizMin[row + x] = m
            }
        }
        val bg = FloatArray(w * h)
        for (y in 0 until h) {
            val y0 = max(0, y - radius)
            val y1 = min(h - 1, y + radius)
            for (x in 0 until w) {
                var m = 255f
                var yi = y0
                while (yi <= y1) {
                    val v = horizMin[yi * w + x]
                    if (v < m) m = v
                    yi += 2
                }
                bg[y * w + x] = m
            }
        }
        return bg
    }
}
