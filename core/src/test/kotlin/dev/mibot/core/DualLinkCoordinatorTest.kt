package dev.mibot.core

import dev.mibot.core.link.ControlAction
import dev.mibot.core.link.DualLinkCoordinator
import dev.mibot.core.link.EspOwnership
import dev.mibot.core.link.HandoffState
import dev.mibot.core.link.IntentSource
import dev.mibot.core.link.LinkId
import dev.mibot.core.link.LinkPreference
import dev.mibot.core.link.LinkSnapshot
import dev.mibot.core.link.MotionIntent
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DualLinkCoordinatorTest {
    private val press = MotionIntent.Drive(60, 60)

    private fun ready(link: LinkId, nowMs: Long, owns: Boolean = false, rtt: Long? = if (link == LinkId.BLE) null else 40,
                      telemetryAgeMs: Long = 100, ackTimeouts: Int = 0, linkFault: Boolean = false) = LinkSnapshot(
        link = link, connected = true, authenticated = true, ownsSession = owns,
        rttMs = rtt, ackTimeouts = ackTimeouts, recentFailures = 0,
        telemetryAtMs = nowMs - telemetryAgeMs, motionReady = !linkFault, linkFault = linkFault,
    )

    private fun dead(link: LinkId) = LinkSnapshot(
        link = link, connected = false, authenticated = false, ownsSession = false,
        rttMs = null, ackTimeouts = 0, recentFailures = 1, telemetryAtMs = null, motionReady = false,
    )

    /** The ESP's own statement, derived from the snapshots unless a test overrides it. */
    private fun ownershipOf(snapshots: List<LinkSnapshot>): EspOwnership =
        snapshots.firstOrNull { it.ownsSession }?.let { EspOwnership.Held(it.link) } ?: EspOwnership.None

    private fun input(
        nowMs: Long, snapshots: List<LinkSnapshot>, holding: Boolean = true,
        intentRenewedAtMs: Long = nowMs, stopLatched: Boolean = false, fault: Boolean = false,
        foreignOwner: Boolean = false, identity: String = "fw1|boot7",
        espOwnership: EspOwnership = ownershipOf(snapshots),
        source: IntentSource = IntentSource.MANUAL,
        lastAcceptedControlAtMs: Long = 0,
        allowPersistentHandoff: Boolean = false,
    ) = DualLinkCoordinator.Input(nowMs, snapshots, holding, press, intentRenewedAtMs,
        stopLatched, fault, foreignOwner, identity, espOwnership, source, lastAcceptedControlAtMs,
        allowPersistentHandoff = allowPersistentHandoff)

    // ------------------------------------------------------------------ selection

    @Test fun wifiOnlyPressIgnoresBlePreferenceAndNeverTransfersOnDisconnect() {
        val c = DualLinkCoordinator(); c.preference = LinkPreference.PREFER_BLE
        var now = 10_000L
        assertEquals(ControlAction.Renew(LinkId.WIFI, press), c.tick(input(now,
            listOf(ready(LinkId.WIFI, now, owns = true), ready(LinkId.BLE, now)))
            .copy(requiredLink = LinkId.WIFI)).action)
        now += 100
        val lost = c.tick(input(now, listOf(dead(LinkId.WIFI), ready(LinkId.BLE, now, owns = true))))
        assertTrue(lost.pressInvalidated)
        assertTrue(lost.action is ControlAction.Stop || lost.action is ControlAction.Refused)
        now += 100
        val recovered = c.tick(input(now, listOf(ready(LinkId.WIFI, now, owns = true), ready(LinkId.BLE, now))))
        assertTrue(recovered.pressInvalidated)
        assertFalse(recovered.action is ControlAction.Renew || recovered.action is ControlAction.Transfer)
        c.tick(input(now, listOf(ready(LinkId.BLE, now, owns = true)), holding = false))
        now += 100
        assertEquals(ControlAction.Renew(LinkId.BLE, press),
            c.tick(input(now, listOf(ready(LinkId.BLE, now, owns = true)))).action)
    }

    @Test fun wifiOnlyPressCannotStartOnBleWhenWifiIsAlreadyGone() {
        val c = DualLinkCoordinator()
        val out = c.tick(input(10_000, listOf(dead(LinkId.WIFI), ready(LinkId.BLE, 10_000, owns = true)))
            .copy(requiredLink = LinkId.WIFI))
        assertTrue(out.pressInvalidated)
        assertFalse(out.action is ControlAction.Renew || out.action is ControlAction.Transfer)
    }

    @Test fun aLivePressStaysOnItsLinkEvenWhenTheOtherOneLooksBetter() {
        val c = DualLinkCoordinator(); c.preference=LinkPreference.PREFER_WIFI
        var now = 10_000L
        val first = c.tick(input(now, listOf(ready(LinkId.WIFI, now, owns = true, rtt = 200), ready(LinkId.BLE, now, rtt = 30))))
        assertEquals(ControlAction.Renew(LinkId.WIFI, press), first.action)
        now += 300; c.preference=LinkPreference.AUTO
        val second = c.tick(input(now, listOf(ready(LinkId.WIFI, now, owns = true, rtt = 200), ready(LinkId.BLE, now, rtt = 30))))
        assertEquals(ControlAction.Renew(LinkId.WIFI, press), second.action, "a better RTT never interrupts a press")
    }

    @Test fun preferenceOnlyAppliesToTheNextPressNotToTheLiveOne() {
        val c = DualLinkCoordinator()
        var now = 100_000L
        c.tick(input(now, listOf(ready(LinkId.WIFI, now, owns = true), ready(LinkId.BLE, now))))
        c.preference = LinkPreference.PREFER_BLE
        now += 200
        assertEquals(ControlAction.Renew(LinkId.WIFI, press),
            c.tick(input(now, listOf(ready(LinkId.WIFI, now, owns = true), ready(LinkId.BLE, now)))).action)
        val idle = c.tick(input(now, listOf(ready(LinkId.WIFI, now, owns = true), ready(LinkId.BLE, now)), holding = false))
        assertEquals(LinkId.BLE, idle.decision.selected)
    }

    @Test fun bothLinksAreRankedIndependentlyAndDegradationIsReported() {
        val c = DualLinkCoordinator()
        val now = 110_000L
        val sampled = c.tick(input(now, listOf(
            ready(LinkId.WIFI, now, owns = true, telemetryAgeMs = 1_500, ackTimeouts = 3),
            ready(LinkId.BLE, now),
        ), holding = false))
        val wifi = sampled.decision.scores.first { it.link == LinkId.WIFI }
        val ble = sampled.decision.scores.first { it.link == LinkId.BLE }
        assertTrue(wifi.score < ble.score, "a stale, timing-out link must score lower")
        assertEquals(LinkId.BLE, sampled.decision.selected)
    }

    // ------------------------------------------------------------------ hand-off

    @Test fun losingTheOwningLinkRequestsAHandoverAndNeverRenewsBeforeItIsGranted() {
        val c = DualLinkCoordinator()
        var now = 20_000L
        c.tick(input(now, listOf(ready(LinkId.WIFI, now, owns = true), ready(LinkId.BLE, now)), lastAcceptedControlAtMs = now))
        now += 120
        val lost = c.tick(input(now, listOf(dead(LinkId.WIFI), ready(LinkId.BLE, now)), lastAcceptedControlAtMs = now - 120))
        assertEquals(ControlAction.Transfer(LinkId.BLE), lost.action, "the press must ask for the session, not assume it")
        assertEquals(null, lost.controlLink, "nothing may be renewed before the hand-over is granted")
        now += 40
        val resumed = c.tick(input(now, listOf(dead(LinkId.WIFI), ready(LinkId.BLE, now, owns = true)), lastAcceptedControlAtMs = now - 160))
        assertEquals(ControlAction.Renew(LinkId.BLE, press), resumed.action)
        assertEquals(HandoffState.RESUMED, resumed.handoffState)
    }

    @Test fun theHandoffWindowIsMeasuredFromAnAcknowledgedFrameNotFromADecision() {
        val c = DualLinkCoordinator()
        var now = 30_000L
        c.tick(input(now, listOf(ready(LinkId.WIFI, now, owns = true), ready(LinkId.BLE, now)), lastAcceptedControlAtMs = now))
        // The last frame the ESP acknowledged was 4 s ago: the outage is already over budget even
        // though the coordinator kept deciding to renew right up to this tick.
        now += 4_000
        val late = c.tick(input(now, listOf(dead(LinkId.WIFI), ready(LinkId.BLE, now)),
            lastAcceptedControlAtMs = now - 4_000))
        assertTrue(late.action is ControlAction.Refused, "got ${late.action}")
        assertEquals(null, late.controlLink)
    }

    @Test fun aHandoverThatNeverCompletesIsRefusedInsteadOfHanging() {
        val c = DualLinkCoordinator()
        var now = 40_000L
        c.tick(input(now, listOf(ready(LinkId.WIFI, now, owns = true), ready(LinkId.BLE, now))))
        now += 120
        assertTrue(c.tick(input(now, listOf(dead(LinkId.WIFI), ready(LinkId.BLE, now)))).action is ControlAction.Transfer)
        now += 2_000
        val late = c.tick(input(now, listOf(dead(LinkId.WIFI), ready(LinkId.BLE, now))))
        assertTrue(late.action is ControlAction.Refused, "got ${late.action}")
        assertEquals(null, late.controlLink)
    }

    /** B5e-11: the persistent-handoff switch may not bypass the interrupt-timeout hard stop. */
    @Test fun persistentHandoffCannotReviveAPressPastTheInterruptTimeout() {
        val c = DualLinkCoordinator()
        val pause = 1_500L
        var now = 45_000L
        c.tick(input(now, listOf(ready(LinkId.WIFI, now, owns = true), ready(LinkId.BLE, now)),
            lastAcceptedControlAtMs = now, allowPersistentHandoff = true))
        now += pause + 1
        val late = c.tick(input(now, listOf(dead(LinkId.WIFI), ready(LinkId.BLE, now, owns = true)),
            lastAcceptedControlAtMs = now - pause - 1,
            allowPersistentHandoff = true))
        assertTrue(late.pressInvalidated)
        assertTrue(late.action is ControlAction.Refused || late.action is ControlAction.Stop,
            "a persistent-handoff press must not resume after the hard-stop window: ${late.action}")
        assertEquals(null, late.controlLink)
    }

    /** B5e-11: a required link that is gone invalidates even with persistent handoff enabled. */
    @Test fun persistentHandoffCannotIgnoreALostRequiredLink() {
        val c = DualLinkCoordinator()
        val now = 46_000L
        val out = c.tick(input(now, listOf(dead(LinkId.WIFI), ready(LinkId.BLE, now, owns = true)),
            lastAcceptedControlAtMs = now).copy(requiredLink = LinkId.WIFI)
            .copy(allowPersistentHandoff = true))
        assertTrue(out.pressInvalidated, "required link loss must void the press even with handoff enabled")
        assertFalse(out.action is ControlAction.Renew || out.action is ControlAction.Transfer)
        assertEquals(null, out.controlLink)
    }

    @Test fun anIdlePressAsksForTheSessionInsteadOfRenewingWithoutOne() {
        val c = DualLinkCoordinator()
        val now = 50_000L
        val asked = c.tick(input(now, listOf(ready(LinkId.WIFI, now), ready(LinkId.BLE, now))))
        assertEquals(ControlAction.Transfer(asked.decision.selected!!), asked.action)
        assertEquals(null, asked.controlLink)
    }

    @Test fun aPressWithNoUsableLinkIsRefusedNotQueued() {
        val c = DualLinkCoordinator()
        val now = 60_000L
        c.tick(input(now, listOf(ready(LinkId.WIFI, now, owns = true))))
        val nothing = c.tick(input(now + 100, listOf(dead(LinkId.WIFI), dead(LinkId.BLE))))
        assertTrue(nothing.action is ControlAction.Refused, "got ${nothing.action}")
        assertTrue(nothing.reason.isNotBlank(), "a refusal must say why")
        assertEquals(null, nothing.controlLink)
    }

    // ------------------------------------------------------------------ ownership evidence

    @Test fun aContradictoryOwnershipClaimIsNotProofTheOldSessionIsGone() {
        val c = DualLinkCoordinator()
        var now = 70_000L
        c.tick(input(now, listOf(ready(LinkId.WIFI, now, owns = true), ready(LinkId.BLE, now)), lastAcceptedControlAtMs = now))
        now += 100
        // BLE now claims the session, but the ESP still reports Wi-Fi as the owner. A per-link claim is
        // not evidence: the coordinator must not renew, it must wait for the controller to say otherwise.
        val contradiction = c.tick(input(now, listOf(dead(LinkId.WIFI), ready(LinkId.BLE, now, owns = true)),
            espOwnership = EspOwnership.Held(LinkId.WIFI), lastAcceptedControlAtMs = now - 100))
        assertTrue(contradiction.action is ControlAction.Refused, "got ${contradiction.action}")
        assertEquals(null, contradiction.controlLink)
    }

    @Test fun unknownOwnershipIsNeverTreatedAsRevoked() {
        val c = DualLinkCoordinator()
        var now = 80_000L
        c.tick(input(now, listOf(ready(LinkId.WIFI, now, owns = true), ready(LinkId.BLE, now)), lastAcceptedControlAtMs = now))
        now += 100
        val unknown = c.tick(input(now, listOf(dead(LinkId.WIFI), ready(LinkId.BLE, now, owns = true)),
            espOwnership = EspOwnership.Unknown, lastAcceptedControlAtMs = now - 100))
        assertTrue(unknown.action is ControlAction.Refused, "got ${unknown.action}")
        assertEquals(null, unknown.controlLink)
    }

    @Test fun theControllerReportingNoOwnerIsProofEnough() {
        val c = DualLinkCoordinator()
        var now = 90_000L
        c.tick(input(now, listOf(ready(LinkId.WIFI, now, owns = true), ready(LinkId.BLE, now)), lastAcceptedControlAtMs = now))
        now += 100
        val resumed = c.tick(input(now, listOf(dead(LinkId.WIFI), ready(LinkId.BLE, now, owns = true)),
            espOwnership = EspOwnership.None, lastAcceptedControlAtMs = now - 100))
        assertEquals(ControlAction.Renew(LinkId.BLE, press), resumed.action)
    }

    @Test fun anotherControllersSessionIsProofThatOurOldOneIsGone() {
        val c = DualLinkCoordinator()
        var now = 92_000L
        c.tick(input(now, listOf(ready(LinkId.WIFI, now, owns = true), ready(LinkId.BLE, now)), lastAcceptedControlAtMs = now))
        now += 100
        val resumed = c.tick(input(now, listOf(dead(LinkId.WIFI), ready(LinkId.BLE, now, owns = true)),
            espOwnership = EspOwnership.Held(LinkId.USB), lastAcceptedControlAtMs = now - 100))
        assertEquals(ControlAction.Renew(LinkId.BLE, press), resumed.action)
    }

    // ------------------------------------------------------------------ press invalidation

    @Test fun releasingTheFingerStopsImmediately() {
        val c = DualLinkCoordinator()
        var now = 100_000L
        c.tick(input(now, listOf(ready(LinkId.WIFI, now, owns = true))))
        now += 100
        val released = c.tick(input(now, listOf(ready(LinkId.WIFI, now, owns = true)), holding = false))
        assertEquals(ControlAction.Stop(LinkId.WIFI, "松手停止"), released.action)
        assertEquals(null, c.activeLink)
    }

    @Test fun stopFaultAndAForeignOwnerAllStopAPress() {
        val c = DualLinkCoordinator()
        val now = 110_000L
        c.tick(input(now, listOf(ready(LinkId.WIFI, now, owns = true))))
        assertEquals(ControlAction.Stop(LinkId.WIFI, "STOP 锁存"),
            c.tick(input(now + 10, listOf(ready(LinkId.WIFI, now, owns = true)), stopLatched = true)).action)
        val stopped = c.tick(input(now + 10, listOf(ready(LinkId.WIFI, now, owns = true)), stopLatched = true))
        assertTrue(stopped.pressInvalidated)
        // The latch clears while the same key is still held: the press stays void, it may not resume.
        val cleared = c.tick(input(now + 20, listOf(ready(LinkId.WIFI, now, owns = true))))
        assertTrue(cleared.action is ControlAction.Refused, "got ${cleared.action}")
        assertTrue(cleared.pressInvalidated)
        c.tick(input(now + 30, listOf(ready(LinkId.WIFI, now, owns = true)), holding = false))
        c.tick(input(now + 40, listOf(ready(LinkId.WIFI, now, owns = true))))
        val faulted = c.tick(input(now + 50, listOf(ready(LinkId.WIFI, now, owns = true)), fault = true))
        assertEquals(ControlAction.Stop(LinkId.WIFI, "故障锁定"), faulted.action)
        assertTrue(faulted.pressInvalidated)
        // Clearing the reported fault is the second untested transition: the press must still be void.
        val faultCleared = c.tick(input(now + 60, listOf(ready(LinkId.WIFI, now, owns = true))))
        assertTrue(faultCleared.action is ControlAction.Refused, "got ${faultCleared.action}")
        assertTrue(faultCleared.pressInvalidated)
        c.tick(input(now + 70, listOf(ready(LinkId.WIFI, now, owns = true)), holding = false))
        assertEquals(ControlAction.Renew(LinkId.WIFI, press),
            c.tick(input(now + 80, listOf(ready(LinkId.WIFI, now, owns = true)))).action)
    }

    @Test fun aStopVoidsThePressUntilTheFingerIsLifted() {
        val c = DualLinkCoordinator()
        var now = 120_000L
        c.tick(input(now, listOf(ready(LinkId.WIFI, now, owns = true))))
        val stopped = c.tick(input(now + 10, listOf(ready(LinkId.WIFI, now, owns = true)), stopLatched = true))
        assertEquals(ControlAction.Stop(LinkId.WIFI, "STOP 锁存"), stopped.action)
        assertTrue(stopped.pressInvalidated)
        // The latch clears and the healthiest possible links are available, but the operator is still
        // holding the same key: the STOP must not be followed by a silent resume.
        now += 200
        val stillHeld = c.tick(input(now, listOf(ready(LinkId.WIFI, now, owns = true), ready(LinkId.BLE, now))))
        assertTrue(stillHeld.action is ControlAction.Refused, "got ${stillHeld.action}")
        assertTrue(stillHeld.pressInvalidated)
        assertEquals(null, stillHeld.controlLink)
        // Letting go clears it; pressing again is a new, valid press.
        c.tick(input(now + 10, listOf(ready(LinkId.WIFI, now, owns = true)), holding = false))
        now += 20
        val fresh = c.tick(input(now, listOf(ready(LinkId.WIFI, now, owns = true))))
        assertEquals(ControlAction.Renew(LinkId.WIFI, press), fresh.action)
        assertFalse(fresh.pressInvalidated)
    }

    @Test fun anotherControllerTakingTheSessionStopsAndVoidsThePress() {
        val c = DualLinkCoordinator()
        val now = 130_000L
        c.tick(input(now, listOf(ready(LinkId.WIFI, now, owns = true))))
        val foreign = c.tick(input(now + 20, listOf(ready(LinkId.WIFI, now), ready(LinkId.BLE, now)), foreignOwner = true))
        assertEquals(ControlAction.Stop(LinkId.WIFI, "STOP 锁存"), foreign.action)
        assertEquals(null, foreign.controlLink)
        assertTrue(foreign.pressInvalidated)
    }

    @Test fun aRebootInvalidatesThePress() {
        val c = DualLinkCoordinator()
        val now = 140_000L
        c.tick(input(now, listOf(ready(LinkId.WIFI, now, owns = true))))
        val rebooted = c.tick(input(now + 20, listOf(ready(LinkId.WIFI, now, owns = true)), identity = "fw1|boot8"))
        assertEquals(ControlAction.Stop(LinkId.WIFI, "身份变化，旧意图作废"), rebooted.action)
        assertTrue(rebooted.pressInvalidated)
        // The new session is healthy and the finger is still down, but it must not be replayed onto it.
        val stillHeld = c.tick(input(now + 40, listOf(ready(LinkId.WIFI, now, owns = true)), identity = "fw1|boot8"))
        assertTrue(stillHeld.action is ControlAction.Refused, "got ${stillHeld.action}")
        assertTrue(stillHeld.pressInvalidated)
        assertEquals(null, stillHeld.controlLink)
        // Only a fresh press on the new identity is allowed.
        c.tick(input(now + 50, listOf(ready(LinkId.WIFI, now, owns = true)), holding = false, identity = "fw1|boot8"))
        assertEquals(ControlAction.Renew(LinkId.WIFI, press),
            c.tick(input(now + 60, listOf(ready(LinkId.WIFI, now, owns = true)), identity = "fw1|boot8")).action)
    }

    // ------------------------------------------------------------------ intent eligibility

    @Test fun anExpiredGestureIsNeverContinued() {
        val c = DualLinkCoordinator()
        val now = 150_000L
        c.tick(input(now, listOf(ready(LinkId.WIFI, now, owns = true))))
        val stale = c.tick(input(now + 900, listOf(dead(LinkId.WIFI), ready(LinkId.BLE, now + 900)), intentRenewedAtMs = now))
        assertTrue(stale.action is ControlAction.Refused, "got ${stale.action}")
    }

    @Test fun anAutonomousIntentNeverEntersTheHandoff() {
        val c = DualLinkCoordinator()
        val now = 160_000L
        c.tick(input(now, listOf(ready(LinkId.WIFI, now, owns = true))))
        val autonomous = c.tick(input(now + 40, listOf(dead(LinkId.WIFI), ready(LinkId.BLE, now + 40)),
            source = IntentSource.AUTONOMOUS))
        assertEquals(ControlAction.None, autonomous.action, "only a live manual press may be carried across links")
        assertEquals(null, autonomous.controlLink)
    }

    @Test fun aNewPressDoesNotInheritThePreviousOutage() {
        val c = DualLinkCoordinator()
        var now = 170_000L
        c.tick(input(now, listOf(ready(LinkId.WIFI, now, owns = true))))
        now += 500
        c.tick(input(now, listOf(dead(LinkId.WIFI), ready(LinkId.BLE, now)), holding = false))
        // A brand new press must be measured from its own start, not from the previous outage.
        now += 20
        val fresh = c.tick(input(now, listOf(ready(LinkId.BLE, now, owns = true)), lastAcceptedControlAtMs = 0))
        assertEquals(ControlAction.Renew(LinkId.BLE, press), fresh.action)
    }

    @Test fun deduperAcceptsOnlyFramesThatAdvanceTheSample() {
        val c = DualLinkCoordinator()
        assertEquals(TelemetryVerdict.ACCEPT, verdict(c.noteTelemetry(LinkId.WIFI, 7, 1_000)))
        assertEquals(TelemetryVerdict.DUPLICATE, verdict(c.noteTelemetry(LinkId.BLE, 7, 1_000)))
        assertEquals(TelemetryVerdict.ACCEPT, verdict(c.noteTelemetry(LinkId.BLE, 7, 1_100)))
        assertEquals(TelemetryVerdict.STALE, verdict(c.noteTelemetry(LinkId.WIFI, 7, 1_050)))
        assertEquals(TelemetryVerdict.ACCEPT, verdict(c.noteTelemetry(LinkId.WIFI, 8, 10)))
        assertFalse(c.snapshot().isEmpty())
    }
    @Test fun rebootDuringPendingTransferVoidsPressUntilRelease() {
        val c = DualLinkCoordinator();val now=20_000L
        c.tick(input(now,listOf(ready(LinkId.WIFI,now,owns=true))))
        val transfer = c.tick(input(now+200,listOf(dead(LinkId.WIFI),ready(LinkId.BLE,now+200))))
        assertTrue(transfer.action is ControlAction.Transfer)
        assertTrue(c.tick(input(now+300,listOf(ready(LinkId.BLE,now+300,owns=true)),identity="fw1|boot8")).pressInvalidated)
        assertTrue(c.tick(input(now+400,listOf(ready(LinkId.BLE,now+400,owns=true)),identity="fw1|boot8")).action is ControlAction.Refused)
    }
    @Test fun lateRecoveryDoesNotReviveAnExpiredPress() {
        val c=DualLinkCoordinator();val now=30_000L
        c.tick(input(now,listOf(ready(LinkId.WIFI,now,owns=true)),lastAcceptedControlAtMs=now))
        c.tick(input(now+1600,listOf(dead(LinkId.WIFI),ready(LinkId.BLE,now+1600)),lastAcceptedControlAtMs=now))
        val result=c.tick(input(now+1700,listOf(ready(LinkId.BLE,now+1700,owns=true)),lastAcceptedControlAtMs=now))
        assertTrue(result.pressInvalidated);assertTrue(result.action is ControlAction.Refused)
    }
    @Test fun onlineLinkThatLostOwnershipCannotRenew() {
        val c=DualLinkCoordinator();val now=40_000L
        c.tick(input(now,listOf(ready(LinkId.WIFI,now,owns=true))))
        val result=c.tick(input(now+100,listOf(ready(LinkId.WIFI,now+100)),espOwnership=EspOwnership.Held(LinkId.WIFI,999),foreignOwner=true))
        assertFalse(result.action is ControlAction.Renew);assertTrue(result.pressInvalidated)
    }

    @Test fun explicitPreferenceOnANewPressRequestsTheOtherOwner() {
        val c=DualLinkCoordinator();c.preference=LinkPreference.PREFER_BLE;val now=50_000L
        val result=c.tick(input(now,listOf(ready(LinkId.WIFI,now,owns=true),ready(LinkId.BLE,now))))
        assertEquals(ControlAction.Transfer(LinkId.BLE),result.action)
    }
    @Test fun aRecoveredNonOwnerCannotOverrideTheGrantedHandoff() {
        val c=DualLinkCoordinator();c.preference=LinkPreference.PREFER_BLE;val now=60_000L
        c.tick(input(now,listOf(ready(LinkId.BLE,now,owns=true),ready(LinkId.WIFI,now))))
        c.tick(input(now+200,listOf(dead(LinkId.BLE),ready(LinkId.WIFI,now+200))))
        val result=c.tick(input(now+300,listOf(ready(LinkId.BLE,now+300),ready(LinkId.WIFI,now+300,owns=true))))
        assertEquals(ControlAction.Renew(LinkId.WIFI,press),result.action)
    }

    // ------------------------------------------------------------------ degraded transients

    @Test fun releaseDuringARevokeStillStopsInsteadOfDisappearing() {
        val c = DualLinkCoordinator()
        var now = 70_000L
        c.tick(input(now, listOf(ready(LinkId.WIFI, now, owns = true), ready(LinkId.BLE, now)), lastAcceptedControlAtMs = now))
        now += 100
        // The owning link is gone and the handoff is still REVOKING. Releasing the finger here used
        // to look like "nothing was moving" and return Idle, so no STOP ever went out.
        val revoking = c.tick(input(now, listOf(dead(LinkId.WIFI), ready(LinkId.BLE, now)),
            lastAcceptedControlAtMs = now - 100))
        assertTrue(revoking.action is ControlAction.Transfer)
        now += 100
        val released = c.tick(input(now, listOf(dead(LinkId.WIFI), ready(LinkId.BLE, now)),
            holding = false, lastAcceptedControlAtMs = now - 200))
        assertTrue(released.action is ControlAction.Stop, "got ${released.action}")
        assertEquals("松手停止", (released.action as ControlAction.Stop).reason)
    }

    @Test fun faultDuringARevokeStillStopsInsteadOfBeingSwallowed() {
        val c = DualLinkCoordinator()
        var now = 80_000L
        c.tick(input(now, listOf(ready(LinkId.WIFI, now, owns = true)), lastAcceptedControlAtMs = now))
        now += 100
        val faulted = c.tick(input(now, listOf(dead(LinkId.WIFI), ready(LinkId.BLE, now)),
            fault = true, lastAcceptedControlAtMs = now - 100))
        assertTrue(faulted.action is ControlAction.Stop, "got ${faulted.action}")
        assertEquals("故障锁定", (faulted.action as ControlAction.Stop).reason)
        assertTrue(faulted.pressInvalidated)
    }

    @Test fun aStopWithNoReachableLinkStaysVisibleAndIsResentOnRecovery() {
        val c = DualLinkCoordinator()
        var now = 90_000L
        c.tick(input(now, listOf(ready(LinkId.WIFI, now, owns = true)), lastAcceptedControlAtMs = now))
        now += 20
        val stopped = c.tick(input(now, listOf(dead(LinkId.WIFI), dead(LinkId.BLE)), stopLatched = true))
        assertEquals("STOP 锁存", (stopped.action as ControlAction.Stop).reason)
        assertTrue(stopped.stopPending, "an undeliverable STOP must be reported, not dropped")
        now += 20
        val stillGone = c.tick(input(now, listOf(dead(LinkId.WIFI), dead(LinkId.BLE))))
        assertTrue(stillGone.stopPending)
        assertTrue(stillGone.action is ControlAction.Refused, "got ${stillGone.action}")
        now += 20
        val recovered = c.tick(input(now, listOf(ready(LinkId.BLE, now, owns = true))))
        assertTrue(recovered.action is ControlAction.Stop, "the overdue STOP must be re-sent, got ${recovered.action}")
        assertEquals(LinkId.BLE, (recovered.action as ControlAction.Stop).link)
        assertFalse(recovered.stopPending)
    }

    @Test fun oneLinkReportingAControllerFaultStopsThePressEvenIfTheOtherIsHealthy() {
        val c = DualLinkCoordinator()
        var now = 100_000L
        c.tick(input(now, listOf(ready(LinkId.WIFI, now, owns = true), ready(LinkId.BLE, now)), lastAcceptedControlAtMs = now))
        now += 100
        // Wi-Fi still looks perfectly healthy, but the ESP reports a controller fault on the BLE
        // sample. The fault field is controller-wide: a healthy bystander may not keep renewing.
        val faulted = c.tick(input(now, listOf(ready(LinkId.WIFI, now, owns = true), ready(LinkId.BLE, now, linkFault = true)))
            .copy(fault = false, espOwnership = EspOwnership.Held(LinkId.WIFI)))
        assertTrue(faulted.action is ControlAction.Stop, "got ${faulted.action}")
        assertTrue(faulted.pressInvalidated)
    }

    // ------------------------------------------------------------------ latched idle (2A regression)

    /**
     * Latched but idle must not produce a safety frame.
     *
     * `ControlAction.Stop` is the only action [dev.mibot.runtime.esp.DualLinkController.execute]
     * turns into `wifi.stop()`/`ble.stop()` (`perhapsStop()`), so zero Stop actions here is zero
     * STOP frames on the wire over ten idle ticks. Before the fix, STOPPED looked "engaged" and
     * StopNow came out on every tick.
     */
    @Test fun latchedIdleRobotSendsNoStopOnAnyTick() {
        val c = DualLinkCoordinator()
        var now = 200_000L
        repeat(10) { index ->
            val out = c.tick(input(now, listOf(ready(LinkId.WIFI, now, owns = true)),
                holding = false, stopLatched = true))
            assertEquals(ControlAction.None, out.action, "idle latched tick $index produced ${out.action}")
            assertFalse(out.stopPending, "nothing was moving, so nothing is owed")
            now += 400
        }
    }

    /** A STOP that could not reach any link stays owed and is delivered exactly once on recovery. */
    @Test fun anUndeliverableLatchedStopIsResentExactlyOnceWhenALinkReturns() {
        val c = DualLinkCoordinator()
        var now = 210_000L
        c.tick(input(now, listOf(ready(LinkId.WIFI, now, owns = true)), lastAcceptedControlAtMs = now))
        now += 20
        val stopped = c.tick(input(now, listOf(dead(LinkId.WIFI), dead(LinkId.BLE)), stopLatched = true))
        assertTrue(stopped.action is ControlAction.Stop, "the press itself must be cut once")
        assertTrue(stopped.stopPending, "the STOP is owed while no link can carry it")
        now += 20
        val stillGone = c.tick(input(now, listOf(dead(LinkId.WIFI), dead(LinkId.BLE)), stopLatched = true))
        assertTrue(stillGone.stopPending)
        assertFalse(stillGone.action is ControlAction.Stop, "a still-undeliverable STOP is not re-sent into the void")
        now += 20
        val recovered = c.tick(input(now, listOf(ready(LinkId.BLE, now, owns = true)), stopLatched = true))
        assertTrue(recovered.action is ControlAction.Stop, "the overdue STOP must go out on recovery")
        assertEquals(LinkId.BLE, (recovered.action as ControlAction.Stop).link)
        assertFalse(recovered.stopPending)
        now += 20
        val after = c.tick(input(now, listOf(ready(LinkId.BLE, now, owns = true)), stopLatched = true))
        assertFalse(after.action is ControlAction.Stop, "the recovered STOP must not be repeated")
        assertFalse(after.stopPending)
    }

    /**
     * The same identity (no reboot, same motion epoch) must not suppress a second legitimate STOP:
     * two presses/two releases (or a release followed by a fault) both reach the transport. No
     * epoch-based dedupe exists at the dispatch side, and this test pins that.
     */
    @Test fun twoLegitimateStopsInTheSameIdentityBothReachTheTransport() {
        val c = DualLinkCoordinator()
        var now = 220_000L
        c.tick(input(now, listOf(ready(LinkId.WIFI, now, owns = true)), lastAcceptedControlAtMs = now))
        now += 20
        val firstStop = c.tick(input(now, listOf(ready(LinkId.WIFI, now, owns = true)),
            holding = false))
        assertEquals("松手停止", (firstStop.action as ControlAction.Stop).reason)
        now += 100
        val secondPress = c.tick(input(now, listOf(ready(LinkId.WIFI, now, owns = true)),
            lastAcceptedControlAtMs = now))
        assertTrue(secondPress.action is ControlAction.Renew, "a fresh press after a stop must be allowed")
        now += 20
        val secondStop = c.tick(input(now, listOf(ready(LinkId.WIFI, now, owns = true)), fault = true))
        assertEquals("故障锁定", (secondStop.action as ControlAction.Stop).reason,
            "the second stop (same identity) must not be deduplicated away")
    }
}

private enum class TelemetryVerdict { ACCEPT, DUPLICATE, STALE }

private fun verdict(v: dev.mibot.core.link.TelemetryDeduper.Verdict): TelemetryVerdict = when (v) {
    is dev.mibot.core.link.TelemetryDeduper.Verdict.Accept -> TelemetryVerdict.ACCEPT
    is dev.mibot.core.link.TelemetryDeduper.Verdict.Duplicate -> TelemetryVerdict.DUPLICATE
    is dev.mibot.core.link.TelemetryDeduper.Verdict.Stale -> TelemetryVerdict.STALE

}
