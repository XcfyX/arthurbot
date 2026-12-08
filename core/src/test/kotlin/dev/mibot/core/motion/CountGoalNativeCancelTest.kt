package dev.mibot.core.motion

import dev.mibot.core.state.ActionResult
import dev.mibot.core.state.BodyState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.*

/**
 * B1b-10: a cancelled native goal must not stay "accepted".
 *
 * Cancellation while `submit` or `result` is suspended says the *client* stopped observing. The ESP
 * may already have taken the command, so the body must clear its local ownership flags and cut the
 * wire; otherwise [CountGoalBodyService.nativeGoalInFlight] keeps claiming an unobserved goal is live
 * and the Runtime would skip its own STOP on backgrounding.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class CountGoalNativeCancelTest {
    private val identity = CountGoalIdentity(boot = 71, session = 7, epoch = 1)

    private class Sink : NativeFiniteGoalSink {
        override val boot: Long? = 71L
        val stops = mutableListOf<String>()
        val submitGate = CompletableDeferred<Unit>()
        var accepted = false
        var submitted = false
        override suspend fun submit(command: String): NativeGoalTicket? {
            submitted = true
            submitGate.await()
            accepted = true
            return NativeGoalTicket(1, 71, command)
        }
        override suspend fun result(ticket: NativeGoalTicket): NativeGoalResult = NativeGoalResult.Running
        override fun stop() { stops += "STOP" }
    }

    private fun body(sink: Sink, clock: () -> Long) = CountGoalBodyService(
        SimulatedCountGoalEndpoint(identity, clock = clock),
        identity,
        clock = clock,
        nativeSink = sink,
        nativeTimeoutMs = 30_000,
        nativePollMs = 20,
    )

    @Test fun cancellationWhileSubmitIsSuspendedCutsTheWire() = runTest {
        val clock = { testScheduler.currentTime }
        val sink = Sink()
        val body = body(sink, clock)
        body.connect()
        val move = launch { body.move(0.05, 0.15) }
        runCurrent()
        assertTrue(sink.submitted, "submit must have been entered before the cancel")
        move.cancel()
        runCurrent()
        assertEquals(listOf("STOP"), sink.stops)
        assertFalse(body.nativeGoalInFlight())
        assertEquals(BodyState.STOPPED, body.state.value.motionState)
    }

    @Test fun cancellationAfterAcceptanceClearsOwnershipAndCutsTheWire() = runTest {
        val clock = { testScheduler.currentTime }
        val sink = Sink()
        sink.submitGate.complete(Unit)
        val body = body(sink, clock)
        body.connect()
        val move = launch { body.move(0.05, 0.15) }
        advanceTimeBy(100) // accepted, now polling a Running result
        assertTrue(body.nativeGoalInFlight(), "the goal must be accepted before this test means anything")
        move.cancel()
        advanceTimeBy(100)
        runCurrent()
        assertEquals(listOf("STOP"), sink.stops)
        assertFalse(body.nativeGoalInFlight())
        assertEquals(BodyState.STOPPED, body.state.value.motionState)
    }

    @Test fun aDetachedGoalIsNotReportedAsLocallyLive() = runTest {
        val clock = { testScheduler.currentTime }
        val sink = Sink()
        sink.submitGate.complete(Unit)
        val body = body(sink, clock)
        body.connect()
        val move = launch { body.move(0.05, 0.15) }
        advanceTimeBy(100)
        assertTrue(body.nativeGoalInFlight())
        assertTrue(body.detachNativeGoal())
        assertFalse(body.nativeGoalInFlight(), "the ESP keeps running, the client must not claim a live local goal")
        assertTrue(sink.stops.isEmpty(), "a soft detach is not a STOP")
        move.cancel()
        advanceTimeBy(100)
        runCurrent()
        assertTrue(sink.stops.isEmpty(), "a cancelled detached run must not STOP the ESP's goal either")
        assertEquals(BodyState.STOPPED, body.state.value.motionState)
    }

    @Test fun aCompletingNativeGoalStillRunsToSuccess() = runTest {
        // Guard rail: the abort path must not be reached on a normal completion.
        val clock = { testScheduler.currentTime }
        val done = object : NativeFiniteGoalSink {
            override val boot: Long? = 71L
            override suspend fun submit(command: String) = NativeGoalTicket(1, 71, command)
            override suspend fun result(ticket: NativeGoalTicket) = NativeGoalResult.Completed
            override fun stop() = Unit
        }
        val body = CountGoalBodyService(SimulatedCountGoalEndpoint(identity, clock = clock), identity,
            clock = clock, nativeSink = done, nativePollMs = 20)
        body.connect()
        assertEquals(ActionResult.SUCCESS, body.move(0.05, 0.15))
        assertFalse(body.nativeGoalInFlight())
    }
}
