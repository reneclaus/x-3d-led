package com.reneclaus.x3dled.app.data

import android.util.Log
import com.reneclaus.x3dled.core.gif.DancingSanta
import com.reneclaus.x3dled.core.gif.GifDecoder
import com.reneclaus.x3dled.core.gif.GifFrames
import java.io.File
import java.security.MessageDigest
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * The GIFs picked for the projection: the last [maxEntries] of them, newest first, plus which one
 * the tree shows (null: the built-in dancing Santa). Kept in [dir] (`files/gifs`): one
 * `<id>.gif` per picture and `index.json` for the order and the choice. A null [dir] keeps
 * everything in memory (tests).
 *
 * The methods that read or decode files block: call them off the main thread.
 */
class GifLibrary(private val dir: File?, private val maxEntries: Int = MAX_ENTRIES) {
    @Serializable
    private data class Index(val recent: List<String> = emptyList(), val selected: String? = null)

    private val json = Json { ignoreUnknownKeys = true }
    private val memory = HashMap<String, ByteArray>()
    private val thumbs = HashMap<String, GifFrames>()

    private val _recent: MutableStateFlow<List<String>>
    private val _selected: MutableStateFlow<String?>

    /** Ids of the kept GIFs, newest first. */
    val recent: StateFlow<List<String>>

    /** The id of the GIF the projection shows; null for the built-in one. */
    val selected: StateFlow<String?>

    init {
        dir?.mkdirs()
        val index = readIndex()
        val present = index.recent.filter { fileOf(it)?.isFile == true }
        _recent = MutableStateFlow(present)
        _selected = MutableStateFlow(index.selected?.takeIf { it in present })
        recent = _recent.asStateFlow()
        selected = _selected.asStateFlow()
    }

    /**
     * Keeps the GIF in [bytes] (at the front of the list) and selects it. Returns its id, or null
     * if it is not a GIF this app can read. Adding one already kept moves it to the front.
     */
    @Synchronized
    fun add(bytes: ByteArray): String? {
        if (GifDecoder.decode(bytes, maxFrames = 1) == null) return null
        val id = idOf(bytes)
        val f = fileOf(id)
        if (f != null) {
            if (!f.isFile) runCatching { f.writeBytes(bytes) }.onFailure { return null }
        } else {
            memory[id] = bytes
        }
        val list = listOf(id) + _recent.value.filter { it != id }
        val kept = list.take(maxEntries)
        list.drop(maxEntries).forEach(::forget)
        _recent.value = kept
        _selected.value = id
        writeIndex()
        return id
    }

    /** Shows [id] on the tree (null: the built-in GIF). */
    @Synchronized
    fun select(id: String?) {
        _selected.value = id?.takeIf { it in _recent.value }
        writeIndex()
    }

    /** The picture [id] (null: the built-in one), shrunk to at most [maxSide] pixels a side. */
    fun frames(id: String?, maxSide: Int = FRAME_MAX_SIDE): GifFrames? {
        if (id == null) return DancingSanta.frames
        val bytes = bytesOf(id) ?: return null
        return GifDecoder.decode(bytes)?.downscaled(maxSide)
    }

    /** The first frame of [id] (null: the built-in one), small, for a thumbnail. */
    fun thumbnail(id: String?): GifFrames? {
        synchronized(thumbs) { thumbs[id ?: BUILT_IN]?.let { return it } }
        val first =
            if (id == null) {
                DancingSanta.frames.let { GifFrames(it.width, it.height, listOf(it.argb.first()), listOf(100)) }
            } else {
                bytesOf(id)?.let { GifDecoder.decode(it, maxFrames = 1) }?.downscaled(THUMB_MAX_SIDE)
            } ?: return null
        synchronized(thumbs) { thumbs[id ?: BUILT_IN] = first }
        return first
    }

    private fun forget(id: String) {
        memory.remove(id)
        fileOf(id)?.delete()
        synchronized(thumbs) { thumbs.remove(id) }
        if (_selected.value == id) _selected.value = null
    }

    private fun bytesOf(id: String): ByteArray? =
        memory[id] ?: fileOf(id)?.takeIf { it.isFile }?.let { runCatching { it.readBytes() }.getOrNull() }

    private fun fileOf(id: String): File? = dir?.let { File(it, "$id.gif") }

    private fun readIndex(): Index {
        val f = dir?.let { File(it, INDEX) }?.takeIf { it.isFile } ?: return Index()
        return runCatching { json.decodeFromString<Index>(f.readText()) }
            .onFailure { Log.w(TAG, "Ignoring unreadable $INDEX: ${it.message}") }
            .getOrDefault(Index())
    }

    private fun writeIndex() {
        val d = dir ?: return
        runCatching {
            val tmp = File(d, "$INDEX.tmp")
            tmp.writeText(json.encodeToString(Index(_recent.value, _selected.value)))
            val f = File(d, INDEX)
            if (!tmp.renameTo(f)) {
                f.delete()
                tmp.renameTo(f)
            }
        }.onFailure { Log.w(TAG, "Could not save $INDEX: ${it.message}") }
    }

    companion object {
        private const val TAG = "GifLibrary"
        private const val INDEX = "index.json"
        private const val BUILT_IN = "\u0000built-in"

        /** How many picked GIFs are kept. */
        const val MAX_ENTRIES = 8

        /** LEDs are far coarser than this: the projection never needs more pixels. */
        const val FRAME_MAX_SIDE = 96
        const val THUMB_MAX_SIDE = 96

        private fun idOf(bytes: ByteArray): String =
            MessageDigest.getInstance("SHA-1").digest(bytes).take(8).joinToString("") { "%02x".format(it) }
    }
}
