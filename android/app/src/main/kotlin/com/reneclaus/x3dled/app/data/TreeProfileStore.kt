package com.reneclaus.x3dled.app.data

import android.content.Context
import com.reneclaus.x3dled.core.colorscan.ColorScanTreeFrame
import com.reneclaus.x3dled.core.colorscan.ScanColors
import com.reneclaus.x3dled.core.colorscan.ScanKeyframes
import com.reneclaus.x3dled.core.model.LedCloud
import com.reneclaus.x3dled.core.model.LedPoint
import com.reneclaus.x3dled.core.model.LedStatus
import com.reneclaus.x3dled.core.model.TreeNormalizer
import java.io.File
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
data class TreeProfile(
    val id: String,
    val name: String,
    val createdAtEpochMs: Long,
    val isDemo: Boolean = false,
    val cloud: LedCloud,
    /** Scans solved together into [cloud]; their keyframes are kept for the next rescan. */
    val scanCount: Int = 0,
    /** When the tree was last scanned (a rescan updates it); 0 for profiles saved before it existed. */
    val lastScannedAtEpochMs: Long = 0L,
    /**
     * The LED spacing [cloud] is scaled with (m, [com.reneclaus.x3dled.core.colorscan.TreeSize]); a rescan solves with it so the tree
     * keeps its size. Null for profiles saved before it was kept: they used the default.
     */
    val neighborSpacingM: Double? = null,
    /** The color calibration of the tree's last scan (null before it was kept). */
    val scanColors: ScanColors? = null
) {
    /** The spacing a rescan of this tree solves with. */
    val solveSpacingM: Double get() = neighborSpacingM ?: ColorScanTreeFrame.DEFAULT_NEIGHBOR_SPACING_M

    /** The time to show as "scanned": the last (re)scan, or else when the profile was created. */
    val scannedAtEpochMs: Long get() = if (lastScannedAtEpochMs > 0L) lastScannedAtEpochMs else createdAtEpochMs
}

/**
 * Multi-tree profile repository persisting reconstructed [LedCloud] profiles in app storage
 * (`trees` JSON files in `filesDir`) alongside a built-in 600-LED demo tree (`assets/demo_tree.csv`). A scanned
 * tree also keeps its scans' decoded keyframes (`<id>.kfs`, [ScanKeyframes]) so that a rescan
 * can be solved together with them.
 */
class TreeProfileStore(private val context: Context) {
    private val treesDir = File(context.filesDir, "trees").apply { mkdirs() }
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val json =
        Json {
            prettyPrint = true
            ignoreUnknownKeys = true
            encodeDefaults = true
        }

    private val lock = Any()
    private val demoProfile: TreeProfile =
        buildDemoTreeProfile(context.assets.open(DEMO_TREE_ASSET).bufferedReader().use { it.readText() })

    private val _profiles = MutableStateFlow(loadAllProfiles())

    /** The scanned trees, newest first (without the demo set). */
    val profiles: StateFlow<List<TreeProfile>> = _profiles.asStateFlow()

    /**
     * The tree Play shows and streams to: the chosen scanned tree, or the built-in demo set while
     * no tree has been scanned. The demo is never in [profiles].
     */
    private val _activeProfile = MutableStateFlow(resolveInitialActive(_profiles.value))
    val activeProfile: StateFlow<TreeProfile> = _activeProfile.asStateFlow()

    private val _rescanTarget = MutableStateFlow<String?>(null)

    /** The tree the next scan adds views to (set from the Trees page), or null for a new tree. */
    val rescanTarget: StateFlow<String?> = _rescanTarget.asStateFlow()

    fun requestRescan(id: String?) {
        _rescanTarget.value = id?.takeIf { hasScanData(it) }
    }

    /**
     * The LED spacing of the last tree saved from a scan ([com.reneclaus.x3dled.core.colorscan.TreeSize]): a new scan solves with it,
     * so the height it suggests is right for the same string of lights.
     */
    var lastNeighborSpacingM: Double
        get() = prefs.getFloat(KEY_LAST_SPACING, Float.NaN).toDouble().takeIf { it.isFinite() && it > 0 }
            ?: ColorScanTreeFrame.DEFAULT_NEIGHBOR_SPACING_M
        private set(value) {
            prefs.edit().putFloat(KEY_LAST_SPACING, value.toFloat()).apply()
        }

    fun saveProfile(
        name: String,
        cloud: LedCloud,
        keyframes: ScanKeyframes? = null,
        neighborSpacingM: Double? = null,
        scanColors: ScanColors? = null
    ): TreeProfile =
        synchronized(lock) {
            val cleanName = name.trim().ifEmpty { "Scanned Tree" }
            val id = "tree-${UUID.randomUUID().toString().take(8)}"
            keyframes?.write(keyframesFile(id))
            val profile =
                TreeProfile(
                    id = id,
                    name = cleanName,
                    createdAtEpochMs = System.currentTimeMillis(),
                    isDemo = false,
                    cloud = cloud.copy(treeId = id),
                    scanCount = keyframes?.takes ?: 0,
                    lastScannedAtEpochMs = System.currentTimeMillis(),
                    neighborSpacingM = neighborSpacingM,
                    scanColors = scanColors
                )
            writeProfileFile(profile)
            neighborSpacingM?.let { lastNeighborSpacingM = it }
            refreshState(selectId = id)
            profile
        }

    /** Replaces a tree's map with a rescan's joint solve and keeps its keyframes for the next one. */
    fun updateFromRescan(
        id: String,
        cloud: LedCloud,
        keyframes: ScanKeyframes,
        neighborSpacingM: Double,
        scanColors: ScanColors? = null
    ): TreeProfile? =
        synchronized(lock) {
            val current = _profiles.value.firstOrNull { it.id == id } ?: return null
            if (current.isDemo) return null
            keyframes.write(keyframesFile(id))
            val updated =
                current.copy(
                    cloud = cloud.copy(treeId = id),
                    scanCount = keyframes.takes,
                    lastScannedAtEpochMs = System.currentTimeMillis(),
                    neighborSpacingM = neighborSpacingM,
                    scanColors = scanColors ?: current.scanColors
                )
            writeProfileFile(updated)
            lastNeighborSpacingM = neighborSpacingM
            refreshState(selectId = id)
            updated
        }

    /** True when the tree keeps scan keyframes, so it can be rescanned. */
    fun hasScanData(id: String): Boolean = keyframesFile(id).isFile

    /** The tree's stored scan keyframes, or null (demo tree, older profiles, unreadable file). */
    fun loadKeyframes(id: String): ScanKeyframes? = keyframesFile(id).takeIf {
        it.isFile
    }?.let { f -> runCatching { ScanKeyframes.read(f) }.getOrNull() }

    private fun keyframesFile(id: String) = File(treesDir, "$id.kfs")

    fun setActive(id: String): Boolean = synchronized(lock) {
        val target = _profiles.value.firstOrNull { it.id == id } ?: return false
        prefs.edit().putString(KEY_ACTIVE_ID, target.id).apply()
        _activeProfile.value = target
        true
    }

    fun rename(id: String, newName: String): Boolean = synchronized(lock) {
        val clean = newName.trim()
        if (clean.isEmpty()) return false
        val current = _profiles.value.firstOrNull { it.id == id } ?: return false
        if (current.isDemo) return false
        val updated = current.copy(name = clean)
        writeProfileFile(updated)
        refreshState(selectId = _activeProfile.value.id)
        true
    }

    fun delete(id: String): Boolean = synchronized(lock) {
        val target = _profiles.value.firstOrNull { it.id == id } ?: return false
        if (target.isDemo) return false
        File(treesDir, "${target.id}.json").delete()
        keyframesFile(target.id).delete()
        if (_rescanTarget.value == id) _rescanTarget.value = null
        val nextActive =
            if (_activeProfile.value.id == id) null else _activeProfile.value.id
        refreshState(selectId = nextActive)
        true
    }

    fun exportJson(id: String): String? = synchronized(lock) {
        val target = _profiles.value.firstOrNull { it.id == id } ?: return null
        LedCloud.jsonFormat.encodeToString(LedCloud.serializer(), target.cloud)
    }

    /**
     * Saves an exported LedCloud JSON ([exportJson]) as a new tree named [name], which becomes the
     * active one. Returns null when the text is not a usable tree map. The tree has no keyframes,
     * so it cannot be rescanned.
     */
    fun importJson(name: String, text: String): TreeProfile? {
        val cloud = parseImportedCloud(text) ?: return null
        return saveProfile(name.ifBlank { "Imported Tree" }, cloud)
    }

    private fun refreshState(selectId: String?) {
        val loaded = loadAllProfiles()
        _profiles.value = loaded
        val chosen = loaded.firstOrNull { it.id == selectId } ?: loaded.firstOrNull() ?: demoProfile
        prefs.edit().putString(KEY_ACTIVE_ID, chosen.id).apply()
        _activeProfile.value = chosen
    }

    private fun resolveInitialActive(loaded: List<TreeProfile>): TreeProfile {
        val savedId = prefs.getString(KEY_ACTIVE_ID, null)
        return loaded.firstOrNull { it.id == savedId } ?: loaded.firstOrNull() ?: demoProfile
    }

    private fun loadAllProfiles(): List<TreeProfile> {
        val diskProfiles =
            treesDir.listFiles { f -> f.isFile && f.extension == "json" }
                ?.mapNotNull { file ->
                    runCatching {
                        json.decodeFromString(TreeProfile.serializer(), file.readText())
                    }.getOrNull()
                }
                ?.sortedByDescending { it.createdAtEpochMs }
                .orEmpty()
        return diskProfiles
    }

    private fun writeProfileFile(profile: TreeProfile) {
        val file = File(treesDir, "${profile.id}.json")
        file.writeText(json.encodeToString(TreeProfile.serializer(), profile))
    }

    companion object {
        const val DEMO_TREE_ID: String = "demo-tree"
        private const val DEMO_TREE_ASSET: String = "demo_tree.csv"
        private const val PREFS_NAME: String = "x3dled_trees"
        private const val KEY_ACTIVE_ID: String = "active_profile_id"
        private const val KEY_LAST_SPACING: String = "last_neighbor_spacing_m"

        /**
         * The tree map in an exported JSON, or null when it does not parse or is not a usable map:
         * no LEDs, an index outside 0 until ledCount or repeated, or a coordinate that is not finite.
         */
        fun parseImportedCloud(text: String): LedCloud? {
            val cloud =
                runCatching {
                    LedCloud.jsonFormat.decodeFromString(LedCloud.serializer(), text)
                }.getOrNull() ?: return null
            if (cloud.ledCount <= 0 || cloud.leds.isEmpty()) return null
            if (cloud.leds.any { it.index !in 0 until cloud.ledCount }) return null
            if (cloud.leds.map { it.index }.toSet().size != cloud.leds.size) return null
            val finite = cloud.leds.all { it.x.isFinite() && it.y.isFinite() && it.z.isFinite() }
            if (!finite) return null
            return cloud
        }

        /**
         * The built-in demo tree from its coordinate list (`assets/demo_tree.csv`): one `x,y,z` row
         * per LED in meters, z up, rows in LED order; `#` lines and the header are skipped. The
         * points are normalized like a scan's.
         */
        fun buildDemoTreeProfile(csv: String): TreeProfile {
            val points =
                csv.lineSequence()
                    .map { it.trim() }
                    .filter { it.isNotEmpty() && !it.startsWith("#") && it != "x,y,z" }
                    .mapIndexed { idx, line ->
                        val (x, y, z) = line.split(',').map { it.trim().toDouble() }
                        LedPoint(
                            index = idx,
                            x = x,
                            y = y,
                            z = z,
                            status = LedStatus.MEASURED,
                            confidence = 1.0,
                            observationCount = 100
                        )
                    }
                    .toList()
            return TreeProfile(
                id = DEMO_TREE_ID,
                name = "Demo Tree (${points.size} LEDs)",
                createdAtEpochMs = 0L,
                isDemo = true,
                cloud = TreeNormalizer.normalize(treeId = DEMO_TREE_ID, points = points)
            )
        }
    }
}
