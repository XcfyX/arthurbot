package dev.mibot.runtime.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * B6a-01: a cancelled joystick gesture must release the hold and the gesture gate, and the
 * released gesture must not be able to resume from its stale position.
 */
class PadHoldSessionTest {
    private class Recorder {
        val holds = mutableListOf<String>()
        var gates = 0
    }

    @Test fun cancelledGestureReleasesHoldAndGateExactlyOnce() {
        val r = Recorder()
        val session = PadHoldSession(
            endHold = { r.holds += it },
            endGate = { r.gates++ },
        )
        assertTrue(session.beginGate { true })
        session.markHeld(true)
        assertTrue(session.held)

        // onDragCancel and the wrapping finally can both run.
        session.release("joystick cancel")
        session.release("joystick gesture cancelled")

        assertEquals(listOf("joystick cancel"), r.holds)
        assertEquals(1, r.gates)
        assertFalse(session.held)
        assertFalse(session.gateHeld)
    }

    @Test fun aReleasedGestureCannotResumeFromItsStalePosition() {
        val r = Recorder()
        val session = PadHoldSession(endHold = { r.holds += it }, endGate = { r.gates++ })
        assertTrue(session.beginGate { true })
        session.markHeld(true)
        session.release("joystick gesture cancelled")

        // A later speed change (LaunchedEffect(speed, held)) must not see a live hold again.
        session.markHeld(true)
        assertFalse(session.held)
        assertEquals(1, r.holds.size)
        assertEquals(1, r.gates)
    }

    @Test fun aRefusedGateNeverHoldsAnything() {
        val r = Recorder()
        val session = PadHoldSession(endHold = { r.holds += it }, endGate = { r.gates++ })
        session.markHeld(true)
        assertFalse(session.beginGate { false })
        session.release("no press")
        assertEquals(0, r.holds.size)
        assertEquals(0, r.gates)
        assertFalse(session.held)
    }

    @Test fun aNewGestureCanClaimTheGateAfterARelease() {
        val r = Recorder()
        val session = PadHoldSession(endHold = { r.holds += it }, endGate = { r.gates++ })
        assertTrue(session.beginGate { true })
        session.markHeld(true)
        session.release("release")
        assertTrue(session.beginGate { true })
        session.markHeld(true)
        assertTrue(session.held)
    }
}
