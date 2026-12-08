package dev.mibot.core.navigation.planning

import dev.mibot.core.navigation.mapping.GridCellState
import dev.mibot.core.navigation.mapping.OccupancyGrid
import dev.mibot.core.navigation.mapping.Pose2D
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Synthetic checks for the fan information-gain term.
 *
 * The rule under test is the one that motivated adding it: a narrow slit and a wide
 * doorway can hold the same number of frontier cells, and cell count alone cannot
 * tell them apart — but what is visible through them is completely different.
 */
class FrontierInformationGainTest {

    private val cells = 80
    private val resolution = 0.05

    /**
     * A room the robot stands in, with one opening in its +X wall. Outside the wall
     * is unmapped, so everything reachable through the opening is unknown space.
     */
    private fun roomWithOpening(openingCells: Int): OccupancyGrid {
        val unknown = OccupancyGrid.UNKNOWN_BYTE.toByte()
        val free = OccupancyGrid.FREE_BYTE.toByte()
        val wall = OccupancyGrid.OCCUPIED_BYTE.toByte()
        val bytes = ByteArray(cells * cells) { unknown }
        // Interior of the room: x 20..39, y 28..52.
        for (y in 28..52) for (x in 20..39) bytes[y * cells + x] = free
        // The wall between the room and the unmapped area: x = 40, with a gap.
        val gapStart = 40 - openingCells / 2
        for (y in 20..60) {
            val inGap = y in gapStart until (gapStart + openingCells)
            bytes[y * cells + 40] = if (inGap) free else wall
        }
        // Remaining three walls of the room.
        for (y in 28..52) bytes[y * cells + 19] = wall
        for (x in 19..40) {
            bytes[27 * cells + x] = wall
            bytes[53 * cells + x] = wall
        }
        return OccupancyGrid.fromInt8(
            bytes, cells, cells, resolution, originXM = -2.0, originYM = -2.0,
        )
    }

    /**
     * The probe cell stands 0.5 m back from the wall opening (x = 30, wall at x = 40),
     * which is what a robot actually does before driving through. Probing this exact
     * cell in both geometries isolates the doorway width, the variable under test.
     */
    private fun gainAtDoorway(grid: OccupancyGrid): Int =
        FrontierExplorer().informationGain(grid, cellX = 30, cellY = 40)

    @Test
    fun aWideDoorwayScoresFarMoreThanANarrowSlit() {
        val wide = gainAtDoorway(roomWithOpening(openingCells = 12))
        val narrow = gainAtDoorway(roomWithOpening(openingCells = 2))

        assertTrue("wide opening scored $wide, narrow $narrow", wide > narrow)
        assertTrue(
            "a 0.60 m doorway ($wide) must clearly beat a 0.10 m slit ($narrow)",
            wide >= narrow * 2,
        )
    }

    @Test
    fun theProbeCountsOnlyDirectionsThatReachUnknownSpace() {
        // With a 0.60 m opening centred on the probe, several rays fit through; the
        // fan must not invent gain from the sealed directions.
        val wide = gainAtDoorway(roomWithOpening(openingCells = 12))
        assertTrue("wide doorway should expose several directions, got $wide", wide in 3..45)
    }

    @Test
    fun aSealedWallScoresZero() {
        // The same probe cell with no gap: every ray hits the OCCUPIED wall, so no
        // direction reaches unmapped space.
        val sealed = gainAtDoorway(roomWithOpening(openingCells = 0))
        assertTrue("sealed wall must not report gain, got $sealed", sealed == 0)
    }

    @Test
    fun aSealedRoomProducesNoFrontierAtAll() {
        // With no gap the wall is continuous, so no FREE cell inside the room touches
        // unmapped space: the explorer must report "no frontier", not a phantom target.
        val grid = roomWithOpening(openingCells = 0)
        val robot = Pose2D(xM = -0.5, yM = 0.0, yawRad = 0.0)

        val result = FrontierExplorer().explore(
            grid, robot, FrontierOptions(minClusterCells = 1, passabilityRadiusM = 0.0),
        )

        assertTrue("expected Complete, got $result", result is FrontierResult.Complete)
        assertTrue(
            "expected NO_FRONTIER_CELLS, got ${(result as FrontierResult.Complete).reason}",
            result.reason == FrontierReason.NO_FRONTIER_CELLS,
        )
    }

    @Test
    fun anOpenRoomScoresItsFrontier() {
        // Sanity partner for the sealed case: the same room with a gap must produce a
        // frontier with non-zero gain, otherwise the two tests would both pass trivially.
        val grid = roomWithOpening(openingCells = 12)
        val robot = Pose2D(xM = -0.5, yM = 0.0, yawRad = 0.0)

        val result = FrontierExplorer().explore(
            grid, robot, FrontierOptions(minClusterCells = 1, passabilityRadiusM = 0.0),
        )

        assertTrue("expected a target, got $result", result is FrontierResult.Target)
        assertTrue(
            "the doorway frontier must see unmapped space",
            (result as FrontierResult.Target).selected.informationGain > 0,
        )
    }
}
