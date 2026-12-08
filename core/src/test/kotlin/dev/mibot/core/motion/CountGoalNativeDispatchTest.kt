package dev.mibot.core.motion

import dev.mibot.core.state.*
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import kotlin.test.*
import org.junit.Test

/**
 * B1b-03: a native finite goal is dispatched only while the safety gates are still clear at the
 * moment the body goes `MOVING`.
 *
 * The old code checked the gates once, encoded the command, then set `MOVING` and submitted under a
 * second critical section that re-checked nothing. An obstacle or STOP that landed between the two
 * blocks still reached the ESP. The probe below lands exactly in that window.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class CountGoalNativeDispatchTest {
    private val identity = CountGoalIdentity(boot = 71, session = 7, epoch = 1)

    private class FakeSink(override val boot: Long = 71) : NativeFiniteGoalSink {
        val submitted = mutableListOf<String>()
        var result: NativeGoalResult = NativeGoalResult.Completed

        override suspend fun submit(command: String): NativeGoalTicket? {
            submitted += command
            return NativeGoalTicket(1, boot, command)
        }

        override suspend fun result(ticket: NativeGoalTicket): NativeGoalResult = result

        override fun stop() {}
    }

    @Test fun anObstacleLandingBeforeTheDispatchAbandonsTheGoal() = runTest {
        val sink = FakeSink()
        lateinit var body: CountGoalBodyService
        body = CountGoalBodyService(
            SimulatedCountGoalEndpoint(identity, clock = { testScheduler.currentTime }),
            identity,
            clock = { testScheduler.currentTime },
            nativeSink = sink,
            beforeNativeDispatch = { body.setObstacle(true) },
        )
        body.connect()
        assertEquals(ActionResult.BLOCKED, body.move(0.2, 0.1))
        assertTrue(sink.submitted.isEmpty(), "a dispatch that lost its obstacle gate must not reach the ESP")
        assertEquals(BodyState.STOPPED, body.state.value.motionState, "the body never claims to be moving")
        assertTrue(body.state.value.obstacleBlocked)
    }

    @Test fun anEmergencyLandingBeforeTheDispatchAbandonsTheGoal() = runTest {
        val sink = FakeSink()
        lateinit var body: CountGoalBodyService
        body = CountGoalBodyService(
            SimulatedCountGoalEndpoint(identity, clock = { testScheduler.currentTime }),
            identity,
            clock = { testScheduler.currentTime },
            nativeSink = sink,
            beforeNativeDispatch = { body.emergencyStop() },
        )
        body.connect()
        assertEquals(ActionResult.BLOCKED, body.move(0.2, 0.1))
        assertTrue(sink.submitted.isEmpty(), "an emergency between planning and dispatch must not be ignored")
        assertEquals(BodyState.STOPPED, body.state.value.motionState)
    }

    @Test fun aDisconnectLandingBeforeTheDispatchAbandonsTheGoal() = runTest {
        val sink = FakeSink()
        lateinit var body: CountGoalBodyService
        body = CountGoalBodyService(
            SimulatedCountGoalEndpoint(identity, clock = { testScheduler.currentTime }),
            identity,
            clock = { testScheduler.currentTime },
            nativeSink = sink,
            beforeNativeDispatch = { body.disconnect() },
        )
        body.connect()
        assertEquals(ActionResult.BLOCKED, body.move(0.2, 0.1))
        assertTrue(sink.submitted.isEmpty(), "a link that dropped before MOVING cannot accept a new goal")
        assertEquals(BodyState.STOPPED, body.state.value.motionState)
    }

    @Test fun anUnchangedGateStillDispatchesExactlyOneGoal() = runTest {
        val sink = FakeSink()
        val body = CountGoalBodyService(
            SimulatedCountGoalEndpoint(identity, clock = { testScheduler.currentTime }),
            identity,
            clock = { testScheduler.currentTime },
            nativeSink = sink,
        )
        body.connect()
        assertEquals(ActionResult.SUCCESS, body.move(0.2, 0.1))
        assertEquals(1, sink.submitted.size, "the re-check must not turn an ordinary goal into a refusal")
        assertEquals(MotionTaskState.COMPLETED, body.lastOutcome?.state)
    }
}
