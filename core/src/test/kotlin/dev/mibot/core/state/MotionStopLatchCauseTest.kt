package dev.mibot.core.state

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Gemini 2026-12-01 round 3, batch 3: a standing Runtime STOP latch must carry why it stands.
 *
 * The automatic handshake may only compensate a latch that did not interrupt a live chassis, or
 * one whose firmware boot proves the interrupted motion is gone. These checks pin that attribution
 * and the boot proof, so an interruption is never relabelled as a harmless reconnect default.
 */
class MotionStopLatchCauseTest {
    @Test
    fun noLatchHasNoCause() {
        assertEquals(MotionStopLatchCause.NONE, MotionStopLatchRules.attribute(false, false, 7))
        assertEquals(MotionStopLatchCause.NONE,
            MotionStopLatchRules.attribute(latchRaised = false, userStop = true, lastActiveMotionBootId = 7))
    }

    @Test
    fun anOperatorStopIsNamedEvenAfterMotion() {
        // A user STOP is explicit intent, so it is not an "unconfirmed interruption" even though a
        // motion was authorised earlier in this boot.
        assertEquals(MotionStopLatchCause.USER_STOP,
            MotionStopLatchRules.attribute(latchRaised = true, userStop = true, lastActiveMotionBootId = 7))
    }

    @Test
    fun aLatchWithoutAnyAuthorisedMotionIsTheSafeInitialDefault() {
        // Cold start / stationary reconnect: nothing was ever authorised in this process.
        assertEquals(MotionStopLatchCause.INITIAL_OR_RECONNECT_DEFAULT,
            MotionStopLatchRules.attribute(latchRaised = true, userStop = false, lastActiveMotionBootId = null))
        assertEquals(MotionStopLatchCause.INITIAL_OR_RECONNECT_DEFAULT,
            MotionStopLatchRules.attribute(latchRaised = true, userStop = false, lastActiveMotionBootId = 0))
    }

    @Test
    fun aLatchAfterAuthorisedMotionInTheSameBootIsAnUnconfirmedInterruption() {
        // This is the hard-refusal case: the chassis may have been moving when the link/session died.
        assertEquals(MotionStopLatchCause.UNCONFIRMED_MOTION_INTERRUPT,
            MotionStopLatchRules.attribute(latchRaised = true, userStop = false, lastActiveMotionBootId = 7))
    }

    @Test
    fun onlyTheInitialAndUserCausesAreSafeWithoutABootProof() {
        assertTrue(MotionStopLatchRules.causeIsSafe(MotionStopLatchCause.INITIAL_OR_RECONNECT_DEFAULT))
        assertTrue(MotionStopLatchRules.causeIsSafe(MotionStopLatchCause.USER_STOP))
        assertFalse(MotionStopLatchRules.causeIsSafe(MotionStopLatchCause.UNCONFIRMED_MOTION_INTERRUPT))
        assertFalse(MotionStopLatchRules.causeIsSafe(MotionStopLatchCause.NONE))
    }

    @Test
    fun aBootChangeProvesTheOldMotionIsGoneButUnknownBootsDoNot() {
        assertTrue(MotionStopLatchRules.bootProvesRestart(lastActiveMotionBootId = 7, observedBootId = 8))
        // Same boot is exactly the case that must not be auto-compensated.
        assertFalse(MotionStopLatchRules.bootProvesRestart(lastActiveMotionBootId = 7, observedBootId = 7))
        // No motion history or no firmware boot is not proof of anything.
        assertFalse(MotionStopLatchRules.bootProvesRestart(lastActiveMotionBootId = null, observedBootId = 8))
        assertFalse(MotionStopLatchRules.bootProvesRestart(lastActiveMotionBootId = 7, observedBootId = null))
        assertFalse(MotionStopLatchRules.bootProvesRestart(lastActiveMotionBootId = 0, observedBootId = 8))
        assertFalse(MotionStopLatchRules.bootProvesRestart(lastActiveMotionBootId = 7, observedBootId = 0))
    }
}
