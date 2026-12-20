package com.reneclaus.x3dled.app.data

import com.reneclaus.x3dled.core.anim.AnimationParams
import com.reneclaus.x3dled.core.anim.ColorPalette
import com.reneclaus.x3dled.core.anim.TargetPracticeAnimation
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Test

class AnimationSettingsStoreTest {
    private fun tempFile(): File = Files.createTempDirectory("settings").toFile().resolve(AnimationSettingsStore.FILE_NAME)

    @Test
    fun savedSettingsComeBack() {
        val f = tempFile()
        val saved = mapOf("flashlight" to AnimationParams(beamAngleDeg = 12.5f, glowColorHue = 30f))
        AnimationSettingsStore(f).save(saved)
        assertEquals(saved, AnimationSettingsStore(f).load())
    }

    @Test
    fun aSettingMissingFromTheFileTakesTheAnimationsOwnDefault() {
        val f = tempFile()
        // Saved before Target Practice had a beam brightness; with a setting since removed.
        f.writeText("""{"target_practice": {"brightness": 0.5, "paletteId": "ice", "flashlightConeDeg": 30.0}}""")
        val p = AnimationSettingsStore(f).load().getValue(TargetPracticeAnimation.id)
        assertEquals(0.5f, p.brightness)
        assertEquals(ColorPalette.ICE.id, p.paletteId)
        assertEquals(TargetPracticeAnimation.defaults.beamBrightness, p.beamBrightness)
        assertEquals(TargetPracticeAnimation.defaults.beamColorHue, p.beamColorHue)
    }
}
