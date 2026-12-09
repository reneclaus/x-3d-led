package com.x3dled.app.scan

import android.content.Context
import com.x3dled.core.model.ScanExperimentsRecord

/**
 * Opt-in scan experiments (DECISIONS.md 6.19). Each flag gates one self-contained feature so it
 * can be deleted, or made permanent, by removing the flag and its guarded call sites.
 */
data class ScanExperimentOptions(
    /** Before encoding starts, dim each flash color until LED blobs stop saturating. */
    val brightnessCalibration: Boolean = false,
    /** Periodically capture extra manual short-exposure frames next to ARCore's frames. */
    val shortExposureCapture: Boolean = false,
    val shortExposureIntervalMs: Long = 1_000L,
    /** One burst frame per entry, each this many stops below ARCore's current exposure. */
    val shortExposureEvStops: List<Double> = listOf(2.0, 4.0)
) {
    fun toRecord(sharedCamera: Boolean): ScanExperimentsRecord = ScanExperimentsRecord(
        sharedCamera = sharedCamera,
        brightnessCalibration = brightnessCalibration,
        shortExposureCapture = shortExposureCapture,
        shortExposureIntervalMs = if (shortExposureCapture) shortExposureIntervalMs else 0L,
        shortExposureEvStops = if (shortExposureCapture) shortExposureEvStops else emptyList()
    )
}

/** Persists [ScanExperimentOptions] toggles across app restarts. */
class ScanExperimentSettings(context: Context) {
    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun load(): ScanExperimentOptions = ScanExperimentOptions(
        brightnessCalibration = prefs.getBoolean(KEY_BRIGHTNESS, false),
        shortExposureCapture = prefs.getBoolean(KEY_SHORT_EXPOSURE, false)
    )

    fun save(options: ScanExperimentOptions) {
        prefs.edit()
            .putBoolean(KEY_BRIGHTNESS, options.brightnessCalibration)
            .putBoolean(KEY_SHORT_EXPOSURE, options.shortExposureCapture)
            .apply()
    }

    private companion object {
        const val PREFS = "scan_experiments"
        const val KEY_BRIGHTNESS = "brightness_calibration"
        const val KEY_SHORT_EXPOSURE = "short_exposure_capture"
    }
}
