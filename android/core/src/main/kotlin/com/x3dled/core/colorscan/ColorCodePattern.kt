package com.x3dled.core.colorscan

import kotlin.math.roundToInt

/**
 * LED frames for the colour scan: every LED shows a pseudo-random red, green or blue symbol
 * each step (a pure function of seed, step and LED index), or steady white for aiming.
 *
 * Symbols: 0 = off, 1 = red, 2 = green, 3 = blue, 4 = white.
 */
class ColorCodePattern(private val ledCount: Int, private val seed: Long, colors: ColorLevels) {
    /** Symbols of the last rendered frame. */
    val symbols: ByteArray = ByteArray(ledCount)

    private val red = (colors.level * colors.redGain).roundToInt().coerceIn(0, 255)
    private val green = (colors.level * colors.greenGain).roundToInt().coerceIn(0, 255)
    private val blue = (colors.level * colors.blueGain).roundToInt().coerceIn(0, 255)

    /**
     * Renders code step [step] into [out] (`3 * ledCount` bytes). Per LED [states] (null: all
     * [FULL]) may turn it [OFF] (symbol 0: localised, no longer needed for tracking) or [DIM]
     * (same symbol at [dimLevel] of the level: a localised tracking anchor), DECISIONS.md 6.29.
     */
    fun renderCode(step: Long, out: ByteArray, states: ByteArray? = null, dimLevel: Double = 1.0) {
        require(out.size >= ledCount * 3)
        for (i in 0 until ledCount) {
            val st = if (states != null && i < states.size) states[i] else FULL
            val sym = if (st == OFF) 0 else 1 + (hash(seed, SALT_CODE, step, i.toLong()) % 3).toInt()
            symbols[i] = sym.toByte()
            writeSymbol(sym, out, i * 3, if (st == DIM) dimLevel else 1.0)
        }
    }

    /** Every LED steady white (aiming), or off. */
    fun renderSolid(white: Boolean, out: ByteArray) {
        require(out.size >= ledCount * 3)
        val sym = if (white) 4 else 0
        for (i in 0 until ledCount) {
            symbols[i] = sym.toByte()
            writeSymbol(sym, out, i * 3)
        }
    }

    private fun writeSymbol(sym: Int, out: ByteArray, base: Int, scale: Double = 1.0) {
        var r = 0
        var g = 0
        var b = 0
        when (sym) {
            1 -> r = if (scale < 1.0) (red * scale).roundToInt().coerceAtLeast(1) else red
            2 -> g = if (scale < 1.0) (green * scale).roundToInt().coerceAtLeast(1) else green
            3 -> b = if (scale < 1.0) (blue * scale).roundToInt().coerceAtLeast(1) else blue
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
        const val FULL: Byte = 0
        const val DIM: Byte = 1
        const val OFF: Byte = 2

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
    }
}
