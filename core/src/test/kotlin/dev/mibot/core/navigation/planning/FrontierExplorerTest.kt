package dev.mibot.core.navigation.planning

import dev.mibot.core.navigation.mapping.GridCell
import dev.mibot.core.navigation.mapping.OccupancyGrid
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FrontierExplorerTest {

    /** Left free strip x0..8, unknown to the right. */
    private fun halfUnknownGrid(width: Int = 20, height: Int = 10, freeMaxX: Int = 8) =
        asciiGrid(
            *((0 until height).map {
                (0 until width).joinToString("") { x -> if (x <= freeMaxX) "." else "?" }
            }).toTypedArray(),
        )

    /**
     * Dense free map by default; [occupied] wins over [unknown], everything else
     * is FREE. Unlike ASCII rows this is readable for large maps with a handful
     * of walls and unknown pockets.
     */
    private fun buildGrid(
        width: Int,
        height: Int,
        resolutionM: Double = 0.1,
        occupied: (x: Int, y: Int) -> Boolean = { _, _ -> false },
        unknown: (x: Int, y: Int) -> Boolean = { _, _ -> false },
    ): OccupancyGrid {
        val payload = ByteArray(width * height)
        for (y in 0 until height) {
            for (x in 0 until width) {
                payload[y * width + x] = when {
                    occupied(x, y) -> OccupancyGrid.OCCUPIED_BYTE.toByte()
                    unknown(x, y) -> OccupancyGrid.UNKNOWN_BYTE.toByte()
                    else -> OccupancyGrid.FREE_BYTE.toByte()
                }
            }
        }
        return OccupancyGrid.fromInt8(payload, width, height, resolutionM)
    }

    @Test
    fun freeCellsAtTheUnknownBoundaryBecomeTheTarget() {
        val grid = halfUnknownGrid()
        val explorer = FrontierExplorer()
        val result = explorer.explore(
            grid,
            grid.poseAt(2, 5),
            FrontierOptions(countMapEdgesAsUnknown = false),
        )
        assertTrue(result is FrontierResult.Target)
        val target = (result as FrontierResult.Target).selected
        // Target = frontier cell nearest the cluster centroid, not nearest the robot.
        assertEquals(8, target.targetCell.x)
        assertTrue("centroid-nearest row of the column", target.targetCell.y in 4..5)
        assertTrue(target.reachable)
        // Only the free cells touching unknown are frontier cells: one column.
        assertEquals(10, target.cellCount)
        assertTrue(result.clusters.isNotEmpty())
    }

    @Test
    fun clustersSmallerThanTheMinimumAreIgnored() {
        val grid = asciiGrid(
            "???????",
            "???????",
            "???????",
            "???....", // y=4 row: free run of 4
            "???????",
            "???????",
            "???????",
        )
        // The free run's left end is adjacent to unknown, and so is every cell
        // above/below it; all four qualify as frontier cells.
        val explorer = FrontierExplorer()
        val bigEnough = explorer.explore(
            grid, grid.poseAt(5, 4),
            FrontierOptions(minClusterCells = 1, countMapEdgesAsUnknown = false),
        )
        assertTrue(bigEnough is FrontierResult.Target)

        val tooSmall = FrontierExplorer().explore(
            grid, grid.poseAt(5, 4),
            FrontierOptions(minClusterCells = 10, countMapEdgesAsUnknown = false),
        )
        assertTrue(tooSmall is FrontierResult.Complete)
        assertEquals(FrontierReason.ALL_CLUSTERS_EXCLUDED, tooSmall.reason)
    }

    @Test
    fun aSingleFreeCellIsAFrontierOnlyWhenMinimumAllowsIt() {
        val grid = asciiGrid(
            "???????",
            "???????",
            "???????",
            "???....",
            "???????",
            "???????",
            "???????",
        )
        val explorer = FrontierExplorer()
        val result = explorer.explore(
            grid, grid.poseAt(5, 4),
            FrontierOptions(minClusterCells = 1, countMapEdgesAsUnknown = false),
        )
        assertTrue(result is FrontierResult.Target)
    }

    @Test
    fun theDefaultMinimumDropsOneToThreeCellSlivers() {
        // A 1-cell unknown pocket with a wall on one side offers exactly three
        // frontier cells; an adjacent 2-cell pocket offers six. The default
        // minimum (4) must keep only the six-cell cluster.
        val grid = buildGrid(
            width = 12,
            height = 12,
            occupied = { x, y -> x == 1 && y == 5 },
            unknown = { x, y -> (x == 2 && y == 5) || (x == 8 && (y == 5 || y == 6)) },
        )
        val options = FrontierOptions(countMapEdgesAsUnknown = false, coverageCompleteFraction = 1.0)
        assertEquals(4, options.minClusterCells)

        val result = FrontierExplorer().explore(grid, grid.poseAt(5, 1), options)
        assertTrue(result is FrontierResult.Target)
        val selected = (result as FrontierResult.Target).selected
        assertEquals(6, selected.cellCount)
        assertTrue("the three-cell sliver must not survive", result.clusters.none { it.cellCount == 3 })

        val withSliver = FrontierExplorer().explore(
            grid, grid.poseAt(5, 1), options.copy(minClusterCells = 1),
        )
        assertTrue(withSliver is FrontierResult.Target)
        assertTrue(withSliver.clusters.any { it.cellCount == 3 })
    }

    @Test
    fun fullyObservedMapIsCoverageComplete() {
        val grid = asciiGrid(*Array(8) { ".".repeat(8) })
        val result = FrontierExplorer().explore(grid, grid.poseAt(4, 4))
        assertTrue(result is FrontierResult.Complete)
        assertEquals(FrontierReason.COVERAGE_COMPLETE, result.reason)
        assertEquals(1.0, result.observedFraction, 1e-9)
    }

    @Test
    fun mapWithOnlyWallsAndAPocketHasNoFrontierCells() {
        val grid = asciiGrid(
            "#######",
            "#######",
            "#######",
            "###?###",
            "#######",
            "#######",
            "#######",
        )
        val result = FrontierExplorer().explore(
            grid, grid.poseAt(3, 3),
            FrontierOptions(coverageCompleteFraction = 0.99, countMapEdgesAsUnknown = false),
        )
        assertTrue(result is FrontierResult.Complete)
        assertEquals(FrontierReason.NO_FRONTIER_CELLS, result.reason)
        assertTrue(result.observedFraction < 0.99)
    }

    @Test
    fun mapEdgesCountAsUnknownOnlyWhenConfigured() {
        // Free 12x12 map with a 2x2 unknown pocket in the middle.
        val rows = (0 until 12).map { rowIndex ->
            val y = 11 - rowIndex
            (0 until 12).joinToString("") { x ->
                if (x in 5..6 && y in 5..6) "?" else "."
            }
        }
        val grid = asciiGrid(*rows.toTypedArray())
        val withEdges = FrontierExplorer().explore(
            grid,
            grid.poseAt(0, 0),
            FrontierOptions(coverageCompleteFraction = 1.0, countMapEdgesAsUnknown = true),
        )
        assertTrue(withEdges is FrontierResult.Target)
        val edgeTarget = (withEdges as FrontierResult.Target).selected
        assertTrue(
            "the map border is the chosen frontier: ${edgeTarget.targetCell}",
            edgeTarget.targetCell.x == 0 || edgeTarget.targetCell.x == 11 ||
                edgeTarget.targetCell.y == 0 || edgeTarget.targetCell.y == 11,
        )

        val withoutEdges = FrontierExplorer().explore(
            grid,
            grid.poseAt(0, 0),
            FrontierOptions(coverageCompleteFraction = 1.0, countMapEdgesAsUnknown = false),
        )
        assertTrue(withoutEdges is FrontierResult.Target)
        val pocketTarget = (withoutEdges as FrontierResult.Target).selected
        assertTrue(
            "without border frontiers the pocket is what remains",
            pocketTarget.targetCell.x in 4..7 && pocketTarget.targetCell.y in 4..7,
        )
        assertTrue(
            "the border cluster must be closer than the pocket",
            edgeTarget.distanceM < pocketTarget.distanceM,
        )
    }

    @Test
    fun aFrontierBehindAWallIsUnreachableWithoutARouteHook() {
        // Full-height wall at x=8, frontier column at x=14 beyond it.
        val grid = asciiGrid(
            *Array(10) { "........#......?????" },
        )
        val result = FrontierExplorer().explore(
            grid,
            grid.poseAt(2, 5),
            FrontierOptions(countMapEdgesAsUnknown = false),
        )
        assertTrue(result is FrontierResult.Complete)
        assertEquals(FrontierReason.NONE_REACHABLE, result.reason)
        assertTrue("the cluster is reported, just unreachable", result.clusters.isNotEmpty())
        assertTrue(result.clusters.all { !it.reachable })
        assertEquals(1, result.diagnostics?.unreachableSkipped ?: -1)
    }

    @Test
    fun clearanceRadiusCanExcludeATargetTheChassisCannotStandAt() {
        // Free x0..8; unknown beyond x8; a wall row y=5 at x6..8 splits the
        // frontier column into two clusters, both hugging the wall.
        val rows = (0 until 10).map { rowIndex ->
            val y = 9 - rowIndex
            (0 until 15).joinToString("") { x ->
                when {
                    x <= 5 -> "."
                    x <= 8 && y == 5 -> "#"
                    x <= 8 -> "."
                    else -> "?"
                }
            }
        }
        val grid = asciiGrid(*rows.toTypedArray())
        val result = FrontierExplorer().explore(
            grid,
            grid.poseAt(2, 5),
            FrontierOptions(
                minClusterCells = 2,
                passabilityRadiusM = 0.6,
                countMapEdgesAsUnknown = false,
            ),
        )
        assertTrue(result is FrontierResult.Complete)
        assertEquals(FrontierReason.NONE_REACHABLE, result.reason)
        assertTrue(result.clusters.isNotEmpty())
        assertTrue(result.clusters.all { !it.reachable })
    }

    @Test
    fun invalidPoseIsReportedExplicitly() {
        val grid = halfUnknownGrid()
        val result = FrontierExplorer().explore(
            grid,
            dev.mibot.core.navigation.mapping.Pose2D(Double.NaN, 0.0, 0.0),
        )
        assertTrue(result is FrontierResult.Complete)
        assertEquals(FrontierReason.INVALID_POSE, result.reason)
        assertTrue(result.clusters.isEmpty())
    }

    @Test
    fun aNearerFrontierAcrossAWallScoresBelowAFartherOneOnTheSameSide() {
        // Robot at (2,15). A stub wall at x=5, y=6..24 hides an unknown pocket
        // 0.7 m away; reaching it means walking around the wall (~2 m of path).
        // An unknown pocket 1.1 m away at the top is on the open side.
        val grid = buildGrid(
            width = 60,
            height = 30,
            occupied = { x, y -> x == 5 && y in 6..24 },
            unknown = { x, y -> (x in 6..8 && y in 14..16) || (x in 0..3 && y in 27..28) },
        )
        val result = FrontierExplorer().explore(
            grid,
            grid.poseAt(2, 15),
            FrontierOptions(countMapEdgesAsUnknown = false, coverageCompleteFraction = 1.0),
        )
        assertTrue(result is FrontierResult.Target)
        val selected = (result as FrontierResult.Target).selected
        val acrossTheWall = result.clusters.first { it.targetCell == GridCell(9, 15) }
        assertTrue(
            "the wall-hidden frontier is nearer in a straight line",
            acrossTheWall.distanceM < selected.distanceM,
        )
        assertTrue(
            "but its path distance makes it worse: path ${acrossTheWall.score} vs ${selected.score}",
            acrossTheWall.score < selected.score,
        )
        assertEquals(GridCell(2, 26), selected.targetCell)
    }

    @Test
    fun aWallHuggingFrontierIsPulledBackOntoAStandableCell() {
        // Unknown pocket one cell above a wall: every frontier cell sits inside
        // the 0.2 m inflation ring, so the target must step back up to 3 cells.
        val grid = buildGrid(
            width = 12,
            height = 12,
            occupied = { x, y -> y == 5 && x in 0..6 },
            unknown = { x, y -> y == 6 && x in 3..5 },
        )
        val pitched = FrontierExplorer().explore(
            grid,
            grid.poseAt(1, 1),
            FrontierOptions(passabilityRadiusM = 0.2, countMapEdgesAsUnknown = false,
                coverageCompleteFraction = 1.0),
        )
        assertTrue(pitched is FrontierResult.Target)
        val selected = (pitched as FrontierResult.Target).selected
        assertEquals(FrontierReason.FOUND, pitched.reason)
        assertTrue(selected.reachable)
        assertTrue(
            "the fallback must leave the inflated ring: ${selected.targetCell}",
            selected.targetCell.y >= 8,
        )

        // Without inflation the same cluster keeps its wall-hugging target, so
        // the pull-back is what made it selectable.
        val unpitched = FrontierExplorer().explore(
            grid,
            grid.poseAt(1, 1),
            FrontierOptions(countMapEdgesAsUnknown = false, coverageCompleteFraction = 1.0),
        )
        assertTrue(unpitched is FrontierResult.Target)
        assertEquals(GridCell(4, 7), (unpitched as FrontierResult.Target).selected.targetCell)
    }

    @Test
    fun blacklistingBlocksTheTargetUntilItsCooldownExpires() {
        val grid = halfUnknownGrid()
        val options = FrontierOptions(countMapEdgesAsUnknown = false)
        var now = 1_000L
        val explorer = FrontierExplorer(clockMs = { now })
        val first = explorer.explore(grid, grid.poseAt(2, 5), options)
        assertTrue(first is FrontierResult.Target)
        val target = (first as FrontierResult.Target).selected
        explorer.blacklist(target.targetCell, now)

        val blocked = explorer.explore(grid, grid.poseAt(2, 5), options)
        assertTrue(blocked is FrontierResult.Complete)
        assertEquals(FrontierReason.NONE_REACHABLE, blocked.reason)
        assertEquals(1, blocked.diagnostics?.blacklisted ?: -1)

        now += FrontierExplorer.BLACKLIST_COOLDOWN_MS + 1L
        val released = explorer.explore(grid, grid.poseAt(2, 5), options)
        assertTrue("a one-failure entry expires on its own", released is FrontierResult.Target)
        assertTrue(explorer.blacklistEntries.isEmpty())
    }

    @Test
    fun blacklistedTargetIsReleasedWhenKnownFreeAreaGrowsFivePercent() {
        val options = FrontierOptions(countMapEdgesAsUnknown = false)
        val explorer = FrontierExplorer(clockMs = { 1_000L })
        val first = explorer.explore(halfUnknownGrid(), halfUnknownGrid().poseAt(2, 5))
        assertTrue(first is FrontierResult.Target)
        explorer.blacklist((first as FrontierResult.Target).selected.targetCell, 1_000L)
        assertTrue(
            explorer.explore(halfUnknownGrid(), halfUnknownGrid().poseAt(2, 5))
                is FrontierResult.Complete,
        )

        // Same map, more of it known: 9x10 free cells become 13x10 (+44%).
        val grown = halfUnknownGrid(freeMaxX = 12)
        val released = explorer.explore(grown, grown.poseAt(2, 5), options)
        assertTrue("new known area invalidates the failure", released is FrontierResult.Target)
        assertTrue(explorer.blacklistEntries.isEmpty())
    }

    @Test
    fun aSecondFailureMakesTheBlacklistPermanentUntilCleared() {
        val grid = halfUnknownGrid()
        val options = FrontierOptions(countMapEdgesAsUnknown = false)
        var now = 1_000L
        val explorer = FrontierExplorer(clockMs = { now })
        val target = (explorer.explore(grid, grid.poseAt(2, 5), options) as FrontierResult.Target).selected
        explorer.blacklist(target.targetCell, now)
        explorer.blacklist(target.targetCell, now)
        assertEquals(2, explorer.blacklistEntries.single().failCount)
        assertEquals(Long.MAX_VALUE, explorer.blacklistEntries.single().expiresAtMs)

        now += 10 * FrontierExplorer.BLACKLIST_COOLDOWN_MS
        val stillBlocked = explorer.explore(grid, grid.poseAt(2, 5), options)
        assertTrue(stillBlocked is FrontierResult.Complete)
        assertEquals(FrontierReason.NONE_REACHABLE, stillBlocked.reason)

        // New evidence does not release a two-failure entry either.
        val grown = halfUnknownGrid(freeMaxX = 16)
        explorer.explore(grown, grown.poseAt(2, 5), options)
        assertEquals(1, explorer.blacklistEntries.size)
        assertEquals(2, explorer.blacklistEntries.single().failCount)

        explorer.clearBlacklist()
        assertTrue(explorer.explore(grown, grown.poseAt(2, 5), options) is FrontierResult.Target)
        assertTrue(explorer.blacklistEntries.isEmpty())
    }
}
