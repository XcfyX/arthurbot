package dev.mibot.core

import dev.mibot.core.link.DualLinkManager
import dev.mibot.core.link.HandoffAction
import dev.mibot.core.link.HandoffInput
import dev.mibot.core.link.HandoffState
import dev.mibot.core.link.IntentSource
import dev.mibot.core.link.LinkId
import dev.mibot.core.link.LinkObservation
import dev.mibot.core.link.LinkPreference
import dev.mibot.core.link.LinkState
import dev.mibot.core.link.MotionHandoff
import dev.mibot.core.link.MotionIntent
import dev.mibot.core.link.TelemetryDeduper
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DualLinkManagerTest {
    private fun healthy(link: LinkId, nowMs: Long, rtt: Long = 60) =
        LinkObservation(link, connected = true, authenticated = true, rttMs = rtt,
            ackTimeouts = 0, recentFailures = 0, telemetryAtMs = nowMs - 100)

    /** Still eligible, but clearly worse: lagging telemetry plus one ack timeout. */
    private fun laggard(link: LinkId, nowMs: Long) = LinkObservation(link, connected = true, authenticated = true,
        rttMs = 250, ackTimeouts = 1, recentFailures = 0, telemetryAtMs = nowMs - 1_500)

    @Test fun bothLinksAreScoredIndependently() {
        val now = 100_000L
        val manager = DualLinkManager()
        val scores = listOf(healthy(LinkId.BLE, now, rtt = 90),
            LinkObservation(LinkId.WIFI, connected = true, authenticated = true, rttMs = 60, telemetryAtMs = null))
            .map { manager.score(it, now) }
        assertEquals(LinkState.ELIGIBLE, scores[0].state)
        assertEquals(LinkState.DEGRADED, scores[1].state, "no telemetry means it cannot carry motion")
        assertTrue(scores[0].score > scores[1].score)
    }

    @Test fun unauthenticatedLinkIsUnavailableEvenWhenConnected() {
        val score = DualLinkManager().score(
            LinkObservation(LinkId.WIFI, connected = true, authenticated = false, telemetryAtMs = 999_000), 1_000_000)
        assertEquals(LinkState.UNAVAILABLE, score.state)
        assertEquals(0, score.score)
    }

    @Test fun staleTelemetryDegradesALinkAndBlocksMotion() {
        val now = 1_000_000L
        val score = DualLinkManager().score(
            LinkObservation(LinkId.BLE, connected = true, authenticated = true, rttMs = 50,
                telemetryAtMs = now - 5_000), now)
        assertEquals(LinkState.DEGRADED, score.state)
        assertTrue(score.reasons.any { it.contains("过期") })
    }

    @Test fun ackTimeoutsAndFailuresLowerTheScore() {
        val now = 1_000_000L
        val clean = DualLinkManager().score(healthy(LinkId.BLE, now), now)
        val dirty = DualLinkManager().score(
            healthy(LinkId.BLE, now).copy(ackTimeouts = 3, recentFailures = 2), now)
        assertTrue(dirty.score < clean.score)
        assertEquals(LinkState.DEGRADED, dirty.state, "three ack timeouts make the link unusable for motion")
    }

    @Test fun autoSelectsTheBetterLinkAndKeepsItUntilClearlyBeaten() {
        val manager = DualLinkManager(hysteresisMs = 1_000, minScoreGain = 15)
        val t0 = 100_000L
        val first = manager.decide(listOf(healthy(LinkId.WIFI, t0, rtt = 50), healthy(LinkId.BLE, t0, rtt = 200)), LinkPreference.AUTO, t0)
        assertEquals(LinkId.WIFI, first.selected, "Wi-Fi has the better RTT")
        assertTrue(first.switched)

        // BLE becomes slightly better; the incumbent must survive a small margin.
        val t1 = t0 + 500
        val slight = manager.decide(listOf(healthy(LinkId.WIFI, t1, rtt = 200), healthy(LinkId.BLE, t1, rtt = 50)), LinkPreference.AUTO, t1)
        assertEquals(LinkId.WIFI, slight.selected)
        assertFalse(slight.switched)
        assertTrue(slight.reason.contains("保持"))
    }

    @Test fun challengerMustHoldItsLeadForTheHysteresisWindow() {
        val manager = DualLinkManager(hysteresisMs = 1_000, minScoreGain = 15)
        val t0 = 100_000L
        manager.decide(listOf(healthy(LinkId.WIFI, t0, rtt = 50), healthy(LinkId.BLE, t0, rtt = 200)), LinkPreference.AUTO, t0)
        assertEquals("WIFI", manager.snapshot()["current"])

        // BLE is clearly better now (Wi-Fi lags on telemetry and carries an ack timeout), but the lead
        // must hold for the whole hysteresis window before the control channel moves.
        val t1 = t0 + 100
        val observing = manager.decide(listOf(laggard(LinkId.WIFI, t1), healthy(LinkId.BLE, t1, rtt = 30)),
            LinkPreference.AUTO, t1)
        assertEquals(LinkId.WIFI, observing.selected)
        assertTrue(observing.reason.contains("观察中"), observing.reason)

        // Once the lead has held for the window, the channel moves.
        val t2 = t1 + 1_100
        val moved = manager.decide(listOf(laggard(LinkId.WIFI, t2), healthy(LinkId.BLE, t2, rtt = 30)),
            LinkPreference.AUTO, t2)
        assertEquals(LinkId.BLE, moved.selected)
        assertTrue(moved.switched)
    }

    @Test fun manualPreferenceFallsBackAndReportsIt() {
        val manager = DualLinkManager()
        val now = 100_000L
        val decision = manager.decide(
            listOf(LinkObservation(LinkId.BLE, connected = false),
                healthy(LinkId.WIFI, now)), LinkPreference.PREFER_BLE, now)
        assertEquals(LinkId.WIFI, decision.selected)
        assertTrue(decision.fallback, "the console must be able to say the preference was not honoured")
    }

    @Test fun manualPreferenceIsHonouredWhenThatLinkIsEligible() {
        val manager = DualLinkManager()
        val now = 100_000L
        val decision = manager.decide(listOf(healthy(LinkId.BLE, now, rtt = 200), healthy(LinkId.WIFI, now, rtt = 20)),
            LinkPreference.PREFER_BLE, now)
        assertEquals(LinkId.BLE, decision.selected, "debug pinning wins over a better RTT")
        assertFalse(decision.fallback)
    }

    @Test fun noEligibleLinkMeansNoMotionChannel() {
        val manager = DualLinkManager()
        val now = 100_000L
        val decision = manager.decide(listOf(
            LinkObservation(LinkId.BLE, connected = true, authenticated = true, telemetryAtMs = now - 9_000),
            LinkObservation(LinkId.WIFI, connected = false)), LinkPreference.AUTO, now)
        assertNull(decision.selected)
        assertTrue(decision.reason.contains("降级"), decision.reason)
    }
    // ---- Q8 (#549): 0 ms escape, symmetric dwell, and the whole-outage first frame ---------------

    private fun gone(link: LinkId) = LinkObservation(link, connected = false)

    /** Still connected+authenticated but with no telemetry at all: DEGRADED, so not eligible. */
    private fun noTelemetry(link: LinkId) =
        LinkObservation(link, connected = true, authenticated = true, rttMs = 60, telemetryAtMs = null)

    @Test fun aDegradedIncumbentIsLeftImmediatelyWithoutWaitingForHysteresis() {
        val manager = DualLinkManager(hysteresisMs = 10_000)
        val t0 = 1_000_000L
        assertEquals(LinkId.WIFI,
            manager.decide(listOf(healthy(LinkId.WIFI, t0), healthy(LinkId.BLE, t0)), LinkPreference.AUTO, t0).selected)
        val now = t0 + 10
        val decision = manager.decide(listOf(noTelemetry(LinkId.WIFI), healthy(LinkId.BLE, now)), LinkPreference.AUTO, now)
        assertEquals(LinkId.BLE, decision.selected, "a degraded incumbent must not be held for hysteresisMs")
        assertTrue(decision.switched, "the switch happens on the very first frame")
    }

    @Test fun theZeroMillisecondEscapeIsSymmetricAndAlsoCoversAnUnavailableIncumbent() {
        val manager = DualLinkManager(hysteresisMs = 10_000)
        val t0 = 2_000_000L
        assertEquals(LinkId.BLE,
            manager.decide(listOf(gone(LinkId.WIFI), healthy(LinkId.BLE, t0)), LinkPreference.AUTO, t0).selected)
        val now = t0 + 10
        val decision = manager.decide(listOf(healthy(LinkId.WIFI, now), gone(LinkId.BLE)), LinkPreference.AUTO, now)
        assertEquals(LinkId.WIFI, decision.selected, "BLE→WIFI escapes just as fast as WIFI→BLE")
        assertTrue(decision.switched)
    }

    @Test fun aTenSecondDwellHoldsFor9999msAndSwitchesAt10000ms() {
        val manager = DualLinkManager(hysteresisMs = 10_000)
        val t0 = 3_000_000L
        assertEquals(LinkId.WIFI,
            manager.decide(listOf(healthy(LinkId.WIFI, t0), healthy(LinkId.BLE, t0)), LinkPreference.AUTO, t0).selected)
        // Both links stay eligible every tick; the challenger opens its dwell window at t0.
        fun tick(now: Long) = manager.decide(
            listOf(laggard(LinkId.WIFI, now), healthy(LinkId.BLE, now)), LinkPreference.AUTO, now)

        assertEquals(LinkId.WIFI, tick(t0).selected)
        val held = tick(t0 + 9_999)
        assertEquals(LinkId.WIFI, held.selected, "9,999 ms is still inside the dwell")
        assertFalse(held.switched)
        val switched = tick(t0 + 10_000)
        assertEquals(LinkId.BLE, switched.selected, "10,000 ms completes the dwell")
        assertTrue(switched.switched)
    }

    @Test fun anInterruptedLeadRestartsTheDwellTimer() {
        val manager = DualLinkManager(hysteresisMs = 10_000)
        val t0 = 4_000_000L
        assertEquals(LinkId.WIFI,
            manager.decide(listOf(healthy(LinkId.WIFI, t0), healthy(LinkId.BLE, t0)), LinkPreference.AUTO, t0).selected)
        // BLE leads from t0 …
        manager.decide(listOf(laggard(LinkId.WIFI, t0), healthy(LinkId.BLE, t0)), LinkPreference.AUTO, t0)
        // … the lead is interrupted at t0+5,000 (WIFI wins again → pending resets) …
        assertEquals(LinkId.WIFI, manager.decide(
            listOf(healthy(LinkId.WIFI, t0 + 5_000), laggard(LinkId.BLE, t0 + 5_000)),
            LinkPreference.AUTO, t0 + 5_000).selected)
        // … BLE leads again at t0+6,000, so its own 10 s starts there.
        manager.decide(listOf(laggard(LinkId.WIFI, t0 + 6_000), healthy(LinkId.BLE, t0 + 6_000)),
            LinkPreference.AUTO, t0 + 6_000)
        assertEquals(LinkId.WIFI, manager.decide(
            listOf(laggard(LinkId.WIFI, t0 + 15_000), healthy(LinkId.BLE, t0 + 15_000)),
            LinkPreference.AUTO, t0 + 15_000).selected, "9,000 ms after the restart is not enough")
        val switched = manager.decide(
            listOf(laggard(LinkId.WIFI, t0 + 16_000), healthy(LinkId.BLE, t0 + 16_000)),
            LinkPreference.AUTO, t0 + 16_000)
        assertEquals(LinkId.BLE, switched.selected)
        assertTrue(switched.switched)
    }

    @Test fun theFirstFrameOfAWholeLinkOutageReportsSwitchedAndTheNextDoesNot() {
        val manager = DualLinkManager(hysteresisMs = 10_000)
        val t0 = 5_000_000L
        assertEquals(LinkId.WIFI,
            manager.decide(listOf(healthy(LinkId.WIFI, t0), healthy(LinkId.BLE, t0)), LinkPreference.AUTO, t0).selected)
        val first = manager.decide(listOf(gone(LinkId.WIFI), gone(LinkId.BLE)), LinkPreference.AUTO, t0 + 10)
        assertNull(first.selected)
        assertTrue(first.switched, "losing the incumbent is a switch, even when nothing replaces it")
        val second = manager.decide(listOf(gone(LinkId.WIFI), gone(LinkId.BLE)), LinkPreference.AUTO, t0 + 20)
        assertFalse(second.switched, "a continuing outage is not a switch on every frame")
    }
}

class TelemetryDeduperTest {
    @Test fun duplicateSampleFromEitherLinkIsRejected() {
        val deduper = TelemetryDeduper()
        assertTrue(deduper.offer(5, 1_000, LinkId.WIFI) is TelemetryDeduper.Verdict.Accept)
        assertTrue(deduper.offer(5, 1_000, LinkId.BLE) is TelemetryDeduper.Verdict.Duplicate,
            "the same sample identity arriving on the second link is the same sample")
        assertEquals(1L, deduper.accepted)
        assertEquals(1L, deduper.rejectedDuplicate)
    }

    @Test fun olderSampleNeverOverwritesANewerOne() {
        val deduper = TelemetryDeduper()
        deduper.offer(5, 2_000, LinkId.BLE)
        val verdict = deduper.offer(5, 1_800, LinkId.WIFI)
        assertTrue(verdict is TelemetryDeduper.Verdict.Stale)
        assertEquals(200L, (verdict as TelemetryDeduper.Verdict.Stale).behindByMs)
        assertEquals(1L, deduper.accepted, "the stale frame must not become the current state")
    }

    @Test fun newBootRestartsTheSampleIdentity() {
        val deduper = TelemetryDeduper()
        deduper.offer(5, 2_000, LinkId.BLE)
        assertTrue(deduper.offer(6, 10, LinkId.WIFI) is TelemetryDeduper.Verdict.Accept,
            "a lower timestamp from a new boot is a new identity, not a stale frame")
        assertEquals(2L, deduper.accepted)
    }

    @Test fun countersExplainWhatWasRejected() {
        val deduper = TelemetryDeduper()
        deduper.offer(1, 100, LinkId.BLE)
        deduper.offer(1, 100, LinkId.WIFI)
        deduper.offer(1, 50, LinkId.WIFI)
        val snapshot = deduper.snapshot()
        assertEquals(1L, snapshot["accepted"]); assertEquals(1L, snapshot["duplicate"]); assertEquals(1L, snapshot["stale"])
        assertEquals("BLE", snapshot["lastFrom"])
    }
}

class MotionHandoffBasicTest {
    private val identity = "boot589|session4|epoch1"

    private fun input(
        nowMs: Long,
        holding: Boolean = true,
        intent: MotionIntent? = MotionIntent.Drive(60, 60),
        activeLink: LinkId? = LinkId.WIFI,
        available: Set<LinkId> = setOf(LinkId.WIFI, LinkId.BLE),
        revoked: Boolean = true,
        stopLatched: Boolean = false,
        fault: Boolean = false,
        renewedAtMs: Long = nowMs,
        id: String = identity,
        source: IntentSource = IntentSource.MANUAL,
    ) = HandoffInput(nowMs, holding, intent, source, renewedAtMs, activeLink, available, revoked, stopLatched, fault, id)

    @Test fun holdingOnAHealthyLinkKeepsRenewingOnIt() {
        val handoff = MotionHandoff()
        val result = handoff.onTick(input(nowMs = 10_000))
        assertEquals(HandoffState.HOLDING, result.state)
        val action = result.action as HandoffAction.Renew
        assertEquals(LinkId.WIFI, action.link)
        assertEquals(MotionIntent.Drive(60, 60), action.intent)
    }

    @Test fun wifiDropContinuesTheLivePressOnBle() {
        val handoff = MotionHandoff(intentFreshMs = 400, maxHandoffPauseMs = 1_500)
        handoff.onTick(input(nowMs = 10_000))
        // Wi-Fi dies mid-press; the finger never moved, so the intent is re-sampled every tick.
        val lost = handoff.onTick(input(nowMs = 10_100, activeLink = null, available = setOf(LinkId.BLE), revoked = false))
        assertEquals(HandoffState.REVOKING, lost.state)
        assertTrue(lost.action is HandoffAction.Refused, "cannot move until the old session is proven dead")

        val resumed = handoff.onTick(input(nowMs = 10_200, activeLink = null, available = setOf(LinkId.BLE), revoked = true))
        assertEquals(HandoffState.RESUMED, resumed.state)
        val action = resumed.action as HandoffAction.Renew
        assertEquals(LinkId.BLE, action.link)
        assertEquals(MotionIntent.Drive(60, 60), action.intent, "the live intent continues, not a cached frame")
    }

    @Test fun bleToWifiHandoffIsSymmetric() {
        val handoff = MotionHandoff()
        handoff.onTick(input(nowMs = 1_000, activeLink = LinkId.BLE, available = setOf(LinkId.BLE)))
        val resumed = handoff.onTick(input(nowMs = 1_100, activeLink = null, available = setOf(LinkId.WIFI), revoked = true))
        assertEquals(HandoffState.RESUMED, resumed.state)
        assertEquals(LinkId.WIFI, (resumed.action as HandoffAction.Renew).link)
    }

    @Test fun releasingDuringHandoffStopsImmediately() {
        val handoff = MotionHandoff()
        handoff.onTick(input(nowMs = 1_000))
        val released = handoff.onTick(input(nowMs = 1_050, holding = false, activeLink = null, available = emptySet()))
        assertEquals(HandoffState.IDLE, released.state)
        val stop = released.action as HandoffAction.StopNow
        assertEquals("松手停止", stop.reason)
    }

    @Test fun stopLatchedDuringHandoffStopsAndInvalidatesTheIntent() {
        val handoff = MotionHandoff()
        handoff.onTick(input(nowMs = 1_000))
        val stopped = handoff.onTick(input(nowMs = 1_050, stopLatched = true))
        assertEquals(HandoffState.STOPPED, stopped.state)
        assertTrue(stopped.action is HandoffAction.StopNow)
        // Even a still-held finger must not resume afterwards.
        val after = handoff.onTick(input(nowMs = 1_100, stopLatched = true))
        assertTrue(after.action !is HandoffAction.Renew)
        // The moment the latch clears is the one that used to be untested: clearing STOP must not
        // revive the press that the latch already invalidated. A new press needs a finger-up first.
        val cleared = handoff.onTick(input(nowMs = 1_150, stopLatched = false))
        assertEquals(HandoffState.STOPPED, cleared.state,
            "clearing the STOP latch must not turn the same held press back into motion")
        assertTrue(cleared.action is HandoffAction.StopNow || cleared.action is HandoffAction.Refused,
            "a press voided by STOP must stay voided after the latch clears, got ${cleared.action}")
        val released = handoff.onTick(input(nowMs = 1_200, holding = false, stopLatched = false))
        assertEquals(HandoffState.IDLE, released.state)
        val freshPress = handoff.onTick(input(nowMs = 1_250, stopLatched = false))
        assertEquals(HandoffState.HOLDING, freshPress.state, "a new press after release is allowed")
        assertEquals(MotionIntent.Drive(60, 60), (freshPress.action as HandoffAction.Renew).intent)
    }

    @Test fun faultDuringHandoffStopsAndRefusesResumption() {
        val handoff = MotionHandoff()
        handoff.onTick(input(nowMs = 1_000))
        val faulted = handoff.onTick(input(nowMs = 1_050, fault = true))
        assertEquals(HandoffState.STOPPED, faulted.state)
        assertTrue((faulted.action as HandoffAction.StopNow).reason.contains("故障"))
        // Clearing the fault is the second untested moment: the held press must not resume either.
        val cleared = handoff.onTick(input(nowMs = 1_100, fault = false))
        assertEquals(HandoffState.STOPPED, cleared.state,
            "clearing the fault must not resume the press it stopped")
        assertTrue(cleared.action is HandoffAction.StopNow || cleared.action is HandoffAction.Refused,
            "a faulted press must stay voided after the fault clears, got ${cleared.action}")
        val late = handoff.onTick(input(nowMs = 1_150, fault = false, activeLink = null,
            available = setOf(LinkId.BLE), revoked = true))
        assertTrue(late.action !is HandoffAction.Renew,
            "a voided press must not hand over to a surviving link, got ${late.action}")
    }

    @Test fun identityChangeInvalidatesTheIntentAndStops() {
        val handoff = MotionHandoff()
        handoff.onTick(input(nowMs = 1_000))
        val changed = handoff.onTick(input(nowMs = 1_050, id = "boot590|session5|epoch1"))
        assertEquals(HandoffState.STOPPED, changed.state)
        assertTrue(changed.action is HandoffAction.StopNow)
        assertTrue(changed.reason.contains("身份变化"))
    }

    @Test fun handoffIsRefusedWhileTheOldSessionIsNotProvenRevoked() {
        val handoff = MotionHandoff()
        handoff.onTick(input(nowMs = 1_000))
        val result = handoff.onTick(input(nowMs = 1_100, activeLink = null, available = setOf(LinkId.BLE), revoked = false))
        assertEquals(HandoffState.REVOKING, result.state)
        val refused = result.action as HandoffAction.Refused
        assertTrue(refused.reason.contains("撤销"), refused.reason)
    }

    @Test fun aLongOutageNeverResumesAStalePress() {
        val handoff = MotionHandoff(maxHandoffPauseMs = 1_500)
        handoff.onTick(input(nowMs = 1_000))
        // The finger is nominally still down, but the gap is far too long: the intent is not trusted.
        val late = handoff.onTick(input(nowMs = 5_000, activeLink = null, available = setOf(LinkId.BLE), revoked = true))
        assertEquals(HandoffState.REFUSED, late.state)
        assertTrue(late.action is HandoffAction.Refused)
    }

    @Test fun aStaleGestureSampleIsRefusedEvenWhileHolding() {
        val handoff = MotionHandoff(intentFreshMs = 400)
        handoff.onTick(input(nowMs = 1_000))
        val result = handoff.onTick(input(nowMs = 1_600, renewedAtMs = 1_000, activeLink = null,
            available = setOf(LinkId.BLE), revoked = true))
        assertEquals(HandoffState.REFUSED, result.state)
        assertTrue(result.reason.contains("手势已失效"))
    }

    @Test fun aLinkThatIsOnlineButNotAuthenticatedCannotTakeOver() {
        val handoff = MotionHandoff()
        handoff.onTick(input(nowMs = 1_000))
        val result = handoff.onTick(input(nowMs = 1_100, activeLink = null, available = emptySet(), revoked = true))
        assertEquals(HandoffState.SOURCE_LOST, result.state)
        assertTrue((result.action as HandoffAction.Refused).reason.contains("无健康链路"))
    }

    @Test fun autonomousIntentNeverEntersTheHandoffPath() {
        val handoff = MotionHandoff()
        val result = handoff.onTick(input(nowMs = 1_000, activeLink = null, available = setOf(LinkId.BLE),
            source = IntentSource.AUTONOMOUS))
        assertEquals(HandoffState.IDLE, result.state)
        assertTrue(result.action is HandoffAction.Idle)
        assertTrue(result.reason.contains("非手动"))
    }

    @Test fun noIntentMeansNoMotionAndNoHandoff() {
        val handoff = MotionHandoff()
        val result = handoff.onTick(input(nowMs = 1_000, intent = null))
        assertEquals(HandoffState.IDLE, result.state)
        assertTrue(result.action is HandoffAction.Idle)
    }

    @Test fun onlyOneLinkEverReceivesARenewal() {
        val handoff = MotionHandoff()
        val first = handoff.onTick(input(nowMs = 1_000))
        val second = handoff.onTick(input(nowMs = 1_100))
        val links = listOf(first, second).map { (it.action as HandoffAction.Renew).link }.toSet()
        assertEquals(setOf(LinkId.WIFI), links, "two links never hold the same motion intent")
    }

    @Test fun resetClearsTheStateMachine() {
        val handoff = MotionHandoff()
        handoff.onTick(input(nowMs = 1_000, stopLatched = true))
        assertEquals(HandoffState.STOPPED, handoff.state)
        handoff.reset()
        assertEquals(HandoffState.IDLE, handoff.state)
        assertNull(handoff.lastRefusalReason)
    }

}
