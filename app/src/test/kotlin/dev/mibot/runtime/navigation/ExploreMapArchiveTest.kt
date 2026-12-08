package dev.mibot.runtime.navigation

import dev.mibot.core.navigation.mapping.MapFileCodec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.time.Instant
import java.time.ZoneOffset

/**
 * Autosave/terminal transfer acceptance: the named map must be readable by
 * [MapFileCodec] with the locked 80×80 / 0.1 m / int8 geometry, and the copy
 * must end in ENDED only after a successful write.
 */
class ExploreMapArchiveTest {

    private val side = 80
    private val cellCount = side * side
    private val fixedNow = Instant.parse("2026-12-02T14:35:00Z")

    private fun tempDir(): File = Files.createTempDirectory("mibot-explore-archive").toFile()

    private fun cells(free: Int = cellCount): String = buildString {
        repeat(free) { append('1') }
        while (length < cellCount) append('0')
    }

    private fun frame(free: Int = cellCount, originId: Long = 3L): LidarMapFrame {
        val text = """{"ok":true,"v":"LIDAR-MAP/1","boot":9,"rev":7,"width":80,"height":80,""" +
            """"resolutionMm":100,"originId":$originId,"configured":true,"fresh":true,""" +
            """"recovered":false,"free":0,"blocked":0,"sweepAt":1000,"ageMs":250,""" +
            """"frameRotationDeg":0,"cells":"${cells(free)}"}"""
        return (LidarMapJson.parse(text) as LidarMapResult.Frame).map
    }

    private fun pose() = OdomPose(500.0, -250.0, 30.0, boot = 9L, originId = 3L, ageMs = 10L)

    private fun replicaWith(cellsFree: Int = cellCount, session: Long = 7L): LiveMapReplica =
        LiveMapReplica().also {
            it.beginSession(session)
            it.onResult(LidarMapResult.Frame(frame(free = cellsFree)), pose(), atMs = 1_000L)
        }

    private fun archive(dir: File, replica: LiveMapReplica, nowMs: () -> Long = { 1_000L }) =
        ExploreMapArchive(
            dir = dir,
            replica = replica,
            now = nowMs,
            clock = { fixedNow },
            zone = ZoneOffset.UTC,
        )

    @Test
    fun `a terminal round with enough known free cells writes a decodable named map`() {
        val dir = tempDir()
        val replica = replicaWith()
        val archive = archive(dir, replica)
        archive.onExploreStatus(ExploreStatus(phase = ExplorePhase.RUNNING), atMs = 1_000L)
        archive.onExploreStatus(
            ExploreStatus(phase = ExplorePhase.COMPLETE, reason = "NO_FRONTIER_CELLS"),
            atMs = 2_000L,
        )

        val path = File(dir, "explore_20261202_1435_COMPLETED.mbtmap")
        assertTrue("terminal transfer must create ${path.name}", path.isFile)
        val loaded = MapFileCodec.load(path, expectedResolutionM = 0.1)
        assertEquals(side, loaded.grid.width)
        assertEquals(side, loaded.grid.height)
        assertEquals(0.1, loaded.grid.resolutionM, 1e-9)
        assertEquals(7L, loaded.header.session)
        assertEquals(9L, loaded.header.boot)
        assertEquals(3L, loaded.header.originId)
        assertTrue(
            "the persisted body must be the replica body",
            replica.state.value.cells.contentEquals(loaded.grid.exportInt8()),
        )
        assertEquals(MapDisplayState.ENDED, replica.state.value.displayState)
        assertNull(archive.lastWriteError())
    }

    @Test
    fun `an operator cancellation uses the USER_CANCEL terminal token`() {
        val dir = tempDir()
        val replica = replicaWith(session = 8L)
        val archive = archive(dir, replica)
        archive.onExploreStatus(
            ExploreStatus(phase = ExplorePhase.STOPPED, reason = "OPERATOR_STOP"),
            atMs = 1_000L,
        )
        val path = File(dir, "explore_20261202_1435_USER_CANCEL.mbtmap")
        assertTrue(path.isFile)
        val loaded = MapFileCodec.load(path, expectedResolutionM = 0.1)
        assertEquals(8L, loaded.header.session)
        assertEquals(MapDisplayState.ENDED, replica.state.value.displayState)
    }

    @Test
    fun `a terminal round below the free-cell threshold does not write or end`() {
        val dir = tempDir()
        val replica = replicaWith(cellsFree = 19, session = 9L)
        val archive = archive(dir, replica)
        archive.onExploreStatus(
            ExploreStatus(phase = ExplorePhase.FAILED, reason = "STUCK"),
            atMs = 1_000L,
        )
        assertEquals(0, dir.listFiles().orEmpty().size)
        assertEquals(MapDisplayState.LIVE, replica.state.value.displayState)
        assertNull(archive.lastWrittenPath())
    }

    @Test
    fun `a running round overwrites the session draft only after 10 s and plus 20 free cells`() {
        val dir = tempDir()
        val replica = replicaWith(cellsFree = 100, session = 11L)
        val archive = archive(dir, replica, nowMs = { 1_000L })
        archive.onExploreStatus(ExploreStatus(phase = ExplorePhase.RUNNING), atMs = 1_000L)
        archive.onReplica(replica.state.value, atMs = 1_000L)
        val draft = File(dir, "explore_draft_11.mbtmap")

        // 9.999 s later, growth alone must not write yet.
        replica.onResult(LidarMapResult.Frame(frame(free = 120)), pose(), atMs = 10_999L)
        archive.onReplica(replica.state.value, atMs = 10_999L)
        assertFalse("the 10 s interval is not elapsed", draft.isFile)

        // 10 s elapsed and +20 free cells: overwrite the draft atomically.
        replica.onResult(LidarMapResult.Frame(frame(free = 140)), pose(), atMs = 11_000L)
        archive.onReplica(replica.state.value, atMs = 11_000L)
        assertTrue(draft.isFile)
        assertEquals(140, MapFileCodec.load(draft, expectedResolutionM = 0.1).grid
            .exportInt8().count { it.toInt() == 0 })
        assertEquals(draft.absolutePath, archive.lastWrittenPath())
        assertNull(archive.lastWriteError())
    }

    @Test
    fun `draft growth below 20 free cells is skipped even after 10 s`() {
        val dir = tempDir()
        val replica = replicaWith(cellsFree = 100, session = 12L)
        val archive = archive(dir, replica)
        archive.onExploreStatus(ExploreStatus(phase = ExplorePhase.RUNNING), atMs = 1_000L)
        archive.onReplica(replica.state.value, atMs = 1_000L)
        val draft = File(dir, "explore_draft_12.mbtmap")

        replica.onResult(LidarMapResult.Frame(frame(free = 119)), pose(), atMs = 20_000L)
        archive.onReplica(replica.state.value, atMs = 20_000L)
        assertFalse(draft.isFile)
        assertNull(archive.lastWrittenPath())
    }
}
