package dev.mibot.runtime.navigation

import dev.mibot.core.navigation.mapping.OccupancyGrid
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * LiveMapReplica retention rules, driven only by synthetic LIDAR-MAP/1 results.
 *
 * The acceptance case from WP-D1: five consecutive MAP_UNAVAILABLE results
 * must not blank the copy, and the next valid frame returns it to LIVE.
 */
class LiveMapReplicaTest {

    private val side = 80
    private val cellCount = side * side

    private fun cells(free: Int = cellCount): String = buildString {
        repeat(free) { append('1') }
        while (length < cellCount) append('0')
    }

    private fun frame(
        rev: Long = 7,
        boot: Long = 9,
        originId: Long? = 3,
        cells: String = cells(),
        rotationDeg: Double = 0.0,
        width: Int = side,
        height: Int = side,
        resolutionMm: Double = 100.0,
    ): LidarMapFrame {
        val text = """{"ok":true,"v":"LIDAR-MAP/1","boot":$boot,"rev":$rev,""" +
            """"width":$width,"height":$height,"resolutionMm":$resolutionMm,""" +
            """"originId":${originId ?: "null"},"configured":true,"fresh":true,""" +
            """"recovered":false,"free":0,"blocked":0,"sweepAt":1000,"ageMs":250,""" +
            """"frameRotationDeg":$rotationDeg,"cells":"$cells"}"""
        return (LidarMapJson.parse(text) as LidarMapResult.Frame).map
    }

    private fun pose(originId: Long? = 3, boot: Long = 9) = OdomPose(
        xMm = 1_000.0,
        yMm = 2_000.0,
        headingDeg = 45.0,
        boot = boot,
        originId = originId,
        ageMs = 100L,
    )

    private val unavailable =
        LidarMapJson.parse(
            """{"ok":false,"v":"LIDAR-MAP/1","boot":9,"reason":"MAP_UNAVAILABLE"}""",
        )

    @Test
    fun `a valid frame fills the fixed 80x80 copy and goes LIVE`() {
        val replica = LiveMapReplica()
        replica.beginSession(1L)
        replica.onResult(LidarMapResult.Frame(frame()), pose(), acceptedSweeps = 12L, atMs = 1_000L)
        val state = replica.state.value
        assertEquals(MapDisplayState.LIVE, state.displayState)
        assertEquals(side, state.width)
        assertEquals(side, state.height)
        assertEquals(0.1, state.resolutionM, 1e-9)
        assertEquals(cellCount, state.cellCount)
        assertEquals(cellCount, state.cells.size)
        assertEquals(cellCount, state.knownFreeCells)
        assertEquals(12L, state.lastAcceptedSweeps)
        assertEquals(1_000L, state.lastValidAtMs)
        assertTrue(state.cells.all { it.toInt() == OccupancyGrid.FREE_BYTE })
        assertEquals(3L, state.originId)
        assertEquals(9L, state.boot)
        assertEquals(-4.0, state.originPose!!.xM, 1e-9)
        assertEquals(-4.0, state.originPose!!.yM, 1e-9)
        assertTrue(state.lastRobotPose != null)
    }

    @Test
    fun `five MAP_UNAVAILABLE results keep the copy and the next frame returns LIVE`() {
        val replica = LiveMapReplica()
        replica.beginSession(2L)
        replica.onResult(
            LidarMapResult.Frame(frame(cells = cells(free = 500))),
            pose(), atMs = 1_000L,
        )
        val before = replica.state.value.cells.copyOf()
        assertEquals(MapDisplayState.LIVE, replica.state.value.displayState)

        repeat(5) {
            replica.onResult(unavailable, atMs = 2_000L + it)
            val stale = replica.state.value
            assertEquals(MapDisplayState.STALE, stale.displayState)
            assertEquals(cellCount, stale.cells.size)
            assertEquals(500, stale.knownFreeCells)
            assertTrue(
                "MAP_UNAVAILABLE must not blank or alter the retained cells",
                before.contentEquals(stale.cells),
            )
        }

        replica.onResult(LidarMapResult.Frame(frame(rev = 8)), pose(), atMs = 3_000L)
        val recovered = replica.state.value
        assertEquals(MapDisplayState.LIVE, recovered.displayState)
        assertEquals(cellCount, recovered.cells.size)
        assertEquals(cellCount, recovered.knownFreeCells)
        assertEquals(3_000L, recovered.lastValidAtMs)
    }

    @Test
    fun `a timed out or failed frame only goes STALE`() {
        val replica = LiveMapReplica()
        replica.beginSession(3L)
        replica.onResult(LidarMapResult.Frame(frame(cells = cells(free = 40))), pose(), atMs = 1_000L)
        val before = replica.state.value.cells.copyOf()

        replica.onResult(
            LidarMapResult.Failed(NavFailureCodes.TRANSPORT, "read timeout"),
            atMs = 2_000L,
        )
        assertEquals(MapDisplayState.STALE, replica.state.value.displayState)
        assertEquals(40, replica.state.value.knownFreeCells)
        assertTrue(before.contentEquals(replica.state.value.cells))
        assertEquals(1_000L, replica.state.value.lastValidAtMs)

        replica.onResult(LidarMapResult.Unchanged(7L, 9L), atMs = 3_000L)
        assertEquals(MapDisplayState.LIVE, replica.state.value.displayState)
        assertTrue(before.contentEquals(replica.state.value.cells))
    }

    @Test
    fun `an origin change freezes the copy until the new generation's first frame`() {
        val replica = LiveMapReplica()
        replica.beginSession(4L)
        replica.onResult(
            LidarMapResult.Frame(frame(originId = 3L, cells = cells(free = 600))),
            pose(originId = 3L), atMs = 1_000L,
        )
        val oldCopy = replica.state.value.cells.copyOf()
        assertEquals(MapDisplayState.LIVE, replica.state.value.displayState)

        replica.onResult(
            LidarMapResult.Frame(frame(rev = 8, originId = 9L, cells = cells(free = 0))),
            pose(originId = 9L), atMs = 2_000L,
        )
        val frozen = replica.state.value
        assertEquals(MapDisplayState.STALE, frozen.displayState)
        assertEquals(3L, frozen.originId)
        assertEquals(600, frozen.knownFreeCells)
        assertTrue(
            "the old canvas must survive a generation change",
            oldCopy.contentEquals(frozen.cells),
        )

        // A successful `unchanged` poll is not a frame of the new generation: stay frozen.
        replica.onResult(LidarMapResult.Unchanged(7L, 9L), atMs = 2_500L)
        assertEquals(MapDisplayState.STALE, replica.state.value.displayState)
        assertTrue(oldCopy.contentEquals(replica.state.value.cells))

        replica.onResult(
            LidarMapResult.Frame(frame(rev = 9, originId = 9L, cells = cells(free = 0))),
            pose(originId = 9L), atMs = 3_000L,
        )
        val switched = replica.state.value
        assertEquals(MapDisplayState.LIVE, switched.displayState)
        assertEquals(9L, switched.originId)
        assertEquals(0, switched.knownFreeCells)
    }

    @Test
    fun `ENDED survives later polling failures and a new session clears the copy`() {
        val replica = LiveMapReplica()
        replica.beginSession(5L)
        replica.onResult(LidarMapResult.Frame(frame()), pose(), atMs = 1_000L)
        replica.markEnded()
        assertEquals(MapDisplayState.ENDED, replica.state.value.displayState)

        repeat(3) {
            replica.onResult(unavailable, atMs = 2_000L)
            assertEquals(MapDisplayState.ENDED, replica.state.value.displayState)
            assertEquals(cellCount, replica.state.value.knownFreeCells)
        }

        replica.beginSession(6L)
        val fresh = replica.state.value
        assertEquals(MapDisplayState.STALE, fresh.displayState)
        assertEquals(0, fresh.knownFreeCells)
        assertEquals(6L, fresh.sessionId)
        assertNull(fresh.originPose)
    }

    @Test
    fun `a frame with another geometry is refused without blanking the copy`() {
        val replica = LiveMapReplica()
        replica.beginSession(7L)
        replica.onResult(LidarMapResult.Frame(frame(cells = cells(free = 25))), pose(), atMs = 1_000L)
        val before = replica.state.value.cells.copyOf()
        val small = frame(width = 40, height = 40, resolutionMm = 50.0,
            cells = buildString { repeat(40 * 40) { append('1') } })
        replica.onResult(LidarMapResult.Frame(small), pose(), atMs = 2_000L)
        assertEquals(MapDisplayState.STALE, replica.state.value.displayState)
        assertEquals(25, replica.state.value.knownFreeCells)
        assertTrue(before.contentEquals(replica.state.value.cells))
        assertNotEquals(40, replica.state.value.width)
    }
}
