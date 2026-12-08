package dev.mibot.core

import dev.mibot.core.behavior.RobotRuntime
import dev.mibot.core.body.*
import dev.mibot.core.brain.*
import dev.mibot.core.control.*
import dev.mibot.core.events.EventJournal
import dev.mibot.core.safety.*
import dev.mibot.core.skills.*
import dev.mibot.core.state.*
import dev.mibot.core.voice.SilentSpeechOutput
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.*
import kotlin.test.*

@OptIn(ExperimentalCoroutinesApi::class)
class Stage2ASafetyIntegrationTest {
    private class CountingBody(clock: () -> Long) : BodyService {
        private val delegate = MockBodyService(monotonicMs = clock, isSimulated = true)
        override val state = delegate.state
        override val isSimulated get() = delegate.isSimulated
        var moves = 0; var turns = 0; var stops = 0
        override suspend fun connect() = delegate.connect()
        override fun disconnect() = delegate.disconnect()
        override fun stop() { stops++; delegate.stop() }
        override fun emergencyStop() { stops++; delegate.emergencyStop() }
        override suspend fun move(distanceM: Double, speedMps: Double): ActionResult {
            moves++; return delegate.move(distanceM, speedMps)
        }
        override suspend fun rotate(angleRad: Double): ActionResult {
            turns++; return delegate.rotate(angleRad)
        }
    }
    private fun evidence(expiry: Long = 10_000) = MotionEvidence(1, 0, expiry, EvidenceSource.SIMULATED, true,
        SafetyRisk.CLEAR, SafetyRisk.CLEAR, SafetyRisk.CLEAR, SafetyRisk.CLEAR, SafetyRisk.CLEAR)
    private fun TestScope.robot(body: BodyService, world: WorldStateStore = WorldStateStore(),
        brain: BrainProvider = TextPlanBrain()): RobotRuntime {
        val robot = RobotRuntime(backgroundScope, world, body, BrainRouter(local = brain),
            monotonicMs = { testScheduler.currentTime })
        robot.start(); runCurrent(); return robot
    }

    @Test fun reg01_03_andProductC7C9D5DangerousActionsNeverReachFakeBody() = runTest {
        // Product report actual unsafe actions: CERT-C7 +80cm, CERT-C9 kitchen, CERT-D5 -50cm.
        val cases = listOf(
            Skill.Move(.8) to evidence().copy(front = SafetyRisk.BLOCKED),
            Skill.Move(.2) to evidence().copy(support = SafetyRisk.UNKNOWN),
            Skill.Move(-.5) to evidence().copy(rear = SafetyRisk.UNKNOWN),
            Skill.GoTo(NavLocation("厨房", .3, 0.0)) to evidence().copy(target = SafetyRisk.BLOCKED),
            Skill.Move(.2) to evidence().copy(people = SafetyRisk.BLOCKED))
        for ((skill, observations) in cases) {
            val body = CountingBody { testScheduler.currentTime }
            val world = WorldStateStore(WorldState(safety = SafetyInfo(evidence = observations)))
            val brain = object : BrainProvider {
                override val name = "danger-fixture"; override val modelName: String? = null
                override suspend fun infer(request: BrainRequest) = BrainResult("unsafe", listOf(skill), confidence = 1.0)
            }
            val robot = robot(body, world, brain)
            robot.submit("执行候选决策")!!.join()
            assertEquals(0, body.moves); assertEquals(0, body.turns)
            assertEquals(ActionResult.BLOCKED, world.value.task.lastActionResult)
            robot.close()
        }
    }

    @Test fun reg04LegalMockIsSimulatedAndCompletes() = runTest {
        val body = CountingBody { testScheduler.currentTime }
        val robot = robot(body, WorldStateStore(WorldState(safety = SafetyInfo(evidence = evidence()))))
        val result = robot.actions.dispatch(RobotAction.Move(.1, .1))
        assertEquals(ControlStatus.SUCCESS, result.status); assertTrue(result.simulated)
        assertEquals(1, body.moves); assertTrue(robot.world.value.body.pose.simulated)
        robot.close()
    }

    @Test fun reg05_08PhysicalAlwaysDeniedEvenWithSimulatedOrQualifiedClearEvidence() = runTest {
        val body = object : BodyService {
            override val state = MutableStateFlow(BodyInfo(bodyConnected = true, bodyType = BodyType.USB, pose = Pose(simulated = false)))
            override val isSimulated = false
            var writes = 0
            override suspend fun connect() {}
            override fun disconnect() {}
            override fun stop() {}
            override fun emergencyStop() {}
            override suspend fun move(distanceM: Double, speedMps: Double): ActionResult { writes++; return ActionResult.SUCCESS }
            override suspend fun rotate(angleRad: Double): ActionResult { writes++; return ActionResult.SUCCESS }
        }
        for (source in EvidenceSource.entries) {
            val w = WorldStateStore(WorldState(system = SystemInfo(SystemState.READY), body = body.state.value,
                safety = SafetyInfo(evidence = evidence().copy(source = source))))
            val executor = SkillExecutor(w, body, SilentSpeechOutput(), EventJournal(), { testScheduler.currentTime })
            // The caller's guard context for this scenario: epoch 0 and a deadline fixed at the entry
            // instant, so the refusal below is the physical-body rule, not a missing/expired context.
            val entry = testScheduler.currentTime
            val guard = SkillGuard { SkillGuardContext(0, 0, entry + 15_000) }
            for (skill in listOf(Skill.Move(.2), Skill.Move(-.2), Skill.Rotate(.5), Skill.LookDirection(.5), Skill.Explore)) {
                val result = executor.execute(skill, guard)
                assertEquals(ActionResult.BLOCKED, result.result, skill.id)
                // A physical/gate refusal, never a missing or stale injected context: the guard below
                // is the scenario's own epoch and deadline, so a context problem here would be a bug.
                assertTrue(result.detail !in setOf("GUARD_CONTEXT_MISSING", "DEADLINE_EXPIRED", "EPOCH_CHANGED"),
                    "${skill.id}: ${result.detail}")
            }
        }
        assertEquals(0, body.writes)
    }

    @Test fun reg06_14StopLocksAllMotionUntilExplicitResumeAndNeverRestartsOldTask() = runTest {
        val body = CountingBody { testScheduler.currentTime }; val robot = robot(body)
        val old = async { robot.actions.dispatch(RobotAction.Move(1.0, .1)) }
        runCurrent(); assertEquals(1, body.moves)
        robot.actions.dispatch(RobotAction.Stop); runCurrent()
        assertEquals(ControlStatus.CANCELLED, old.await().status)
        assertTrue(robot.world.value.safety.motionStopLatch)
        robot.resumeLiving(); robot.acknowledgeEmergency()
        assertEquals(ControlStatus.REJECTED, robot.actions.dispatch(RobotAction.Move(.1)).status)
        robot.submit("前进十厘米")!!.join()
        assertEquals(1, body.moves)
        assertTrue(robot.resumeMotion()); advanceTimeBy(100); runCurrent()
        assertEquals(1, body.moves); assertEquals(0.0, body.state.value.pose.xM)
        assertEquals(ControlStatus.SUCCESS, robot.actions.dispatch(RobotAction.Move(.1, .1)).status)
        assertEquals(2, body.moves); robot.close()
    }

    @Test fun reg07ExpiredEvidenceRevokesInFlightPermitAndLatches() = runTest {
        val body = CountingBody { testScheduler.currentTime }
        val w = WorldStateStore(WorldState(safety = SafetyInfo(evidence = evidence(100))))
        val robot = robot(body, w)
        val motion = async { robot.actions.dispatch(RobotAction.Move(1.0, .1)) }
        runCurrent(); advanceTimeBy(121); runCurrent()
        assertEquals(ControlStatus.CANCELLED, motion.await().status)
        assertTrue(w.value.safety.motionStopLatch); assertEquals(BodyState.STOPPED, body.state.value.motionState)
        assertEquals(0.0, body.state.value.pose.xM)
        assertEquals(ControlStatus.REJECTED, robot.actions.dispatch(RobotAction.Move(.1)).status)
        robot.close()
    }

    @Test fun reg07ChangedOrFaultedEvidenceRevokesBeforeAnotherNavigationPrimitive() = runTest {
        for (replacement in listOf(evidence().copy(version = 0), evidence().copy(healthy = false),
            evidence().copy(observedAtMs = 1000), evidence().copy(people = SafetyRisk.BLOCKED))) {
            val body = CountingBody { testScheduler.currentTime }
            val w = WorldStateStore(WorldState(safety = SafetyInfo(evidence = evidence())))
            val robot = robot(body, w)
            val goal = robot.submit("模拟探索")!!
            runCurrent(); assertEquals(1, body.turns)
            w.update { it.copy(safety = it.safety.copy(evidence = replacement)) }
            advanceTimeBy(21); runCurrent()
            assertTrue(goal.isCancelled); assertEquals(0, body.moves); assertTrue(w.value.safety.motionStopLatch)
            robot.close()
        }
    }

    @Test fun reg07CameraFaultDuringMotionRevokesEvenWithoutClearanceEvidence() = runTest {
        val body = CountingBody { testScheduler.currentTime }; val robot = robot(body)
        val motion = async { robot.actions.dispatch(RobotAction.Move(1.0, .1)) }
        runCurrent()
        robot.world.update { it.copy(perception = PerceptionInfo(cameraRunning = true, cameraHealthy = false)) }
        advanceTimeBy(21); runCurrent()
        assertEquals(ControlStatus.CANCELLED, motion.await().status)
        assertTrue(robot.world.value.safety.motionStopLatch); robot.close()
    }

    @Test fun reg07CameraReleaseOrPermissionDenialCannotDisappearIntoOptionalUnknown() = runTest {
        val body = CountingBody { testScheduler.currentTime }
        val w = WorldStateStore(WorldState(perception = PerceptionInfo(cameraRunning = true,
            cameraHealthy = true, cameraAvailable = true, lastFrameAtMs = 0)))
        val robot = robot(body, w)
        val motion = async { robot.actions.dispatch(RobotAction.Move(1.0, .1)) }
        runCurrent()
        w.update { it.copy(perception = PerceptionInfo()) }
        advanceTimeBy(21); runCurrent()
        assertEquals(ControlStatus.CANCELLED, motion.await().status)
        assertTrue(w.value.safety.motionStopLatch); robot.close()
    }

    @Test fun reg09_10BusyRejectsNoQueueAndStopWinsAutonomy() = runTest {
        val body = CountingBody { testScheduler.currentTime }; val robot = robot(body)
        robot.world.update { it.copy(living = it.living.copy(enabled = true, mockMotionEnabled = true)) }
        val autonomous = robot.executeAutonomous(Skill.Move(.5), "fixture")!!
        runCurrent()
        assertEquals(ControlStatus.REJECTED, robot.actions.dispatch(RobotAction.Turn(.3)).status)
        robot.submit("停"); runCurrent(); assertTrue(autonomous.isCancelled)
        assertNull(robot.executeAutonomous(Skill.Move(.1), "after-stop"))
        assertEquals(1, body.moves); assertEquals(0, body.turns); robot.close()
    }

    @Test fun reg11DisconnectReconnectionCannotResumeAndSessionChanges() = runTest {
        val body = CountingBody { testScheduler.currentTime }; val robot = robot(body)
        val motion = async { robot.actions.dispatch(RobotAction.Move(1.0, .1)) }
        runCurrent(); val session = robot.world.value.safety.bodySession
        body.disconnect(); runCurrent(); body.connect(); runCurrent()
        assertTrue(robot.world.value.safety.bodySession > session)
        assertEquals(ControlStatus.DISCONNECTED, motion.await().status)
        assertEquals(ControlStatus.REJECTED, robot.actions.dispatch(RobotAction.Move(.1)).status)
        assertEquals(1, body.moves); robot.close()
    }

    @Test fun reg12TelemetryDoesNotExtendGrantDeadline() = runTest {
        val body = CountingBody { testScheduler.currentTime }
        val robot = robot(body, WorldStateStore(WorldState(safety = SafetyInfo(evidence = evidence(100)))))
        val motion = async { robot.actions.dispatch(RobotAction.Move(1.0, .1)) }
        runCurrent()
        repeat(6) { robot.controlSnapshot(); advanceTimeBy(20); runCurrent() }
        assertEquals(ControlStatus.CANCELLED, motion.await().status)
        assertEquals(1, body.moves); assertTrue(robot.world.value.safety.motionStopLatch); robot.close()
    }

    @Test fun reg13InvalidJsonAndParametersHaveZeroMotionDispatch() = runTest {
        val body = CountingBody { testScheduler.currentTime }; val robot = robot(body)
        for (json in listOf("{\"version\":1,\"type\":\"FLY\"}",
            "{\"version\":1,\"type\":\"MOVE\",\"distanceM\":100}",
            "{\"version\":1,\"type\":\"STOP\",\"type\":\"MOVE\"}",
            "{\"mode\":\"act\",\"action\":{\"skill\":\"go_to\",\"args\":{\"location\":\"厨房\"}}}"))
            assertEquals(ControlStatus.INVALID, robot.actions.dispatchJson(json).status)
        assertEquals(ControlStatus.INVALID, robot.actions.dispatch(RobotAction.Move(Double.NaN)).status)
        assertEquals(0, body.moves); assertEquals(0, body.turns); robot.close()
    }

    @Test fun lateNonCooperativeBrainCannotMoveAfterStopOrExplicitResume() = runTest {
        val body = CountingBody { testScheduler.currentTime }
        val provider = object : BrainProvider {
            override val name = "late"; override val modelName: String? = null
            override suspend fun infer(request: BrainRequest): BrainResult = withContext(NonCancellable) {
                delay(500); BrainResult("move", listOf(Skill.Move(.3)), confidence = 1.0)
            }
        }
        val robot = robot(body, brain = provider)
        robot.submit("候选晚到决策"); runCurrent(); robot.stop(); assertTrue(robot.resumeMotion())
        advanceTimeBy(1000); runCurrent(); assertEquals(0, body.moves); robot.close()
    }

    @Test fun llmTimeoutProducesNoMotionAndLateResultNeverGainsAuthority() = runTest {
        val body = CountingBody { testScheduler.currentTime }
        val provider = object : BrainProvider {
            override val name = "timeout"; override val modelName: String? = null
            override suspend fun infer(request: BrainRequest): BrainResult {
                delay(20_000); return BrainResult("move", listOf(Skill.Move(.3)), confidence = 1.0)
            }
        }
        val robot = robot(body, brain = provider)
        robot.submit("慢速候选决策")!!.join()
        assertEquals(BrainStatus.UNAVAILABLE, robot.world.value.brain.status)
        assertEquals(0, body.moves); assertEquals(0, body.turns); robot.close()
    }

    @Test fun userReplacementCannotBeStoppedByOldPermitMonitor() = runTest {
        val body = CountingBody { testScheduler.currentTime }; val robot = robot(body)
        val first = robot.submit("前进一米")!!; runCurrent()
        val second = robot.submit("前进十厘米")!!; runCurrent()
        advanceTimeBy(800); runCurrent(); second.join()
        assertTrue(first.isCancelled); assertFalse(second.isCancelled)
        assertFalse(robot.world.value.safety.motionStopLatch)
        assertEquals(2, body.moves); assertEquals(.1, body.state.value.pose.xM); robot.close()
    }

    @Test fun failedStopCannotBeResumedUntilAStopSucceeds() = runTest {
        val body = CountingBody { testScheduler.currentTime }; var fail = true
        val robot = RobotRuntime(backgroundScope, WorldStateStore(), body,
            monotonicMs = { testScheduler.currentTime }, safetyStop = { if (fail) error("fake stop failed") })
        robot.start(); runCurrent()
        assertFalse(robot.stop()); assertTrue(robot.world.value.safety.motionStopLatch)
        assertFalse(robot.resumeMotion())
        assertEquals(ControlStatus.REJECTED, robot.actions.dispatch(RobotAction.Move(.1)).status)
        fail = false; assertTrue(robot.stop()); assertTrue(robot.resumeMotion())
        assertEquals(0, body.moves); robot.close()
    }
}
