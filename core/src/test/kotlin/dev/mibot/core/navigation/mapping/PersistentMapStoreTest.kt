package dev.mibot.core.navigation.mapping

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.time.Instant
import java.util.zip.GZIPOutputStream
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The MBT-MAP/1 store: an interrupted save must leave the previous file
 * untouched, a gzip bomb must be refused before it exhausts the heap, and a
 * legacy (no-checksum) fixture must still load and round-trip.
 */
class PersistentMapStoreTest {

    private fun tempDir(): File = Files.createTempDirectory("mibot-core-map-store").toFile()

    private fun fixture(): File {
        var dir: File? = File(System.getProperty("user.dir"))
        while (dir != null) {
            val candidate = File(dir, "scripts/fixtures/nav-4x3.mbtmap")
            if (candidate.isFile) return candidate
            dir = dir.parentFile
        }
        error("scripts/fixtures/nav-4x3.mbtmap not found from ${System.getProperty("user.dir")}")
    }

    private fun headerFor(grid: OccupancyGrid, pose: Pose2D): MapHeader = MapHeader(
        v = MapFileCodec.VERSION,
        mapId = "store-test",
        createdAt = "2026-11-28T00:00:00Z",
        updatedAt = "2026-11-28T00:00:00Z",
        session = 1,
        epoch = 1,
        resolution = grid.resolutionM,
        width = grid.width,
        height = grid.height,
        origin = MapPoseJson(grid.originXM, grid.originYM, 0.0),
        occupancyEncoding = "int8",
        pose = MapPoseJson(pose.xM, pose.yM, pose.yawRad),
    )

    @Test
    fun interrupted_save_preserves_previous_valid_map() {
        val dir = tempDir()
        try {
            val grid = OccupancyGrid(width = 20, height = 12, resolutionM = 0.05,
                originXM = -0.1, originYM = -0.1)
            val pose = Pose2D(0.1, 0.1, 0.5)
            val path = File(dir, "room.map")
            MapFileCodec.save(path, grid, pose, mapId = "store-test",
                now = Instant.parse("2026-11-28T00:00:00Z"))
            val before = path.readBytes()

            val nextBytes = MapFileCodec.encode(grid, headerFor(grid, pose), compress = true)
            assertFailsWith<IOException> {
                MapFileCodec.writeAtomic(path, nextBytes) { file ->
                    object : MapSaveSink {
                        private val out = FileOutputStream(file)
                        override fun write(bytes: ByteArray) {
                            out.write(bytes, 0, bytes.size / 2)
                            out.fd.sync()
                            throw IOException("injected failure at 50% of bytes")
                        }
                        override fun sync() = Unit
                        override fun close() = out.close()
                    }
                }
            }

            assertContentEquals(before, path.readBytes(),
                "an interrupted save must not modify the previous map")
            val loaded = MapFileCodec.load(path)
            assertEquals(grid.width, loaded.grid.width)
            assertEquals(grid.height, loaded.grid.height)
            for (y in 0 until grid.height) for (x in 0 until grid.width) {
                assertEquals(grid.stateAt(x, y), loaded.grid.stateAt(x, y))
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun gzip_bomb_rejected_before_oom() {
        val compressed = ByteArrayOutputStream()
        GZIPOutputStream(compressed).use { gz ->
            gz.write("{\"v\":\"MBT-MAP/1\"}\n".toByteArray(Charsets.UTF_8))
            val chunk = ByteArray(1024 * 1024)
            // 65 MiB of highly compressible zeros: ~50 KB on disk, over the 64 MiB bound.
            repeat(65) { gz.write(chunk) }
        }
        val bytes = compressed.toByteArray()
        assertTrue(bytes.size < 200_000,
            "crafted stream should stay small on disk, was ${bytes.size} B")
        val failure = assertFailsWith<MapCorruptionException> {
            MapFileCodec.decode(bytes)
        }
        assertTrue(failure.message.orEmpty().contains("64 MiB"),
            "the controlled refusal should name the decompression bound: ${failure.message}")
    }

    @Test
    fun legacy_map_fixture_loads_cleanly() {
        val dir = tempDir()
        try {
            val copy = File(dir, "nav-4x3.mbtmap")
            fixture().copyTo(copy, overwrite = true)
            val legacy = MapFileCodec.load(copy)
            assertEquals(4, legacy.grid.width)
            assertEquals(3, legacy.grid.height)
            assertEquals(0.05, legacy.grid.resolutionM)
            assertNull(legacy.header.bodySha256,
                "the legacy fixture must not be rejected for lacking a checksum header")

            val now = Instant.parse("2026-11-28T00:00:00Z")
            MapFileCodec.save(copy, legacy.grid, legacy.pose,
                session = legacy.header.session, epoch = legacy.header.epoch,
                boot = legacy.header.boot, originId = legacy.header.originId,
                mapId = legacy.header.mapId, compress = false, now = now)
            val firstSave = copy.readBytes()
            val reloaded = MapFileCodec.load(copy)
            assertEquals(legacy.grid.width, reloaded.grid.width)
            assertEquals(legacy.grid.height, reloaded.grid.height)
            assertContentEquals(legacy.grid.exportInt8(), reloaded.grid.exportInt8(),
                "save -> load must preserve every cell")
            assertNotNull(reloaded.header.bodySha256,
                "a save must write a body checksum for the next load to verify")

            // Same map + same timestamp: the second save is byte-identical.
            MapFileCodec.save(copy, reloaded.grid, reloaded.pose,
                session = reloaded.header.session, epoch = reloaded.header.epoch,
                boot = reloaded.header.boot, originId = reloaded.header.originId,
                mapId = reloaded.header.mapId, compress = false, now = now)
            assertContentEquals(firstSave, copy.readBytes(),
                "save -> load -> save must be byte-identical at a fixed timestamp")

            // The checksum is enforced: one damaged body byte is a controlled refusal.
            val bytes = copy.readBytes()
            val newline = bytes.indexOfFirst { it.toInt() == '\n'.code }
            assertTrue(newline > 0)
            bytes[newline + 1] = 50
            assertFailsWith<MapCorruptionException> { MapFileCodec.decode(bytes) }
        } finally {
            dir.deleteRecursively()
        }
    }
}
