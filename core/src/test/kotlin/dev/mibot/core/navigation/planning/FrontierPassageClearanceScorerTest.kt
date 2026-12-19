package dev.mibot.core.navigation.planning

import dev.mibot.core.navigation.mapping.GridCell
import dev.mibot.core.navigation.mapping.OccupancyGrid
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FrontierPassageClearanceScorerTest {

    @Test
    fun wideDoorwayOutranksEquidistantNarrowChairLegSlit() {
        val width = 40
        val height = 40
        val cells = ByteArray(width * height) { 0 } // FREE
        // Build a narrow 2-cell (0.10 m) slit around (10, 20) bounded by occupied walls at x=9 and x=11.
        for (y in 15..25) {
            cells[y * width + 9] = 100
            cells[y * width + 11] = 100
        }
        // Area around (30, 20) remains wide open (> 0.85 m).
        val grid = OccupancyGrid.fromInt8(
            width = width,
            height = height,
            resolutionM = 0.05,
            originXM = 0.0,
            originYM = 0.0,
            payload = cells,
        )

        val narrowCluster = FrontierCluster(
            clusterId = 1,
            cellCount = 10,
            targetCell = GridCell(10, 20),
            targetWorld = WorldPoint(0.50, 1.00),
            centroidWorld = WorldPoint(0.50, 1.00),
            distanceM = 1.0,
            score = 3.0,
            reachable = true,
            informationGain = 12,
        )
        val wideCluster = FrontierCluster(
            clusterId = 2,
            cellCount = 10,
            targetCell = GridCell(30, 20),
            targetWorld = WorldPoint(1.50, 1.00),
            centroidWorld = WorldPoint(1.50, 1.00),
            distanceM = 1.0,
            score = 3.0,
            reachable = true,
            informationGain = 12,
        )

        val ranked = FrontierPassageClearanceScorer.rank(grid, listOf(narrowCluster, wideCluster))
        assertEquals(2, ranked.size)
        assertEquals(2, ranked.first().cluster.clusterId)
        assertFalse(ranked.first().tightPassage)
        assertTrue(ranked.last().tightPassage)
        assertTrue(ranked.first().compositeScore > ranked.last().compositeScore)

        val summary = FrontierPassageClearanceScorer.diagnosticsSummary(ranked)
        assertTrue(summary.contains("candidates=2 tight=1 bestId=2"))
    }

    @Test
    fun dropsNanScoredClustersAndReturnsZeroWidthOnOccupiedOrOutOfBoundsCenter() {
        val width = 20
        val height = 20
        val cells = ByteArray(width * height) { 0 }
        cells[10 * width + 10] = 100 // OCCUPIED center
        val grid = OccupancyGrid.fromInt8(width, height, 0.05, 0.0, 0.0, cells)

        assertEquals(0.0 to 0.0, FrontierPassageClearanceScorer.measurePassageWidth(grid, 10, 10))
        assertEquals(0.0 to 0.0, FrontierPassageClearanceScorer.measurePassageWidth(grid, -1, 5))

        val nanCluster = FrontierCluster(
            clusterId = 9,
            cellCount = 8,
            targetCell = GridCell(5, 5),
            targetWorld = WorldPoint(0.25, 0.25),
            centroidWorld = WorldPoint(0.25, 0.25),
            distanceM = 0.5,
            score = Double.NaN,
            reachable = true,
            informationGain = 10,
        )
        val validCluster = nanCluster.copy(clusterId = 10, score = 2.0)

        val ranked = FrontierPassageClearanceScorer.rank(grid, listOf(nanCluster, validCluster))
        assertEquals(1, ranked.size)
        assertEquals(10, ranked.first().cluster.clusterId)
    }
}
