package dev.mibot.runtime.navigation

import dev.mibot.core.navigation.planning.FrontierReason
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Termination classification for "no target left".
 *
 * These cases encode the ruling on Q6: completion is a topological claim backed by a
 * mapped-area floor, never a ratio over the whole canvas. The previous rule (20 known
 * FREE cells = 0.05 m² at 5 cm, about the robot's own footprint) would call a room
 * finished the moment the frontier blinked.
 */
class ExploreTerminationTest {

    private fun classify(
        reason: FrontierReason = FrontierReason.NO_FRONTIER_CELLS,
        areaM2: Double = 5.0,
        blocked: Int = 0,
        sweeps: Long = 12L,
        targets: Int = 2,
        minAreaM2: Double = 1.5,
    ): NoTargetOutcome = classifyNoTarget(
        reason = reason,
        knownFreeAreaM2 = areaM2,
        blacklistedClusters = blocked,
        sweepsAccepted = sweeps,
        targetsLocked = targets,
        minKnownFreeAreaM2 = minAreaM2,
    )

    @Test
    fun topologyClosedWithEnoughAreaIsComplete() {
        assertEquals(NoTargetOutcome.COMPLETE, classify())
    }

    @Test
    fun coverageCompleteKeepsItsOwnMeaning() {
        assertEquals(
            NoTargetOutcome.COMPLETE,
            classify(reason = FrontierReason.COVERAGE_COMPLETE, areaM2 = 100.0),
        )
    }

    @Test
    fun aBlacklistedFrontierIsPartialNotComplete() {
        // The robot mapped a room but could not get into the next one. Reporting
        // COMPLETE here is how an unfinished map gets archived as finished.
        assertEquals(NoTargetOutcome.PARTIAL, classify(blocked = 2))
    }

    @Test
    fun anUnreachableFrontierIsPartial() {
        assertEquals(NoTargetOutcome.PARTIAL, classify(reason = FrontierReason.NONE_REACHABLE))
    }

    @Test
    fun anAlmostEmptyMapIsNotCompletion() {
        // 0.05 m² was the old threshold; at 5 cm that is 20 cells, i.e. the robot itself.
        assertEquals(NoTargetOutcome.TOO_LITTLE_AREA, classify(areaM2 = 0.05))
    }

    @Test
    fun theAreaFloorOutranksTheBlacklistVerdict() {
        // If too little is mapped, "blocked" is not the real story — the sweep count or
        // the pose is. Area first keeps the failure message honest.
        assertEquals(NoTargetOutcome.TOO_LITTLE_AREA, classify(areaM2 = 0.2, blocked = 3))
    }

    @Test
    fun noAcceptedSweepIsNotCompletion() {
        assertEquals(NoTargetOutcome.NO_EVIDENCE, classify(sweeps = 0L))
    }

    @Test
    fun noLockedTargetIsNotCompletion() {
        assertEquals(NoTargetOutcome.NO_EVIDENCE, classify(targets = 0))
    }

    @Test
    fun theAreaFloorIsInclusive() {
        assertEquals(NoTargetOutcome.COMPLETE, classify(areaM2 = 1.5))
        assertEquals(
            NoTargetOutcome.TOO_LITTLE_AREA,
            classify(areaM2 = 1.4999),
        )
    }
}
