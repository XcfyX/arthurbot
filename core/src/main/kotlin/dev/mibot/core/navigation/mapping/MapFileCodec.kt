package dev.mibot.core.navigation.mapping

import com.google.gson.Gson
import com.google.gson.GsonBuilder
import com.google.gson.JsonParser
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.time.Instant
import java.util.UUID
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import kotlin.math.abs

class UnsupportedMapVersionException(message: String) : IllegalArgumentException(message)
open class InvalidMapFileException(message: String) : IllegalArgumentException(message)

/** A truncated/damaged map: bad gzip, a decompression bomb or a checksum mismatch. */
class MapCorruptionException(
    message: String,
    val backupAvailable: Boolean = false,
) : InvalidMapFileException(message)

/** Header pose block (`{x, y, yaw}`); yaw is radians (contract §9 extension). */
data class MapPoseJson(val x: Double, val y: Double, val yaw: Double)

/** Frontier point entry kept for contract shape; Phase 1 writes none. */
data class MapPointJson(val x: Double, val y: Double, val score: Double = 0.0)

/** One-line JSON header of an MBT-MAP/1 file (docs/contracts/system-contract.md §3). */
data class MapHeader(
    val v: String = MapFileCodec.VERSION,
    val mapId: String = "",
    val createdAt: String = "",
    val updatedAt: String = "",
    val session: Long = 0,
    val epoch: Long = 0,
    val resolution: Double = 0.0,
    val width: Int = 0,
    val height: Int = 0,
    val origin: MapPoseJson = MapPoseJson(0.0, 0.0, 0.0),
    val occupancyEncoding: String = "int8",
    val pose: MapPoseJson = MapPoseJson(0.0, 0.0, 0.0),
    val frontier: List<MapPointJson> = emptyList(),
    val annotations: List<Map<String, Any>> = emptyList(),
    // Non-contract extras, tolerated by other readers per §0.
    val boot: Long? = null,
    val originId: Long? = null,
    /** SHA-256 of the decompressed row-major body; absent on legacy files. */
    val bodySha256: String? = null,
)

data class LoadedMap(
    val grid: OccupancyGrid,
    val pose: Pose2D,
    val header: MapHeader,
    val compressed: Boolean,
)

/** Test seam: the default sink is a real [FileOutputStream]; tests inject a failing one. */
internal interface MapSaveSink : Closeable {
    fun write(bytes: ByteArray)
    fun sync()
}

internal class FileMapSaveSink(file: File) : MapSaveSink {
    private val out = FileOutputStream(file)
    override fun write(bytes: ByteArray) = out.write(bytes)
    override fun sync() { out.fd.sync() }
    override fun close() = out.close()
}

/**
 * Reads and writes the MBT-MAP/1 container: one UTF-8 JSON header line, one
 * newline, then the row-major int8 body (`-1 unknown / 0 free / 100 occupied`).
 *
 * A whole file may additionally be gzip-wrapped (for sync); decoding detects
 * the gzip magic (0x1f 0x8b) and unwraps it first. Version, encoding, grid
 * size, body length and every body byte are validated on load — a malformed
 * file is refused, never partially applied.
 *
 * Compatibility: [decode] rejects a different `v`, a non-axis-aligned origin
 * yaw, and (when [expectedResolutionM] is given) a different resolution.
 */
object MapFileCodec {
    const val VERSION = "MBT-MAP/1"
    private const val ENCODING_INT8 = "int8"
    private const val GZIP_MAGIC_0 = 0x1f
    private const val GZIP_MAGIC_1 = 0x8b

    /** Upper bound for gzip output; a larger stream is refused before it exhausts the heap. */
    const val MAX_DECOMPRESSED_BYTES: Long = 64L * 1024L * 1024L

    private val gson: Gson = GsonBuilder().create()

    fun save(
        path: File,
        grid: OccupancyGrid,
        pose: Pose2D,
        session: Long = 0,
        epoch: Long = 0,
        boot: Long? = null,
        originId: Long? = null,
        mapId: String = UUID.randomUUID().toString(),
        compress: Boolean = false,
        now: Instant = Instant.now(),
    ): MapHeader {
        val body = grid.exportInt8()
        val header = buildHeader(grid, pose, session, epoch, boot, originId, mapId, now)
            .copy(bodySha256 = sha256Hex(body))
        writeAtomic(path.absoluteFile, encodeContainer(header, body, compress))
        return header
    }

    fun encode(grid: OccupancyGrid, header: MapHeader, compress: Boolean): ByteArray {
        val body = grid.exportInt8()
        return encodeContainer(header.copy(bodySha256 = sha256Hex(body)), body, compress)
    }

    private fun encodeContainer(
        header: MapHeader,
        body: ByteArray,
        compress: Boolean,
    ): ByteArray {
        val headerJson = gson.toJson(header)
        val headerBytes = headerJson.toByteArray(Charsets.UTF_8)
        val raw = ByteArray(headerBytes.size + 1 + body.size)
        System.arraycopy(headerBytes, 0, raw, 0, headerBytes.size)
        raw[headerBytes.size] = '\n'.code.toByte()
        System.arraycopy(body, 0, raw, headerBytes.size + 1, body.size)
        if (!compress) return raw
        val out = ByteArrayOutputStream(raw.size + 64)
        GZIPOutputStream(out).use { it.write(raw) }
        return out.toByteArray()
    }

    fun backupFile(path: File): File = sibling(path, ".bak")

    fun corruptFile(path: File): File = sibling(path, ".corrupt")

    /**
     * Atomic write protocol: same-directory temp -> fd.sync() -> verify ->
     * rotate a verified current file to `.bak` -> atomic rename over target.
     * A failure at any step leaves the previous map byte-identical.
     */
    internal fun writeAtomic(
        target: File,
        bytes: ByteArray,
        openSink: (File) -> MapSaveSink = { FileMapSaveSink(it) },
    ) {
        val dir = target.absoluteFile.parentFile
            ?: throw IOException("map path has no parent: ${target.path}")
        if (!dir.isDirectory && !dir.mkdirs() && !dir.isDirectory) {
            throw IOException("cannot create map directory: ${dir.path}")
        }
        val temp = File(dir, ".${target.name}.tmp-${UUID.randomUUID()}")
        var moved = false
        try {
            openSink(temp).use { sink ->
                sink.write(bytes)
                sink.sync()
            }
            // Never touch the current file until the complete temp map decodes and
            // its checksum (when present) verifies.
            try {
                decode(temp.readBytes())
            } catch (e: Exception) {
                throw IOException("temp map failed verification: ${e.message}", e)
            }
            if (target.isFile && runCatching { decode(target.readBytes()) }.isSuccess) {
                writeBytesAtomically(backupFile(target), target.readBytes())
            }
            moveAtomically(temp, target)
            moved = true
        } finally {
            if (!moved) temp.delete()
        }
    }

    private fun sibling(path: File, suffix: String): File {
        val parent = path.absoluteFile.parentFile ?: File(".")
        return File(parent, path.name + suffix)
    }

    private fun writeBytesAtomically(target: File, bytes: ByteArray) {
        val absolute = target.absoluteFile
        val dir = absolute.parentFile ?: throw IOException("path has no parent: ${absolute.path}")
        if (!dir.isDirectory && !dir.mkdirs() && !dir.isDirectory) {
            throw IOException("cannot create directory: ${dir.path}")
        }
        val temp = File(dir, ".${absolute.name}.tmp-${UUID.randomUUID()}")
        var moved = false
        try {
            FileMapSaveSink(temp).use { sink ->
                sink.write(bytes)
                sink.sync()
            }
            moveAtomically(temp, absolute)
            moved = true
        } finally {
            if (!moved) temp.delete()
        }
    }

    private fun moveAtomically(source: File, target: File) {
        try {
            Files.move(
                source.toPath(), target.toPath(),
                StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING,
            )
        } catch (e: AtomicMoveNotSupportedException) {
            Files.move(source.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
        } catch (e: UnsupportedOperationException) {
            Files.move(source.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }

    private fun readGzipBounded(bytes: ByteArray): ByteArray {
        try {
            GZIPInputStream(ByteArrayInputStream(bytes)).use { input ->
                val out = ByteArrayOutputStream(64 * 1024)
                val buffer = ByteArray(8 * 1024)
                var total = 0L
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    total += read
                    if (total > MAX_DECOMPRESSED_BYTES) {
                        throw MapCorruptionException(
                            "gzip body exceeds ${MAX_DECOMPRESSED_BYTES / (1024 * 1024)} MiB " +
                                "decompressed limit")
                    }
                    out.write(buffer, 0, read)
                }
                return out.toByteArray()
            }
        } catch (e: MapCorruptionException) {
            throw e
        } catch (e: Exception) {
            throw InvalidMapFileException("gzip body is corrupt: ${e.message}")
        }
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it) }

    fun decode(bytes: ByteArray, expectedResolutionM: Double? = null): LoadedMap {
        var payload = bytes
        val compressed = bytes.size >= 2 &&
            bytes[0].toInt() and 0xff == GZIP_MAGIC_0 &&
            bytes[1].toInt() and 0xff == GZIP_MAGIC_1
        if (compressed) {
            payload = readGzipBounded(bytes)
        }
        val newline = indexOfNewline(payload)
            ?: throw InvalidMapFileException("missing header/body separator")
        val headerJson = String(payload, 0, newline, Charsets.UTF_8)
        val body = ByteArray(payload.size - newline - 1)
        System.arraycopy(payload, newline + 1, body, 0, body.size)

        val json = try {
            JsonParser.parseString(headerJson).asJsonObject
        } catch (e: RuntimeException) {
            throw InvalidMapFileException("header is not valid JSON: ${e.message}")
        }
        val expectedBodySha256 = json.get("bodySha256")
            ?.takeIf { !it.isJsonNull }?.asString
        requireField(json, "v")
        val version = json.get("v").asString
        if (version != VERSION) {
            throw UnsupportedMapVersionException("unsupported map version '$version' (expected '$VERSION')")
        }
        requireField(json, "occupancyEncoding")
        val encoding = json.get("occupancyEncoding").asString
        if (encoding != ENCODING_INT8) {
            throw UnsupportedMapVersionException("unsupported occupancyEncoding '$encoding'")
        }
        val resolution = json.get("resolution").asDouble
        if (!resolution.isFinite() || resolution !in 0.02..1.0) {
            throw InvalidMapFileException("resolution out of range: $resolution")
        }
        if (expectedResolutionM != null && abs(resolution - expectedResolutionM) > 1e-9) {
            throw InvalidMapFileException(
                "resolution mismatch: file=$resolution expected=$expectedResolutionM")
        }
        val width = json.get("width").asInt
        val height = json.get("height").asInt
        if (width !in 1..4096 || height !in 1..4096) {
            throw InvalidMapFileException("bad grid size ${width}x$height")
        }
        val cellCount = width.toLong() * height.toLong()
        if (cellCount > 16_000_000L) throw InvalidMapFileException("grid too large")
        if (body.size.toLong() != cellCount) {
            throw InvalidMapFileException("body length ${body.size} != $cellCount cells")
        }
        if (expectedBodySha256 != null) {
            val actualBodySha256 = sha256Hex(body)
            if (!expectedBodySha256.equals(actualBodySha256, ignoreCase = true)) {
                throw MapCorruptionException(
                    "body checksum mismatch: header=$expectedBodySha256 actual=$actualBodySha256")
            }
        }
        val origin = json.getAsJsonObject("origin")
            ?: throw InvalidMapFileException("missing origin")
        val originYaw = origin.get("yaw")?.asDouble ?: 0.0
        if (!originYaw.isFinite() || abs(originYaw) > 1e-12) {
            throw InvalidMapFileException(
                "origin yaw $originYaw rad is not supported (axis-aligned grid only)")
        }
        val originX = origin.get("x").asDouble
        val originY = origin.get("y").asDouble
        if (!originX.isFinite() || !originY.isFinite()) {
            throw InvalidMapFileException("origin is not finite")
        }
        for (value in body) {
            val byte = value.toInt()
            if (byte != OccupancyGrid.UNKNOWN_BYTE && byte != OccupancyGrid.FREE_BYTE &&
                byte != OccupancyGrid.OCCUPIED_BYTE
            ) {
                throw InvalidMapFileException("invalid occupancy byte $byte")
            }
        }
        val grid = OccupancyGrid(width, height, resolution, originX, originY)
        grid.importInt8(body)

        val poseJson = json.getAsJsonObject("pose")
            ?: throw InvalidMapFileException("missing pose")
        val pose = Pose2D(
            poseJson.get("x").asDouble,
            poseJson.get("y").asDouble,
            poseJson.get("yaw").asDouble,
        )
        if (!pose.isFinite) throw InvalidMapFileException("pose is not finite")

        val header = gson.fromJson(json, MapHeader::class.java).copy(
            bodySha256 = expectedBodySha256)
        return LoadedMap(grid, pose, header, compressed)
    }

    fun load(path: File, expectedResolutionM: Double? = null): LoadedMap =
        decode(path.readBytes(), expectedResolutionM)

    fun ensureCompatible(header: MapHeader, expectedResolutionM: Double, expectedWidth: Int,
                         expectedHeight: Int) {
        if (header.v != VERSION) {
            throw UnsupportedMapVersionException("unsupported map version '${header.v}'")
        }
        if (abs(header.resolution - expectedResolutionM) > 1e-9 ||
            header.width != expectedWidth || header.height != expectedHeight
        ) {
            throw InvalidMapFileException(
                "map geometry ${header.width}x${header.height}@${header.resolution} " +
                    "does not match ${expectedWidth}x${expectedHeight}@$expectedResolutionM")
        }
    }

    private fun buildHeader(
        grid: OccupancyGrid,
        pose: Pose2D,
        session: Long,
        epoch: Long,
        boot: Long?,
        originId: Long?,
        mapId: String,
        now: Instant,
    ): MapHeader {
        val iso = now.toString()
        return MapHeader(
            v = VERSION,
            mapId = mapId,
            createdAt = iso,
            updatedAt = iso,
            session = session,
            epoch = epoch,
            resolution = grid.resolutionM,
            width = grid.width,
            height = grid.height,
            origin = MapPoseJson(grid.originXM, grid.originYM, 0.0),
            occupancyEncoding = ENCODING_INT8,
            pose = MapPoseJson(pose.xM, pose.yM, pose.yawRad),
            frontier = emptyList(),
            annotations = emptyList(),
            boot = boot,
            originId = originId,
        )
    }

    private fun indexOfNewline(bytes: ByteArray): Int? {
        for (i in bytes.indices) {
            if (bytes[i].toInt() == '\n'.code) return i
        }
        return null
    }

    private fun requireField(json: com.google.gson.JsonObject, name: String) {
        if (!json.has(name) || json.get(name).isJsonNull) {
            throw InvalidMapFileException("missing '$name' in header")
        }
    }
}
