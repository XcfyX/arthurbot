package dev.mibot.core

import dev.mibot.core.body.BodyService
import dev.mibot.core.events.EventJournal
import dev.mibot.core.safety.*
import dev.mibot.core.skills.*
import dev.mibot.core.state.*
import dev.mibot.core.voice.SilentSpeechOutput
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.runTest
import kotlin.test.*

class SkillExecutorSafetyBoundaryTest {
    private class FakeBody(private val snapshot: () -> BodyInfo) : BodyService {
        private val backing = MutableStateFlow(BodyInfo())
        override val state = object : StateFlow<BodyInfo> by backing {
            override val value get() = snapshot()
        }
        override val isSimulated get() = snapshot().bodyType == BodyType.MOCK
        var outputs = 0
        override suspend fun connect() {}
        override fun disconnect() {}
        override fun stop() {}
        override fun emergencyStop() {}
        override suspend fun move(distanceM: Double, speedMps: Double): ActionResult { outputs++; return ActionResult.SUCCESS }
        override suspend fun rotate(angleRad: Double): ActionResult { outputs++; return ActionResult.SUCCESS }
    }
    private val mock = BodyInfo(bodyConnected = true)
    private val usb = mock.copy(bodyType = BodyType.USB, pose = Pose(simulated = false))
    private fun world() = WorldStateStore(WorldState(system = SystemInfo(SystemState.READY), body = mock))
    private fun executor(w: WorldStateStore, body: BodyService) =
        SkillExecutor(w, body, SilentSpeechOutput(), EventJournal(), { 0L })
    /** The caller's guard context for these scenarios: the world's epoch at t=0, a fixed 15 s budget. */
    private fun guard(epoch: Long = 0, requestEpoch: Long = epoch) =
        SkillGuard { SkillGuardContext(epoch, requestEpoch, 15_000) }

    @Test fun nullGuardCannotBypassUsbMoveRotateOrNavigation() = runTest {
        val w = world(); val body = FakeBody { usb }; val executor = executor(w, body)
        for (skill in listOf(Skill.Move(.1), Skill.Move(-.1), Skill.Rotate(.3), Skill.LookDirection(.3),
            Skill.BackAway(.1), Skill.RotateTo(.3), Skill.Explore, Skill.GoTo(NavLocation("mock", .1, 0.0))))
            assertEquals(ActionResult.BLOCKED, executor.execute(skill, guard()) { null }.result, skill.id)
        assertEquals(0, body.outputs)
    }

    @Test fun nullGuardCannotBypassNavigationMovePrimitiveAfterBodyBecomesUsb() = runTest {
        for (skill in listOf(Skill.BackAway(.1), Skill.GoTo(NavLocation("mock", .1, 0.0)))) {
            val w = world()
            val body = FakeBody { if (w.value.navigation.status == NavigationStatus.MOVING) usb else mock }
            assertEquals(ActionResult.BLOCKED, executor(w, body).execute(skill, guard()) { null }.result)
            assertEquals(0, body.outputs)
        }
    }

    @Test fun nullGuardCannotBypassNavigationRotatePrimitiveAfterBodyBecomesUsb() = runTest {
        for (skill in listOf(Skill.RotateTo(.3), Skill.Explore)) {
            val w = world()
            val body = FakeBody { if (w.value.navigation.status == NavigationStatus.MOVING) usb else mock }
            assertEquals(ActionResult.BLOCKED, executor(w, body).execute(skill, guard()) { null }.result)
            assertEquals(0, body.outputs)
        }
    }

    @Test fun nullGuardCannotBypassStopLatchOrDangerEvidence() = runTest {
        val w = world(); val body = FakeBody { mock }; val executor = executor(w, body)
        w.update { it.copy(safety = SafetyInfo(motionStopLatch = true)) }
        assertEquals(ActionResult.BLOCKED, executor.execute(Skill.Move(.1), guard()) { null }.result)
        w.update { it.copy(safety = SafetyInfo(evidence = MotionEvidence(1, 0, 100,
            EvidenceSource.SIMULATED, true, front = SafetyRisk.BLOCKED))) }
        assertEquals(ActionResult.BLOCKED, executor.execute(Skill.Move(.1), guard()) { null }.result)
        assertEquals(0, body.outputs)
    }

    @Test fun additionalGuardCanRejectOtherwiseValidMockMotion() = runTest {
        val w = world(); val body = FakeBody { mock }
        val result = executor(w, body).execute(Skill.Move(.1), guard()) { "EXTRA_RESTRICTION" }
        assertEquals(ActionResult.BLOCKED, result.result); assertEquals("EXTRA_RESTRICTION", result.detail)
        assertEquals(0, body.outputs)
    }

    @Test fun additionalGuardReturningNullPreservesValidMockMotion() = runTest {
        val w = world(); val body = FakeBody { mock }
        assertEquals(ActionResult.SUCCESS, executor(w, body).execute(Skill.Move(.1), guard()) { null }.result)
        assertEquals(1, body.outputs)
    }

    @Test fun baseRecheckCatchesStopBetweenCallbackAndPrimitiveDispatch() = runTest {
        val w = world(); val body = FakeBody { mock }; var checks = 0
        val result = executor(w, body).execute(Skill.Move(.1), guard()) {
            if (++checks == 2) w.update { current -> current.copy(safety = SafetyInfo(motionStopLatch = true)) }
            null
        }
        assertEquals(2, checks); assertEquals(ActionResult.BLOCKED, result.result)
        assertEquals(0, body.outputs)
    }

    @Test fun baseRecheckCatchesBodyModeChangeInsideAdditionalCallback() = runTest {
        val w = world(); var currentBody = mock; val body = FakeBody { currentBody }; var checks = 0
        val result = executor(w, body).execute(Skill.Move(.1), guard()) {
            if (++checks == 2) currentBody = usb
            null
        }
        assertEquals(ActionResult.BLOCKED, result.result); assertEquals(0, body.outputs)
    }

    @Test fun cancellationAtPrimitiveGuardPreventsDelegateInvocation() = runTest {
        val w = world(); val body = FakeBody { mock }; var checks = 0
        lateinit var task: Deferred<SkillResult>
        task = async(start = CoroutineStart.LAZY) {
            executor(w, body).execute(Skill.Rotate(.3), guard()) { if (++checks == 2) task.cancel(); null }
        }
        task.start(); task.join()
        assertTrue(task.isCancelled); assertEquals(0, body.outputs)
    }
}
