package dev.mibot.core

import dev.mibot.core.behavior.RobotRuntime
import dev.mibot.core.body.BodyService
import dev.mibot.core.body.MockBodyService
import dev.mibot.core.control.*
import dev.mibot.core.state.*
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.*
import kotlin.test.*

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class RuntimeAttachedStopTest {
    @Test fun backgroundFenceCanReleaseManualControlWithoutCancellingFiniteGoal() = runTest {
        val calls = mutableListOf<String>()
        val runtime = RobotRuntime(backgroundScope, WorldStateStore(WorldState(system = SystemInfo(SystemState.READY))),
            MockBodyService(monotonicMs = { testScheduler.currentTime }, isSimulated = true), monotonicMs = { testScheduler.currentTime },
            safetyStop = { calls += if (it) "emergency" else "stop" },
            backgroundSafetyStop = { calls += "release-manual" })
        runtime.start(); runCurrent()
        runtime.setForeground(false)
        runtime.stop()
        runtime.stop(emergency = true)
        assertEquals(listOf("release-manual", "stop", "emergency"), calls)
        runtime.close()
        assertEquals(listOf("release-manual", "stop", "emergency", "release-manual"), calls)
    }

    @Test fun typedTextBackgroundAndEmergencyUseTheSameAttachedFence() = runTest {
        val calls = mutableListOf<Boolean>()
        val runtime = RobotRuntime(backgroundScope, WorldStateStore(WorldState(system = SystemInfo(SystemState.READY))),
            MockBodyService(monotonicMs = { testScheduler.currentTime }, isSimulated = true), monotonicMs = { testScheduler.currentTime },
            router = dev.mibot.core.brain.BrainRouter(TextPlanBrain(), timeoutMs = 1_000),
            safetyStop = { calls += it })
        runtime.start(); runCurrent()
        assertEquals(ControlStatus.SUCCESS, runtime.actions.dispatch(RobotAction.Stop).status)
        assertEquals(listOf(false), calls)
        // 文字 STOP 现在是一轮正常的 Brain 决策（没有停词硬线）：模型答 stop，Runtime 走同一条 STOP 路径。
        runtime.submit("停止"); runCurrent()
        assertEquals(listOf(false, false), calls)
        runtime.setForeground(false)
        assertEquals(listOf(false, false, false), calls)
        runtime.stop(emergency = true)
        assertEquals(listOf(false, false, false, true), calls)
        assertEquals(SystemState.EMERGENCY, runtime.world.value.system.runtimeState)
        runtime.close()
    }

    @Test fun emergencyStopFromAMovingBodyStopsTheChassisAndReportsTheFence() = runTest {
        val inner = MockBodyService(monotonicMs = { testScheduler.currentTime }, isSimulated = true)
        val body = object : BodyService by inner {
            var stops = 0
            override fun stop() { stops++; inner.stop() }
            override fun emergencyStop() { stops++; inner.emergencyStop() }
        }
        val calls = mutableListOf<Boolean>()
        val runtime = RobotRuntime(backgroundScope, WorldStateStore(WorldState(system = SystemInfo(SystemState.READY))),
            body, monotonicMs = { testScheduler.currentTime }, safetyStop = { calls += it })
        runtime.start(); runCurrent()
        backgroundScope.launch { runtime.actions.dispatch(RobotAction.Move(0.6)) }
        advanceTimeBy(300); runCurrent()
        // Precondition: the body is really moving, so "it stopped" below is not an idle claim.
        assertEquals(BodyState.MOVING, body.state.value.motionState)
        assertTrue(runtime.stop(emergency = true), "both fences succeeded")
        assertEquals(listOf(true), calls, "the attached emergency fence must be invoked")
        assertEquals(1, body.stops, "the emergency must reach the body exactly once")
        assertEquals(BodyState.STOPPED, body.state.value.motionState)
        assertEquals(0.0, body.state.value.pose.xM, "the cut move never committed a pose")
        assertEquals(SystemState.EMERGENCY, runtime.world.value.system.runtimeState)
        runtime.close()
    }

    @Test fun attachedFenceFailureStillCancelsAndStopsAMovingBodyWithoutReportingSuccess() = runTest {
        val inner = MockBodyService(monotonicMs = { testScheduler.currentTime }, isSimulated = true)
        val body = object : BodyService by inner {
            var stops = 0
            override fun stop() { stops++; inner.stop() }
            override fun emergencyStop() { stops++; inner.emergencyStop() }
        }
        val world = WorldStateStore(WorldState(system = SystemInfo(SystemState.READY)))
        val runtime = RobotRuntime(backgroundScope, world, body, monotonicMs = { testScheduler.currentTime },
            safetyStop = { error("attached fence failed") })
        runtime.start(); runCurrent()
        backgroundScope.launch { runtime.actions.dispatch(RobotAction.Move(0.6)) }
        advanceTimeBy(300); runCurrent()
        // Same precondition as the passing case: a failure path is only meaningful on a moving body.
        assertEquals(BodyState.MOVING, body.state.value.motionState)
        assertFalse(runtime.stop(emergency = true), "a failed attached fence must not report success")
        assertEquals(1, body.stops, "the body's own stop must still run after the fence failed")
        assertEquals(BodyState.STOPPED, body.state.value.motionState, "the body must be stopped even when the fence failed")
        assertEquals(0.0, body.state.value.pose.xM, "the cut move never committed a pose")
        assertTrue(world.value.interaction.lastRobotText.contains("停止请求失败"))
        assertTrue(runtime.journal.events.value.any { it.event == "AttachedStopFailed" })
        runtime.close()
    }
}
