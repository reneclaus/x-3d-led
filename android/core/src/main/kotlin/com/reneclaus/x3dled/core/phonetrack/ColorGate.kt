package com.reneclaus.x3dled.core.phonetrack

import com.reneclaus.x3dled.core.colorscan.CsMath
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * Matches only spots whose color fits the color their LED was showing. Works for any animation:
 * it learns how the camera sees the LEDs' colors (a 3x3 linear map from the sent color to the
 * seen one, in linear light, fitted to confirmed matches) and turns itself on only once that map
 * predicts the confirmed matches' colors well ([active]). Until then, and for spots too
 * saturated or LEDs too dim to have a reliable color, every pairing is allowed.
 */
class ColorGate(private val config: Config = Config()) {
    data class Config(
        /** Most distance (rg chromaticity) between a spot's color and its LED's predicted one. */
        val maxChroma: Double = 0.09,
        /** Confirmed pairs before the gate may turn on, and the share of recent ones it must keep. */
        val minPairs: Int = 150,
        val minKeep: Double = 0.92,
        /** Spots this bright (any channel) are saturated: their color says little. */
        val saturated: Float = 245f,
        /** LEDs dimmer than this (brightest channel sent) have no reliable color. */
        val minLevel: Int = 10,
        /** Forgetting per pair, so the map follows the camera's white balance and exposure. */
        val forget: Double = 0.998
    )

    private val ata = DoubleArray(9)
    private val atb = Array(3) { DoubleArray(3) }
    private var map: DoubleArray? = null
    private var pairs = 0
    private val recent = DoubleArray(RECENT)
    private var recentN = 0
    private var recentNext = 0

    /** Whether the gate is filtering pairings now. */
    var active = false
        private set

    /** Share of recent confirmed pairs the gate would keep (diagnostics). */
    var keepRate = 0.0
        private set

    /** Learns from a confirmed match: LED [s] (sent, 0..255) seen as a spot of color [o] (0..255). */
    fun learn(sr: Int, sg: Int, sb: Int, or: Float, og: Float, ob: Float, peak: Float) {
        if (!usable(sr, sg, sb, or, og, ob, peak)) return
        // The LEDs are driven linearly (WLED applies no gamma to streamed frames): the sent
        // value is already linear light; only the camera's output is gamma-encoded.
        val s = doubleArrayOf(sr / 255.0, sg / 255.0, sb / 255.0)
        val o = doubleArrayOf(lin(or / 255.0), lin(og / 255.0), lin(ob / 255.0))
        // Error of the map so far, before it learns this pair.
        map?.let { m ->
            val p = CsMath.mulVec3(m, s)
            val e = chromaDist(p[0], p[1], p[2], o[0], o[1], o[2])
            recent[recentNext] = e
            recentNext = (recentNext + 1) % RECENT
            if (recentN < RECENT) recentN++
        }
        val f = config.forget
        for (k in 0 until 9) ata[k] *= f
        for (c in 0 until 3) for (k in 0 until 3) atb[c][k] *= f
        for (i in 0 until 3) for (j in 0 until 3) ata[3 * i + j] += s[i] * s[j]
        for (c in 0 until 3) for (k in 0 until 3) atb[c][k] += s[k] * o[c]
        pairs++
    }

    /** Refits the map from what was learned and decides whether the gate is on. */
    fun refit() {
        if (pairs < 20) return
        // Ridge towards a scaled identity: colors never shown stay plausible.
        val tr = (ata[0] + ata[4] + ata[8]) / 3
        val mu = 1e-3 * tr + 1e-9
        val m = DoubleArray(9)
        for (c in 0 until 3) {
            val a = ata.copyOf()
            val b = atb[c].copyOf()
            for (k in 0 until 3) {
                a[4 * k] += mu
            }
            b[c] += mu * 1.0
            if (!CsMath.choleskySolve(a, b, 3)) return
            for (k in 0 until 3) m[3 * c + k] = b[k]
        }
        map = m
        if (recentN >= 50) {
            var keep = 0
            for (k in 0 until recentN) if (recent[k] <= config.maxChroma) keep++
            keepRate = keep.toDouble() / recentN
        }
        active = pairs >= config.minPairs && keepRate >= config.minKeep
    }

    /** Whether a spot of color [o] may be the LED showing [s]. */
    fun compatible(sr: Int, sg: Int, sb: Int, or: Float, og: Float, ob: Float, peak: Float): Boolean {
        if (!active) return true
        val m = map ?: return true
        if (!usable(sr, sg, sb, or, og, ob, peak)) return true
        val p = CsMath.mulVec3(m, doubleArrayOf(sr / 255.0, sg / 255.0, sb / 255.0))
        return chromaDist(p[0], p[1], p[2], lin(or / 255.0), lin(og / 255.0), lin(ob / 255.0)) <= config.maxChroma
    }

    private fun usable(sr: Int, sg: Int, sb: Int, or: Float, og: Float, ob: Float, peak: Float) =
        maxOf(sr, sg, sb) >= config.minLevel && peak < config.saturated && or + og + ob > 15f

    companion object {
        private const val RECENT = 400

        /** sRGB-like decoding of the camera's output (the LEDs are driven linearly). */
        fun lin(v: Double) = v.coerceIn(0.0, 1.0).pow(2.2)

        /** Distance between two colors' rg chromaticities. */
        fun chromaDist(r1: Double, g1: Double, b1: Double, r2: Double, g2: Double, b2: Double): Double {
            val s1 = (r1 + g1 + b1).coerceAtLeast(1e-9)
            val s2 = (r2 + g2 + b2).coerceAtLeast(1e-9)
            val dr = r1 / s1 - r2 / s2
            val dg = g1 / s1 - g2 / s2
            return sqrt(dr * dr + dg * dg)
        }

        fun chromaDist(r1: Int, g1: Int, b1: Int, r2: Int, g2: Int, b2: Int): Double =
            if (r1 + g1 + b1 == 0 || r2 + g2 + b2 == 0) 0.0
            else chromaDist(r1.toDouble(), g1.toDouble(), b1.toDouble(), r2.toDouble(), g2.toDouble(), b2.toDouble())
    }
}
