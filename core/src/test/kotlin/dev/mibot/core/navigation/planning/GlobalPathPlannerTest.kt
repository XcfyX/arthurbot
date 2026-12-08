package dev.mibot.core.navigation.planning

import dev.mibot.core.navigation.mapping.GridCell
import dev.mibot.core.navigation.mapping.GridCellState
import dev.mibot.core.navigation.mapping.OccupancyGrid
import dev.mibot.core.navigation.mapping.Pose2D
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sqrt

class GlobalPathPlannerTest {

    private val planner = GlobalPathPlanner()

    private fun freeGrid(width: Int, height: Int, occupied: Set<Pair<Int, Int>> = emptySet()): OccupancyGrid {
        val rows = (0 until height).map { rowIndex ->
            val y = height - 1 - rowIndex
            (0 until width).joinToString("") { x ->
                if (occupied.contains(x to y)) "#" else "."
            }
        }
        return asciiGrid(*rows.toTypedArray())
    }

    private fun noInflation(radiusM: Double = 0.0) = PlanOptions(robotRadiusM = radiusM)

    private fun success(result: PlanResult): PlanResult.Success {
        assertTrue("expected success, got $result", result is PlanResult.Success)
        return result as PlanResult.Success
    }

    private fun failure(result: PlanResult): PlanResult.Failure {
        assertTrue("expected failure, got $result", result is PlanResult.Failure)
        return result as PlanResult.Failure
    }

    private fun assertAllWaypointsFree(grid: OccupancyGrid, result: PlanResult.Success) {
        for (waypoint in result.waypoints) {
            assertEquals(
                "waypoint ${waypoint.cellX},${waypoint.cellY} is not FREE",
                GridCellState.FREE,
                grid.stateAt(waypoint.cellX, waypoint.cellY),
            )
        }
    }

    @Test
    fun openFieldPlansStraightPathBetweenCells() {
        val grid = freeGrid(12, 8)
        val start = grid.poseAt(1, 3)
        val goal = grid.cellWorld(10, 3)
        val result = success(planner.plan(grid, start, goal, noInflation()))

        assertEquals(1, result.waypoints.first().cellX)
        assertEquals(3, result.waypoints.first().cellY)
        assertEquals(10, result.waypoints.last().cellX)
        assertEquals(3, result.waypoints.last().cellY)
        assertTrue(result.pathLengthM > 0.0)
        assertAllWaypointsFree(grid, result)
    }

    @Test
    fun goalEqualsStartReturnsSingleWaypoint() {
        val grid = freeGrid(8, 8)
        val start = grid.poseAt(4, 4)
        val result = success(planner.plan(grid, start, grid.cellWorld(4, 4), noInflation()))
        assertEquals(1, result.waypoints.size)
        assertEquals(0.0, result.pathLengthM, 1e-9)
        assertEquals(0, result.expandedCells)
    }

    @Test
    fun distanceFieldCountsOrthogonalAndDiagonalStepsInMetres() {
        val grid = freeGrid(10, 10)
        val costmap = PlanCostmapBuilder.build(
            grid, 0.0, emptyList(), InflationMode.HARD, 0.0, 0.0,
        )
        val field = planner.computeDistanceField(costmap, GridCell(0, 0))

        assertEquals(0.0, field[0 * 10 + 0].toDouble(), 1e-6)
        assertEquals(0.3, field[0 * 10 + 3].toDouble(), 1e-5)
        assertEquals(3 * 0.1 * sqrt(2.0), field[3 * 10 + 3].toDouble(), 1e-4)
        assertTrue(field.all { it.isFinite() })
    }

    @Test
    fun distanceFieldKeepsCellsBehindAWallAtInfinity() {
        // Full-height wall at x=4: nothing on the right can be reached.
        val grid = freeGrid(10, 6, occupied = (0 until 6).map { 4 to it }.toSet())
        val costmap = PlanCostmapBuilder.build(
            grid, 0.0, emptyList(), InflationMode.HARD, 0.0, 0.0,
        )
        val field = planner.computeDistanceField(costmap, GridCell(1, 3))

        assertTrue(field[3 * 10 + 1].isFinite())
        assertTrue("wall is not traversable", field[3 * 10 + 4].isInfinite())
        assertTrue("neither is anything behind it", field[3 * 10 + 8].isInfinite())
    }

    @Test
    fun distanceFieldWalksAroundAGapInsteadOfThroughAWall() {
        // Wall at x=6 for y=1..5; only the y=0 row connects the two halves.
        val grid = freeGrid(12, 6, occupied = (1..5).map { 6 to it }.toSet())
        val costmap = PlanCostmapBuilder.build(
            grid, 0.0, emptyList(), InflationMode.HARD, 0.0, 0.0,
        )
        val field = planner.computeDistanceField(costmap, GridCell(0, 3))

        val detour = field[3 * 12 + 11].toDouble()
        val straightLine = 11 * 0.1
        assertTrue("the gap costs extra distance: $detour", detour > straightLine)
        assertTrue("but the route exists", detour.isFinite())
    }

    @Test
    fun distanceFieldSeedsAnUnknownStartCell() {
        // The mapper never writes the chassis' own cell, so the start may be
        // UNKNOWN while the cell beside it is FREE.
        val grid = asciiGrid(
            ".....",
            ".....",
            "..?..",
            ".....",
            ".....",
        )
        val costmap = PlanCostmapBuilder.build(
            grid, 0.0, emptyList(), InflationMode.HARD, 0.0, 0.0,
        )
        val field = planner.computeDistanceField(costmap, GridCell(2, 2))

        assertEquals(0.0, field[2 * 5 + 2].toDouble(), 1e-6)
        assertEquals(0.1, field[1 * 5 + 2].toDouble(), 1e-5)
    }

    @Test
    fun obstacleRingIsUnreachableFromInside() {
        val size = 15
        val ringMin = 4
        val ringMax = 10
        val rows = (0 until size).map { rowIndex ->
            val y = size - 1 - rowIndex
            (0 until size).joinToString("") { x ->
                val onRing = x in ringMin..ringMax && y in ringMin..ringMax &&
                    (x == ringMin || x == ringMax || y == ringMin || y == ringMax)
                if (onRing) "#" else "."
            }
        }
        val grid = asciiGrid(*rows.toTypedArray())
        val result = failure(
            planner.plan(grid, grid.poseAt(7, 7), grid.cellWorld(13, 7), noInflation()),
        )
        assertEquals(PlanErrorCode.UNREACHABLE, result.code)
        assertTrue(result.detail.contains("没有可通行路径"))
    }

    @Test
    fun ringInteriorGoalIsReachableFromInside() {
        val size = 15
        val ringMin = 4
        val ringMax = 10
        val rows = (0 until size).map { rowIndex ->
            val y = size - 1 - rowIndex
            (0 until size).joinToString("") { x ->
                val onRing = x in ringMin..ringMax && y in ringMin..ringMax &&
                    (x == ringMin || x == ringMax || y == ringMin || y == ringMax)
                if (onRing) "#" else "."
            }
        }
        val grid = asciiGrid(*rows.toTypedArray())
        val result = success(
            planner.plan(grid, grid.poseAt(6, 6), grid.cellWorld(8, 8), noInflation()),
        )
        assertAllWaypointsFree(grid, result)
    }

    @Test
    fun narrowCorridorPassesOnlyWhenWiderThanRobotDiameter() {
        // Band y=6..10 is 0.5 m wide; radius 0.2 m leaves one clear row (y=8).
        val wide = corridorGrid(width = 20, height = 13, wallYs = listOf(5, 11))
        val wideResult = success(
            planner.plan(wide, wide.poseAt(1, 8), wide.cellWorld(18, 8),
                PlanOptions(robotRadiusM = 0.2)),
        )
        assertAllWaypointsFree(wide, wideResult)

        // Left room x0..8 and right room x15..23 are joined only by a 3-cell
        // neck (x9..14, y7..9) cut through a full-height wall. The same radius
        // inflates the neck shut; the goal sits in the wide room, not in it.
        val neck = neckGrid(width = 24, height = 16, neckX = 9..14, neckYs = 7..9)
        val narrowResult = failure(
            planner.plan(neck, neck.poseAt(2, 8), neck.cellWorld(21, 8),
                PlanOptions(robotRadiusM = 0.2)),
        )
        assertEquals(PlanErrorCode.UNREACHABLE, narrowResult.code)

        // Proves the failure is the inflation layer, not a missing route.
        val withoutInflation = success(
            planner.plan(neck, neck.poseAt(2, 8), neck.cellWorld(21, 8), noInflation()),
        )
        assertAllWaypointsFree(neck, withoutInflation)
    }

    @Test
    fun softInflationModePenalizesWithoutBlocking() {
        val narrow = corridorGrid(width = 20, height = 13, wallYs = listOf(6, 10))
        val soft = success(
            planner.plan(narrow, narrow.poseAt(1, 8), narrow.cellWorld(18, 8),
                PlanOptions(robotRadiusM = 0.2, inflationMode = InflationMode.SOFT)),
        )
        assertAllWaypointsFree(narrow, soft)
    }

    @Test
    fun deadEndEscapeUsesTheOnlyOpening() {
        val width = 17
        val height = 9
        val occupied = HashSet<Pair<Int, Int>>()
        for (x in 0 until width) {
            occupied.add(x to 0)
            occupied.add(x to height - 1)
        }
        for (y in 0 until height) {
            occupied.add(0 to y)
            occupied.add(width - 1 to y)
        }
        // Inner box x=2..14, y=2..6 with a single opening at (2,4).
        for (x in 2..14) {
            occupied.add(x to 2)
            occupied.add(x to 6)
        }
        for (y in 2..6) {
            occupied.add(2 to y)
            occupied.add(14 to y)
        }
        occupied.remove(2 to 4)
        val grid = freeGrid(width, height, occupied)
        // Robot inside the inner room; the only opening is cell (2,4).
        // Smoothing is off so every traversed cell stays in the waypoint list.
        val options = PlanOptions(robotRadiusM = 0.0, smoothPath = false)
        val result = success(planner.plan(grid, grid.poseAt(8, 4), grid.cellWorld(15, 4), options))
        assertTrue(
            "path must leave through the single opening",
            result.waypoints.any { it.cellX == 2 && it.cellY == 4 },
        )
        assertAllWaypointsFree(grid, result)
    }

    @Test
    fun occupiedGoalIsRejectedAndNeverSnappedToAFreeCell() {
        val grid = freeGrid(10, 10, occupied = setOf(5 to 5))
        val result = failure(planner.plan(grid, grid.poseAt(1, 1), grid.cellWorld(5, 5), noInflation()))
        assertEquals(PlanErrorCode.GOAL_IN_OBSTACLE, result.code)
        assertFalse("a rejected goal must not return a path", result.code == PlanErrorCode.UNREACHABLE)
    }

    @Test
    fun unknownGoalIsRejectedUnlessUnknownTraversalIsExplicit() {
        // Free x0..8, unknown x9..14.
        val rows = (0 until 10).map { rowIndex ->
            val y = 9 - rowIndex
            (0 until 15).joinToString("") { x -> if (x <= 8) "." else "?" }
        }
        val grid = asciiGrid(*rows.toTypedArray())
        val strict = failure(planner.plan(grid, grid.poseAt(2, 5), grid.cellWorld(12, 5), noInflation()))
        assertEquals(PlanErrorCode.GOAL_UNKNOWN, strict.code)

        val permissive = success(
            planner.plan(grid, grid.poseAt(2, 5), grid.cellWorld(12, 5),
                PlanOptions(robotRadiusM = 0.0, unknownTraversable = true)),
        )
        assertEquals(12, permissive.waypoints.last().cellX)
    }

    @Test
    fun startInOccupiedCellIsRejected() {
        val grid = freeGrid(10, 10, occupied = setOf(2 to 2))
        val result = failure(planner.plan(grid, grid.poseAt(2, 2), grid.cellWorld(8, 8), noInflation()))
        assertEquals(PlanErrorCode.START_IN_OBSTACLE, result.code)
    }

    @Test
    fun unknownStartIsRejectedWhenNotAllowed() {
        val rows = (0 until 10).map { rowIndex ->
            val y = 9 - rowIndex
            (0 until 15).joinToString("") { x -> if (x <= 8) "." else "?" }
        }
        val grid = asciiGrid(*rows.toTypedArray())
        val result = failure(
            planner.plan(grid, grid.poseAt(12, 5), grid.cellWorld(2, 5),
                PlanOptions(robotRadiusM = 0.0, allowUnknownStart = false)),
        )
        assertEquals(PlanErrorCode.START_UNKNOWN, result.code)
    }

    @Test
    fun unknownStartIsNotAutomaticallyTraversable() {
        // Free x0..8, unknown x9..14. The robot pose is in an unobserved cell.
        val rows = (0 until 10).map { rowIndex ->
            val y = 9 - rowIndex
            (0 until 15).joinToString("") { x -> if (x <= 8) "." else "?" }
        }
        val grid = asciiGrid(*rows.toTypedArray())

        // Default options must fail closed; the previous default silently exempted
        // an unobserved start cell from the UNKNOWN rule.
        val default = failure(
            planner.plan(grid, grid.poseAt(9, 5), grid.cellWorld(2, 5),
                PlanOptions(robotRadiusM = 0.0)),
        )
        assertEquals(PlanErrorCode.START_UNKNOWN, default.code)

        // The exemption remains available, but only as a deliberate opt-in.
        val explicit = success(
            planner.plan(grid, grid.poseAt(9, 5), grid.cellWorld(2, 5),
                PlanOptions(robotRadiusM = 0.0, allowUnknownStart = true)),
        )
        assertEquals(2, explicit.waypoints.last().cellX)
    }

    @Test
    fun goalOutsideTheGridIsOutOfBounds() {
        val grid = freeGrid(10, 10)
        val result = failure(planner.plan(grid, grid.poseAt(1, 1), WorldPoint(5.0, 0.5), noInflation()))
        assertEquals(PlanErrorCode.OUT_OF_BOUNDS, result.code)
    }

    @Test
    fun nonFiniteCoordinatesAreInvalidRequests() {
        val grid = freeGrid(10, 10)
        val result = failure(
            planner.plan(grid, Pose2D(Double.NaN, 0.5, 0.0), grid.cellWorld(8, 8), noInflation()),
        )
        assertEquals(PlanErrorCode.INVALID_REQUEST, result.code)
        assertEquals(0, result.expandedCells)
    }

    @Test
    fun expansionCapFailsWithLimitCodeInsteadOfPartialPath() {
        val grid = freeGrid(30, 20)
        val result = failure(
            planner.plan(grid, grid.poseAt(1, 1), grid.cellWorld(28, 18),
                PlanOptions(robotRadiusM = 0.0, limits = PlanLimits(maxExpandedCells = 3))),
        )
        assertEquals(PlanErrorCode.NO_PATH_WITHIN_LIMITS, result.code)
        assertTrue("the cap must stop the search early", result.expandedCells >= 3)
    }

    @Test
    fun dynamicOverlayCellsBecomeImpassableWithoutTouchingTheGrid() {
        val grid = freeGrid(20, 11)
        val overlay = (1..9).map { y -> GridCell(9, y) }
        val result = success(
            planner.plan(grid, grid.poseAt(1, 5), grid.cellWorld(18, 5),
                PlanOptions(robotRadiusM = 0.0), overlay),
        )
        for (waypoint in result.waypoints) {
            assertFalse(
                "path must not cross a dynamic obstacle cell",
                overlay.contains(GridCell(waypoint.cellX, waypoint.cellY)),
            )
        }
        // The persistent grid is unchanged: the overlay is a per-call view.
        for (cell in overlay) {
            assertEquals(GridCellState.FREE, grid.stateAt(cell.x, cell.y))
        }
    }

    @Test
    fun cornerCuttingIsRefusedByDefault() {
        val grid = asciiGrid(
            "#####",
            "#####",
            "#####",
            "#.###",
            ".####",
        )
        // (0,0) and (1,1) are the only free cells; both orthogonal neighbours are walls.
        val blocked = failure(planner.plan(grid, grid.poseAt(0, 0), grid.cellWorld(1, 1), noInflation()))
        assertEquals(PlanErrorCode.UNREACHABLE, blocked.code)

        val cutting = success(
            planner.plan(grid, grid.poseAt(0, 0), grid.cellWorld(1, 1),
                PlanOptions(robotRadiusM = 0.0, noCornerCutting = false)),
        )
        assertEquals(1, cutting.waypoints.last().cellX)
        assertEquals(1, cutting.waypoints.last().cellY)
    }

    @Test
    fun fourConnectedModeStillFindsAnOpenRoute() {
        val grid = freeGrid(12, 8)
        val result = success(
            planner.plan(grid, grid.poseAt(1, 3), grid.cellWorld(10, 3),
                PlanOptions(robotRadiusM = 0.0, allowDiagonalMoves = false)),
        )
        assertEquals(10, result.waypoints.last().cellX)
        assertEquals(3, result.waypoints.last().cellY)
    }

    @Test
    fun smoothingKeepsEverySegmentCollisionFree() {
        // L-shaped obstacle forces a bend; smoothing must not cut the corner.
        val grid = freeGrid(
            14, 10,
            occupied = (0..6).map { y -> 6 to y }.toSet(),
        )
        val result = success(
            planner.plan(grid, grid.poseAt(2, 0), grid.cellWorld(12, 8), noInflation()),
        )
        assertTrue("smoothing should remove some bends", result.waypoints.size >= 2)
        val blocked = (0..6).map { y -> GridCell(6, y) }.toSet()
        var previous = result.waypoints.first()
        for (waypoint in result.waypoints.drop(1)) {
            val steps = 16
            for (step in 1 until steps) {
                val u = step.toDouble() / steps
                val x = previous.xM + (waypoint.xM - previous.xM) * u
                val y = previous.yM + (waypoint.yM - previous.yM) * u
                val cell = grid.worldToCell(x, y)
                assertNotNull(cell)
                assertFalse(
                    "smoothed segment crosses an obstacle at $cell",
                    blocked.contains(cell),
                )
            }
            previous = waypoint
        }
    }

    @Test
    fun softModeKeepsAOneCellHardStandoff() {
        // Two-row tunnel (y=4,5) between two rooms. Every tunnel row touches a
        // wall, so SOFT mode's default one-cell standoff floor leaves no
        // traversable cell: the cost ring may never be the only thing keeping a
        // plan off an obstacle.
        val tunnel = neckGrid(width = 20, height = 9, neckX = 8..11, neckYs = 4..5)
        val sealed = failure(
            planner.plan(
                tunnel, tunnel.poseAt(2, 4), tunnel.cellWorld(17, 4),
                PlanOptions(robotRadiusM = 0.1, inflationMode = InflationMode.SOFT),
            ),
        )
        assertEquals(PlanErrorCode.UNREACHABLE, sealed.code)

        // The floor is a floor, not a hidden HARD radius: opting out restores the
        // old cost-only behaviour for a caller that knowingly squeezes through.
        val squeezable = success(
            planner.plan(
                tunnel, tunnel.poseAt(2, 4), tunnel.cellWorld(17, 4),
                PlanOptions(
                    robotRadiusM = 0.1,
                    inflationMode = InflationMode.SOFT,
                    softHardFloorCells = 0,
                ),
            ),
        )
        assertAllWaypointsFree(tunnel, squeezable)
        assertTrue(
            "the opt-out must actually use the two-row tunnel",
            squeezable.waypoints.any { it.cellY == 4 || it.cellY == 5 },
        )
    }

    @Test
    fun softSmoothingDoesNotCutThroughThePenaltyRing() {
        // Stub wall: the route has to go around its top edge. Without a cost
        // check the greedy string pull draws a straight line that grazes the
        // penalty ring A* paid to avoid.
        val grid = stubWallGrid(width = 32, height = 22, wallX = 16, wallTopY = 10)
        val options = PlanOptions(
            robotRadiusM = 0.1,
            inflationMode = InflationMode.SOFT,
            softInflationRadiusM = 0.3,
            softCostWeight = 5.0,
            startExemptFromInflation = false,
        )
        val raw = success(planner.plan(grid, grid.poseAt(2, 2), grid.cellWorld(30, 2), options.copy(smoothPath = false)))
        val smoothed = success(planner.plan(grid, grid.poseAt(2, 2), grid.cellWorld(30, 2), options))
        assertTrue("the geometry must offer a shortcut to reject", smoothed.waypoints.size < raw.waypoints.size)

        val penalty = costmapFor(grid, options).penalty
        assertNotNull("SOFT mode must produce a penalty field", penalty)
        val field = penalty!!
        fun maxPenalty(result: PlanResult.Success): Float =
            sampledCells(result).maxOf { field[it.y * grid.width + it.x] }

        // A* with a steep weight routes outside the ring; the raw path proves it.
        assertEquals(1.0f, maxPenalty(raw), 1e-6f)
        // Smoothing must not trade that clearance away for a shorter line.
        assertEquals("cost-aware smoothing entered the SOFT penalty ring", 1.0f, maxPenalty(smoothed), 1e-6f)

        // Documents the defect: pure geometric string pulling does cut the ring,
        // which is exactly the "planned cost thrown away" behaviour B2b-09 flags.
        val geometric = success(
            planner.plan(grid, grid.poseAt(2, 2), grid.cellWorld(30, 2),
                options.copy(costAwareSmoothing = false)),
        )
        assertTrue(
            "geometric-only smoothing is expected to graze the ring",
            maxPenalty(geometric) > 1.0f,
        )
    }

    @Test
    fun hardSmoothingDoesNotCutTheInflationRing() {
        // Same stub wall under HARD inflation: no smoothed segment may pass
        // inside the robot-radius standoff. Line of sight has to reject it, not
        // only the obstacle cell itself.
        val grid = stubWallGrid(width = 32, height = 22, wallX = 16, wallTopY = 10)
        val options = PlanOptions(
            robotRadiusM = 0.2,
            inflationMode = InflationMode.HARD,
            startExemptFromInflation = false,
        )
        val result = success(planner.plan(grid, grid.poseAt(2, 2), grid.cellWorld(30, 2), options))
        val costmap = costmapFor(grid, options)
        for (cell in sampledCells(result)) {
            val index = cell.y * grid.width + cell.x
            assertFalse("smoothed segment is inside the HARD standoff at $cell", costmap.inflated[index])
            assertFalse("smoothed segment crosses an obstacle at $cell", costmap.lethal[index])
        }
    }

    @Test
    fun hardModeSmoothingIsUnchangedByTheCostAwareFlag() {
        // HARD mode has no penalty field, so the new cost check must be a no-op
        // there: the old and new smoothing agree cell for cell.
        val grid = stubWallGrid(width = 32, height = 22, wallX = 16, wallTopY = 10)
        val base = PlanOptions(robotRadiusM = 0.2, startExemptFromInflation = false)
        val costAware = success(planner.plan(grid, grid.poseAt(2, 2), grid.cellWorld(30, 2), base))
        val geometric = success(
            planner.plan(grid, grid.poseAt(2, 2), grid.cellWorld(30, 2), base.copy(costAwareSmoothing = false)),
        )
        assertEquals(
            geometric.waypoints.map { it.cellX to it.cellY },
            costAware.waypoints.map { it.cellX to it.cellY },
        )
    }

    @Test
    fun negativeSoftHardFloorIsAnInvalidRequest() {
        val grid = freeGrid(10, 10)
        val result = failure(
            planner.plan(grid, grid.poseAt(1, 1), grid.cellWorld(8, 8),
                PlanOptions(robotRadiusM = 0.0, softHardFloorCells = -1)),
        )
        assertEquals(PlanErrorCode.INVALID_REQUEST, result.code)
    }

    /** Merged costmap for assertions; only valid for options without a start exemption. */
    private fun costmapFor(grid: OccupancyGrid, options: PlanOptions): PlanCostmap {
        assertFalse("costmapFor needs startExemptFromInflation = false", options.startExemptFromInflation)
        return PlanCostmapBuilder.build(
            grid = grid,
            robotRadiusM = options.robotRadiusM,
            overlay = emptyList(),
            mode = options.inflationMode,
            softRadiusM = options.softInflationRadiusM,
            softCostWeight = options.softCostWeight,
            softHardFloorCells = options.softHardFloorCells,
        )
    }

    /** Cells the smoother validates: quarter-cell steps between waypoint centres. */
    private fun sampledCells(result: PlanResult.Success, stepsPerCell: Int = 4): List<GridCell> {
        val out = ArrayList<GridCell>()
        fun add(cellX: Int, cellY: Int) {
            val cell = GridCell(cellX, cellY)
            if (out.isEmpty() || out.last() != cell) out.add(cell)
        }
        var previous = result.waypoints.first()
        add(previous.cellX, previous.cellY)
        for (waypoint in result.waypoints.drop(1)) {
            val steps = max(abs(waypoint.cellX - previous.cellX), abs(waypoint.cellY - previous.cellY)) * stepsPerCell
            for (step in 1..steps) {
                val u = step.toDouble() / steps
                val x = (previous.cellX + (waypoint.cellX - previous.cellX) * u).roundToInt()
                val y = (previous.cellY + (waypoint.cellY - previous.cellY) * u).roundToInt()
                add(x, y)
            }
            previous = waypoint
        }
        return out
    }

    private fun stubWallGrid(width: Int, height: Int, wallX: Int, wallTopY: Int): OccupancyGrid {
        val occupied = (0..wallTopY).map { y -> wallX to y }.toSet()
        return freeGrid(width, height, occupied)
    }

    private fun corridorGrid(width: Int, height: Int, wallYs: List<Int>): OccupancyGrid {
        val rows = (0 until height).map { rowIndex ->
            val y = height - 1 - rowIndex
            (0 until width).joinToString("") { x ->
                if (wallYs.contains(y)) "#" else "."
            }
        }
        return asciiGrid(*rows.toTypedArray())
    }

    private fun neckGrid(width: Int, height: Int, neckX: IntRange, neckYs: IntRange): OccupancyGrid {
        val occupied = HashSet<Pair<Int, Int>>()
        for (x in neckX) {
            for (y in 0 until height) {
                if (y !in neckYs) occupied.add(x to y)
            }
        }
        return freeGrid(width, height, occupied)
    }
}
