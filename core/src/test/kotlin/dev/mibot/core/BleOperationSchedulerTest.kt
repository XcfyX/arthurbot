package dev.mibot.core

import dev.mibot.core.ble.BleOperationScheduler
import dev.mibot.core.ble.BleOpLane
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import kotlin.test.*

@OptIn(ExperimentalCoroutinesApi::class)
class BleOperationSchedulerTest {
    @Test fun slowAttFinishesAndPollingWaitsInsteadOfCreatingBusyTail() = runTest {
        val scheduler = BleOperationScheduler()
        val starts = mutableListOf<Long>()
        repeat(3) {
            delay(250)
            assertTrue(scheduler.run { starts += testScheduler.currentTime; delay(360) })
        }
        assertEquals(listOf(250L, 860L, 1470L), starts)
    }
    @Test fun controlAcquisitionWaitsForOneAttButStopCancelsTheWaiter() = runTest {
        val scheduler = BleOperationScheduler()
        val events = mutableListOf<String>()
        val att = launch { scheduler.run { events += "ATT_START"; delay(200); events += "ATT_END" } }
        runCurrent()
        val control = launch {
            scheduler.run(waitForSlot = true) { events += "CONTROL" }
        }
        runCurrent()
        assertFalse(events.contains("CONTROL"))
        val stop = launch { scheduler.run(priorityStop = true) { events += "STOP" } }
        runCurrent()
        assertTrue(scheduler.stopQueued)
        att.join(); control.join(); stop.join()
        assertEquals(listOf("ATT_START", "ATT_END", "STOP"), events)
        assertFalse(scheduler.stopQueued)
    }

    @Test fun queuedStopRejectsNewPollsAndRunsImmediatelyAfterAttCompletion() = runTest {
        val scheduler = BleOperationScheduler()
        val events = mutableListOf<String>()
        val att = launch { scheduler.run { delay(360); events += "ATT_END" } }
        runCurrent()
        val stop = launch { scheduler.run(priorityStop = true) { events += "STOP" } }
        runCurrent()
        assertTrue(scheduler.stopQueued)
        assertFalse(scheduler.run { fail("poll overtook STOP") })
        att.join(); stop.join()
        assertEquals(listOf("ATT_END", "STOP"), events)
        assertFalse(scheduler.stopQueued)
        assertTrue(scheduler.run { events += "POLL" })
    }

    /**
     * Two safety sources can fire almost together (touch STOP and a remote ESTOP). The second is
     * queued behind the first instead of being silently discarded, and it still runs its own
     * frame: STOP and ESTOP are different firmware commands and must not be coalesced.
     */
    @Test fun secondStopWaitsForTheFirstInsteadOfBeingSilentlyDropped() = runTest {
        val scheduler = BleOperationScheduler()
        val events = mutableListOf<String>()
        val stop = launch { scheduler.run(priorityStop = true) { delay(120); events += "STOP" } }
        runCurrent()
        val estop = launch { scheduler.run(priorityStop = true) { events += "ESTOP" } }
        runCurrent()
        assertTrue(scheduler.stopQueued)
        stop.join(); estop.join()
        assertEquals(listOf("STOP", "ESTOP"), events)
        assertFalse(scheduler.stopQueued)
    }
    @Test fun cancelledStopAndFailedAttReleaseTheirState() = runTest {
        val scheduler = BleOperationScheduler()
        val att = launch { scheduler.run { awaitCancellation() } }
        runCurrent()
        val stop = launch { scheduler.run(true) { fail("cancelled STOP dispatched") } }
        runCurrent(); stop.cancelAndJoin()
        assertFalse(scheduler.stopQueued)
        att.cancelAndJoin()
        assertFailsWith<IllegalStateException> { scheduler.run { error("GATT_FAILED") } }
        assertTrue(scheduler.run {})
    }
    @Test fun stopWaitRemainsBoundedAndNeverDispatchesAfterTimeout() = runTest {
        val scheduler = BleOperationScheduler()
        val att = launch { scheduler.run { awaitCancellation() } }
        runCurrent()
        assertFailsWith<TimeoutCancellationException> { scheduler.run(true) { fail("timed-out STOP dispatched") } }
        // A STOP no longer sits behind the firmware's full 8 s ATT budget. The caller now
        // receives an explicit timeout after one frame-scale wait and can report/disconnect.
        assertEquals(1_000L, testScheduler.currentTime)
        assertFalse(scheduler.stopQueued)
        att.cancelAndJoin()
        assertTrue(scheduler.run {})
    }

    /**
     * 2B regression: a CLEARSTOP occupies a priority-stop slot of its own while it runs, so reading
     * the self-inclusive `stopQueued` inside its send block is *always* true. Using that value to
     * gate [dev.mibot.core.ble.RetiredSessionRecovery] killed every replay deterministically.
     * `anotherStopQueued` is false for the CLEARSTOP itself and true only for a real STOP/ESTOP
     * queued behind it, which is the correct outranking rule.
     */
    @Test fun clearStopHoldingTheStopLaneStillReplaysTheRetiredSession() = runTest {
        val scheduler = BleOperationScheduler()
        val attempts = mutableListOf<Int>()
        var selfInclusiveStopQueued: Boolean? = null
        var anotherStopQueued: Boolean? = null
        val priorStop = launch { scheduler.run(priorityStop = true) { delay(150) } }
        runCurrent()
        val clear = async<String?> {
            var recovered: String? = null
            scheduler.run(priorityStop = true) {
                recovered = dev.mibot.core.ble.RetiredSessionRecovery.run<String?>(
                    verb = "CLEARSTOP",
                    send = { attempt ->
                        attempts += attempt
                        if (attempt == 0) {
                            selfInclusiveStopQueued = scheduler.stopQueued
                            anotherStopQueued = scheduler.anotherStopQueued
                            dev.mibot.core.ble.RetiredSessionRecovery.Attempt(null, true)
                        } else {
                            dev.mibot.core.ble.RetiredSessionRecovery.Attempt("STOPCLEARED", false)
                        }
                    },
                    renew = {},
                    stopQueued = { scheduler.anotherStopQueued },
                    connected = { true },
                )
            }
            recovered
        }
        priorStop.join()
        assertEquals("STOPCLEARED", clear.await(), "the CLEARSTOP replay must not be suppressed by its own slot")
        assertEquals(listOf(0, 1), attempts)
        assertEquals(true, selfInclusiveStopQueued, "the old value was true for the CLEARSTOP itself")
        assertEquals(false, anotherStopQueued, "only a genuinely queued second safety frame outranks the replay")
    }

    /** The exact pre-fix wiring (`stopQueued`) would have dropped the replay. */
    @Test fun selfInclusiveStopQueuedWouldSuppressTheClearStopReplay() = runTest {
        val scheduler = BleOperationScheduler()
        val attempts = mutableListOf<Int>()
        val priorStop = launch { scheduler.run(priorityStop = true) { delay(100) } }
        runCurrent()
        val clear = async<String?> {
            var recovered: String? = null
            scheduler.run(priorityStop = true) {
                recovered = dev.mibot.core.ble.RetiredSessionRecovery.run<String?>(
                    verb = "CLEARSTOP",
                    send = { attempt ->
                        attempts += attempt
                        dev.mibot.core.ble.RetiredSessionRecovery.Attempt(null, attempt == 0)
                    },
                    renew = {},
                    stopQueued = { scheduler.stopQueued },
                    connected = { true },
                )
            }
            recovered
        }
        priorStop.join()
        assertEquals(null, clear.await())
        assertEquals(listOf(0), attempts, "the self-inclusive value deterministically killed the replay")
    }

    // ---- Q5 (#549): explicit priority lanes -------------------------------------------------

    @Test fun diagnosticLaneIsRefusedWhileAPressHoldsTheLink() = runTest {
        val scheduler = BleOperationScheduler()
        var ran = false
        scheduler.motionHoldActive = true
        assertFalse(scheduler.run(lane = BleOpLane.DIAGNOSTIC) { ran = true })
        assertFalse(ran, "a snapshot read must not take the ATT slot during a press")
        scheduler.motionHoldActive = false
        assertTrue(scheduler.run(lane = BleOpLane.DIAGNOSTIC) { ran = true })
        assertTrue(ran)
    }

    @Test fun telemetryYieldsToAQueuedControlFrameUnlessItDeclaresItselfUrgent() = runTest {
        val scheduler = BleOperationScheduler()
        var controlRan = false
        val control = launch { scheduler.run(waitForSlot = true) { controlRan = true; delay(100) } }
        runCurrent()
        assertTrue(controlRan)
        assertTrue(scheduler.controlQueued, "a running control frame counts as queued control work")

        var telemetryRan = false
        assertFalse(
            scheduler.run(waitForSlot = true, lane = BleOpLane.TELEMETRY) { telemetryRan = true },
            "an ordinary telemetry read must not steal the slot from a live press",
        )
        assertFalse(telemetryRan)

        val urgent = launch {
            scheduler.run(waitForSlot = true, lane = BleOpLane.TELEMETRY, urgentTelemetry = true) {
                telemetryRan = true
            }
        }
        runCurrent()
        control.join()
        urgent.join()
        assertTrue(telemetryRan, "an ageing sample is allowed to cut in once")
    }

    @Test fun queuedStopRefusesEveryLane() = runTest {
        val scheduler = BleOperationScheduler()
        val att = launch { scheduler.run { delay(300) } }
        runCurrent()
        val stop = launch { scheduler.run(priorityStop = true) { } }
        runCurrent()
        assertTrue(scheduler.stopQueued)
        assertFalse(scheduler.run(lane = BleOpLane.DIAGNOSTIC) { }, "diagnostic behind a stop")
        assertFalse(
            scheduler.run(lane = BleOpLane.TELEMETRY, urgentTelemetry = true) { },
            "even urgent telemetry waits for the stop",
        )
        assertFalse(scheduler.run(lane = BleOpLane.CONTROL) { }, "control behind a stop")
        att.join()
        stop.join()
    }
}
