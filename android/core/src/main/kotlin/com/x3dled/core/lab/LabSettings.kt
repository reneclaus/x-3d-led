package com.x3dled.core.lab

import kotlinx.serialization.Serializable

/**
 * Phase-0 capture lab (DECISIONS.md 6.21): settings for recording raw camera + LED data without
 * ARCore, to evaluate high-fps colour capture, colour-coded LED patterns and strip timing.
 */
@Serializable
enum class LabCameraMode(val label: String, val fps: Int, val highSpeed: Boolean) {
    HS_120("1080p 120 fps (high-speed)", 120, true),
    HS_240("1080p 240 fps (high-speed)", 240, true),
    STD_60("1080p 60 fps (manual)", 60, false),
    STD_30("1080p 30 fps (manual)", 30, false)
}

@Serializable
enum class LabExposureMode(val label: String) {
    /** Auto exposure with exposure compensation, locked once settled (works in high-speed). */
    AUTO_EV_LOCK("Auto + EV, then lock"),

    /** Auto exposure with exposure compensation, never locked. */
    AUTO_EV("Auto + EV"),

    /** Manual exposure time + ISO (full control in standard sessions; high-speed may ignore). */
    MANUAL("Manual time + ISO")
}

@Serializable
enum class LabFocusMode(val label: String) {
    FIXED("Fixed distance"),
    CONTINUOUS("Continuous AF")
}

@Serializable
enum class LabLedPattern(val label: String, val description: String) {
    OFF("Off", "All LEDs off."),
    STATIC_WHITE("Static white", "Every active LED steady white (aiming / reference)."),
    STATIC_RGB(
        "Static colours",
        "Every active LED holds one random colour (R/G/B) per subset period."
    ),
    STRIP_TIMING(
        "Strip timing",
        "Whole strip steps off,R,off,G,off,B,off,W: latency, refresh skew, colour separation."
    ),
    CODE_RGB(
        "Colour code RGB",
        "Every active LED always lit; random R/G/B symbol each step (trackable while coding)."
    ),
    CODE_RGBK("Colour code RGB+off", "Random symbol from off/R/G/B each step."),
    CODE_BINARY("Binary white", "Random on/off white each step (today's style, for comparison).")
}

/** One timed segment of the LED schedule; `durationSec == null` runs until the user stops. */
@Serializable
data class LabLedSegment(
    val pattern: LabLedPattern,
    val stepHz: Double,
    val durationSec: Double? = null
)

/** One timed segment of a manual exposure sweep (standard sessions). */
@Serializable
data class LabExposureStep(val exposureUs: Int, val iso: Int, val durationSec: Double)

@Serializable
data class LabColorLevels(
    /** Peak channel value 0..255 for a full-on symbol. */
    val level: Int = 110,
    val redGain: Double = 1.0,
    val greenGain: Double = 0.55,
    val blueGain: Double = 1.0
)

@Serializable
data class LabSettings(
    val presetId: String = "custom",
    val cameraMode: LabCameraMode = LabCameraMode.HS_120,
    val exposureMode: LabExposureMode = LabExposureMode.AUTO_EV_LOCK,
    /** Exposure compensation in EV (auto modes). */
    val evCompensation: Double = -2.0,
    /** Manual exposure time (MANUAL mode). */
    val exposureUs: Int = 2000,
    /** Manual ISO (MANUAL mode). */
    val iso: Int = 400,
    val focusMode: LabFocusMode = LabFocusMode.FIXED,
    /** Fixed focus distance in metres (FIXED focus). */
    val focusDistanceM: Double = 1.5,
    val opticalStabilization: Boolean = false,
    val ledSegments: List<LabLedSegment> =
        listOf(LabLedSegment(LabLedPattern.CODE_RGB, stepHz = 30.0)),
    val exposureSweep: List<LabExposureStep> = emptyList(),
    /** Fraction of LEDs taking part in the pattern (the rest stay off). */
    val activeFraction: Double = 1.0,
    /** Active subset (and STATIC_RGB colours) re-drawn after this many seconds. */
    val subsetPeriodSec: Double = 5.0,
    val colors: LabColorLevels = LabColorLevels(),
    val seed: Long = 1L,
    val recordVideo: Boolean = true,
    val videoBitrateMbps: Int = 50,
    /** Blob detection threshold on the 5x5-blurred max(R,G,B), 0..255. */
    val blobThreshold: Int = 40,
    /** Light the tree steady white while aiming (not recording). */
    val aimLights: Boolean = true,
    /**
     * Decode the RGB code live while recording (tracker + decoder on the phone) and solve 3D
     * when the take stops (DECISIONS.md 6.22/6.23). Needs a CODE_RGB schedule.
     */
    val colorScan: Boolean = false
)

/** Recommended Phase-0 protocols; each sets everything so a take is one tap. */
@Serializable
data class LabPreset(
    val id: String,
    val title: String,
    val instructions: String,
    val settings: LabSettings
)

object LabPresets {
    private val timingRates = listOf(15.0, 20.0, 25.0, 30.0, 40.0, 50.0, 60.0)

    val ALL: List<LabPreset> =
        listOf(
            LabPreset(
                id = "colorscan",
                title = "Live colour scan (60 fps manual 1 ms)",
                instructions =
                "Stand 1.5-3 m from the tree with the whole tree in view and walk slowly around " +
                    "it (the banner turns red when the picture moves too fast). Yellow rings mark " +
                    "LEDs that still need views, placed between their strand neighbours: aim at " +
                    "them from another angle or closer in. Tap Stop when the captured count stops " +
                    "rising: the 3D solve runs on the phone (about a minute), then Save as tree profile.",
                settings =
                LabSettings(
                    presetId = "colorscan",
                    cameraMode = LabCameraMode.STD_60,
                    exposureMode = LabExposureMode.MANUAL,
                    exposureUs = 1000,
                    iso = 400,
                    focusMode = LabFocusMode.CONTINUOUS,
                    activeFraction = 1.0,
                    ledSegments = listOf(LabLedSegment(LabLedPattern.CODE_RGB, 30.0)),
                    recordVideo = false,
                    colorScan = true
                )
            ),
            LabPreset(
                id = "timing120",
                title = "1. Strip timing (120 fps)",
                instructions =
                "Stand 1.5-2 m from the tree and hold the phone still, whole tree in view. " +
                    "Steps the whole strip through off/R/G/B/W at 15-60 Hz (~35 s, stops itself).",
                settings =
                LabSettings(
                    presetId = "timing120",
                    cameraMode = LabCameraMode.HS_120,
                    ledSegments =
                    timingRates.map { LabLedSegment(LabLedPattern.STRIP_TIMING, it, 5.0) },
                    focusDistanceM = 1.75
                )
            ),
            LabPreset(
                id = "exposure60",
                title = "2. Exposure sweep (60 fps manual)",
                instructions =
                "Same spot, hold still. Colour code at 30 Hz while exposure steps " +
                    "0.25-8 ms at ISO 400 (~24 s, stops itself).",
                settings =
                LabSettings(
                    presetId = "exposure60",
                    cameraMode = LabCameraMode.STD_60,
                    exposureMode = LabExposureMode.MANUAL,
                    focusDistanceM = 1.75,
                    ledSegments = listOf(LabLedSegment(LabLedPattern.CODE_RGB, 30.0, 24.0)),
                    exposureSweep =
                    listOf(250, 500, 1000, 2000, 4000, 8000).map {
                        LabExposureStep(exposureUs = it, iso = 400, durationSec = 4.0)
                    }
                )
            ),
            LabPreset(
                id = "walk120",
                title = "3. Colour-code walk (120 fps)",
                instructions =
                "Walk slowly around the tree from 2-3 m (tap Far), then a second lap close " +
                    "in for hidden LEDs (tap Close). Stop when done (~2-3 min).",
                settings =
                LabSettings(
                    presetId = "walk120",
                    cameraMode = LabCameraMode.HS_120,
                    focusMode = LabFocusMode.CONTINUOUS,
                    activeFraction = 0.5,
                    ledSegments = listOf(LabLedSegment(LabLedPattern.CODE_RGB, 30.0))
                )
            ),
            LabPreset(
                id = "walk60",
                title = "4. Colour-code walk (60 fps manual 2 ms)",
                instructions =
                "Same walk as 3 (far lap, then close lap) with manual 2 ms exposure at 60 fps.",
                settings =
                LabSettings(
                    presetId = "walk60",
                    cameraMode = LabCameraMode.STD_60,
                    exposureMode = LabExposureMode.MANUAL,
                    exposureUs = 2000,
                    iso = 400,
                    focusMode = LabFocusMode.CONTINUOUS,
                    activeFraction = 0.5,
                    ledSegments = listOf(LabLedSegment(LabLedPattern.CODE_RGB, 20.0))
                )
            ),
            LabPreset(
                id = "density120",
                title = "5. Density steps (120 fps)",
                instructions =
                "Hold still ~2 m away. All LEDs colour-coding, active share stepping " +
                    "100/50/25% (redrawn every 5 s) - walk a quarter turn per 15 s (~45 s).",
                settings =
                LabSettings(
                    presetId = "density120",
                    cameraMode = LabCameraMode.HS_120,
                    focusDistanceM = 2.0,
                    activeFraction = 1.0,
                    ledSegments = listOf(LabLedSegment(LabLedPattern.CODE_RGB, 30.0, 45.0))
                )
            ),
            LabPreset(
                id = "binary120",
                title = "6. Binary on/off walk (120 fps)",
                instructions = "Comparison take: white on/off code at 30 Hz. Walk as in 3.",
                settings =
                LabSettings(
                    presetId = "binary120",
                    cameraMode = LabCameraMode.HS_120,
                    focusMode = LabFocusMode.CONTINUOUS,
                    activeFraction = 0.5,
                    ledSegments = listOf(LabLedSegment(LabLedPattern.CODE_BINARY, 30.0))
                )
            ),
            LabPreset(
                id = "timing240",
                title = "7. 240 fps check",
                instructions = "Hold still ~2 m away. Strip timing at 30 and 60 Hz (~10 s).",
                settings =
                LabSettings(
                    presetId = "timing240",
                    cameraMode = LabCameraMode.HS_240,
                    focusDistanceM = 2.0,
                    videoBitrateMbps = 80,
                    ledSegments =
                    listOf(
                        LabLedSegment(LabLedPattern.STRIP_TIMING, 30.0, 5.0),
                        LabLedSegment(LabLedPattern.STRIP_TIMING, 60.0, 5.0)
                    )
                )
            )
        )

    /** Density preset steps the active fraction over time; other presets keep it constant. */
    fun activeFractionAt(settings: LabSettings, elapsedSec: Double): Double =
        if (settings.presetId == "density120") {
            when {
                elapsedSec < 15.0 -> 1.0
                elapsedSec < 30.0 -> 0.5
                else -> 0.25
            }
        } else {
            settings.activeFraction
        }
}
