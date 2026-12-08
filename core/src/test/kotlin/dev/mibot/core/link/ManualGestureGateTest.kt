package dev.mibot.core.link

import org.junit.Assert.*
import org.junit.Test

class ManualGestureGateTest {
    @Test fun authorizationCannotOutliveTheStopEpoch() {
        val fence = ManualStopFence()
        assertFalse(fence.isLatched(false, 1))
        assertTrue(fence.isLatched(true, 1))
        fence.authorize(1)
        assertFalse(fence.isLatched(true, 1))
        assertTrue(fence.isLatched(true, 2))
    }
    @Test fun oldGestureMustEndBeforeNewAuthorization() {
        val gate = ManualGestureGate()
        var authorizations = 0
        val authorize = { authorizations++; true }
        assertTrue(gate.begin(authorize))
        assertFalse(gate.begin(authorize))
        assertEquals(1, authorizations)
        gate.end()
        assertTrue(gate.begin(authorize))
        assertEquals(2, authorizations)
        gate.end()
        assertFalse(gate.begin { false })
        assertTrue(gate.begin(authorize))
    }

    @Test fun stopRequiresReleaseAndANewGesture() {
        val gate = ManualGestureGate()
        val fence = ManualStopFence()
        fence.authorize(1)
        assertTrue(gate.begin { true })
        assertTrue(fence.isLatched(true, 2))
        assertFalse(gate.begin { fence.authorize(2); true })
        assertTrue(fence.isLatched(true, 2))
        gate.end()
        assertTrue(gate.begin { fence.authorize(2); true })
        assertFalse(fence.isLatched(true, 2))
    }

    @Test fun stalledPressCannotContinueWithoutANewGesture() {
        val gate = ManualGestureGate()
        assertTrue(gate.begin { true })
        assertTrue(gate.continueWhileOwned(true))
        assertFalse(gate.continueWhileOwned(false))
        assertFalse(gate.continueWhileOwned(true))
        gate.end()
        assertTrue(gate.begin { true })
    }
}
