package dev.mibot.core.navigation.mapping

import com.google.gson.Gson
import com.google.gson.GsonBuilder
import java.io.File
import java.util.UUID

/**
 * A named item or place pinned onto a saved map (e.g. "充电座", "书桌", "水杯").
 *
 * Coordinates are in the map's metric world frame (`xM`, `yM`, optional `yawRad`).
 */
data class MapLandmark(
    val id: String = UUID.randomUUID().toString().take(8),
    val name: String,
    val xM: Double,
    val yM: Double,
    val yawRad: Double? = null,
    val category: String = "物品",
    val createdAtMs: Long = System.currentTimeMillis(),
) {
    val isFinite: Boolean
        get() = name.isNotBlank() && xM.isFinite() && yM.isFinite() && (yawRad == null || yawRad.isFinite())
}

/**
 * Metadata and semantic landmarks stored alongside a saved `.mbtmap` file.
 */
data class SavedMapMeta(
    val id: String,
    val name: String,
    val fileName: String,
    val createdAtMs: Long,
    val updatedAtMs: Long,
    val autoSaved: Boolean = false,
    /** Protected user maps (e.g. "宿舍") cannot be deleted or overwritten by auto-save. */
    val protected: Boolean = false,
    val width: Int = 0,
    val height: Int = 0,
    val resolutionM: Double = 0.05,
    val landmarks: List<MapLandmark> = emptyList(),
)

/**
 * Persistent named map library + item landmark store.
 *
 * Stores each high-resolution 5 cm [OccupancyGrid] using [MapFileCodec.save]
 * (`<id>.mbtmap`) alongside `<id>.meta.json` containing the human name,
 * protection flag, and pinned [MapLandmark]s.
 */
class MapLibraryStore(private val dir: File) {
    private val gson: Gson = GsonBuilder().setPrettyPrinting().create()
    private val lock = Any()

    fun listMaps(): List<SavedMapMeta> = synchronized(lock) {
        if (!dir.exists()) return@synchronized emptyList()
        dir.listFiles { f -> f.isFile && f.name.endsWith(".meta.json") }
            ?.mapNotNull { file ->
                runCatching { gson.fromJson(file.readText(Charsets.UTF_8), SavedMapMeta::class.java) }.getOrNull()
            }
            ?.filter { File(dir, it.fileName).isFile }
            ?.sortedByDescending { it.updatedAtMs }
            ?: emptyList()
    }

    fun getMeta(id: String): SavedMapMeta? = synchronized(lock) {
        val file = metaFile(id)
        if (!file.isFile) return@synchronized null
        runCatching { gson.fromJson(file.readText(Charsets.UTF_8), SavedMapMeta::class.java) }.getOrNull()
    }

    fun saveMap(
        name: String,
        grid: OccupancyGrid,
        pose: Pose2D,
        autoSaved: Boolean = false,
        protected: Boolean = name.trim() == "宿舍",
        boot: Long? = null,
        originId: Long? = null,
        existingId: String? = null,
        nowMs: Long = System.currentTimeMillis(),
    ): SavedMapMeta = synchronized(lock) {
        dir.mkdirs()
        val cleanName = name.trim().ifEmpty { "地图_${nowMs / 1000}" }
        val existing = existingId?.let { getMeta(it) }
        val id = if (existing != null && !(autoSaved && existing.protected)) {
            existing.id
        } else {
            "map_${nowMs}_${UUID.randomUUID().toString().take(4)}"
        }
        val mapFileName = "$id.mbtmap"
        val mapFile = File(dir, mapFileName)
        MapFileCodec.save(
            path = mapFile,
            grid = grid,
            pose = pose,
            mapId = id,
            boot = boot,
            originId = originId,
        )
        val meta = SavedMapMeta(
            id = id,
            name = cleanName,
            fileName = mapFileName,
            createdAtMs = existing?.createdAtMs ?: nowMs,
            updatedAtMs = nowMs,
            autoSaved = autoSaved,
            protected = existing?.protected ?: protected,
            width = grid.width,
            height = grid.height,
            resolutionM = grid.resolutionM,
            landmarks = existing?.landmarks ?: emptyList(),
        )
        writeMetaAtomically(meta)
        meta
    }

    fun loadMap(id: String): Pair<SavedMapMeta, LoadedMap>? = synchronized(lock) {
        val meta = getMeta(id) ?: return@synchronized null
        val file = File(dir, meta.fileName)
        if (!file.isFile) return@synchronized null
        val loaded = runCatching { MapFileCodec.load(file) }.getOrNull() ?: return@synchronized null
        meta to loaded
    }

    fun addOrUpdateLandmark(
        mapId: String,
        landmark: MapLandmark,
        nowMs: Long = System.currentTimeMillis(),
    ): SavedMapMeta? = synchronized(lock) {
        require(landmark.isFinite) { "landmark must have non-blank name and finite coordinates" }
        val meta = getMeta(mapId) ?: return@synchronized null
        val updatedList = meta.landmarks
            .filterNot { it.id == landmark.id || it.name.equals(landmark.name.trim(), ignoreCase = true) } +
            landmark.copy(name = landmark.name.trim())
        val updated = meta.copy(updatedAtMs = nowMs, landmarks = updatedList)
        writeMetaAtomically(updated)
        updated
    }

    fun removeLandmark(
        mapId: String,
        landmarkId: String,
        nowMs: Long = System.currentTimeMillis(),
    ): SavedMapMeta? = synchronized(lock) {
        val meta = getMeta(mapId) ?: return@synchronized null
        val updated = meta.copy(
            updatedAtMs = nowMs,
            landmarks = meta.landmarks.filterNot { it.id == landmarkId },
        )
        writeMetaAtomically(updated)
        updated
    }

    fun deleteMap(mapId: String): Boolean = synchronized(lock) {
        val meta = getMeta(mapId) ?: return@synchronized false
        if (meta.protected) return@synchronized false
        File(dir, meta.fileName).delete()
        metaFile(mapId).delete()
        true
    }

    private fun metaFile(id: String): File = File(dir, "$id.meta.json")

    private fun writeMetaAtomically(meta: SavedMapMeta) {
        dir.mkdirs()
        val target = metaFile(meta.id)
        val tmp = File(dir, "${meta.id}.meta.json.tmp")
        tmp.writeText(gson.toJson(meta), Charsets.UTF_8)
        if (!tmp.renameTo(target)) {
            target.writeText(gson.toJson(meta), Charsets.UTF_8)
            tmp.delete()
        }
    }
}
