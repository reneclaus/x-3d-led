package com.x3dled.app.data

import android.content.Context
import com.x3dled.core.model.LedCloud
import com.x3dled.core.model.LedPoint
import com.x3dled.core.model.LedStatus
import com.x3dled.core.model.RoomPlane
import com.x3dled.core.model.SurfaceKind
import com.x3dled.core.model.Vec3
import com.x3dled.core.recon.TreeNormalizer
import java.io.File
import java.util.UUID
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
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
    val cloud: LedCloud
)

/**
 * Multi-tree profile repository persisting reconstructed [LedCloud] profiles in app storage
 * (`trees` JSON files in `filesDir`) alongside a built-in 500-LED virtual demo tree.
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
    private val demoProfile: TreeProfile = buildDemoTreeProfile()

    private val _profiles = MutableStateFlow(loadAllProfiles())
    val profiles: StateFlow<List<TreeProfile>> = _profiles.asStateFlow()

    private val _activeProfile = MutableStateFlow(resolveInitialActive(_profiles.value))
    val activeProfile: StateFlow<TreeProfile> = _activeProfile.asStateFlow()

    private val _pendingMergeProfileId = MutableStateFlow<String?>(null)
    val pendingMergeProfileId: StateFlow<String?> = _pendingMergeProfileId.asStateFlow()

    fun requestMergeForProfile(id: String?) {
        _pendingMergeProfileId.value = id
    }

    fun updateProfileCloud(id: String, cloud: LedCloud): TreeProfile? = synchronized(lock) {
        val current = _profiles.value.firstOrNull { it.id == id } ?: return null
        if (current.isDemo) return null
        val updated =
            current.copy(
                createdAtEpochMs = System.currentTimeMillis(),
                cloud = cloud.copy(treeId = id)
            )
        writeProfileFile(updated)
        refreshState(selectId = id)
        updated
    }

    fun saveProfile(name: String, cloud: LedCloud): TreeProfile = synchronized(lock) {
        val cleanName = name.trim().ifEmpty { "Scanned Tree" }
        val id = "tree-${UUID.randomUUID().toString().take(8)}"
        val profile =
            TreeProfile(
                id = id,
                name = cleanName,
                createdAtEpochMs = System.currentTimeMillis(),
                isDemo = false,
                cloud = cloud.copy(treeId = id)
            )
        writeProfileFile(profile)
        refreshState(selectId = id)
        profile
    }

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
        val nextActive =
            if (_activeProfile.value.id == id) DEMO_TREE_ID else _activeProfile.value.id
        refreshState(selectId = nextActive)
        true
    }

    fun exportJson(id: String): String? = synchronized(lock) {
        val target = _profiles.value.firstOrNull { it.id == id } ?: return null
        LedCloud.jsonFormat.encodeToString(LedCloud.serializer(), target.cloud)
    }

    private fun refreshState(selectId: String) {
        val loaded = loadAllProfiles()
        _profiles.value = loaded
        val chosen = loaded.firstOrNull { it.id == selectId } ?: demoProfile
        prefs.edit().putString(KEY_ACTIVE_ID, chosen.id).apply()
        _activeProfile.value = chosen
    }

    private fun resolveInitialActive(loaded: List<TreeProfile>): TreeProfile {
        val savedId = prefs.getString(KEY_ACTIVE_ID, DEMO_TREE_ID) ?: DEMO_TREE_ID
        return loaded.firstOrNull { it.id == savedId } ?: demoProfile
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
        return listOf(demoProfile) + diskProfiles
    }

    private fun writeProfileFile(profile: TreeProfile) {
        val file = File(treesDir, "${profile.id}.json")
        file.writeText(json.encodeToString(TreeProfile.serializer(), profile))
    }

    companion object {
        const val DEMO_TREE_ID: String = "demo-tree-500"
        private const val PREFS_NAME: String = "x3dled_trees"
        private const val KEY_ACTIVE_ID: String = "active_profile_id"

        fun buildDemoTreeProfile(ledCount: Int = 500): TreeProfile {
            val height = 1.80
            val baseRadius = 0.62
            val turns = 15.0
            val rawPoints =
                (0 until ledCount).map { idx ->
                    val u = idx.toDouble() / (ledCount - 1).coerceAtLeast(1)
                    val z = u * height
                    val r = (1.0 - 0.90 * u) * baseRadius
                    val theta = u * turns * 2.0 * PI
                    LedPoint(
                        index = idx,
                        x = r * cos(theta),
                        y = r * sin(theta),
                        z = z,
                        status = LedStatus.MEASURED,
                        confidence = 0.98,
                        observationCount = 16,
                        reprojectionErrorPx = 0.25
                    )
                }
            val demoPlanes =
                listOf(
                    RoomPlane(
                        kind = SurfaceKind.FLOOR,
                        polygon =
                        listOf(
                            Vec3(-1.1, -1.1, 0.0),
                            Vec3(1.1, -1.1, 0.0),
                            Vec3(1.1, 1.1, 0.0),
                            Vec3(-1.1, 1.1, 0.0)
                        )
                    ),
                    RoomPlane(
                        kind = SurfaceKind.WALL,
                        polygon =
                        listOf(
                            Vec3(-1.1, 0.95, 0.0),
                            Vec3(1.1, 0.95, 0.0),
                            Vec3(1.1, 0.95, 2.1),
                            Vec3(-1.1, 0.95, 2.1)
                        )
                    )
                )
            val cloud =
                TreeNormalizer.normalize(
                    treeId = DEMO_TREE_ID,
                    points = rawPoints,
                    roomPlanes = demoPlanes
                )
            return TreeProfile(
                id = DEMO_TREE_ID,
                name = "Demo Tree (500 LEDs)",
                createdAtEpochMs = 0L,
                isDemo = true,
                cloud = cloud
            )
        }
    }
}
