package dev.mibot.core

import dev.mibot.core.behavior.*
import dev.mibot.core.body.*
import dev.mibot.core.brain.*
import dev.mibot.core.skills.Skill
import dev.mibot.core.control.*
import dev.mibot.core.state.*
import dev.mibot.core.voice.SpeechOutputService
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.*
import kotlin.math.PI
import kotlin.test.*

@OptIn(ExperimentalCoroutinesApi::class)
class ActionDispatcherTest {
    private fun TestScope.robot(body: BodyService = MockBodyService(monotonicMs = { testScheduler.currentTime }, isSimulated = true),
        voice: SpeechOutputService = dev.mibot.core.voice.SilentSpeechOutput(),
        provider: dev.mibot.core.brain.BrainProvider = TextPlanBrain()): RobotRuntime {
        val runtime = RobotRuntime(backgroundScope, WorldStateStore(WorldState(system = SystemInfo(SystemState.READY))), body,
            router = dev.mibot.core.brain.BrainRouter(provider, timeoutMs = 1_000),
            voice = voice, monotonicMs = { testScheduler.currentTime })
        runtime.start(); runCurrent()
        return runtime
    }

    @Test fun allActionsRoundTripStrictJson() {
        val actions = listOf(RobotAction.Stop, RobotAction.Move(.1), RobotAction.Turn(-PI), RobotAction.LookAt(-1.0, .7),
            RobotAction.HeadMove(0.0, 0.0), RobotAction.SetExpression(FaceExpression.HAPPY), RobotAction.Speak("你好\n\"机器人\""), RobotAction.Wait(20))
        actions.forEach { assertEquals(it, RobotActionJson.decode(RobotActionJson.encode(it))) }
    }

    @Test fun malformedAndAmbiguousJsonRejected() = runTest {
        val runtime = robot()
        val bad = listOf("{}", "[]", "{\"version\":1,\"type\":\"FLY\"}",
            "{\"version\":1,\"type\":\"STOP\",\"pwm\":100}", "{\"version\":1,\"type\":\"STOP\",\"type\":\"MOVE\"}",
            "{\"version\":1,\"type\":\"STOP\"} {}", "{\"version\":\"1\",\"type\":\"STOP\"}",
            "{\"version\":1,\"type\":\"WAIT\",\"durationMs\":1.5}", "{\"version\":1,\"type\":\"WAIT\",\"durationMs\":1e100}",
            "{\"version\":1,\"type\":\"MOVE\",\"distanceM\":0.1,\"speedMps\":\"0.1\"}",
            "{\"version\":1,\"type\":\"SET_EXPRESSION\",\"expression\":\"FAKE\",\"holdMs\":2}",
            "{\"version\":1,\"type\":\"STOP\",}", "x".repeat(4097))
        for (json in bad) assertEquals(ControlStatus.INVALID, runtime.actions.dispatchJson(json).status, json)
        runtime.close()
    }

    @Test fun parameterBoundsBeforeControllers() = runTest {
        val runtime = robot()
        for (action in listOf(RobotAction.Move(Double.NaN), RobotAction.Move(.1, .251), RobotAction.Move(1.01),
            RobotAction.Move(0.0), RobotAction.Turn(PI + .01), RobotAction.Turn(0.0), RobotAction.LookAt(1.01, 0.0),
            RobotAction.LookAt(0.0, Double.POSITIVE_INFINITY), RobotAction.HeadMove(PI, 0.0), RobotAction.Wait(60_001),
            RobotAction.SetExpression(FaceExpression.HAPPY, 0), RobotAction.Speak(" "))) {
            assertEquals(ControlStatus.INVALID, runtime.actions.dispatch(action).status)
        }
        assertEquals(0.0, runtime.body.state.value.pose.xM)
        runtime.close()
    }

    @Test fun mockMoveTurnWaitAndJsonStop() = runTest {
        val runtime = robot()
        val move = async { runtime.actions.dispatch(RobotAction.Move(.1, .1)) }
        runCurrent(); assertEquals(true, runtime.actions.snapshot().isMoving)
        advanceTimeBy(1100); runCurrent()
        assertEquals(ControlStatus.SUCCESS, move.await().status); assertTrue(move.await().simulated)
        assertEquals(.1, runtime.body.state.value.pose.xM)
        val turn = async { runtime.actions.dispatch(RobotAction.Turn(PI / 2)) }
        advanceTimeBy(1600); runCurrent()
        assertEquals(ControlStatus.SUCCESS, turn.await().status)
        assertEquals(PI / 2, runtime.body.state.value.pose.headingRad)
        val wait = async { runtime.actions.dispatch(RobotAction.Wait(10)) }
        advanceTimeBy(11); runCurrent(); assertEquals(ControlStatus.SUCCESS, wait.await().status)
        assertEquals(ControlStatus.SUCCESS, runtime.actions.dispatchJson("{\"version\":1,\"type\":\"STOP\"}").status)
        runtime.close()
    }

    @Test fun boundedFaceActionsReachExistingEngineAndExpire() = runTest {
        val runtime = robot()
        assertEquals(ControlStatus.SUCCESS, runtime.actions.dispatch(RobotAction.SetExpression(FaceExpression.HAPPY, 500)).status)
        assertEquals(ControlStatus.SUCCESS, runtime.actions.dispatch(RobotAction.LookAt(-.8, .5, 500)).status)
        val w = LivingReducer.tick(runtime.world.value, 200)
        assertEquals(FaceExpression.HAPPY, w.living.face.expression)
        assertEquals(-.8, w.living.face.gazeX); assertEquals(.5, w.living.face.gazeY)
        assertNotEquals(FaceExpression.HAPPY, LivingReducer.tick(w, 600).living.face.expression)
        runtime.actions.dispatch(RobotAction.Stop)
        assertEquals(FaceControl(), runtime.world.value.living.control)
        assertTrue(runtime.world.value.living.paused)
        runtime.close()
    }

    @Test fun faceCannotMaskSafetyAndSleepRejectsRequests() = runTest {
        val runtime = robot()
        runtime.actions.dispatch(RobotAction.SetExpression(FaceExpression.HAPPY))
        runtime.actions.dispatch(RobotAction.LookAt(1.0, .7))
        runtime.world.update { it.copy(system = SystemInfo(SystemState.EMERGENCY)) }
        assertEquals(FaceExpression.ALERT, LivingReducer.tick(runtime.world.value, 1).living.face.expression)
        assertEquals(ControlStatus.REJECTED, runtime.actions.dispatch(RobotAction.SetExpression(FaceExpression.IDLE)).status)
        runtime.world.update { it.copy(system = SystemInfo(SystemState.SLEEP)) }
        assertEquals(ControlStatus.REJECTED, runtime.actions.dispatch(RobotAction.LookAt(0.0, 0.0)).status)
        runtime.close()
    }

    @Test fun headMoveIsGimbalYawAndReportsTheMissingAxisHonestly() = runTest {
        val body = MockBodyService(monotonicMs = { testScheduler.currentTime }, isSimulated = true)
        val runtime = robot(body)
        // canonical v1.3：HeadMove 不再是"没有控制器"的硬拒，而是云台偏航技能。
        // 没有接云台时如实报 UNSUPPORTED（未接入），不假装转过，也不退化成转底盘。
        assertEquals(ControlStatus.UNSUPPORTED, runtime.actions.dispatch(RobotAction.HeadMove(0.0, 0.0)).status)
        assertEquals(BodyState.STOPPED, body.state.value.motionState, "a gimbal move must never rotate the chassis")
        assertEquals(0.0, body.state.value.pose.headingRad)
        // 俯仰没有物理轴：非 0 的 tilt 是参数错误，不是"顺手改成水平"。
        assertEquals(ControlStatus.INVALID, runtime.actions.dispatch(RobotAction.HeadMove(0.2, 0.2)).status)
        body.setObstacle(true)
        assertEquals(ControlStatus.REJECTED, runtime.actions.dispatch(RobotAction.Move(.1)).status)
        body.disconnect()
        assertEquals(ControlStatus.DISCONNECTED, runtime.actions.dispatch(RobotAction.Move(.1)).status)
        assertEquals(ControlStatus.DISCONNECTED, runtime.actions.dispatch(RobotAction.Stop).status)
        assertNull(runtime.actions.snapshot().isMoving)
        runtime.close()
    }

    @Test fun stopCancelsTypedMotionBusyHasNoQueue() = runTest {
        val runtime = robot()
        val move = async { runtime.actions.dispatch(RobotAction.Move(1.0, .1)) }
        runCurrent()
        assertEquals(ControlStatus.REJECTED, runtime.actions.dispatch(RobotAction.Turn(1.0)).status)
        assertEquals(ControlStatus.SUCCESS, runtime.actions.dispatch(RobotAction.Stop).status)
        runCurrent(); assertEquals(ControlStatus.CANCELLED, move.await().status)
        advanceTimeBy(20_000); runCurrent()
        assertEquals(0.0, runtime.body.state.value.pose.xM)
        assertEquals(BodyState.STOPPED, runtime.body.state.value.motionState)
        runtime.close()
    }

    @Test fun legacyStopAndBackgroundCancelTypedWait() = runTest {
        val runtime = robot()
        val wait = async { runtime.actions.dispatch(RobotAction.Wait(60_000)) }
        runCurrent(); runtime.stop(); runCurrent()
        assertEquals(ControlStatus.CANCELLED, wait.await().status)
        val again = async { runtime.actions.dispatch(RobotAction.Wait(60_000)) }
        runCurrent(); runtime.setForeground(false); runCurrent()
        assertEquals(ControlStatus.CANCELLED, again.await().status)
        assertEquals(ControlStatus.REJECTED, runtime.actions.dispatch(RobotAction.LookAt(0.0, 0.0)).status)
        runtime.close()
    }

    @Test fun typedStopCancelsLegacyRuntimeTask() = runTest {
        val runtime = robot()
        val old = runtime.submit("前进1米")!!
        runCurrent(); runtime.actions.dispatch(RobotAction.Stop); runCurrent()
        assertTrue(old.isCancelled)
        assertEquals(0.0, runtime.body.state.value.pose.xM)
        runtime.close()
    }

    private class ProbeBody(val mode: String) : BodyService {
        override val state = MutableStateFlow(BodyInfo(bodyConnected = true))
        override val isSimulated = true
        var stops = 0
        override suspend fun connect() {}
        override fun stop() { stops++; state.value = state.value.copy(motionState = BodyState.STOPPED) }
        override fun emergencyStop() = stop()
        override fun disconnect() { stop(); state.value = state.value.copy(bodyConnected = false) }
        override suspend fun rotate(angleRad: Double) = move(.1, .1)
        override suspend fun move(distanceM: Double, speedMps: Double): ActionResult {
            state.value = state.value.copy(motionState = BodyState.MOVING)
            return when (mode) {
                "throw" -> error("adapter failed")
                "failure" -> ActionResult.FAILED
                "late" -> withContext(NonCancellable) { delay(100); ActionResult.SUCCESS }
                else -> { delay(60_000); ActionResult.SUCCESS }
            }
        }
    }

    @Test fun timeoutStopsAdapter() = runTest {
        val body = ProbeBody("timeout"); val runtime = robot(body)
        val action = async { runtime.actions.dispatch(RobotAction.Move(.1)) }
        runCurrent(); advanceTimeBy(15_001); runCurrent()
        assertEquals(ControlStatus.TIMEOUT, action.await().status)
        assertTrue(body.stops > 0); assertEquals(BodyState.STOPPED, body.state.value.motionState)
        runtime.close()
    }

    @Test fun failureAndExceptionStopAdapter() = runTest {
        for (mode in listOf("throw", "failure")) {
            val body = ProbeBody(mode); val runtime = robot(body)
            assertEquals(ControlStatus.FAILED, runtime.actions.dispatch(RobotAction.Turn(.5)).status)
            assertTrue(body.stops > 0)
            runtime.close()
        }
    }

    @Test fun disconnectDuringMotionNeverSuccess() = runTest {
        val body = ProbeBody("timeout"); val runtime = robot(body)
        val action = async { runtime.actions.dispatch(RobotAction.Move(.1)) }
        runCurrent(); body.disconnect(); runCurrent()
        assertEquals(ControlStatus.DISCONNECTED, action.await().status)
        runtime.close()
    }

    @Test fun lateCompletionCannotOverrideStopOrReplacement() = runTest {
        val body = ProbeBody("late"); val runtime = robot(body)
        val old = async { runtime.actions.dispatch(RobotAction.Move(.1)) }
        runCurrent(); runtime.actions.dispatch(RobotAction.Stop)
        runtime.actions.dispatch(RobotAction.SetExpression(FaceExpression.CURIOUS))
        advanceTimeBy(101); runCurrent()
        assertEquals(ControlStatus.CANCELLED, old.await().status)
        assertEquals(FaceExpression.CURIOUS, runtime.world.value.living.face.expression)
        assertEquals(1, body.stops)
        runtime.close()
    }

    @Test fun callerCancellationStopsOwnedAction() = runTest {
        val body = ProbeBody("timeout"); val runtime = robot(body)
        val action = launch { runtime.actions.dispatch(RobotAction.Move(.1)) }
        runCurrent(); action.cancel(); runCurrent()
        assertTrue(body.stops > 0)
        assertEquals(BodyState.STOPPED, body.state.value.motionState)
        runtime.close()
    }

    @Test fun speechUsesTrueCompletionAndDeadline() = runTest {
        for (mode in listOf("success", "false", "throw", "timeout")) {
            val voice = object : SpeechOutputService {
                override suspend fun speak(text: String): Boolean = when (mode) {
                    "success" -> true
                    "false" -> false
                    "throw" -> error("TTS error")
                    else -> { delay(60_000); true }
                }
                override fun stop() {}
            }
            val runtime = robot(voice = voice)
            val action = async { runtime.actions.dispatch(RobotAction.Speak("你好")) }
            advanceTimeBy(16_001); runCurrent()
            assertEquals(when (mode) { "success" -> ControlStatus.SUCCESS; "timeout" -> ControlStatus.TIMEOUT; else -> ControlStatus.FAILED }, action.await().status)
            runtime.close()
        }
    }

    @Test fun worldProjectionDoesNotInventUsbBatteryOrPerson() = runTest {
        val runtime = robot()
        assertNull(runtime.actions.snapshot().espConnected)
        assertNull(runtime.actions.snapshot().phoneBatteryPercent)
        assertNull(runtime.actions.snapshot().robotBatteryPercent)
        assertNull(runtime.actions.snapshot().userVisible)
        runtime.world.update { it.copy(perception = PerceptionInfo(cameraRunning = true, cameraHealthy = true, lastFrameAtMs = 0, personVisible = true)) }
        assertEquals(true, runtime.actions.snapshot().userVisible)
        advanceTimeBy(2201); runCurrent(); assertNull(runtime.actions.snapshot().userVisible)
        runtime.close()
    }

    @Test fun usbPlaceholderAndEvenConnectedUsbCannotExecuteMotion() = runTest {
        val stub = RobotRuntime(backgroundScope, WorldStateStore(WorldState(system = SystemInfo(SystemState.READY))), UsbEsp32BodyService())
        assertEquals(ControlStatus.DISCONNECTED, stub.actions.dispatch(RobotAction.Move(.1)).status)
        assertEquals(ControlStatus.DISCONNECTED, stub.actions.dispatch(RobotAction.Stop).status)
        assertNull(stub.actions.snapshot().isMoving)
        stub.close()
        val body = ProbeBody("throw")
        body.state.value = body.state.value.copy(bodyType = BodyType.USB)
        val runtime = robot(body)
        assertEquals(ControlStatus.UNSUPPORTED, runtime.actions.dispatch(RobotAction.Move(.1)).status)
        assertEquals(ControlStatus.UNSUPPORTED, runtime.actions.dispatch(RobotAction.Turn(.1)).status)
        assertEquals(ControlStatus.UNSUPPORTED, runtime.actions.dispatch(RobotAction.Stop).status)
        assertNull(runtime.actions.snapshot().isMoving)
        runtime.close()
    }

    @Test fun typedStopCancelsPendingMockInference() = runTest {
        var cancelled = false
        val provider = object : BrainProvider {
            override val name = "mock-gate"
            override val modelName: String? = null
            override suspend fun infer(request: BrainRequest): BrainResult {
                try { delay(5000) } finally { cancelled = true }
                return BrainResult("late-move", listOf(Skill.Move(.1)), confidence = 1.0)
            }
        }
        val runtime = robot()
        runtime.router.local = provider
        runtime.submit("not a rule"); runCurrent()
        assertEquals(BrainStatus.RUNNING, runtime.world.value.brain.status)
        runtime.actions.dispatch(RobotAction.Stop); runCurrent()
        assertTrue(cancelled)
        advanceTimeBy(6000); runCurrent()
        assertEquals(0.0, runtime.body.state.value.pose.xM)
        runtime.close()
    }

    @Test fun stopAdapterFailureStillClearsFaceCancelsTasksAndStopsVoice() = runTest {
        val body = object : BodyService {
            override val state = MutableStateFlow(BodyInfo(bodyConnected = true))
            override val isSimulated = true
            override suspend fun connect() {}
            override fun disconnect() {}
            override fun stop() { error("stop unavailable") }
            override fun emergencyStop() = stop()
            override suspend fun move(distanceM: Double, speedMps: Double) = ActionResult.FAILED
            override suspend fun rotate(angleRad: Double) = ActionResult.FAILED
        }
        var voiceStops = 0
        val voice = object : SpeechOutputService {
            override suspend fun speak(text: String) = true
            override fun stop() { voiceStops++ }
        }
        val runtime = robot(body, voice)
        assertEquals(ControlStatus.FAILED, runtime.actions.dispatch(RobotAction.Move(.1)).status)
        runtime.actions.dispatch(RobotAction.SetExpression(FaceExpression.HAPPY))
        val wait = async { runtime.actions.dispatch(RobotAction.Wait(60_000)) }; runCurrent()
        assertEquals(ControlStatus.FAILED, runtime.actions.dispatch(RobotAction.Stop).status)
        runCurrent(); assertEquals(ControlStatus.CANCELLED, wait.await().status)
        assertEquals(FaceControl(), runtime.world.value.living.control)
        assertTrue(voiceStops > 0)
        assertEquals(ActionResult.FAILED, runtime.world.value.task.lastActionResult)
        runtime.close()
    }

    @Test fun stopWorksEvenFromAlreadyCancelledCaller() = runTest {
        val runtime = robot()
        val move = async { runtime.actions.dispatch(RobotAction.Move(1.0, .1)) }; runCurrent()
        var stopped: ControlResult? = null
        launch {
            currentCoroutineContext().cancel()
            stopped = runtime.actions.dispatch(RobotAction.Stop)
        }
        runCurrent()
        assertEquals(ControlStatus.SUCCESS, stopped?.status)
        assertEquals(ControlStatus.CANCELLED, move.await().status)
        runtime.close()
    }
}
