package dev.mibot.core.navigation.mapping

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.Assert.assertThrows

class OccupancyGridTest {

    @Test fun everyCellStartsUnknownAndNoEchoFreezesNothing() {
        val grid = OccupancyGrid(width = 40, height = 40)
        for (y in 0 until 40) for (x in 0 until 40) {
            assertEquals(GridCellState.UNKNOWN, grid.stateAt(x, y))
        }
        // All-NaN sweep: every ray is a missing echo, so no evidence at all.
        val stats = grid.integrateRangeSweep(Pose2D(1.0, 1.0, 0.0), allBins(Double.NaN))
        assertEquals(0, stats.rays)
        assertEquals(0, stats.freeCells)
        assertEquals(0, stats.occupiedCells)
        assertEquals(0.0, grid.observedFraction(), 1e-12)
    }

    @Test fun singleHitMarksOccupiedAndClearsCellsAlongTheRay() {
        val grid = OccupancyGrid(width = 80, height = 80)
        grid.integrateRangeSweep(Pose2D(2.0, 2.0, 0.0), bins(0 to 1.0))
        // Bin 0 bearing 2° at 1.0 m: world (2.9994, 2.0349) -> cell (59,40).
        assertEquals(GridCellState.OCCUPIED, grid.stateAt(59, 40))
        val crossed = grid.worldToCell(2.5, 2.0)!!
        assertEquals(GridCellState.FREE, grid.stateAt(crossed.x, crossed.y))
        // Off-axis and behind cells were never observed.
        val side = grid.worldToCell(2.5, 2.5)!!
        assertEquals(GridCellState.UNKNOWN, grid.stateAt(side.x, side.y))
    }

    @Test fun repeatedHitsAndMissesAreClampedBothWays() {
        val grid = OccupancyGrid(width = 20, height = 20, resolutionM = 0.05,
            originXM = -0.5, originYM = -0.5)
        repeat(50) { grid.integrateRangeSweep(Pose2D(0.0, 0.0, 0.0), bins(0 to 0.3)) }
        val hit = grid.worldToCell(0.3 - 0.025, 0.0)!!
        assertEquals(GridCellState.OCCUPIED, grid.stateAt(hit.x, hit.y))
        assertEquals(OccupancyGrid.DEFAULT_MAX_LOG_ODDS.toDouble(), grid.logOddsAt(hit.x, hit.y).toDouble(), 1e-6)
        // A later, persistently empty sweep can clear it back to FREE.
        repeat(50) { grid.integrateRangeSweep(Pose2D(0.0, 0.0, 0.0), bins(0 to 1.5)) }
        val cleared = grid.worldToCell(0.3 - 0.025, 0.0)!!
        assertEquals(GridCellState.FREE, grid.stateAt(cleared.x, cleared.y))
        assertEquals(OccupancyGrid.DEFAULT_MIN_LOG_ODDS.toDouble(), grid.logOddsAt(cleared.x, cleared.y).toDouble(), 1e-6)
    }

    @Test fun truncatedMaxRangeRayClearsButClaimsNoHit() {
        val grid = OccupancyGrid(width = 200, height = 40, resolutionM = 0.05,
            originXM = 0.0, originYM = 0.0, maxRangeM = 1.0)
        val stats = grid.integrateRangeSweep(Pose2D(0.5, 1.0, 0.0), bins(0 to 3.0))
        assertEquals(1, stats.rays)
        assertEquals(0, stats.occupiedCells)
        assertTrue(stats.freeCells > 0)
        val boundary = grid.worldToCell(1.4, 1.0)!!
        assertEquals(GridCellState.FREE, grid.stateAt(boundary.x, boundary.y))
        val beyond = grid.worldToCell(1.6, 1.0)!!
        assertEquals(GridCellState.UNKNOWN, grid.stateAt(beyond.x, beyond.y))
    }

    @Test fun rotationPlacesHitsInWorldFrame() {
        // Pose turned +90°: bin 0 (bearing +2°) points at world +Y.
        val grid = OccupancyGrid(width = 80, height = 80, resolutionM = 0.05,
            originXM = 0.0, originYM = 0.0)
        grid.integrateRangeSweep(Pose2D(2.0, 2.0, Math.toRadians(90.0)), bins(0 to 1.0))
        val expected = grid.worldToCell(2.0 - 1.0 * kotlin.math.sin(Math.toRadians(2.0)),
            2.0 + 1.0 * kotlin.math.cos(Math.toRadians(2.0)))!!
        assertEquals(GridCellState.OCCUPIED, grid.stateAt(expected.x, expected.y))
        // A cell the rotated ray never crossed stays UNKNOWN.
        assertEquals(GridCellState.UNKNOWN, grid.stateAt(60, 40))
    }

    @Test fun poseOutsideGridLandsNothing() {
        val grid = OccupancyGrid(width = 10, height = 10, resolutionM = 0.1)
        val stats = grid.integrateRangeSweep(Pose2D(10.0, 10.0, 0.0), bins(0 to 1.0))
        assertEquals(MapUpdateStats(), stats)
    }

    @Test fun int8ExportUsesContractEncodingAndRoundTrips() {
        val grid = OccupancyGrid(width = 30, height = 30, resolutionM = 0.05,
            originXM = -0.5, originYM = -0.5)
        grid.integrateRangeSweep(Pose2D(0.0, 0.0, 0.0), bins(5 to 0.8, 44 to 1.2))
        val bytes = grid.exportInt8()
        assertEquals(30 * 30, bytes.size)
        val distinct = bytes.map { it.toInt() }.toSet()
        assertTrue(distinct.contains(OccupancyGrid.FREE_BYTE))
        assertTrue(distinct.contains(OccupancyGrid.OCCUPIED_BYTE))
        assertTrue(distinct.contains(OccupancyGrid.UNKNOWN_BYTE))
        assertTrue(distinct.all { it == -1 || it == 0 || it == 100 })

        val restored = OccupancyGrid.fromInt8(bytes, 30, 30, 0.05, -0.5, -0.5)
        for (y in 0 until 30) for (x in 0 until 30) {
            assertEquals(grid.stateAt(x, y), restored.stateAt(x, y))
        }
    }

    @Test fun importRejectsWrongLengthAndForeignBytes() {
        val grid = OccupancyGrid(width = 4, height = 4)
        assertThrows(IllegalArgumentException::class.java) { grid.importInt8(ByteArray(15)) }
        val payload = ByteArray(16) { OccupancyGrid.UNKNOWN_BYTE.toByte() }
        payload[3] = 42
        assertThrows(IllegalArgumentException::class.java) { grid.importInt8(payload) }
    }

    @Test fun invalidGeometryIsRejectedUpFront() {
        assertThrows(IllegalArgumentException::class.java) {
            OccupancyGrid(width = 0, height = 10)
        }
        assertThrows(IllegalArgumentException::class.java) {
            OccupancyGrid(width = 10, height = 10, resolutionM = 0.001)
        }
    }

    @Test fun standingCellIsWrittenFreeUnlessItIsOccupied() {
        val grid = OccupancyGrid(width = 10, height = 10, resolutionM = 0.1)
        assertEquals(GridCellState.UNKNOWN, grid.stateAt(3, 3))
        assertTrue(grid.markStandingCellFree(3, 3))
        assertEquals(GridCellState.FREE, grid.stateAt(3, 3))
        // A standing claim must never erase a measured obstacle.
        grid.integrateRangeSweep(Pose2D(0.5, 0.5, 0.0), bins(0 to 0.4))
        val occupied = (0 until grid.width).flatMap { x ->
            (0 until grid.height).filter { y -> grid.stateAt(x, y) == GridCellState.OCCUPIED }.map { y -> x to y }
        }.first()
        assertFalse(grid.markStandingCellFree(occupied.first, occupied.second))
        assertEquals(GridCellState.OCCUPIED, grid.stateAt(occupied.first, occupied.second))
        assertFalse("out of bounds is refused", grid.markStandingCellFree(-1, 0))
    }

    @Test fun resetClearsEvidenceButNotGeometry() {
        val grid = OccupancyGrid(width = 40, height = 40)
        grid.integrateRangeSweep(Pose2D(1.0, 1.0, 0.0), bins(0 to 0.5))
        assertTrue(grid.observedFraction() > 0.0)
        grid.reset()
        assertEquals(0.0, grid.observedFraction(), 1e-12)
        assertEquals(40, grid.width)
    }

    @Test fun emptySweepAndInvalidPoseAreNoops() {
        val grid = OccupancyGrid(width = 20, height = 20)
        assertFalse(grid.observedFraction() > 0.0)
        val nullSweep = grid.integrateRangeSweep(Pose2D(1.0, 1.0, 0.0), null)
        assertEquals(MapUpdateStats(), nullSweep)
        val badPose = grid.integrateRangeSweep(Pose2D(Double.NaN, 1.0, 0.0), bins(0 to 0.5))
        assertEquals(MapUpdateStats(), badPose)
        assertNull(grid.worldToCell(Double.NaN, 0.0))
    }
}
