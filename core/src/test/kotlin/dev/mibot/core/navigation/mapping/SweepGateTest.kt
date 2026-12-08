package dev.mibot.core.navigation.mapping

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SweepGateTest {

    private val limits = SweepGateLimits()
    private val state = SweepGateState(boot = 7L, originId = 1L)
    private val pose = Pose2D(1.0, 1.0, 0.0)

    @Test fun freshInEpochSweepWithCurrentPoseIsAccepted() {
        val decision = SweepGate.evaluate(sweep(allBins(1.0), sweepAtMs = 1000), pose, 900,
            state, limits)
        assertTrue(decision.accepted)
        assertNull(decision.reason)
        assertFalse(decision.degraded)
    }

    @Test fun everyDropReasonIsReachableAndDistinct() {
        val cases = listOf(
            Triple(sweep(null, sweepAtMs = 1000), 900L, SweepDropReason.SUMMARY_ONLY),
            Triple(sweep(DoubleArray(50) { 1.0 }, sweepAtMs = 1000), 900L, SweepDropReason.WRONG_BIN_COUNT),
            Triple(sweep(allBins(1.0), sweepAtMs = 1000, fresh = false), 900L, SweepDropReason.NOT_FRESH),
            Triple(
                sweep(allBins(1.0), sweepAtMs = 1000, ageMs = LIDAR_AGE_UNKNOWN_MS),
                900L,
                SweepDropReason.AGE_UNKNOWN,
            ),
            Triple(sweep(allBins(1.0), sweepAtMs = 1000, health = "STALE"), 900L, null),
            Triple(sweep(bins(0 to 1.0), sweepAtMs = 1000), 900L, SweepDropReason.NO_VALID_RANGE),
            Triple(sweep(allBins(1.0), sweepAtMs = 1000, coveragePct = 50), 900L, SweepDropReason.COVERAGE_LOW),
        )
        for ((frame, poseAt, expectedReason) in cases) {
            val decision = SweepGate.evaluate(frame, pose, poseAt, state, limits)
            assertEquals(expectedReason, decision.reason)
            assertEquals(expectedReason == null, decision.accepted)
        }
    }

    @Test fun missingAgeIsUnknownNotFresh() {
        // B2b-18a: a frame without `ageMs` used to default to 0 and pass as fresh.
        val decision = SweepGate.evaluate(
            sweep(allBins(1.0), sweepAtMs = 1000, ageMs = LIDAR_AGE_UNKNOWN_MS),
            pose, 900, state, limits)
        assertFalse(decision.accepted)
        assertEquals(SweepDropReason.AGE_UNKNOWN, decision.reason)
        // A frame that states its age keeps the existing behaviour.
        assertTrue(SweepGate.evaluate(
            sweep(allBins(1.0), sweepAtMs = 1000, ageMs = 10), pose, 900, state, limits).accepted)
    }

    @Test fun freshFlagAloneDoesNotOpenTheGate() {
        // `fresh=false` must drop even if health says FRESH_COMPLETE_SWEEP: the flag is
        // what the firmware's own clock decided.
        val decision = SweepGate.evaluate(
            sweep(allBins(1.0), sweepAtMs = 1000, fresh = false, health = "FRESH_COMPLETE_SWEEP"),
            pose, 900, state, limits)
        assertEquals(SweepDropReason.NOT_FRESH, decision.reason)
    }

    @Test fun poseSkewBoundIsInclusiveAt250ms() {
        assertTrue(SweepGate.evaluate(sweep(allBins(1.0), sweepAtMs = 1000), pose, 750, state).accepted)
        assertEquals(SweepDropReason.POSE_STALE,
            SweepGate.evaluate(sweep(allBins(1.0), sweepAtMs = 1000), pose, 749, state).reason)
        assertEquals(SweepDropReason.POSE_STALE,
            SweepGate.evaluate(sweep(allBins(1.0), sweepAtMs = 1000), pose, 1251, state).reason)
    }

    @Test fun epochMismatchAsksForRestartBeforeAnyOtherCheck() {
        val decision = SweepGate.evaluate(
            sweep(allBins(1.0), sweepAtMs = 900, boot = 9L),
            null, null, state, limits)
        assertEquals(SweepDropReason.SESSION_CHANGED, decision.reason)
        assertTrue(decision.restartEpoch)
    }

    @Test fun outOfOrderUsesLastAcceptedTimestamp() {
        val current = SweepGateState(boot = 7, originId = 1, lastAcceptedSweepAtMs = 1000)
        assertEquals(SweepDropReason.OUT_OF_ORDER,
            SweepGate.evaluate(sweep(allBins(1.0), sweepAtMs = 1000), pose, 900, current).reason)
        assertTrue(SweepGate.evaluate(sweep(allBins(1.0), sweepAtMs = 1001), pose, 900, current).accepted)
    }

    @Test fun degradedWhenCoverageLowWithinDropLine() {
        val decision = SweepGate.evaluate(
            sweep(allBins(1.0), sweepAtMs = 1000, coveragePct = 85), pose, 900, state)
        assertTrue(decision.accepted)
        assertTrue(decision.degraded)
        val atLine = SweepGate.evaluate(
            sweep(allBins(1.0), sweepAtMs = 1000, coveragePct = 90), pose, 900, state)
        assertFalse(atLine.degraded)
    }

    @Test fun missingPoseIsStaleNotAccepted() {
        assertEquals(SweepDropReason.POSE_STALE,
            SweepGate.evaluate(sweep(allBins(1.0), sweepAtMs = 1000), null, null, state).reason)
        assertEquals(SweepDropReason.POSE_STALE,
            SweepGate.evaluate(sweep(allBins(1.0), sweepAtMs = 1000),
                Pose2D(Double.NaN, 1.0, 0.0), 900, state).reason)
    }
}
