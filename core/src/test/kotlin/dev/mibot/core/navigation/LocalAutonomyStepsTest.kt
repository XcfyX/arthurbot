package dev.mibot.core.navigation

import dev.mibot.core.link.EspFiniteGoal
import org.junit.Assert.*
import org.junit.Test
import kotlin.math.PI

class LocalAutonomyStepsTest {
    private val pose = LocalRobotPose(.05, .05, .0, 1000, "boot1")
    private val target = LocalGridWaypoint(.65, .05)

    private fun grid(verified: Boolean): RollingLocalGrid {
        val grid = RollingLocalGrid(widthCells = 20, heightCells = 20)
        grid.updatePose(0.0, 0.0, "boot1")
        if (verified) {
            val free = LocalGridEvidence(LocalCellState.FREE, PassabilitySource.DEPTH,
                970, 1300, .9)
            for (x in -6..7) for (y in -6..6)
                grid.observe((x + .5) * .1, (y + .5) * .1, "boot1", LocalGridLayer.STATIC, free)
        }
        return grid
    }

    @Test fun noObservedFreeCorridorProducesNoMotion() {
        assertTrue(LocalAutonomySteps.next(grid(false), pose, target, 1010, .12)
            is LocalAutonomySteps.Decision.NoRoute)
    }

    @Test fun shortMoveReobservesAfterAtMostTwelveCentimetres() {
        val decision = LocalAutonomySteps.next(grid(true), pose, target, 1010, .1)
        val step = (decision as LocalAutonomySteps.Decision.Command).step
        assertTrue(step is EspFiniteGoal.Step.Move)
        assertTrue((step as EspFiniteGoal.Step.Move).millimetres in 10..120)
        assertNotNull(EspFiniteGoal.encode(101, listOf(step)))
    }

    @Test fun sharpTurnIsSplitAndCannotContinueBlind() {
        val decision = LocalAutonomySteps.next(grid(true), pose.copy(headingRad = PI / 2),
            target, 1010, .1)
        val step = (decision as LocalAutonomySteps.Decision.Command).step
        assertTrue(step is EspFiniteGoal.Step.Turn)
        assertTrue(kotlin.math.abs((step as EspFiniteGoal.Step.Turn).degrees) <= 30)
    }

    @Test fun distantGoalDoesNotRequireUnseenDestinationToMove() {
        val farGoal = LocalGridWaypoint(1.55, .05)
        val decision = LocalAutonomySteps.next(grid(true), pose, farGoal,
            1010, .12, maxPoseAgeMs = 300)
        assertTrue("must follow measured free frontier",
            decision is LocalAutonomySteps.Decision.Command)
        val move = (decision as LocalAutonomySteps.Decision.Command).step
        assertTrue(move is EspFiniteGoal.Step.Move)
        assertTrue((move as EspFiniteGoal.Step.Move).millimetres in 10..120)
    }

    @Test fun stalePoseAndEpochBlockCommands() {
        val grid = grid(true)
        assertTrue(LocalAutonomySteps.next(grid, pose.copy(timestampMs = 0),
            target, 1010, .1) is LocalAutonomySteps.Decision.NoRoute)
        assertTrue(LocalAutonomySteps.next(grid, pose.copy(epoch = "another"),
            target, 1010, .1) is LocalAutonomySteps.Decision.NoRoute)
    }

    @Test fun nonFiniteHeadingNeverBecomesAForwardCommand() {
        // NaN previously bypassed `abs(delta) > 6.0` and fell straight through to a MOVE.
        // Inf previously spun in the normaliser instead of returning.
        val grid = grid(true)
        for (heading in listOf(Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY)) {
            val decision = LocalAutonomySteps.next(grid, pose.copy(headingRad = heading),
                target, 1010, .1)
            assertTrue("heading=$heading must not produce a step: $decision",
                decision is LocalAutonomySteps.Decision.NoRoute)
            assertEquals("INVALID_HEADING",
                (decision as LocalAutonomySteps.Decision.NoRoute).reason)
        }
    }
}
