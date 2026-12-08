package dev.mibot.runtime.esp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Press ownership on the single motion slot.
 *
 * The rules here are the ones a remote console relies on: it can never take over the operator's live
 * press, and it can never release a press it did not start. `DualLinkController` applies them; this
 * covers the decisions themselves, including the case that motivated extracting them — a press that
 * ends without a release (the stall path) must also drop its owner, or a later remote RELEASE answers
 * DONE for a press that no longer exists.
 */
class PressOwnershipTest {

    @Test
    fun `an empty slot reports nothing held`() {
        val slot = PressOwnership()
        assertFalse(slot.held)
        assertNull(slot.owner)
    }

    @Test
    fun `a free slot may be taken by any surface`() {
        val slot = PressOwnership()
        assertTrue(slot.mayTakeBy(PressOwnership.LOCAL))
        assertTrue(slot.mayTakeBy(PressOwnership.REMOTE))
    }

    @Test
    fun `the owner may renew its own press`() {
        val slot = PressOwnership().takenBy(PressOwnership.REMOTE)
        assertTrue(slot.mayTakeBy(PressOwnership.REMOTE))
    }

    @Test
    fun `a second surface cannot take over a live press`() {
        val local = PressOwnership().takenBy(PressOwnership.LOCAL)
        assertFalse(local.mayTakeBy(PressOwnership.REMOTE))
        val remote = PressOwnership().takenBy(PressOwnership.REMOTE)
        assertFalse(remote.mayTakeBy(PressOwnership.LOCAL))
    }

    @Test
    fun `only the owner may release`() {
        val local = PressOwnership().takenBy(PressOwnership.LOCAL)
        assertTrue(local.mayReleaseBy(PressOwnership.LOCAL))
        // The host watchdog runs as the remote surface; it must not cancel the operator's hold.
        assertFalse(local.mayReleaseBy(PressOwnership.REMOTE))

        val remote = PressOwnership().takenBy(PressOwnership.REMOTE)
        assertTrue(remote.mayReleaseBy(PressOwnership.REMOTE))
        assertFalse(remote.mayReleaseBy(PressOwnership.LOCAL))
    }

    @Test
    fun `releasing drops the owner so a stale release cannot claim a dead press`() {
        val held = PressOwnership().takenBy(PressOwnership.REMOTE)
        val afterStall = held.released()
        assertFalse(afterStall.held)
        assertNull(afterStall.owner)
        // This is the regression: after the press ended on its own, the remote surface no longer owns
        // anything, so a RELEASE is a no-op rather than a DONE for work that is not happening.
        assertFalse(afterStall.mayReleaseBy(PressOwnership.REMOTE))
    }

    @Test
    fun `the slot is reusable after a release, including by the other surface`() {
        val afterRelease = PressOwnership().takenBy(PressOwnership.REMOTE).released()
        assertTrue(afterRelease.mayTakeBy(PressOwnership.LOCAL))
        assertEquals(PressOwnership.LOCAL, afterRelease.takenBy(PressOwnership.LOCAL).owner)
    }
}
