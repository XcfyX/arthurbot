package dev.mibot.runtime.navigation

import dev.mibot.core.navigation.facade.GridSnapshot
import dev.mibot.core.navigation.mapping.GridCell
import dev.mibot.core.navigation.mapping.OccupancyGrid
import dev.mibot.core.navigation.mapping.Pose2D
import dev.mibot.core.navigation.planning.PlannedWaypoint
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** WP-B2 committed-target helpers: swept-clear release, pruned waypoint pickup, no-progress. */
class ExplorePathPlanTest {

    private fun grid(vararg freeOverrides: Pair<Int, Int>, extraUnknown: List<Pair<Int, Int>> = emptyList()): GridSnapshot {
        val w = 21
        val h = 21
        val cells = ByteArray(w * h) { OccupancyGrid.FREE_BYTE.toByte() }
        for ((x, y) in freeOverrides) cells[y * w + x] = OccupancyGrid.FREE_BYTE.toByte()
        for ((x, y) in extraUnknown) cells[y * w + x] = OccupancyGrid.UNKNOWN_BYTE.toByte()
        return GridSnapshot(w, h, 0.1, -1.05, -1.05, 0.0, 0L, cells)
    }

    @Test fun `a goal area with fewer than 4 frontier cells is swept clear`() {
        // Fully free map: the only frontier cells are the outer border, far outside the
        // 5-cell radius around the goal, so the goal itself is clear.
        val cleared = grid(extraUnknown = emptyList())
        assertTrue(ExplorePathMath.sweptClear(cleared, GridCell(10, 10)))
        // Make exactly 4 frontier cells around the goal: an UNKNOWN hole's four FREE
        // neighbours become frontier cells inside the radius.
        val notCleared = grid(extraUnknown = listOf(12 to 10))
        assertFalse(ExplorePathMath.sweptClear(notCleared, GridCell(10, 10)))
        assertEquals(4, ExplorePathMath.frontierCellsNear(notCleared, GridCell(10, 10)))
    }

    @Test fun `frontier cells outside the 5 cell radius do not count`() {
        // UNKNOWN hole at (18,10) is 8 cells away from the goal: its FREE neighbours are
        // frontier cells, but outside the 500 mm sweep-clear radius.
        val farHole = grid(extraUnknown = listOf(18 to 10))
        assertTrue(ExplorePathMath.sweptClear(farHole, GridCell(10, 10)))
    }

    @Test fun `the next pruned waypoint uses 250 mm intermediate and 300 mm final radius`() {
        val path = listOf(
            PlannedWaypoint(0.30, 0.0, 0, 0),
            PlannedWaypoint(1.00, 0.0, 0, 0),
        )
        assertEquals(0, ExplorePathMath.nextWaypointIndex(path, Pose2D.IDENTITY))
        // The only remaining waypoint is the goal at 280 mm: inside the 300 mm final radius.
        val onlyGoal = listOf(PlannedWaypoint(0.28, 0.0, 0, 0))
        assertNull(ExplorePathMath.nextWaypointIndex(onlyGoal, Pose2D.IDENTITY))
    }

    @Test fun `remaining path length walks the pruned corners from the current pose`() {
        val path = listOf(
            PlannedWaypoint(2.0, 0.0, 0, 0),
            PlannedWaypoint(2.0, 2.0, 0, 0),
        )
        assertEquals(4.0, ExplorePathMath.remainingPathM(path, 0, Pose2D.IDENTITY), 1e-9)
        assertEquals(2.0 * Math.sqrt(2.0), ExplorePathMath.remainingPathM(path, 1, Pose2D.IDENTITY), 1e-9)
    }

    @Test fun `no progress needs two move steps or 20 s plus a 150 mm shortfall`() {
        val target = ActiveTarget(
            goalCell = GridCell(10, 10),
            goalWorld = dev.mibot.core.navigation.planning.WorldPoint(0.0, 0.0),
            lockedAtMs = 0L,
            lockedRemainingPathM = 3.0,
            waypoints = emptyList(),
            wpIndex = 0,
            moveStepsTaken = 2,
            bestRemainingPathM = 2.9,
        )
        assertTrue("2 steps and only 100 mm shrink", ExplorePathMath.noProgress(target, 1_000L))
        target.bestRemainingPathM = 2.6
        assertFalse("2 steps and 400 mm shrink", ExplorePathMath.noProgress(target, 1_000L))
        target.bestRemainingPathM = 2.9
        assertTrue("20 s even without two move steps",
            ExplorePathMath.noProgress(target.copy(moveStepsTaken = 1), 20_000L))
        assertFalse("not enough time and not enough steps",
            ExplorePathMath.noProgress(target.copy(moveStepsTaken = 1), 10_000L))
    }

    @Test fun `a second real failure cannot pre-empt a physically arrived goal`() {
        // The step that ended the segment is the second consecutive real failure, but the post-step
        // pose is inside the 300 mm arrival radius: arrival wins and the target is not blacklisted.
        assertEquals(
            TargetRelease.ARRIVED,
            stepEndRelease(segmentEnd = TargetRelease.ARRIVED, failuresAtMax = true),
        )
        assertFalse(TargetRelease.ARRIVED.blacklistsTarget)
    }

    @Test fun `a second real failure cannot pre-empt an already swept-clear goal`() {
        assertEquals(
            TargetRelease.SWEPT_CLEAR,
            stepEndRelease(segmentEnd = TargetRelease.SWEPT_CLEAR, failuresAtMax = true),
        )
        assertFalse(TargetRelease.SWEPT_CLEAR.blacklistsTarget)
    }

    @Test fun `two real failures release only when no segment-end verdict fired`() {
        assertEquals(
            TargetRelease.FAILED_TWICE,
            stepEndRelease(segmentEnd = null, failuresAtMax = true),
        )
        assertTrue(TargetRelease.FAILED_TWICE.blacklistsTarget)
        assertNull("one real failure keeps the target committed",
            stepEndRelease(segmentEnd = null, failuresAtMax = false))
        assertEquals("a failure verdict still takes precedence over the fallback",
            TargetRelease.NO_PROGRESS,
            stepEndRelease(segmentEnd = TargetRelease.NO_PROGRESS, failuresAtMax = true))
        assertEquals(TargetRelease.UNREACHABLE,
            stepEndRelease(segmentEnd = TargetRelease.UNREACHABLE, failuresAtMax = true))
        assertTrue(TargetRelease.UNREACHABLE.blacklistsTarget)
        assertTrue(TargetRelease.NO_PROGRESS.blacklistsTarget)
    }

    @Test fun `a MOVE-end wait accepts the first poll that advances acceptedSweeps`() = runBlocking {
        var calls = 0
        val wait = awaitAcceptedSweepAdvance(baseline = 7L, polls = 5, pollMs = 1L) {
            calls++
            LidarMapInfo(acceptedSweeps = if (calls >= 2) 8L else 7L, scanFresh = true)
        }
        assertTrue(wait.accepted)
        assertEquals(8L, wait.lastAcceptedSweeps)
        assertEquals(2, wait.pollsUsed)
    }

    @Test fun `a MOVE-end wait that never advances reports the timeout and the stale scan`() = runBlocking {
        val wait = awaitAcceptedSweepAdvance(baseline = 7L, polls = 5, pollMs = 1L) {
            LidarMapInfo(acceptedSweeps = 7L, scanFresh = false)
        }
        assertFalse(wait.accepted)
        assertEquals("the whole 5-poll budget was used", 5, wait.pollsUsed)
        assertEquals(7L, wait.lastAcceptedSweeps)
        assertEquals(false, wait.lastScanFresh)
    }

    @Test fun `a MOVE-end wait without any readable info is a timeout, not a zero-sweep claim`() = runBlocking {
        val wait = awaitAcceptedSweepAdvance(baseline = 3L, polls = 5, pollMs = 1L) { null }
        assertFalse(wait.accepted)
        assertNull(wait.lastAcceptedSweeps)
        assertNull(wait.lastScanFresh)
    }
}
