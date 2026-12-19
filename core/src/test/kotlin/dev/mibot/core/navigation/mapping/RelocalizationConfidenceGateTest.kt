package dev.mibot.core.navigation.mapping

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RelocalizationConfidenceGateTest {

    @Test
    fun startsUninitializedAndPausesNavigation() {
        val gate = RelocalizationConfidenceGate()
        val snap = gate.evaluateAt(nowMs = 1_000L)

        assertEquals(RelocLockState.UNINITIALIZED, snap.state)
        assertTrue(snap.requiresNavigationPause)
        assertNull(snap.lockedPose)
    }

    @Test
    fun requiresConsecutiveConsistentHypothesesBeforeLocking() {
        val gate = RelocalizationConfidenceGate(RelocGateConfig(minConsecutiveLockFrames = 3))

        val s1 = gate.onHypothesis(RelocHypothesis(1.00, 2.00, 0.10, 0.82, 0.75, 1_000L))
        val s2 = gate.onHypothesis(RelocHypothesis(1.04, 2.02, 0.12, 0.85, 0.78, 1_200L))
        val s3 = gate.onHypothesis(RelocHypothesis(1.06, 2.01, 0.11, 0.88, 0.80, 1_400L))

        assertEquals(RelocLockState.ACQUIRING, s1.state)
        assertTrue(s1.requiresNavigationPause)
        assertEquals(RelocLockState.ACQUIRING, s2.state)
        assertEquals(RelocLockState.LOCKED, s3.state)
        assertFalse(s3.requiresNavigationPause)
        assertEquals(RelocRecoveryAction.NONE, s3.recommendedAction)
    }

    @Test
    fun rejectsSymmetricRoomJumpDuringAcquisitionAndResetsStreak() {
        val gate = RelocalizationConfidenceGate(RelocGateConfig(minConsecutiveLockFrames = 3))

        gate.onHypothesis(RelocHypothesis(0.0, 0.0, 0.0, 0.85, 0.80, 1_000L))
        gate.onHypothesis(RelocHypothesis(0.05, 0.02, 0.05, 0.86, 0.81, 1_200L))
        // Symmetric-room false jump 2.5m away must reset acquisition streak
        val jumped = gate.onHypothesis(RelocHypothesis(2.50, 1.00, 0.05, 0.90, 0.85, 1_400L))

        assertEquals(RelocLockState.ACQUIRING, jumped.state)
        assertEquals(1, jumped.consecutiveGoodFrames)
        assertTrue(jumped.requiresNavigationPause)
    }

    @Test
    fun handlesAngleWrapAroundPiWithoutFalseJump() {
        val gate = RelocalizationConfidenceGate(RelocGateConfig(minConsecutiveLockFrames = 3))

        gate.onHypothesis(RelocHypothesis(1.0, 1.0, 3.10, 0.80, 0.70, 1_000L))
        gate.onHypothesis(RelocHypothesis(1.02, 1.01, -3.12, 0.82, 0.72, 1_200L))
        val locked = gate.onHypothesis(RelocHypothesis(1.03, 1.02, 3.13, 0.85, 0.74, 1_400L))

        assertEquals(RelocLockState.LOCKED, locked.state)
        assertFalse(locked.requiresNavigationPause)
    }

    @Test
    fun degradesToDriftedThenLostOnRepeatedPoorMatchesOrKidnappedJump() {
        val gate = RelocalizationConfidenceGate(
            RelocGateConfig(minConsecutiveLockFrames = 2, badFramesToDrift = 2, badFramesToLost = 4),
        )
        gate.onHypothesis(RelocHypothesis(1.0, 1.0, 0.0, 0.85, 0.75, 1_000L))
        assertEquals(RelocLockState.LOCKED, gate.onHypothesis(RelocHypothesis(1.02, 1.0, 0.01, 0.86, 0.76, 1_200L)).state)

        // Two consecutive kidnapped jumps -> DRIFTED
        gate.onHypothesis(RelocHypothesis(3.0, 3.0, 1.5, 0.80, 0.70, 1_400L))
        val drifted = gate.onHypothesis(RelocHypothesis(3.0, 3.0, 1.5, 0.80, 0.70, 1_600L))
        assertEquals(RelocLockState.DRIFTED, drifted.state)
        assertEquals(RelocRecoveryAction.HOLD_AND_RESCAN, drifted.recommendedAction)

        // Four consecutive bad frames -> LOST + pause navigation
        gate.onHypothesis(RelocHypothesis(3.0, 3.0, 1.5, 0.20, 0.15, 1_800L))
        val lost = gate.onHypothesis(RelocHypothesis(3.0, 3.0, 1.5, 0.20, 0.15, 2_000L))
        assertEquals(RelocLockState.LOST, lost.state)
        assertTrue(lost.requiresNavigationPause)
        assertEquals(RelocRecoveryAction.IN_PLACE_SLOW_SPIN_RELOC, lost.recommendedAction)
    }

    @Test
    fun timesOutToLostWhenNoFreshMatchArrives() {
        val gate = RelocalizationConfidenceGate(RelocGateConfig(minConsecutiveLockFrames = 1, poseStaleTimeoutMs = 3_000L))
        gate.onHypothesis(RelocHypothesis(0.5, 0.5, 0.0, 0.80, 0.70, 1_000L))

        val fresh = gate.evaluateAt(3_500L)
        assertEquals(RelocLockState.LOCKED, fresh.state)

        val stale = gate.evaluateAt(5_000L)
        assertEquals(RelocLockState.LOST, stale.state)
        assertTrue(stale.requiresNavigationPause)
    }

    @Test
    fun nonFiniteHypothesisIsHandledSafelyAndCanReset() {
        val gate = RelocalizationConfidenceGate(RelocGateConfig(minConsecutiveLockFrames = 1))
        val bad = gate.onHypothesis(RelocHypothesis(Double.NaN, 0.0, 0.0, 0.9, 0.9, 1_000L))
        assertEquals(RelocLockState.UNINITIALIZED, bad.state)
        assertTrue(bad.requiresNavigationPause)

        gate.onHypothesis(RelocHypothesis(0.2, 0.2, 0.0, 0.85, 0.80, 1_200L))
        gate.reset()
        assertEquals(RelocLockState.UNINITIALIZED, gate.evaluateAt(1_300L).state)
    }
}
