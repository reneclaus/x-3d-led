package com.reneclaus.x3dled.app.data

import android.util.Log
import com.reneclaus.x3dled.core.anim.AnimationParams
import com.reneclaus.x3dled.core.anim.AnimationRegistry
import java.io.File
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject

/**
 * Each animation's own settings (speed, palette, ...), keyed by animation id, kept in
 * `animation_settings.json` in `filesDir` so they survive restarts. A null [file] keeps them in
 * memory only. A setting missing from the file (one added since it was saved) takes the
 * animation's own default; one no longer known is dropped.
 */
class AnimationSettingsStore(private val file: File?) {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    fun load(): Map<String, AnimationParams> {
        val f = file?.takeIf { it.isFile } ?: return emptyMap()
        return runCatching {
            json.decodeFromString<Map<String, JsonObject>>(f.readText()).mapValues { (id, saved) ->
                val base = json.encodeToJsonElement(AnimationRegistry.byId(id).defaults).jsonObject
                json.decodeFromJsonElement<AnimationParams>(JsonObject(base + saved))
            }
        }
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
