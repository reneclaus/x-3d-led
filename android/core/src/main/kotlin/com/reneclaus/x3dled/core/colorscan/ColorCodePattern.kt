package com.reneclaus.x3dled.core.colorscan

import kotlin.math.roundToInt

/**
 * LED frames for the color scan: every LED shows a red, green or blue symbol each step, or
 * steady white for aiming. Symbols: 0 = off, 1 = red, 2 = green, 3 = blue, 4 = white.
 *
 * Codes ([scheme], DECISIONS.md S3):
 * - [CODE_GOLAY] (default, up to 729 LEDs): each LED has its own word of the cyclic ternary
 *   Golay code [11,6,5] and shows symbol `word[step mod 11]`. Any 11 consecutive steps of two
 *   LEDs then differ in at least 5 places, so 11 steps identify an LED. Every step's symbols
 *   pass through one permutation of the three colors, the same for all LEDs and drawn per step
 *   (distances are unchanged): an LED's sequence looks random, a track decoded one step off
 *   does not match another LED's word, and the steady-light filter does not trip.
 * - Once at most [DUAL_MAX] LEDs are lit (a rescan, or late in a scan when most localized
 *   LEDs are dark), the lit LEDs move to words of the dual subcode [11,5,6] (243 words, distance
 *   at least 6).
 * - [CODE_RANDOM]: a pseudo-random symbol per (step, LED), the code before HISTORY.md 6.32 (takes recorded
 *   until then; more LEDs than the Golay code has words).
 */
class ColorCodePattern(
    private val ledCount: Int,
    private val seed: Long,
    colors: ColorLevels,
    scheme: String = CODE_GOLAY
) {
    /** The code actually used ([CODE_RANDOM] when there are more LEDs than Golay words). */
    val scheme: String = schemeFor(scheme, ledCount)

    /** Symbols of the last rendered frame. */
    val symbols: ByteArray = ByteArray(ledCount)

    private val red = (colors.level * colors.redGain).roundToInt().coerceIn(0, 255)
    private val green = (colors.level * colors.greenGain).roundToInt().coerceIn(0, 255)
    private val blue = (colors.level * colors.blueGain).roundToInt().coerceIn(0, 255)

    /** Golay word index per LED (-1: none, a dark LED after the switch to the dual subcode). */
    private val word = IntArray(ledCount)

    /** Lit LEDs have moved to the dual subcode. */
    var dualCode = false
        private set

    init {
        if (this.scheme == CODE_GOLAY) {
            val order = shuffled(TernaryGolay.WORDS, SALT_ASSIGN)
            for (i in 0 until ledCount) word[i] = order[i]
        }
    }

    /**
     * Renders code step [step] into [out] (`3 * ledCount` bytes). Per LED [states] (null: all
     * [FULL]) may turn it [OFF] (symbol 0: localized, no longer needed for tracking), DECISIONS.md
     * S9.
     */
    fun renderCode(step: Long, out: ByteArray, states: ByteArray? = null) {
        require(out.size >= ledCount * 3)
        fun lit(i: Int) = states == null || i >= states.size || states[i] != OFF
        val golay = scheme == CODE_GOLAY
        if (golay) assignWords(::lit)
        val perm = PERMS[(hash(seed, SALT_PERM, step, 0L) % PERMS.size).toInt()]
        val pos = (step % TernaryGolay.N).toInt()
        for (i in 0 until ledCount) {
            val sym = when {
                !lit(i) -> 0
                golay -> 1 + perm[TernaryGolay.symbol(word[i], pos)]
                else -> 1 + (hash(seed, SALT_CODE, step, i.toLong()) % 3).toInt()
            }
            symbols[i] = sym.toByte()
            writeSymbol(sym, out, i * 3)
        }
    }

    /**
     * Moves the lit LEDs to the dual subcode once few are lit (an LED already on a dual word
     * keeps it), and gives an LED lit again later an unused word.
     */
    private fun assignWords(lit: (Int) -> Boolean) {
        val litCount = (0 until ledCount).count(lit)
        if (!dualCode && litCount <= DUAL_MAX) {
            dualCode = true
            val used = BooleanArray(TernaryGolay.WORDS)
            for (i in 0 until ledCount) {
                if (lit(i) && TernaryGolay.isDual(word[i]) && !used[word[i]]) used[word[i]] = true else word[i] = -1
            }
            val free = TernaryGolay.dualWords.filter { !used[it] }.let { d -> shuffled(d.size, SALT_DUAL).map { d[it] } }
            var next = 0
            for (i in 0 until ledCount) if (lit(i) && word[i] < 0) word[i] = free[next++]
        }
        if (dualCode && (0 until ledCount).any { lit(it) && word[it] < 0 }) {
            val used = BooleanArray(TernaryGolay.WORDS)
            for (i in 0 until ledCount) if (word[i] >= 0) used[word[i]] = true
            val pool = TernaryGolay.dualWords.filter { !used[it] } + (0 until TernaryGolay.WORDS).filter { !used[it] && !TernaryGolay.isDual(it) }
            var next = 0
            for (i in 0 until ledCount) if (lit(i) && word[i] < 0) word[i] = pool[next++]
        }
    }

    /** A seeded permutation of 0 until n. */
    private fun shuffled(n: Int, salt: Long): IntArray {
        val a = IntArray(n) { it }
        for (k in n - 1 downTo 1) {
            val j = (hash(seed, salt, k.toLong(), 0L) % (k + 1)).toInt()
            val t = a[k]
            a[k] = a[j]
            a[j] = t
        }
        return a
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
        const val FULL: Byte = 0
        const val OFF: Byte = 2

        const val CODE_GOLAY = "golay11"
        const val CODE_RANDOM = "random"

        /** Lit LEDs move to the dual Golay subcode (243 words) once at most this many are lit. */
        const val DUAL_MAX = 240

        private const val SALT_CODE = 0xc0deL
        private const val SALT_PERM = 0x9e43L
        private const val SALT_ASSIGN = 0xa551L
        private const val SALT_DUAL = 0xd0a1L

        /** The code a pattern for [ledCount] LEDs uses when [code] is asked for. */
        fun schemeFor(code: String, ledCount: Int): String =
            if (code == CODE_GOLAY && ledCount <= TernaryGolay.WORDS) CODE_GOLAY else CODE_RANDOM

        /** The six permutations of the three colors. */
        private val PERMS = arrayOf(
            intArrayOf(0, 1, 2), intArrayOf(0, 2, 1), intArrayOf(1, 0, 2),
            intArrayOf(1, 2, 0), intArrayOf(2, 0, 1), intArrayOf(2, 1, 0)
        )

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

/**
 * The cyclic ternary Golay code [11,6,5]: the 729 multiples of g(x) = 2 + x^2 + 2x^3 + x^4 + x^5
 * over GF(3), and its dual subcode [11,5,6] (243 words orthogonal to the code; it is contained
 * in it).
 */
object TernaryGolay {
    const val N = 11
    const val WORDS = 729
    private val G = intArrayOf(2, 0, 1, 2, 1, 1)

    private val words: Array<ByteArray> = Array(WORDS) { m ->
        val c = IntArray(N)
        var msg = m
        for (i in 0 until N - G.size + 1) {
            val d = msg % 3
            msg /= 3
            if (d != 0) for (k in G.indices) c[i + k] = (c[i + k] + d * G[k]) % 3
        }
        ByteArray(N) { c[it].toByte() }
    }

    private val dual: BooleanArray = BooleanArray(WORDS) { w ->
        // orthogonal to every generator row (the shifts of g)
        (0 until N - G.size + 1).all { r -> (G.indices.sumOf { k -> G[k] * words[w][r + k] }) % 3 == 0 }
    }

    /** Indices of the dual subcode's words. */
    val dualWords: List<Int> = (0 until WORDS).filter { dual[it] }

    fun isDual(w: Int) = w >= 0 && dual[w]

    /** Symbol 0..2 of word [w] at position [pos] (0 until [N]). */
    fun symbol(w: Int, pos: Int): Int = words[w][pos].toInt()

    fun word(w: Int): ByteArray = words[w].copyOf()
}
