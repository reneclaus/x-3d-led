package com.x3dled.app.data

import android.util.Log
import com.x3dled.core.anim.AnimationParams
import java.io.File
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * Each animation's own settings (speed, palette, ...), keyed by animation id, kept in
 * `animation_settings.json` in `filesDir` so they survive restarts. A null [file] keeps them in
 * memory only.
 */
class AnimationSettingsStore(private val file: File?) {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    fun load(): Map<String, AnimationParams> {
        val f = file?.takeIf { it.isFile } ?: return emptyMap()
        return runCatching { json.decodeFromString<Map<String, AnimationParams>>(f.readText()) }
            .onFailure { Log.w(TAG, "Ignoring unreadable ${f.name}: ${it.message}") }
            .getOrDefault(emptyMap())
    }

    fun save(settings: Map<String, AnimationParams>) {
        val f = file ?: return
        runCatching {
            val tmp = File(f.parentFile, "${f.name}.tmp")
            tmp.writeText(json.encodeToString(settings))
            if (!tmp.renameTo(f)) {
                f.delete()
                tmp.renameTo(f)
            }
        }.onFailure { Log.w(TAG, "Could not save ${f.name}: ${it.message}") }
    }

    companion object {
        private const val TAG = "AnimationSettingsStore"
        const val FILE_NAME = "animation_settings.json"
    }
}
