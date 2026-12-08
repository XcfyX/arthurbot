package dev.mibot.core

import dev.mibot.core.link.HandoffAction
import dev.mibot.core.link.HandoffInput
import dev.mibot.core.link.HandoffResult
import dev.mibot.core.link.HandoffState
import dev.mibot.core.link.IntentSource
import dev.mibot.core.link.LinkId
import dev.mibot.core.link.MotionHandoff
import dev.mibot.core.link.MotionIntent
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The STOP latch is level-triggered by nature (the Runtime latch stays set until explicitly
 * resumed), but the **safety frame** it produces must be edge-triggered: one click of STOP sends one
 * STOP. Before this fix every tick re-sent StopNow from [HandoffState.STOPPED], so a latched idle
 * robot flooded the transports roughly every 400 ms until the app process was killed.
 */
class MotionHandoffTest {
    private val press = MotionIntent.Drive(60, 60)

    private fun tick(
        handoff: MotionHandoff, now: Long,
        holding: Boolean = true, intent: MotionIntent? = press,
        active: LinkId? = LinkId.WIFI, available: Set<LinkId> = setOf(LinkId.WIFI),
        stopLatched: Boolean = false, fault: Boolean = false,
        identity: String = "fw|boot7", renewedAt: Long = now,
        oldSessionRevoked: Boolean = true, lastAcceptedRenewAtMs: Long = 0,
        source: IntentSource = IntentSource.MANUAL,
    ): HandoffResult = handoff.onTick(HandoffInput(
        nowMs = now, holding = holding, intent = intent, source = source,
        intentRenewedAtMs = renewedAt, activeLink = active, availableLinks = available,
        oldSessionRevoked = oldSessionRevoked, stopLatched = stopLatched, fault = fault,
        identity = identity, lastAcceptedRenewAtMs = lastAcceptedRenewAtMs,
    ))

    private fun HandoffResult.stopNow() = action as? HandoffAction.StopNow

    // (1) IDLE + sustained latch: latch the display once, never send a frame.
    @Test fun idleLatchedTicksStayIdleAndOnlyTheFirstTickLatches() {
        val handoff = MotionHandoff()
        var now = 10_000L
        val first = tick(handoff, now, holding = false, intent = null, active = null,
            available = emptySet(), stopLatched = true)
        assertEquals(HandoffState.STOPPED, first.state, "the latch must be visible while it is held")
        assertEquals(HandoffAction.Idle, first.action, "nothing was moving, so nothing may be cut")
        repeat(9) {
            now += 400
            val next = tick(handoff, now, holding = false, intent = null, active = null,
                available = emptySet(), stopLatched = true)
            assertEquals(HandoffAction.Idle, next.action, "tick ${it + 2} re-sent a STOP")
        }
        assertEquals(HandoffState.STOPPED, handoff.state)
    }

    // (2) Every engaged state cuts exactly once when the latch/fault stays on.
    @Test fun everyEngagedStateStopsOnlyOnTheLatchTransition() {
        listOf(
            "HOLDING" to engageHolding(),
            "SOURCE_LOST" to engageSourceLost(),
            "REVOKING" to engageRevoking(),
            "RESUMED" to engageResumed(),
            "REFUSED" to engageRefused(),
        ).forEach { (name, prepare) ->
            val handoff = MotionHandoff()
            var now = 20_000L
            prepare(handoff, now)
            val latched = tick(handoff, now + 10, stopLatched = true)
            assertTrue(latched.stopNow() != null, "$name must stop on the latch transition")
            repeat(4) {
                now += 100
                val next = tick(handoff, now + 10, stopLatched = true)
                assertEquals(HandoffAction.Idle, next.action, "$name re-sent a STOP while latched")
            }
        }
    }

    private fun engageHolding() = { handoff: MotionHandoff, now: Long ->
        tick(handoff, now) // first tick records identity
        assertEquals(HandoffState.HOLDING,
            tick(handoff, now + 50).also { assertTrue(it.action is HandoffAction.Renew) }.state)
    }

    private fun engageSourceLost() = { handoff: MotionHandoff, now: Long ->
        val result = tick(handoff, now, active = null, available = emptySet())
        assertEquals(HandoffState.SOURCE_LOST, result.state)
        assertTrue(result.action is HandoffAction.Refused)
    }

    private fun engageRevoking() = { handoff: MotionHandoff, now: Long ->
        tick(handoff, now) // identity
        tick(handoff, now + 50)
        val result = tick(handoff, now + 100, active = null, available = emptySet(),
            oldSessionRevoked = false)
        assertEquals(HandoffState.REVOKING, result.state)
    }

    private fun engageResumed() = { handoff: MotionHandoff, now: Long ->
        tick(handoff, now)
        tick(handoff, now + 50)
        val result = tick(handoff, now + 100, active = null, available = setOf(LinkId.BLE))
        assertEquals(HandoffState.RESUMED, result.state)
        assertTrue(result.action is HandoffAction.Renew)
    }

    private fun engageRefused() = { handoff: MotionHandoff, now: Long ->
        val result = tick(handoff, now, active = null, available = emptySet(),
            renewedAt = now - 900)
        assertEquals(HandoffState.REFUSED, result.state)
    }

    // (3) Releasing after a latched stop returns to IDLE without a ghost "finger-up" STOP.
    @Test fun stoppedThenReleasedGoesIdleWithoutAGhostStop() {
        val handoff = MotionHandoff()
        tick(handoff, 30_000)
        val stopped = tick(handoff, 30_050, stopLatched = true)
        assertTrue(stopped.stopNow() != null)
        val released = tick(handoff, 30_100, holding = false, intent = null,
            active = null, available = emptySet(), stopLatched = false)
        assertEquals(HandoffState.IDLE, released.state)
        assertEquals(HandoffAction.Idle, released.action)
    }

    // (4) A second legitimate press must still produce its own STOP.
    @Test fun aSecondPressAndReleaseStillDeliversItsOwnStop() {
        val handoff = MotionHandoff()
        var now = 40_000L
        tick(handoff, now)
        assertTrue(tick(handoff, now + 50).action is HandoffAction.Renew)
        assertTrue(tick(handoff, now + 100, stopLatched = true).stopNow() != null)
        // Latch released, finger lifted: the latched state must not swallow the release.
        assertEquals(HandoffAction.Idle,
            tick(handoff, now + 150, holding = false, intent = null, active = null,
                available = emptySet(), stopLatched = false).action)
        // Fresh press, then a genuine release: exactly one new STOP leaves.
        now += 400
        assertTrue(tick(handoff, now, renewedAt = now).action is HandoffAction.Renew)
        val release = tick(handoff, now + 50, holding = false, intent = null,
            active = null, available = emptySet(), stopLatched = false)
        assertTrue(release.stopNow() != null, "the second press's release was swallowed")
    }

    /** The boundary where the latch clears and the finger presses again on the same tick. */
    @Test fun latchReleaseAndRepressOnTheSameTickDoesNotSwallowTheNextRelease() {
        val handoff = MotionHandoff()
        var now = 45_000L
        tick(handoff, now)
        tick(handoff, now + 50)
        assertTrue(tick(handoff, now + 100, stopLatched = true).stopNow() != null)
        // Finger lifts to clear the voided press, then operator starts a fresh press after latch release.
        tick(handoff, now + 125, holding = false, intent = null, stopLatched = false)
        val rePressed = tick(handoff, now + 150, stopLatched = false, renewedAt = now + 150)
        assertTrue(rePressed.action is HandoffAction.Renew,
            "a new press after the latch release must not be refused as a latched press")
        val release = tick(handoff, now + 200, holding = false, intent = null,
            active = null, available = emptySet(), stopLatched = false)
        assertTrue(release.stopNow() != null, "the re-press's release was swallowed")
    }

    // (5) Identity change: one STOP from an engaged state; none from STOPPED.
    @Test fun identityChangeStopsOnceWhileEngagedAndSilentlyLeavesStopped() {
        val handoff = MotionHandoff()
        var now = 50_000L
        tick(handoff, now)
        tick(handoff, now + 50)
        val changed = tick(handoff, now + 100, identity = "fw|boot8")
        assertTrue(changed.stopNow() != null, "a live press must be cut when the chassis identity changes")
        val stable = tick(handoff, now + 150, identity = "fw|boot8")
        assertTrue(stable.action !is HandoffAction.StopNow,
            "a stable identity must not re-send the STOP")

        // STOPPED (already latched by the identity change) followed by another identity change.
        val stoppedHandoff = MotionHandoff()
        tick(stoppedHandoff, now, identity = "fw|1", stopLatched = true)
        val again = tick(stoppedHandoff, now + 50, identity = "fw|2", stopLatched = true)
        assertEquals(HandoffAction.Idle, again.action)
        assertEquals(HandoffState.IDLE, again.state, "STOPPED is left, not re-latched as engaged")
    }

    // (6) A stale intent while the link is still usable stops once, not every tick.
    @Test fun staleIntentOnALiveLinkStopsOnlyOnce() {
        val handoff = MotionHandoff()
        var now = 60_000L
        tick(handoff, now)
        tick(handoff, now + 50)
        val stale = tick(handoff, now + 500, renewedAt = now)
        assertTrue(stale.stopNow() != null)
        assertEquals(HandoffState.STOPPED, stale.state)
        repeat(3) {
            now += 100
            val next = tick(handoff, now + 500, renewedAt = 60_000L)
            assertEquals(HandoffAction.Idle, next.action, "a stale intent re-sent a STOP while latched")
        }
    }
}
