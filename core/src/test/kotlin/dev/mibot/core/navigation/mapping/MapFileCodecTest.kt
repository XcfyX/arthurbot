package dev.mibot.core.navigation.mapping

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class MapFileCodecTest {

    @Test fun roundTripPreservesEveryCellStateAndPose() {
        val grid = OccupancyGrid(width = 60, height = 40, resolutionM = 0.05,
            originXM = -1.5, originYM = -1.0)
        grid.integrateRangeSweep(Pose2D(0.0, 0.0, Math.toRadians(20.0)),
            bins(0 to 0.9, 10 to 1.4, 45 to 2.2, 80 to 0.6))
        val pose = Pose2D(0.42, -0.31, Math.toRadians(-15.0))

        val bytes = MapFileCodec.encode(grid, headerFor(grid, pose), compress = false)
        assertEquals('\n'.code.toByte(), bytes[headerEnd(bytes)])
        val loaded = MapFileCodec.decode(bytes)
        assertEquals(grid.width, loaded.grid.width)
        assertEquals(grid.height, loaded.grid.height)
        assertEquals(grid.resolutionM, loaded.grid.resolutionM, 1e-12)
        assertEquals(grid.originXM, loaded.grid.originXM, 1e-12)
        assertEquals(grid.originYM, loaded.grid.originYM, 1e-12)
        assertEquals(pose.xM, loaded.pose.xM, 1e-12)
        assertEquals(pose.yM, loaded.pose.yM, 1e-12)
        assertEquals(pose.yawRad, loaded.pose.yawRad, 1e-12)
        for (y in 0 until grid.height) for (x in 0 until grid.width) {
            assertEquals(grid.stateAt(x, y), loaded.grid.stateAt(x, y))
        }
        assertFalse(loaded.compressed)
        assertEquals("MBT-MAP/1", loaded.header.v)
        assertEquals("int8", loaded.header.occupancyEncoding)
    }

    @Test fun compressedFileIsDetectedAndDecodesIdentically() {
        val grid = OccupancyGrid(width = 30, height = 30)
        grid.integrateRangeSweep(Pose2D(1.0, 1.0, 0.0), allBins(0.7))
        val header = headerFor(grid, Pose2D.IDENTITY)
        val plain = MapFileCodec.encode(grid, header, compress = false)
        val gz = MapFileCodec.encode(grid, header, compress = true)
        assertEquals(0x1f, gz[0].toInt() and 0xff)
        assertEquals(0x8b, gz[1].toInt() and 0xff)
        assertTrue(gz.size < plain.size)
        val plainLoaded = MapFileCodec.decode(plain)
        val gzLoaded = MapFileCodec.decode(gz)
        assertTrue(gzLoaded.compressed)
        for (y in 0 until 30) for (x in 0 until 30) {
            assertEquals(plainLoaded.grid.stateAt(x, y), gzLoaded.grid.stateAt(x, y))
        }
    }

    @Test fun saveAndLoadThroughDisk() {
        val dir = Files.createTempDirectory("mibot-map").toFile()
        try {
            val grid = OccupancyGrid(width = 20, height = 20, resolutionM = 0.05,
                originXM = -0.5, originYM = -0.5)
            grid.integrateRangeSweep(Pose2D(0.0, 0.0, 0.0), bins(0 to 0.5))
            val path = File(dir, "maps/test.mbm")
            val header = MapFileCodec.save(path, grid, Pose2D(0.0, 0.0, 0.0),
                session = 12, epoch = 3, boot = 7, originId = 1, mapId = "map-test")
            assertTrue(path.exists())
            assertEquals("map-test", header.mapId)
            val loaded = MapFileCodec.load(path, expectedResolutionM = 0.05)
            assertEquals(12L, loaded.header.session)
            assertEquals(3L, loaded.header.epoch)
            assertEquals(7L, loaded.header.boot)
            assertEquals(1L, loaded.header.originId)
            // 0.5 m ahead at bearing 2°: world (0.4994, 0.0175) -> cell (19,10).
            assertEquals(GridCellState.OCCUPIED, loaded.grid.stateAt(19, 10))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun wrongVersionIsRefusedWithItsOwnException() {
        val bytes = minimalFile(version = "MBT-MAP/2")
        val ex = runCatching { MapFileCodec.decode(bytes) }.exceptionOrNull()
        assertTrue(ex is UnsupportedMapVersionException)
    }

    @Test fun wrongResolutionExpectationIsRefused() {
        val bytes = minimalFile(resolution = 0.1)
        val ex = runCatching { MapFileCodec.decode(bytes, expectedResolutionM = 0.05) }
            .exceptionOrNull()
        assertTrue(ex is InvalidMapFileException)
    }

    @Test fun truncatedOrPaddedBodyIsRefused() {
        val good = minimalFile(width = 8, height = 8)
        val truncated = good.copyOf(good.size - 1)
        assertTrue(runCatching { MapFileCodec.decode(truncated) }.exceptionOrNull()
            is InvalidMapFileException)
        val padded = good + byteArrayOf(0)
        assertTrue(runCatching { MapFileCodec.decode(padded) }.exceptionOrNull()
            is InvalidMapFileException)
    }

    @Test fun missingHeaderOrNonZeroOriginYawIsRefused() {
        assertTrue(runCatching { MapFileCodec.decode(ByteArray(10)) }.exceptionOrNull()
            is InvalidMapFileException)
        val bytes = minimalFile().copyOf()
        val newline = headerEnd(bytes)
        val header = String(bytes, 0, newline, Charsets.UTF_8)
            .replace("\"yaw\":0.0", "\"yaw\":0.3")
        assertTrue(header.contains("\"yaw\":0.3"))
        val rebuilt = (header + "\n").toByteArray(Charsets.UTF_8) + ByteArray(64)
        assertTrue(runCatching { MapFileCodec.decode(rebuilt) }.exceptionOrNull()
            is InvalidMapFileException)
    }

    @Test fun corruptBodyByteIsRefused() {
        val bytes = minimalFile().copyOf()
        val newline = headerEnd(bytes)
        val corrupt = bytes.copyOf()
        corrupt[newline + 1] = 7
        assertTrue(runCatching { MapFileCodec.decode(corrupt) }.exceptionOrNull()
            is InvalidMapFileException)
    }

    @Test fun ensureCompatibleRejectsMismatch() {
        val grid = OccupancyGrid(width = 10, height = 10)
        val header = headerFor(grid, Pose2D.IDENTITY)
        MapFileCodec.ensureCompatible(header, 0.05, 10, 10)
        assertTrue(runCatching { MapFileCodec.ensureCompatible(header, 0.05, 20, 20) }
            .exceptionOrNull() is InvalidMapFileException)
        assertTrue(runCatching { MapFileCodec.ensureCompatible(header, 0.1, 10, 10) }
            .exceptionOrNull() is InvalidMapFileException)
    }

    private fun headerFor(grid: OccupancyGrid, pose: Pose2D) = MapHeader(
        v = MapFileCodec.VERSION,
        mapId = "unit-map",
        createdAt = "2026-11-25T00:00:00Z",
        updatedAt = "2026-11-25T00:00:00Z",
        session = 1,
        epoch = 1,
        resolution = grid.resolutionM,
        width = grid.width,
        height = grid.height,
        origin = MapPoseJson(grid.originXM, grid.originYM, 0.0),
        occupancyEncoding = "int8",
        pose = MapPoseJson(pose.xM, pose.yM, pose.yawRad),
    )

    private fun headerEnd(bytes: ByteArray): Int =
        bytes.indexOfFirst { it.toInt() == '\n'.code }

    private fun minimalFile(
        version: String = MapFileCodec.VERSION,
        resolution: Double = 0.05,
        width: Int = 8,
        height: Int = 8,
    ): ByteArray {
        val header = """{"v":"$version","mapId":"m","createdAt":"t","updatedAt":"t",
            "session":1,"epoch":1,"resolution":$resolution,"width":$width,"height":$height,
            "origin":{"x":0.0,"y":0.0,"yaw":0.0},"occupancyEncoding":"int8",
            "pose":{"x":0.0,"y":0.0,"yaw":0.0},"frontier":[],"annotations":[]}"""
            .replace("\n", "").replace("  ", "")
        val body = ByteArray(width * height) { OccupancyGrid.UNKNOWN_BYTE.toByte() }
        return header.toByteArray(Charsets.UTF_8) + byteArrayOf('\n'.code.toByte()) + body
    }
}
