package dev.mibot.core.navigation

import org.junit.Assert.*
import org.junit.Test

class RollingLocalGridTest {
    @Test fun emptyMapIsUnknownAnd2dCannotDeclareFree() {
        val grid = RollingLocalGrid()
        assertTrue(grid.updatePose(0.0, 0.0, "boot-a"))
        assertEquals(LocalCellState.UNKNOWN, grid.sample(0.2, 0.0, 100, "boot-a").state)
        assertThrows(IllegalArgumentException::class.java) {
            LocalGridEvidence(LocalCellState.FREE, PassabilitySource.CAMERA_2D, 100, 250, 0.95)
        }
    }

    @Test fun dynamicBlockerExpiresToUnknownNotOlderFree() {
        val grid = RollingLocalGrid()
        assertTrue(grid.updatePose(0.0, 0.0, "boot-a"))
        val verifiedFree = LocalGridEvidence(LocalCellState.FREE, PassabilitySource.DEPTH, 100, 700, .85)
        val person = LocalGridEvidence(LocalCellState.BLOCKED, PassabilitySource.CAMERA_2D, 300, 360, .9)
        assertTrue(grid.observe(0.1, 0.0, "boot-a", LocalGridLayer.STATIC, verifiedFree))
        assertEquals(LocalCellState.FREE, grid.sample(0.1, 0.0, 250, "boot-a").state)
        assertTrue(grid.observe(0.1, 0.0, "boot-a", LocalGridLayer.DYNAMIC, person))
        assertEquals(LocalCellState.BLOCKED, grid.sample(0.1, 0.0, 330, "boot-a").state)
        assertEquals(LocalCellState.UNKNOWN, grid.sample(0.1, 0.0, 380, "boot-a").state)
        assertTrue(grid.observe(0.1, 0.0, "boot-a", LocalGridLayer.STATIC,
            verifiedFree.copy(observedAtMs = 420, validUntilMs = 800)))
        assertEquals(LocalCellState.FREE, grid.sample(0.1, 0.0, 430, "boot-a").state)
        assertEquals(LocalCellState.UNKNOWN, grid.sample(0.1, 0.0, 801, "boot-a").state)
    }

    @Test fun staleUpdatesCannotOverwriteNewerEvidence() {
        val grid = RollingLocalGrid()
        grid.updatePose(0.0, 0.0, "boot-a")
        val current = LocalGridEvidence(LocalCellState.BLOCKED, PassabilitySource.DEPTH, 500, 900, .95)
        val old = LocalGridEvidence(LocalCellState.FREE, PassabilitySource.DEPTH, 200, 800, .95)
        assertTrue(grid.observe(0.1, 0.1, "boot-a", LocalGridLayer.STATIC, current))
        assertFalse(grid.observe(0.1, 0.1, "boot-a", LocalGridLayer.STATIC, old))
        assertEquals(LocalCellState.BLOCKED, grid.sample(0.1, 0.1, 600, "boot-a").state)
        assertFalse(grid.observe(0.1, 0.1, "boot-a", LocalGridLayer.DYNAMIC, old))
    }

    @Test fun frameEpochChangesAndRollingWindowEvictsOldCells() {
        val grid = RollingLocalGrid(widthCells = 10, heightCells = 10)
        val occupied = LocalGridEvidence(LocalCellState.BLOCKED, PassabilitySource.CAMERA_2D, 100, 1000, .9)
        assertTrue(grid.updatePose(0.0, 0.0, "boot-a"))
        assertTrue(grid.observe(0.2, 0.0, "boot-a", LocalGridLayer.STATIC, occupied))
        assertTrue(grid.snapshot(200, "boot-a").any { it.state == LocalCellState.BLOCKED })
        assertTrue(grid.updatePose(3.0, 3.0, "boot-a"))
        assertTrue(grid.snapshot(200, "boot-a").isEmpty())
        assertTrue(grid.updatePose(0.0, 0.0, "boot-b"))
        assertEquals(LocalCellState.UNKNOWN, grid.sample(0.2, 0.0, 200, "boot-b").state)
        assertFalse(grid.observe(0.2, 0.0, "boot-a", LocalGridLayer.STATIC, occupied))
        assertEquals(LocalCellState.UNKNOWN, grid.sample(0.2, 0.0, 200, "boot-a").state)
    }

    @Test fun impossiblePoseCannotClearExistingEpoch() {
        val grid = RollingLocalGrid()
        grid.updatePose(0.0, 0.0, "boot-a")
        assertFalse(grid.updatePose(Double.NaN, 0.0, "boot-b"))
        assertEquals("boot-a", grid.epoch)
    }
}
