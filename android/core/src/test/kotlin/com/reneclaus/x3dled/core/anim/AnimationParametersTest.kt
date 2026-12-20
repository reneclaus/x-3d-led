package com.reneclaus.x3dled.core.anim

import com.reneclaus.x3dled.core.model.LedCloud
import com.reneclaus.x3dled.core.model.LedPoint
import com.reneclaus.x3dled.core.model.LedStatus
import com.reneclaus.x3dled.core.model.RgbBuffer
import com.reneclaus.x3dled.core.model.TreeNormalizer
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The Play screen shows an animation's [LedAnimation.parameters] and nothing else, so that list
 * must be exactly what its render reads: each listed parameter changes the picture, and moving any
 * parameter it does not list changes nothing.
 */
class AnimationParametersTest {
    private val cloud: LedCloud =
        TreeNormalizer.normalize(
            "t",
            (0 until 400).map { idx ->
                val u = idx.toDouble() / 399
                val r = (1.0 - 0.88 * u) * 0.62
                val th = u * 15.0 * 2.0 * PI
                LedPoint(idx, r * cos(th), r * sin(th), u * 1.8, status = LedStatus.MEASURED)
            }
        )

    /** Every parameter the panel can offer, with two clearly different settings. */
    private val all: Map<String, Pair<AnimationParams, AnimationParams>> =
        buildMap {
            val base = AnimationParams()
            put("palette", base.copy(paletteId = ColorPalette.RAINBOW.id) to base.copy(paletteId = ColorPalette.FIRE.id))
            put("explosionPalette", base.copy(explosionPaletteId = ColorPalette.RAINBOW.id) to base.copy(explosionPaletteId = ColorPalette.ICE.id))
            for (color in listOf("beamColor", "glowColor", "targetColor", "sphereColor")) {
                put(color, base.with("${color}Hue", 0f).with("${color}Saturation", 1f) to base.with("${color}Hue", 200f).with("${color}Saturation", 0.4f))
            }
            listOf(
                "brightness" to (0.3f to 1f),
                "speed" to (0.4f to 2.5f),
                "scale" to (0.5f to 2.5f),
                "density" to (0.1f to 0.9f),
                "fireworkMaxSize" to (0.3f to 1.1f),
                "fireworkFrequency" to (0.5f to 4f),
                "fireworkFadeWithSize" to (0f to 1f),
                "snakeCount" to (1f to 5f),
                "snakeLength" to (0.2f to 0.9f),
                "beamCylinder" to (0f to 1f),
                "beamAngleDeg" to (3f to 18f),
                "beamDiameter" to (0.05f to 0.4f),
                "beamBrightness" to (0.3f to 1f),
                "glowBrightness" to (0f to 0.2f),
                "snowWindIntervalSec" to (10f to 80f),
                "snowGustStrength" to (0.25f to 1f),
                "sliceThickness" to (0.05f to 0.4f),
                "sliceSpeed" to (0.15f to 0.9f),
                "targetSize" to (0.08f to 0.25f),
                "targetBrightness" to (0.3f to 1f),
                "targetAimSec" to (0.8f to 5f),
                "explosionSize" to (0.2f to 1f),
                "explosionBrightness" to (0.3f to 1f),
                "seekRange" to (0.2f to 0.9f),
                "sphereBrightness" to (0.3f to 1f),
                "sphereSpeed" to (0.8f to 3f)
            ).forEach { (key, v) -> put(key, base.with(key, v.first) to base.with(key, v.second)) }
        }

    /** Frames over a stretch of time (long enough for Snowdrift's gusts), from a fresh start. */
    private fun film(anim: LedAnimation, params: AnimationParams): List<ByteArray> {
        anim.reset()
        val buf = RgbBuffer(cloud.ledCount)
        // 3.5 s: just after Hide and Seek's preview sends a search sphere.
        return listOf(0.5, 2.0, 3.5, 4.5, 9.0, 20.0, 45.0, 70.0, 95.0).map { t ->
            anim.render(cloud, t, params, buf)
            buf.bytes.copyOf()
        }.also { anim.reset() }
    }

    private fun differs(anim: LedAnimation, pair: Pair<AnimationParams, AnimationParams>): Boolean {
        val a = film(anim, pair.first)
        val b = film(anim, pair.second)
        return a.indices.any { !a[it].contentEquals(b[it]) }
    }

    @Test
    fun everyListedParameterChangesThePicture() {
        for (anim in AnimationRegistry.all) {
            // The GIF picker chooses the picture, not a value in AnimationParams.
            for (spec in anim.parameters.filter { it.kind != ParamKind.GIF }) {
                val pair = all[spec.key] ?: error("${anim.id}: no test values for ${spec.key}")
                // A parameter shown only under a condition (a cylinder's diameter) is tried under it.
                val cond = spec.showIf
                val inCase = if (cond == null) pair else pair.first.with(cond.key, if (cond.on) 1f else 0f) to pair.second.with(cond.key, if (cond.on) 1f else 0f)
                assertTrue("${anim.id} lists ${spec.key} but ignores it", differs(anim, inCase))
            }
        }
    }

    @Test
    fun noUnlistedParameterChangesThePicture() {
        for (anim in AnimationRegistry.all) {
            val listed = anim.parameters.map { it.key }.toSet()
            for ((key, pair) in all) {
                if (key in listed) continue
                // Also with a cylindrical beam, so a diameter read by mistake shows.
                val cyl = pair.first.with("beamCylinder", 1f) to pair.second.with("beamCylinder", 1f)
                if ("beamCylinder" in listed) assertFalse("${anim.id} reads $key but does not list it", differs(anim, cyl))
                assertFalse("${anim.id} reads $key but does not list it", differs(anim, pair))
            }
        }
    }
}
