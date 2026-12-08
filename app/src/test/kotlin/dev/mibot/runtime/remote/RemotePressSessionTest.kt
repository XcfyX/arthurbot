package dev.mibot.runtime.remote

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * B6a-03: a cancelled remote joystick gesture must release the remote HOLD instead of relying on
 * the Host/ESP lease to expire.
 */
class RemotePressSessionTest {
    private class Recorder {
        var releases = 0
    }

    private fun session(r: Recorder) = RemotePressSession { r.releases++ }

    @Test fun cancelledGestureReleasesTheRemoteDriveExactlyOnce() {
        val r = Recorder()
        val s = session(r)
        s.begin()
        s.markHolding(true)
        assertTrue(s.holding)

        // onDragCancel and the wrapping finally may both run.
        s.cancel()
        s.cancel()

        assertEquals(1, r.releases)
        assertFalse(s.holding)
    }

    @Test fun aCancelledGestureCannotResumeFromTheStaleVector() {
        val r = Recorder()
        val s = session(r)
        s.begin()
        s.markHolding(true)
        s.cancel()
        s.markHolding(true)
        assertFalse(s.holding)
        assertEquals(1, r.releases)
        // A later drag can only start a new gesture.
        s.begin()
        s.markHolding(true)
        assertTrue(s.holding)
    }

    @Test fun returningToTheCentreEndsTheVectorWithoutEndingTheGesture() {
        val r = Recorder()
        val s = session(r)
        s.begin()
        s.markHolding(true)
        s.endVector()
        assertFalse(s.holding)
        assertEquals(1, r.releases)
        // Still active: moving out of the dead zone begins a new vector.
        s.markHolding(true)
        assertTrue(s.holding)
    }

    @Test fun aCentreGestureThatNeverHeldDoesNotSendARelease() {
        val r = Recorder()
        val s = session(r)
        s.begin()
        s.endVector()
        s.cancel()
        assertEquals(0, r.releases)
    }
}
