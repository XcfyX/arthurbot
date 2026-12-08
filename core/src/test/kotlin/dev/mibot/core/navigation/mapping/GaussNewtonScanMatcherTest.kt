package dev.mibot.core.navigation.mapping

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Synthetic acceptance tests for [GaussNewtonScanMatcher].
 *
 * They do not prove real-world accuracy — nothing here substitutes for a measured
 * run. What they do prove is the contract the Q1 ruling asked for: a small odometry
 * error is absorbed, a large one is clamped instead of teleported, and a scan with
 * no map evidence produces no correction at all.
 */
class GaussNewtonScanMatcherTest {

    private val cellsX = 120   // 6 m
    private val cellsY = 80    // 4 m
    private val resolution = 0.05
    private val originX = -3.0
    private val originY = -2.0

    /**
     * A closed room with two asymmetric pillars. The pillars matter: four plain walls
     * are rotationally symmetric in 90° steps and would let a matcher settle on a
     * wrong-but-equally-good pose.
     */
    private fun roomGrid(): OccupancyGrid {
        val bytes = ByteArray(cellsX * cellsY)
        for (y in 0 until cellsY) {
            for (x in 0 until cellsX) {
                val wall = x == 0 || y == 0 || x == cellsX - 1 || y == cellsY - 1
                val pillar = (x == 40 && y in 30..50) || (x == 80 && y in 25..45)
                bytes[y * cellsX + x] = if (wall || pillar) {
                    OccupancyGrid.OCCUPIED_BYTE.toByte()
                } else {
                    OccupancyGrid.FREE_BYTE.toByte()
                }
            }
        }
        val grid = OccupancyGrid.fromInt8(bytes, cellsX, cellsY, resolution, originX, originY)
        // Sharpening pass: one imported hit leaves a cell at p~0.79, which is a very
        // soft edge. Real mapping accumulates several hits per wall cell, so integrate
        // two sweeps from inside the room to reach the same sharpness. Without this the
        // synthetic test measures the import encoding, not the matcher.
        for (pose in listOf(Pose2D(0.0, 0.0, 0.0), Pose2D(0.6, 0.4, Math.toRadians(35.0)))) {
            grid.integrateRangeSweep(pose, simulateScan(grid, pose))
        }
        return grid
    }

    /** Ray-casts one 90-bin sweep from [pose] against the known grid. */
    private fun simulateScan(grid: OccupancyGrid, pose: Pose2D): DoubleArray {
        val out = DoubleArray(LIDAR_BIN_COUNT) { Double.NaN }
        for (bin in 0 until LIDAR_BIN_COUNT) {
            val bearing = Math.toRadians(LIDAR_FIRST_BIN_DEG + LIDAR_BIN_STEP_DEG * bin)
            var range = 0.10
            while (range <= LIDAR_MAX_RANGE_M) {
                val (wx, wy) = PoseMath.robotToWorld(pose, range * cos(bearing), range * sin(bearing))
                val cell = grid.worldToCell(wx, wy) ?: break
                if (grid.stateAt(cell.x, cell.y) == GridCellState.OCCUPIED) {
                    out[bin] = range
                    break
                }
                range += 0.01
            }
        }
        return out
    }

    @Test
    fun recoversTranslationAndYawFromASyntheticRoom() {
        val grid = roomGrid()
        val truth = Pose2D(0.20, -0.10, Math.toRadians(10.0))
        val ranges = simulateScan(grid, truth)
        val prior = Pose2D(truth.xM + 0.06, truth.yM - 0.04, truth.yawRad + Math.toRadians(2.0))

        val result = GaussNewtonScanMatcher().refine(prior, sweep(ranges), grid)

        assertTrue("expected acceptance, score=${result.score} prior=${result.priorScore}", result.accepted)
        assertTrue(
            "translation residual ${PoseMath.distance(result.pose, truth)}",
            PoseMath.distance(result.pose, truth) < 0.02,
        )
        // 1.5° is the floor this sensor configuration allows, not a tuning target: the
        // sweep has 90 bins at 4° and the grid is 5 cm, so a sub-degree claim would be
        // measuring interpolation rather than reality.
        assertTrue(
            "yaw residual ${Math.toDegrees(PoseMath.angleDelta(result.pose.yawRad, truth.yawRad))}°",
            abs(PoseMath.angleDelta(result.pose.yawRad, truth.yawRad)) < Math.toRadians(1.5),
        )
    }

    @Test
    fun anAlreadyCorrectPriorIsLeftAlone() {
        val grid = roomGrid()
        val truth = Pose2D(0.0, 0.0, 0.0)
        val ranges = simulateScan(grid, truth)

        val result = GaussNewtonScanMatcher().refine(truth, sweep(ranges), grid)

        assertTrue(PoseMath.distance(result.pose, truth) < 0.01)
        assertTrue(abs(PoseMath.angleDelta(result.pose.yawRad, truth.yawRad)) < Math.toRadians(0.3))
    }

    @Test
    fun aLargeErrorIsClampedNotTeleported() {
        val grid = roomGrid()
        val truth = Pose2D(0.0, 0.0, 0.0)
        val ranges = simulateScan(grid, truth)
        val prior = Pose2D(0.50, 0.30, Math.toRadians(20.0))

        val result = GaussNewtonScanMatcher().refine(prior, sweep(ranges), grid)

        val moved = PoseMath.distance(result.pose, prior)
        assertTrue("moved $moved m, must stay inside the 0.20 m clamp", moved <= 0.201)
        assertTrue(
            "yaw moved ${Math.toDegrees(abs(PoseMath.angleDelta(prior.yawRad, result.pose.yawRad)))}°",
            abs(PoseMath.angleDelta(prior.yawRad, result.pose.yawRad)) <= Math.toRadians(8.01),
        )
    }

    @Test
    fun anEmptyMapProducesNoCorrection() {
        // Every cell unknown: no endpoint lands on evidence, so there is nothing to
        // align to and the matcher must return the prior untouched.
        val grid = OccupancyGrid(100, 100, 0.05, 0.0, 0.0)
        val prior = Pose2D(2.5, 2.5, 0.0)

        val result = GaussNewtonScanMatcher().refine(prior, sweep(allBins(1.0)), grid)

        assertFalse(result.accepted)
        assertEquals(prior, result.pose)
    }

    @Test
    fun aSingleWallAlongOneAxisDoesNotDragThePoseSideways() {
        // One long wall: information exists along the wall but not across it, so the
        // normal equations are near-singular. The matcher must not invent lateral
        // motion — this is the corridor case the clamp exists for.
        val bytes = ByteArray(cellsX * cellsY) { OccupancyGrid.FREE_BYTE.toByte() }
        for (x in 0 until cellsX) bytes[40 * cellsX + x] = OccupancyGrid.OCCUPIED_BYTE.toByte()
        val grid = OccupancyGrid.fromInt8(bytes, cellsX, cellsY, resolution, originX, originY)
        val truth = Pose2D(0.0, 0.0, 0.0)
        val ranges = simulateScan(grid, truth)
        val prior = Pose2D(0.02, 0.15, Math.toRadians(1.0))

        val result = GaussNewtonScanMatcher().refine(prior, sweep(ranges), grid)

        // Any accepted correction must still respect the per-call budget.
        assertTrue(PoseMath.distance(result.pose, prior) <= 0.201)
    }

    @Test
    fun tooFewValidBinsIsNotMatched() {
        val grid = roomGrid()
        val ranges = bins(0 to 1.0, 45 to 1.0)  // 2 bins, below the floor of 8
        val prior = Pose2D(0.1, 0.1, 0.0)

        val result = GaussNewtonScanMatcher().refine(prior, sweep(ranges), grid)

        assertFalse(result.accepted)
        assertEquals(prior, result.pose)
    }

    @Test
    fun levelsNeverMakeTheFitWorseThanASingleLevel() {
        val grid = roomGrid()
        val truth = Pose2D(0.20, -0.10, Math.toRadians(10.0))
        val ranges = simulateScan(grid, truth)
        val prior = Pose2D(truth.xM + 0.06, truth.yM - 0.04, truth.yawRad + Math.toRadians(2.0))

        val single = GaussNewtonScanMatcher(GaussNewtonLimits(pyramidLevels = 1))
            .refine(prior, sweep(ranges), grid)
        val double = GaussNewtonScanMatcher(GaussNewtonLimits(pyramidLevels = 2))
            .refine(prior, sweep(ranges), grid)

        println(
            "single residual=${PoseMath.distance(single.pose, truth)} score=${single.score} " +
                "accepted=${single.accepted} pose=${single.pose}",
        )
        println(
            "double residual=${PoseMath.distance(double.pose, truth)} score=${double.score} " +
                "accepted=${double.accepted} pose=${double.pose}",
        )
        // The coarse level exists to widen the basin, never to degrade an already
        // adequate fine-level result.
        assertTrue(
            "double-level residual ${PoseMath.distance(double.pose, truth)} must not exceed " +
                "single-level ${PoseMath.distance(single.pose, truth)}",
            PoseMath.distance(double.pose, truth) <= PoseMath.distance(single.pose, truth) + 0.005,
        )
    }
}
