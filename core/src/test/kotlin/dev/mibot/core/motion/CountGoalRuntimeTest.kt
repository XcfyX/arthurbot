package dev.mibot.core.motion

import dev.mibot.core.behavior.RobotRuntime
import dev.mibot.core.control.ControlStatus
import dev.mibot.core.control.RobotAction
import dev.mibot.core.skills.CanonicalActionJson
import dev.mibot.core.state.*
import dev.mibot.core.voice.SilentSpeechOutput
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.math.PI
import kotlin.test.*

/**
 * The whole P0-A path, in software: typed action -> RobotRuntime -> BodyService -> count-goal task ->
 * simulated W1 endpoint -> correlated completion or failure.
 *
 * Everything here is **software evidence**. The endpoint models the firmware, so a pass proves the
 * Runtime correlates, cancels and refuses correctly — not that a body moved, and not that
 * `COUNT_TARGET_HARDWARE_QUALIFIED` may be raised.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class CountGoalRuntimeTest {
    private val identity = CountGoalIdentity(boot = 71, session = 7, epoch = 1)

    private fun readyWorld() = WorldStateStore(
        WorldState(system = SystemInfo(SystemState.READY), body = BodyInfo(bodyConnected = true)),
    )

    private fun TestScope.robot(body: CountGoalBodyService, world: WorldStateStore): RobotRuntime {
        val runtime = RobotRuntime(backgroundScope, world, body, voice = SilentSpeechOutput(),
            monotonicMs = { testScheduler.currentTime })
        runtime.start()
        runCurrent()
        return runtime
    }

    @Test fun aTypedMoveCompletesOnlyOnVerifiedEncoderEvidence() = runTest {
        val endpoint = SimulatedCountGoalEndpoint(identity, clock = { testScheduler.currentTime })
        val body = CountGoalBodyService(endpoint, identity, clock = { testScheduler.currentTime })
        body.connect()
        val runtime = robot(body, readyWorld())
        val move = async { runtime.actions.dispatch(RobotAction.Move(0.2)) }
        advanceUntilIdle()
        val result = move.await()
        assertEquals(ControlStatus.SUCCESS, result.status)
        assertTrue(result.simulated)
        // The pose moved because the goal completed, and only then.
        assertEquals(0.2, runtime.body.state.value.pose.xM, 1e-9)
        assertEquals(MotionTaskState.COMPLETED, body.lastOutcome?.state)
        assertTrue(endpoint.received.any { it.contains("MOVECOUNTS") })
        runtime.close()
    }

    @Test fun anAcknowledgedButUnfinishedGoalNeverReportsSuccess() = runTest {
        // The endpoint accepts every command and answers every renewal, but never reports progress.
        val endpoint = SimulatedCountGoalEndpoint(identity, clock = { testScheduler.currentTime })
            .apply { ackOnly = true }
        val body = CountGoalBodyService(endpoint, identity, clock = { testScheduler.currentTime })
        body.connect()
        val runtime = robot(body, readyWorld())
        val move = async { runtime.actions.dispatch(RobotAction.Move(0.2)) }
        advanceUntilIdle()
        val result = move.await()
        assertNotEquals(ControlStatus.SUCCESS, result.status)
        assertEquals(0.0, runtime.body.state.value.pose.xM)
        assertEquals(BodyState.STOPPED, runtime.body.state.value.motionState)
        runtime.close()
    }

    @Test fun aFirmwareFaultRefusesTheTypedAction() = runTest {
        val endpoint = SimulatedCountGoalEndpoint(identity, clock = { testScheduler.currentTime })
            .apply { faultReason = "TARGET_SKEW" }
        val body = CountGoalBodyService(endpoint, identity, clock = { testScheduler.currentTime })
        body.connect()
        val runtime = robot(body, readyWorld())
        val turn = async { runtime.actions.dispatch(RobotAction.Turn(PI / 2)) }
        advanceUntilIdle()
        assertEquals(ControlStatus.FAILED, turn.await().status)
        assertEquals(0.0, runtime.body.state.value.pose.headingRad)
        runtime.close()
    }

    @Test fun stopCancelsTheRunningGoalAndTheEndpointIsCut() = runTest {
        val endpoint = SimulatedCountGoalEndpoint(identity, clock = { testScheduler.currentTime })
        val body = CountGoalBodyService(endpoint, identity, clock = { testScheduler.currentTime })
        body.connect()
        val runtime = robot(body, readyWorld())
        val before = endpoint.stopCounter()
        val move = async { runtime.actions.dispatch(RobotAction.Move(0.9)) }
        runCurrent()
        assertEquals(ControlStatus.SUCCESS, runtime.actions.dispatch(RobotAction.Stop).status)
        advanceUntilIdle()
        assertEquals(ControlStatus.CANCELLED, move.await().status)
        assertEquals(0.0, runtime.body.state.value.pose.xM)
        assertEquals(BodyState.STOPPED, runtime.body.state.value.motionState)
        assertTrue(endpoint.stopCounter() > before, "STOP must cut the endpoint, not just the loop")
        runtime.close()
    }

    @Test fun aSecondActionIsRejectedNotQueued() = runTest {
        val endpoint = SimulatedCountGoalEndpoint(identity, clock = { testScheduler.currentTime })
        val body = CountGoalBodyService(endpoint, identity, clock = { testScheduler.currentTime })
        body.connect()
        val runtime = robot(body, readyWorld())
        val first = async { runtime.actions.dispatch(RobotAction.Move(0.9)) }
        runCurrent()
        assertEquals(ControlStatus.REJECTED, runtime.actions.dispatch(RobotAction.Turn(0.5)).status)
        runtime.actions.dispatch(RobotAction.Stop)
        advanceUntilIdle()
        first.await()
        runtime.close()
    }

    @Test fun theStopLatchBlocksTheNextTypedMove() = runTest {
        val endpoint = SimulatedCountGoalEndpoint(identity, clock = { testScheduler.currentTime })
        val body = CountGoalBodyService(endpoint, identity, clock = { testScheduler.currentTime })
        body.connect()
        val runtime = robot(body, readyWorld())
        runtime.actions.dispatch(RobotAction.Stop)
        val denied = runtime.actions.dispatch(RobotAction.Move(0.2))
        assertEquals(ControlStatus.REJECTED, denied.status)
        assertTrue(denied.detail.contains("MOTION_STOP_LATCHED"))
        assertTrue(endpoint.received.none { it.contains("MOVECOUNTS") })
        runtime.close()
    }

    @Test fun canonicalJsonReachesTheCountGoalPathEndToEnd() = runTest {
        val endpoint = SimulatedCountGoalEndpoint(identity, clock = { testScheduler.currentTime })
        val body = CountGoalBodyService(endpoint, identity, clock = { testScheduler.currentTime })
        body.connect()
        val runtime = robot(body, readyWorld())
        val action = CanonicalActionJson.decode("""{"action":"move_distance","cm":20}""")
        val result = async { runtime.actions.dispatch(action) }
        advanceUntilIdle()
        assertEquals(ControlStatus.SUCCESS, result.await().status)
        // 20 cm under the nominal calibration is the known 4145-count goal per wheel.
        val frame = endpoint.received.first { it.contains("MOVECOUNTS") }.split(' ')
        assertEquals(listOf("4145", "4145", "4145", "4145"), frame.subList(5, 9))
        runtime.close()
    }

    @Test fun aNegativeTurnDrivesTheOppositeWheelSigns() = runTest {
        val endpoint = SimulatedCountGoalEndpoint(identity, clock = { testScheduler.currentTime })
        val body = CountGoalBodyService(endpoint, identity, clock = { testScheduler.currentTime })
        body.connect()
        val runtime = robot(body, readyWorld())
        val action = CanonicalActionJson.decode("""{"action":"turn_angle","deg":-90}""")
        val result = async { runtime.actions.dispatch(action) }
        advanceUntilIdle()
        assertEquals(ControlStatus.SUCCESS, result.await().status)
        val frame = endpoint.received.first { it.contains("MOVECOUNTS") }.split(' ')
        // deg < 0 is a RIGHT turn: left wheels positive, right wheels negative.
        assertTrue(frame[5].toInt() > 0 && frame[6].toInt() > 0)
        assertTrue(frame[7].toInt() < 0 && frame[8].toInt() < 0)
        runtime.close()
    }

    @Test fun canonicalDispatchIsTheSameAuthorityAsATypedDispatch() = runTest {
        // The C4 entry point is a decoder in front of the same executeAction, not a second path: the
        // status, the pose and the wire must be identical to what a typed caller gets.
        val endpoint = SimulatedCountGoalEndpoint(identity, clock = { testScheduler.currentTime })
        val body = CountGoalBodyService(endpoint, identity, clock = { testScheduler.currentTime })
        body.connect()
        val runtime = robot(body, readyWorld())
        val result = async { runtime.actions.dispatchCanonical("""{"action":"move_distance","cm":20}""") }
        advanceUntilIdle()
        assertEquals(ControlStatus.SUCCESS, result.await().status)
        assertEquals(0.2, runtime.body.state.value.pose.xM, 1e-9)
        runtime.close()
    }

    @Test fun aCanonicalCapabilityGapIsUnsupportedNotInvalid() = runTest {
        // go_to and report_battery are recognised C4 verbs with no RobotAction equivalent. Reporting
        // them as INVALID would read as a typo, and dispatching anything at all would be a silent
        // downgrade into a neighbouring action.
        val endpoint = SimulatedCountGoalEndpoint(identity, clock = { testScheduler.currentTime })
        val body = CountGoalBodyService(endpoint, identity, clock = { testScheduler.currentTime })
        body.connect()
        val runtime = robot(body, readyWorld())
        for (json in listOf("""{"action":"go_to","location":"厨房"}""", """{"action":"report_battery"}""")) {
            val result = runtime.actions.dispatchCanonical(json)
            assertEquals(ControlStatus.UNSUPPORTED, result.status, json)
            assertTrue(result.detail.contains("UNSUPPORTED_ACTION"), json)
        }
        // A malformed or unknown payload stays INVALID, and nothing reached the body.
        assertEquals(ControlStatus.INVALID, runtime.actions.dispatchCanonical("""{"action":"teleport"}""").status)
        assertEquals(ControlStatus.INVALID, runtime.actions.dispatchCanonical("""{"version":1,"type":"MOVE","distanceM":0.1}""").status)
        assertTrue(endpoint.received.none { it.contains("MOVECOUNTS") })
        runtime.close()
    }

    @Test fun canonicalStopAndOutOfEnvelopeAreJudgedLikeAnyOtherAction() = runTest {
        val endpoint = SimulatedCountGoalEndpoint(identity, clock = { testScheduler.currentTime })
        val body = CountGoalBodyService(endpoint, identity, clock = { testScheduler.currentTime })
        body.connect()
        val runtime = robot(body, readyWorld())
        // Out of the C4 envelope is refused at decode time, before any Runtime state changes.
        assertEquals(ControlStatus.INVALID, runtime.actions.dispatchCanonical("""{"action":"move_distance","cm":101}""").status)
        assertEquals(0.0, runtime.body.state.value.pose.xM)
        // stop decodes and reaches the same STOP authority.
        assertEquals(ControlStatus.SUCCESS, runtime.actions.dispatchCanonical("""{"action":"stop"}""").status)
        assertTrue(runtime.world.value.safety.motionStopLatch)
        val afterStop = runtime.actions.dispatchCanonical("""{"action":"move_distance","cm":20}""")
        assertEquals(ControlStatus.REJECTED, afterStop.status)
        assertEquals(0.0, runtime.body.state.value.pose.xM)
        runtime.close()
    }

    @Test fun aOneMetreMoveIsRefusedRatherThanShortened() = runTest {
        // The Runtime envelope allows 1.0 m, but 1.0 m is ~20700 counts per wheel at the nominal
        // calibration and the firmware ceiling is 20000. The body must refuse the command outright:
        // silently shortening it would execute a distance the caller never asked for, and splitting it
        // would be two commands with two independent completions.
        val endpoint = SimulatedCountGoalEndpoint(identity, clock = { testScheduler.currentTime })
        val body = CountGoalBodyService(endpoint, identity, clock = { testScheduler.currentTime })
        body.connect()
        val runtime = robot(body, readyWorld())
        val refused = runtime.actions.dispatch(RobotAction.Move(1.0))
        assertEquals(ControlStatus.REJECTED, refused.status)
        // The planner's reason is what the body recorded; the Runtime passes the skill's own wording.
        assertEquals("ABOVE_FIRMWARE_CEILING", body.lastOutcome?.detail)
        assertEquals(MotionTaskState.FAILED, body.lastOutcome?.state)
        // Nothing reached the wire, nothing moved, and the body is left usable rather than latched.
        assertTrue(endpoint.received.none { it.contains("MOVECOUNTS") })
        assertEquals(0.0, runtime.body.state.value.pose.xM)
        assertEquals(BodyState.STOPPED, runtime.body.state.value.motionState)
        val accepted = async { runtime.actions.dispatch(RobotAction.Move(0.9)) }
        advanceUntilIdle()
        assertEquals(ControlStatus.SUCCESS, accepted.await().status)
        assertEquals(0.9, runtime.body.state.value.pose.xM, 1e-9)
        runtime.close()
    }

    @Test fun aCallerCancellationCutsTheEndpoint() = runTest {
        val endpoint = SimulatedCountGoalEndpoint(identity, clock = { testScheduler.currentTime })
        val body = CountGoalBodyService(endpoint, identity, clock = { testScheduler.currentTime })
        body.connect()
        val runtime = robot(body, readyWorld())
        val before = endpoint.stopCounter()
        val job = launch { runtime.actions.dispatch(RobotAction.Move(0.9)) }
        runCurrent()
        job.cancel()
        runCurrent()
        assertTrue(endpoint.stopCounter() > before)
        assertEquals(BodyState.STOPPED, runtime.body.state.value.motionState)
        runtime.close()
    }
}
