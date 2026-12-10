package com.x3dled.core.lab

import kotlin.math.floor
import kotlin.math.roundToInt

/**
 * Deterministic LED frames for the capture lab. Every frame is a pure function of
 * (seed, pattern, step, elapsed time), and the app also records the exact bytes it sent.
 *
 * Symbols: 0 = off, 1 = red, 2 = green, 3 = blue, 4 = white.
 */
class LabPatternGenerator(
    private val ledCount: Int,
    private val seed: Long,
    private val colors: LabColorLevels,
    private val subsetPeriodSec: Double
) {
    val symbols: ByteArray = ByteArray(ledCount)

    /** Renders the frame for global step [step] into [out] (`3 * ledCount` bytes). */
    fun render(
        pattern: LabLedPattern,
        step: Long,
        elapsedSec: Double,
        activeFraction: Double,
        out: ByteArray
    ) {
        require(out.size >= ledCount * 3)
        val subset = floor(elapsedSec / subsetPeriodSec.coerceAtLeast(0.1)).toLong()
        for (i in 0 until ledCount) {
            val active =
                activeFraction >= 1.0 ||
                    unit(hash(seed, SALT_SUBSET, subset, i.toLong())) < activeFraction
            val sym =
                when (pattern) {
                    LabLedPattern.OFF -> 0
                    LabLedPattern.STATIC_WHITE -> if (active) 4 else 0
                    LabLedPattern.STATIC_RGB ->
                        if (active) 1 + (hash(seed, SALT_STATIC, subset, i.toLong()) % 3).toInt() else 0
                    LabLedPattern.STRIP_TIMING -> TIMING_SEQUENCE[(step % TIMING_SEQUENCE.size).toInt()]
                    LabLedPattern.CODE_RGB ->
                        if (active) 1 + (hash(seed, SALT_CODE, step, i.toLong()) % 3).toInt() else 0
                    LabLedPattern.CODE_RGBK ->
                        if (active) (hash(seed, SALT_CODE, step, i.toLong()) % 4).toInt() else 0
                    LabLedPattern.CODE_BINARY ->
                        if (active && hash(seed, SALT_CODE, step, i.toLong()) % 2 == 0L) 4 else 0
                }
            symbols[i] = sym.toByte()
            writeSymbol(sym, out, i * 3)
        }
    }

    private val red = (colors.level * colors.redGain).roundToInt().coerceIn(0, 255)
    private val green = (colors.level * colors.greenGain).roundToInt().coerceIn(0, 255)
    private val blue = (colors.level * colors.blueGain).roundToInt().coerceIn(0, 255)

    private fun writeSymbol(sym: Int, out: ByteArray, base: Int) {
        var r = 0
        var g = 0
        var b = 0
        when (sym) {
            1 -> r = red
            2 -> g = green
            3 -> b = blue
            4 -> {
                // White at roughly the same peak level as a single channel.
                r = (red * 0.75).roundToInt()
                g = (green * 0.75).roundToInt()
                b = (blue * 0.75).roundToInt()
            }
        }
        out[base] = r.toByte()
        out[base + 1] = g.toByte()
        out[base + 2] = b.toByte()
    }

    companion object {
        /** Strip timing: off, R, off, G, off, B, off, W (whole strip). */
        val TIMING_SEQUENCE = intArrayOf(0, 1, 0, 2, 0, 3, 0, 4)

        private const val SALT_SUBSET = 0x5b5bL
        private const val SALT_STATIC = 0x57a7L
        private const val SALT_CODE = 0xc0deL

        /** splitmix64-style mix of the inputs; non-negative result. */
        fun hash(seed: Long, salt: Long, a: Long, b: Long): Long {
            var z = seed * -0x61c8864680b583ebL + salt
            z = mix(z xor a)
            z = mix(z + b * -0x40a7b892e31b1a47L)
            return z ushr 1
        }

        private fun mix(x: Long): Long {
            var z = x + -0x61c8864680b583ebL
            z = (z xor (z ushr 30)) * -0x40a7b892e31b1a47L
            z = (z xor (z ushr 27)) * -0x6b2fb644ecceee15L
            return z xor (z ushr 31)
        }

        private fun unit(h: Long): Double = (h ushr 11).toDouble() / (1L shl 52).toDouble()
    }
}
