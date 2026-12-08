package dev.mibot.core

import dev.mibot.core.behavior.RobotRuntime
import dev.mibot.core.body.MockBodyService
import dev.mibot.core.body.BodyService
import dev.mibot.core.brain.*
import dev.mibot.core.events.EventJournal
import dev.mibot.core.rules.RuleEngine
import dev.mibot.core.skills.*
import dev.mibot.core.state.*
import dev.mibot.core.voice.SpeechOutputService
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import kotlin.math.PI
import kotlin.test.*

@OptIn(ExperimentalCoroutinesApi::class)
class RuntimeSafetyTest {
    private val ready = WorldState(system = SystemInfo(SystemState.READY), body = BodyInfo(bodyConnected = true))
    @Test fun chineseAndDecimalDistancesUseSi() {
        val rules = RuleEngine()
        for (text in listOf("往前走30厘米。", "前进三十厘米", "前进0.3米", "前进零点三米", "向前走三十公分")) {
            assertEquals(0.3, (rules.match(text)!!.skills.single() as Skill.Move).distanceM, 0.00001, text)
        }
        assertEquals(-0.1, (rules.match("后退十厘米")!!.skills.single() as Skill.Move).distanceM, 0.00001)
        assertEquals(-PI / 6, (rules.match("右转三十度")!!.skills.single() as Skill.Rotate).angleRad, 0.00001)
    }
    @Test fun stopWinsOverOtherInstructions() {
        val rules = RuleEngine()
        for (text in listOf("停。", "停止", "别动", "不要动", "前进三十厘米然后停止", "stop")) assertEquals(Skill.Stop, rules.match(text)!!.skills.single(), text)
    }
    @Test fun unsupportedGraspingNeverBecomesMotion() {
        val result = RuleEngine().match("帮我拿一下桌上的杯子。")!!
        assertIs<Skill.Speak>(result.skills.single())
        assertTrue((result.skills.single() as Skill.Speak).text.contains("没有机械臂"))
    }
    // AI motion control now understands a short sequence in one sentence. The old contract refused the
    // whole text because a partially understood command must never execute only its first half; the
    // sequence parser keeps that property by matching every clause (or refusing the text entirely).
    @Test fun mixedCommandIsMatchedAsAWholeSequence() {
        val match = RuleEngine().match("前进30厘米再右转90度")!!
        assertEquals("si_motion_sequence", match.reason)
        assertEquals(2, match.skills.size)
        assertEquals(0.3, (match.skills[0] as Skill.Move).distanceM, 0.00001)
        assertEquals(-PI / 2, (match.skills[1] as Skill.Rotate).angleRad, 0.00001)
        // Text that only partially parses is still refused as a whole.
        assertNull(RuleEngine().match("前进30厘米再右转九十度好吗谢谢"))
    }
    @Test fun batteryQueriesAreRules() { assertEquals(Skill.ReportBattery, RuleEngine().match("你还有多少电？")!!.skills.single()) }
    @Test fun chineseNumbersAndInvalidNumbers() {
        assertEquals(102.0, RuleEngine.parseNumber("一百零二"))
        assertEquals(12.5, RuleEngine.parseNumber("十二点五"))
        assertNull(RuleEngine.parseNumber("零点")); assertNull(RuleEngine.parseNumber("NaN"))
    }
    @Test fun oversizedChineseDistanceCannotWrapIntoValidMotion() = runTest {
        assertEquals(4_294_967_326.0, RuleEngine.parseNumber("四二九四九六七三二六"))
        val robot = runtime()
        robot.submit("前进四二九四九六七三二六厘米"); runCurrent()
        assertEquals(ActionResult.BLOCKED, robot.world.value.task.lastActionResult)
        assertEquals(0.0, robot.body.state.value.pose.xM)
        robot.close()
    }
    @Test fun nonfiniteAndOversizeMotionRejected() {
        for (distance in listOf(Double.NaN, Double.POSITIVE_INFINITY, 100.0, -100.0, 0.0)) assertNotNull(ExecutionValidator.validate(Skill.Move(distance), ready))
        for (speed in listOf(-1.0, 0.0, 100.0, Double.NaN)) assertNotNull(ExecutionValidator.validate(Skill.Move(0.3, speed), ready))
        assertNotNull(ExecutionValidator.validate(Skill.Rotate(4.0), ready))
        assertNotNull(ExecutionValidator.validate(Skill.Wait(60_001), ready))
    }
    @Test fun disconnectedBlockedAndEmergencyRejectMotion() {
        assertNotNull(ExecutionValidator.validate(Skill.Move(.3), ready.copy(body = BodyInfo())))
        assertNotNull(ExecutionValidator.validate(Skill.Rotate(1.0), ready.copy(body = ready.body.copy(obstacleBlocked = true))))
        assertNotNull(ExecutionValidator.validate(Skill.Move(.3), ready.copy(system = SystemInfo(SystemState.EMERGENCY))))
        assertNull(ExecutionValidator.validate(Skill.Stop, WorldState()))
    }
    @Test fun invalidLaterSkillRejectsWholePlan() {
        assertNotNull(ExecutionValidator.validatePlan(listOf(Skill.Move(.1), Skill.Move(100.0)), ready))
    }
    @Test fun stateAxesAreIndependentAndAtomic() = runTest {
        val world = WorldStateStore()
        coroutineScope {
            launch(Dispatchers.Default) { repeat(1000) { world.update { it.copy(system = it.system.copy(uptimeMs = it.system.uptimeMs + 1)) } } }
            launch(Dispatchers.Default) { repeat(1000) { world.update { it.copy(system = it.system.copy(uptimeMs = it.system.uptimeMs + 1)) } } }
        }
        world.update { it.copy(body = it.body.copy(motionState = BodyState.MOVING), interaction = it.interaction.copy(interactionState = InteractionState.SPEAKING)) }
        assertEquals(2000, world.value.system.uptimeMs)
        assertEquals(BodyState.MOVING, world.value.body.motionState)
        assertEquals(InteractionState.SPEAKING, world.value.interaction.interactionState)
        assertNull(world.value.perception.personVisible)
    }
    @Test fun mockMoveAndRotateUpdateSimulatedPose() = runTest {
        val body = MockBodyService(monotonicMs = { testScheduler.currentTime }, isSimulated = true); body.connect()
        val move = async { body.move(.3, .15) }; runCurrent()
        assertEquals(BodyState.MOVING, body.state.value.motionState)
        advanceTimeBy(2100); assertEquals(ActionResult.SUCCESS, move.await())
        assertEquals(.3, body.state.value.pose.xM, .00001)
        val rotate = async { body.rotate(PI / 2) }; advanceTimeBy(1600); runCurrent()
        assertEquals(ActionResult.SUCCESS, rotate.await())
        assertEquals(PI / 2, body.state.value.pose.headingRad, .00001)
        assertTrue(body.state.value.pose.simulated)
    }
    @Test fun mockMotionUsesElapsedDeadlineWhenDispatchIsDelayed() = runTest {
        // Each wake occurs after 200 ms on the body clock, rather than the requested20ms.
        val body = MockBodyService(monotonicMs = { testScheduler.currentTime * 10 }, isSimulated = true)
        body.connect()
        val motion = async { body.move(.3, .1) }
        runCurrent(); advanceTimeBy(300); runCurrent()
        assertTrue(motion.isCompleted)
        assertEquals(ActionResult.SUCCESS, motion.await())
        assertEquals(.3, body.state.value.pose.xM, .00001)
    }
    @Test fun mockStopImmediatelyChangesStateAndCancelsCompletion() = runTest {
        val body = MockBodyService(monotonicMs = { testScheduler.currentTime }, isSimulated = true); body.connect()
        val job = async { body.move(1.0, .1) }; runCurrent(); advanceTimeBy(100)
        body.stop(); assertEquals(BodyState.STOPPED, body.state.value.motionState)
        advanceTimeBy(30); assertEquals(ActionResult.CANCELLED, job.await())
        assertEquals(0.0, body.state.value.pose.xM)
    }
    @Test fun oldMotionFinallyCannotStopNewMotion() = runTest {
        val body = MockBodyService(monotonicMs = { testScheduler.currentTime }, isSimulated = true); body.connect()
        val first = async { body.move(.8, .1) }; runCurrent(); body.stop()
        val second = async { body.move(.3, .15) }; runCurrent()
        advanceTimeBy(30); assertEquals(ActionResult.CANCELLED, first.await())
        assertEquals(BodyState.MOVING, body.state.value.motionState)
        advanceTimeBy(2100); assertEquals(ActionResult.SUCCESS, second.await())
    }
    @Test fun obstacleStopsMockEvenWithoutRuntime() = runTest {
        val body = MockBodyService(monotonicMs = { testScheduler.currentTime }, isSimulated = true); body.connect()
        val job = async { body.move(.8, .1) }; runCurrent(); body.setObstacle(true)
        assertEquals(BodyState.STOPPED, body.state.value.motionState)
        advanceTimeBy(30); assertEquals(ActionResult.CANCELLED, job.await())
        assertEquals(ActionResult.BLOCKED, body.move(.3, .15))
    }
    private fun TestScope.runtime(provider: BrainProvider = TextPlanBrain()): RobotRuntime = RobotRuntime(backgroundScope, WorldStateStore(), MockBodyService(monotonicMs = { testScheduler.currentTime }, isSimulated = true), BrainRouter(provider), monotonicMs = { testScheduler.currentTime }).also { it.start(); runCurrent() }
    @Test fun runtimeStopCancelsMoveWithoutWaiting() = runTest {
        val robot = runtime(); val job = robot.submit("前进一米")!!; runCurrent(); advanceTimeBy(100)
        assertEquals(BodyState.MOVING, robot.world.value.body.motionState)
        // 新输入本身立刻撤掉旧动作（cancelMotion），随后的 stop 技能在下一轮里落 STOP 锁存并记账。
        robot.submit("停。"); assertEquals(BodyState.STOPPED, robot.world.value.body.motionState)
        runCurrent()
        assertEquals(ActionResult.CANCELLED, robot.world.value.task.lastActionResult)
        assertTrue(job.isCancelled); robot.close()
    }
    @Test fun lateNonCooperativeBrainCannotMoveAfterStop() = runTest {
        val provider = object : BrainProvider {
            override val name = "late"; override val modelName: String? = null
            override suspend fun infer(request: BrainRequest): BrainResult = withContext(NonCancellable) {
                delay(2000); BrainResult("move", listOf(Skill.Move(.3)), confidence = 1.0)
            }
        }
        val robot = runtime(provider); robot.submit("走一点点"); runCurrent()
        robot.submit("停"); advanceTimeBy(3000); runCurrent()
        assertEquals(BodyState.STOPPED, robot.body.state.value.motionState)
        assertEquals(0.0, robot.body.state.value.pose.xM)
        assertFalse(robot.journal.events.value.any { it.event == "SkillStarted" && it.state == "move" }); robot.close()
    }
    @Test fun stopAtDispatchCannotStartCancelledMotion() = runTest {
        val delegate = MockBodyService(monotonicMs = { testScheduler.currentTime }, isSimulated = true)
        lateinit var robot: RobotRuntime
        var started = 0
        var readsBeforeStop = -1
        val body = object : BodyService by delegate {
            override val state get() = delegate.state.also {
                if (readsBeforeStop > 0 && --readsBeforeStop == 0) robot.stop()
            }
            override suspend fun move(distanceM: Double, speedMps: Double): ActionResult {
                started++
                return delegate.move(distanceM, speedMps)
            }
        }
        robot = RobotRuntime(backgroundScope, WorldStateStore(), body)
        robot.start(); runCurrent()
        // First read validates the whole plan; second refreshes observed body at dispatch.
        readsBeforeStop = 2
        robot.submit("前进三十厘米"); runCurrent()
        assertEquals(0, started)
        assertEquals(BodyState.STOPPED, delegate.state.value.motionState)
        assertEquals(BrainStatus.IDLE, robot.world.value.brain.status)
        assertNull(robot.world.value.task.currentTask)
        assertNull(robot.world.value.task.currentSkill)
        robot.close()
    }
    @Test fun staleVoiceFailureCannotStopNewTask() = runTest {
        val voice = object : SpeechOutputService {
            override suspend fun speak(text: String): Boolean = withContext(NonCancellable) {
                delay(500)
                error("late speech failure")
            }
            override fun stop() {}
        }
        val robot = RobotRuntime(backgroundScope, WorldStateStore(), MockBodyService(monotonicMs = { testScheduler.currentTime }, isSimulated = true), router = BrainRouter(TextPlanBrain()), voice = voice)
        robot.start(); runCurrent()
        robot.submit("你好"); runCurrent()
        robot.stop()
        assertTrue(robot.resumeMotion())
        robot.submit("前进一米"); runCurrent()
        assertEquals(BodyState.MOVING, robot.body.state.value.motionState)
        advanceTimeBy(600); runCurrent()
        assertEquals(BodyState.MOVING, robot.body.state.value.motionState)
        assertEquals("前进一米", robot.world.value.task.currentTask)
        robot.close()
    }
    @Test fun illegalBrainPlanNeverMoves() = runTest {
        val robot = runtime(fixedBrain(listOf(Skill.Move(.1), Skill.Move(100.0))))
        robot.submit("走远一点"); runCurrent()
        assertEquals(ActionResult.BLOCKED, robot.world.value.task.lastActionResult)
        assertEquals(0.0, robot.body.state.value.pose.xM); robot.close()
    }
    @Test fun brainStopDiscardsAllOtherPlanActions() = runTest {
        val robot = runtime(fixedBrain(listOf(Skill.Stop, Skill.Move(.3))))
        robot.submit("换个姿势"); runCurrent()
        assertEquals(0.0, robot.body.state.value.pose.xM)
        assertEquals(BodyState.STOPPED, robot.body.state.value.motionState); robot.close()
    }
    @Test fun brainFailureFallsBackToTheLocalNoModelSafePath() = runTest {
        val provider = object : BrainProvider {
            override val name = "unavailable"; override val modelName: String? = null
            override suspend fun infer(request: BrainRequest): BrainResult = error("offline")
        }
        val robot = runtime(provider); robot.submit("你好机器人"); runCurrent()
        assertEquals(BrainStatus.UNAVAILABLE, robot.world.value.brain.status)
        // 规则召回已从管线里删除（D-20261128-07）：模型不可用时**没有**第二套理解，
        // 本地兜底只做安全方向——不产生动作、保持原地停止、把本轮如实标成 BLOCKED。
        robot.submit("前进三十厘米"); runCurrent()
        assertEquals(0.0, robot.body.state.value.pose.xM, "no model means no motion")
        assertEquals(BodyState.STOPPED, robot.body.state.value.motionState)
        assertEquals(ActionResult.BLOCKED, robot.world.value.task.lastActionResult)
        assertFalse(robot.world.value.safety.motionStopLatch, "a provider outage is not an emergency latch")
        assertTrue(robot.world.value.interaction.lastRobotText.contains("没有执行任何动作"))
        assertTrue(robot.journal.events.value.any { it.event == "LocalNoModelFallback" })
        robot.close()
    }
    @Test fun bodyDisconnectCancelsActiveTask() = runTest {
        val robot = runtime(); robot.submit("前进三十厘米"); runCurrent(); robot.body.disconnect(); runCurrent()
        assertEquals(BodyState.STOPPED, robot.body.state.value.motionState)
        assertFalse(robot.world.value.body.bodyConnected)
        robot.submit("前进三十厘米"); runCurrent(); assertEquals(ActionResult.BLOCKED, robot.world.value.task.lastActionResult); robot.close()
    }
    @Test fun emergencyIsLatchedAcrossNewInputs() = runTest {
        val robot = runtime(); robot.submit("前进三十厘米"); runCurrent(); robot.stop(emergency = true)
        robot.submit("前进三十厘米"); runCurrent()
        assertEquals(SystemState.EMERGENCY, robot.world.value.system.runtimeState)
        assertEquals(BodyState.STOPPED, robot.body.state.value.motionState)
        robot.acknowledgeEmergency()
        assertTrue(robot.world.value.safety.motionStopLatch)
        assertTrue(robot.resumeMotion())
        robot.submit("前进三十厘米"); runCurrent()
        assertEquals(BodyState.MOVING, robot.body.state.value.motionState); robot.close()
    }
    @Test fun startupCannotClearEmergencyLatch() = runTest {
        val robot = RobotRuntime(backgroundScope, WorldStateStore(), MockBodyService(monotonicMs = { testScheduler.currentTime }, isSimulated = true), router = BrainRouter(TextPlanBrain()))
        robot.start()
        robot.stop(emergency = true)
        runCurrent()
        assertEquals(SystemState.EMERGENCY, robot.world.value.system.runtimeState)
        robot.submit("前进三十厘米"); runCurrent()
        assertEquals(ActionResult.BLOCKED, robot.world.value.task.lastActionResult)
        assertEquals(BodyState.STOPPED, robot.body.state.value.motionState)
        robot.close()
    }
    @Test fun emergencyAcknowledgementCannotClearOtherSystemFaults() = runTest {
        val robot = runtime()
        robot.world.update { it.copy(system = it.system.copy(runtimeState = SystemState.FAULT)) }
        robot.acknowledgeEmergency()
        assertEquals(SystemState.FAULT, robot.world.value.system.runtimeState)
        robot.close()
    }
    @Test fun acknowledgingEmergencyClearsWhicheverSimulatedBodyIsInstalled() = runTest {
        // The Runtime used to acknowledge through a cast to MockBodyService only. Any other simulated
        // body then kept its latch: acknowledging reported success while every later move stayed
        // blocked. The acknowledgement must follow the interface, not one implementation.
        val endpoint = dev.mibot.core.motion.SimulatedCountGoalEndpoint(
            dev.mibot.core.motion.CountGoalIdentity(boot = 71, session = 7, epoch = 1),
            clock = { testScheduler.currentTime },
        )
        val body = dev.mibot.core.motion.CountGoalBodyService(endpoint, dev.mibot.core.motion.CountGoalIdentity(71, 7, 1), clock = { testScheduler.currentTime })
        val robot = RobotRuntime(backgroundScope, WorldStateStore(), body, monotonicMs = { testScheduler.currentTime }).also { it.start(); runCurrent() }
        val before = endpoint.received.size
        robot.stop(emergency = true)
        // First half: the emergency must have reached this body, not just the Runtime. A body whose
        // emergencyStop() collapsed into an ordinary stop() would accept the next goal straight away.
        assertEquals(ActionResult.BLOCKED, body.move(0.1, 0.15))
        assertEquals(before, endpoint.received.size, "a latched body must send nothing at all")
        robot.acknowledgeEmergency()
        runCurrent()
        assertEquals(SystemState.READY, robot.world.value.system.runtimeState)
        // Second half: the acknowledgement has to reach the same body and clear that same latch.
        body.move(0.1, 0.15)
        assertTrue(endpoint.received.size > before, "a latched count-goal body would have sent no frame")
        robot.close()
    }
    @Test fun backgroundingStopsAndBlocksMotion() = runTest {
        val robot = runtime(); robot.submit("前进三十厘米"); runCurrent(); robot.setForeground(false)
        assertEquals(BodyState.STOPPED, robot.body.state.value.motionState)
        assertNull(robot.submit("前进三十厘米")); robot.close()
    }
    @Test fun failingVoiceCannotPreventSafetyStop() = runTest {
        val body = MockBodyService(monotonicMs = { testScheduler.currentTime }, isSimulated = true)
        val voice = object : SpeechOutputService {
            override suspend fun speak(text: String) = false
            override fun stop() { error("voice binder failed") }
        }
        val robot = RobotRuntime(backgroundScope, WorldStateStore(), body, voice = voice)
        robot.start(); runCurrent()
        val motion = backgroundScope.launch { body.move(.3, .15) }; runCurrent()
        robot.stop(); assertEquals(BodyState.STOPPED, body.state.value.motionState)
        assertTrue(robot.journal.events.value.any { it.event == "StopFailed" })
        motion.cancel(); robot.close()
    }
    @Test fun batterySpeechUsesObservedWorldState() = runTest {
        val robot = runtime(); robot.world.update { it.copy(phone = PhoneInfo(73, true, 36.5)) }
        robot.submit("你还有多少电？"); runCurrent()
        assertTrue(robot.world.value.interaction.lastRobotText.contains("73%"))
        assertTrue(robot.world.value.interaction.lastRobotText.contains("充电")); robot.close()
    }
    @Test fun routerReservesAdvancedMockWithoutNetwork() = runTest {
        val routed = BrainRouter().route(BrainRequest("去门口等一分钟", ready, emptyList()))
        assertTrue(routed.advancedUsed); assertEquals("advanced-mock", routed.provider)
        assertFalse(routed.result.suggestedSkills.any { it is Skill.Move })
    }
    @Test fun routerTimeoutDoesNotBreakCallerCancellation() = runTest {
        val provider = object : BrainProvider {
            override val name = "slow"; override val modelName: String? = null
            override suspend fun infer(request: BrainRequest): BrainResult { delay(10_000); return BrainResult("late") }
        }
        val pending = async { BrainRouter(provider, timeoutMs = 100).route(BrainRequest("hi", ready, emptyList())) }
        advanceTimeBy(200); assertTrue(pending.await().unavailable)
        val cancelled = launch { BrainRouter(provider).route(BrainRequest("hi", ready, emptyList())) }; runCurrent(); cancelled.cancel(); runCurrent(); assertTrue(cancelled.isCancelled)
    }
    @Test fun invalidAdvancedConfidenceFailsClosed() = runTest {
        val local = object : BrainProvider {
            override val name = "test-local"; override val modelName: String? = null
            override suspend fun infer(request: BrainRequest) = BrainResult("complex", confidence = 1.0, needsAdvancedBrain = true)
        }
        val advanced = object : BrainProvider {
            override val name = "test-advanced"; override val modelName: String? = null
            override suspend fun infer(request: BrainRequest) = BrainResult("move", listOf(Skill.Move(.3)), confidence = Double.NaN)
        }
        val routed = BrainRouter(local, advanced).route(BrainRequest("complex", ready, emptyList()))
        assertTrue(routed.unavailable)
        assertFalse(routed.result.suggestedSkills.any { it is Skill.Move })
    }
    @Test fun journalIsBounded() { val journal = EventJournal(3); repeat(10) { journal.record("test", "event$it") }; assertEquals(listOf("event7", "event8", "event9"), journal.events.value.map { it.event }) }
    private fun fixedBrain(plan: List<Skill>) = object : BrainProvider {
        override val name = "test"; override val modelName: String? = null
        override suspend fun infer(request: BrainRequest) = BrainResult("move", plan, confidence = 1.0)
    }
}
