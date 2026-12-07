package com.x3dled.core.scan

import com.x3dled.core.model.RgbBuffer

/**
 * `SPARSE_ECC_V1` temporal LED codec matching `sim/codec.py` bit-for-bit.
 *
 * - 4 interleaved spatial groups (`group = ledIndex % 4`, `localIndex = ledIndex / 4`, up to 1024 LEDs).
 * - 16 slots per group cycle:
 *   - Slot 0: `BLANK` (all OFF)
 *   - Slot 1: `ANCHOR_START` (active group ON)
 *   - Slots 2..14: 13-bit `(13, 8, 4)` extended Hamming codeword XOR `0x1555`
 *   - Slot 15: `ANCHOR_END` (active group ON)
 */
object SparseEccCodec {
    val CALIBRATION_PREAMBLE: IntArray =
        intArrayOf(
            0, 1, 0, 1, 1, 1, 1, 0, 1, 0, 1, 1,
            0, 0, 1, 0, 0, 0, 1, 1, 0, 1, 1, 0
        )
    const val CALIBRATION_SLOT_DURATION_MS: Int = 75
    const val CODEWORD_MASK: Int = 0x1555
    const val CODE_LENGTH: Int = 16
    const val DEFAULT_GROUP_COUNT: Int = 4

    private val DATA_BIT_POSITIONS_1BASED = intArrayOf(3, 5, 6, 7, 9, 10, 11, 12)
    private val PARITY_POSITIONS_1BASED = intArrayOf(1, 2, 4, 8)

    val CODEBOOK_13_8: IntArray = IntArray(256) { encode13x8(it) }

    fun encode13x8(localIndex: Int): Int {
        require(localIndex in 0..255) { "localIndex must be in 0..255, got $localIndex" }
        val bits = IntArray(13)
        for (bitIdx in DATA_BIT_POSITIONS_1BASED.indices) {
            val pos1 = DATA_BIT_POSITIONS_1BASED[bitIdx]
            bits[pos1 - 1] = (localIndex ushr bitIdx) and 1
        }
        for (p1 in PARITY_POSITIONS_1BASED) {
            var parity = 0
            for (pos1 in 1..12) {
                if (pos1 != p1 && (pos1 and p1) != 0) {
                    parity = parity xor bits[pos1 - 1]
                }
            }
            bits[p1 - 1] = parity
        }
        var overall = 0
        for (pos0 in 0 until 12) {
            overall = overall xor bits[pos0]
        }
        bits[12] = overall

        var word = 0
        for (idx in 0 until 13) {
            word = word or ((bits[idx] and 1) shl idx)
        }
        return word xor CODEWORD_MASK
    }

    data class DecodeResult(val localIndex: Int?, val hammingDistance: Int)

    /**
     * Decodes a 13-bit received word with optional [erasureMask] (bit `1` = uncertain/missing slot).
     * Returns uniquely decoded `localIndex` when distance <= 1 and erasures <= 2.
     */
    fun decode13x8(receivedWord: Int, erasureMask: Int = 0): DecodeResult {
        var bestIdx = -1
        var bestDist = 99
        var tie = false
        val validMask = erasureMask.inv() and 0x1FFF

        for (idx in 0 until 256) {
            val diff = (receivedWord xor CODEBOOK_13_8[idx]) and validMask
            val dist = Integer.bitCount(diff)
            if (dist < bestDist) {
                bestDist = dist
                bestIdx = idx
                tie = false
            } else if (dist == bestDist) {
                tie = true
            }
        }
        val erasureCount = Integer.bitCount(erasureMask)
        val valid =
            bestIdx >= 0 &&
                !tie &&
                ((erasureCount == 0 && bestDist <= 1) || (erasureCount in 1..2 && bestDist == 0))
        return if (valid) {
            DecodeResult(bestIdx, bestDist)
        } else {
            DecodeResult(null, bestDist)
        }
    }

    fun localSlotState(localIndex: Int, slotInCycle: Int): Boolean {
        require(slotInCycle in 0 until CODE_LENGTH) {
            "slotInCycle must be 0..15, got $slotInCycle"
        }
        if (slotInCycle == 0) return false
        if (localIndex !in 0..255) return false
        if (slotInCycle == 1 || slotInCycle == 15) return true
        val word = CODEBOOK_13_8[localIndex]
        return ((word ushr (slotInCycle - 2)) and 1) != 0
    }

    fun ledSlotState(
        ledIndex: Int,
        slotInCycle: Int,
        activeGroup: Int,
        groupCount: Int = DEFAULT_GROUP_COUNT
    ): Boolean {
        require(slotInCycle in 0 until CODE_LENGTH) {
            "slotInCycle must be 0..15, got $slotInCycle"
        }
        if (slotInCycle == 0) return false
        if (ledIndex % groupCount != activeGroup) return false
        return localSlotState(ledIndex / groupCount, slotInCycle)
    }

    fun renderCalibrationPattern(slotIndex: Int, onValue: Int = 255, outBuffer: RgbBuffer) {
        val isOn = slotIndex in CALIBRATION_PREAMBLE.indices && CALIBRATION_PREAMBLE[slotIndex] == 1
        if (isOn) {
            outBuffer.fill(onValue, onValue, onValue)
        } else {
            outBuffer.clear()
        }
    }

    fun renderEncodingPattern(
        slotInCycle: Int,
        activeGroup: Int,
        groupCount: Int = DEFAULT_GROUP_COUNT,
        onValue: Int = 255,
        outBuffer: RgbBuffer
    ) {
        for (i in 0 until outBuffer.ledCount) {
            if (ledSlotState(i, slotInCycle, activeGroup, groupCount)) {
                outBuffer.setLed(i, onValue, onValue, onValue)
            } else {
                outBuffer.setLed(i, 0, 0, 0)
            }
        }
    }

    /**
     * Renders an encoding pattern slot using per-LED packed RGB colors (`0xRRGGBB`, `0` = muted).
     */
    fun renderEncodingPattern(
        slotInCycle: Int,
        activeGroup: Int,
        ledRgbColors: IntArray,
        groupCount: Int = DEFAULT_GROUP_COUNT,
        outBuffer: RgbBuffer
    ) {
        for (i in 0 until outBuffer.ledCount) {
            val rgb = if (i < ledRgbColors.size) ledRgbColors[i] else 0xFFFFFF
            if (rgb != 0 && ledSlotState(i, slotInCycle, activeGroup, groupCount)) {
                outBuffer.setLed(i, (rgb ushr 16) and 0xFF, (rgb ushr 8) and 0xFF, rgb and 0xFF)
            } else {
                outBuffer.setLed(i, 0, 0, 0)
            }
        }
    }

    /**
     * Renders an encoding pattern slot supporting constant steady glow on inactive groups
     * (`idleRgbColors`, constant across slots `0..15` so `slot 0` background subtraction cancels
     * it out) and solid steady emission across all cycles (`steadyAlwaysMask`).
     */
    fun renderEncodingPattern(
        slotInCycle: Int,
        activeGroup: Int,
        activeRgbColors: IntArray,
        idleRgbColors: IntArray,
        steadyAlwaysMask: BooleanArray,
        groupCount: Int = DEFAULT_GROUP_COUNT,
        outBuffer: RgbBuffer
    ) {
        for (i in 0 until outBuffer.ledCount) {
            val steady = i < steadyAlwaysMask.size && steadyAlwaysMask[i]
            val rgb =
                if (steady) {
                    if (i < idleRgbColors.size) idleRgbColors[i] else 0x006E00
                } else if (i % groupCount != activeGroup) {
                    if (i < idleRgbColors.size) idleRgbColors[i] else 0
                } else {
                    val active = if (i < activeRgbColors.size) activeRgbColors[i] else 0xFFFFFF
                    if (active != 0 && ledSlotState(i, slotInCycle, activeGroup, groupCount)) {
                        active
                    } else {
                        0
                    }
                }
            if (rgb != 0) {
                outBuffer.setLed(i, (rgb ushr 16) and 0xFF, (rgb ushr 8) and 0xFF, rgb and 0xFF)
            } else {
                outBuffer.setLed(i, 0, 0, 0)
            }
        }
    }

    /**
     * Renders a slot for dynamically packed cycle membership ([cycleLeds], where position
     * `localIdx` determines the 13-bit codeword). All inactive LEDs retain [idleRgbColors] (if
     * non-zero), while [steadyAlwaysMask] LEDs hold their solid color on every slot.
     */
    fun renderDynamicEncodingPattern(
        slotInCycle: Int,
        cycleLeds: IntArray,
        activeRgbColors: IntArray,
        idleRgbColors: IntArray,
        steadyAlwaysMask: BooleanArray,
        outBuffer: RgbBuffer
    ) {
        for (i in 0 until outBuffer.ledCount) {
            val idle = if (i < idleRgbColors.size) idleRgbColors[i] else 0
            if (idle != 0) {
                outBuffer.setLed(i, (idle ushr 16) and 0xFF, (idle ushr 8) and 0xFF, idle and 0xFF)
            } else {
                outBuffer.setLed(i, 0, 0, 0)
            }
        }
        val activeLimit = minOf(cycleLeds.size, 256)
        for (localIdx in 0 until activeLimit) {
            val ledIdx = cycleLeds[localIdx]
            if (ledIdx !in 0 until outBuffer.ledCount) continue
            if (ledIdx < steadyAlwaysMask.size && steadyAlwaysMask[ledIdx]) continue
            val active = if (ledIdx < activeRgbColors.size) activeRgbColors[ledIdx] else 0xFFFFFF
            if (active != 0 && localSlotState(localIdx, slotInCycle)) {
                outBuffer.setLed(
                    ledIdx,
                    (active ushr 16) and 0xFF,
                    (active ushr 8) and 0xFF,
                    active and 0xFF
                )
            } else {
                outBuffer.setLed(ledIdx, 0, 0, 0)
            }
        }
    }
}
