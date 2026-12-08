package dev.mibot.core

import dev.mibot.core.behavior.RobotRuntime
import dev.mibot.core.body.MockBodyService
import dev.mibot.core.brain.*
import dev.mibot.core.events.EventJournal
import dev.mibot.core.memory.ShortTermMemory
import dev.mibot.core.rules.RuleEngine
import dev.mibot.core.skills.*
import dev.mibot.core.state.*
import dev.mibot.core.voice.SpeechOutputService
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import kotlin.test.*

@OptIn(ExperimentalCoroutinesApi::class)
class NextActionMemoryTest {
    private abstract class NextProvider : BrainProvider {
        override val name = "one-action-test"
        override val modelName: String? = null
        override suspend fun infer(request: BrainRequest): BrainResult = error("Runtime must use nextDecision")
    }
    private fun TestScope.robot(provider: BrainProvider = TextPlanBrain(), voice: SpeechOutputService = object : SpeechOutputService {
        override suspend fun speak(text: String) = false
        override fun stop() {}
    }) = RobotRuntime(backgroundScope, WorldStateStore(), MockBodyService(monotonicMs = { testScheduler.currentTime }, isSimulated = true), BrainRouter(provider), voice,
        monotonicMs = { testScheduler.currentTime }).also { it.start(); runCurrent() }

    @Test fun eachDecisionSeesActualResultAndFreshPose() = runTest {
        val requests = mutableListOf<BrainRequest>()
        val provider = object : NextProvider() {
            override suspend fun nextDecision(request: BrainRequest): BrainDecision {
                requests += request
                return when (request.step) {
                    0 -> BrainDecision(Skill.Move(.03), confidence = 1.0)
                    1 -> {
                        assertEquals(ActionResult.SUCCESS, request.completedSkillResults.single().outcome.result)
                        assertEquals(.03, request.world.body.pose.xM, .00001)
                        BrainDecision(Skill.Rotate(.1), confidence = 1.0)
                    }
                    else -> BrainDecision(complete = true, confidence = 1.0)
                }
            }
        }
        val robot = robot(provider)
        robot.submit("检查这一轮任务")
        advanceTimeBy(2000); runCurrent()
        assertEquals(listOf(0, 1, 2), requests.map { it.step })
        assertEquals(2, requests.last().completedSkillResults.size)
        assertEquals(2L, robot.world.value.task.resultSequence)
        assertNull(robot.world.value.task.currentTask)
        robot.close()
    }
    @Test fun eightLegacyActionsRemainWholePlanValidatedWithoutDuplicatingNinth() = runTest {
        var requests = 0
        val provider = object : BrainProvider {
            override val name = "legacy"; override val modelName: String? = null
            override suspend fun infer(request: BrainRequest): BrainResult {
                requests++
                return BrainResult("waits", List(8) { Skill.Wait(0) }, confidence = 1.0)
            }
        }
        val robot = robot(provider)
        robot.submit("依次等待"); runCurrent()
        assertEquals(9, requests)
        assertEquals(8L, robot.world.value.task.resultSequence)
        assertEquals(ActionResult.SUCCESS, robot.world.value.task.lastActionResult)
        robot.close()
    }
    @Test fun endlessOneActionProviderStopsAtActionBudget() = runTest {
        var requests = 0
        val provider = object : NextProvider() {
            override suspend fun nextDecision(request: BrainRequest): BrainDecision {
                requests++
                return BrainDecision(Skill.Wait(0), confidence = 1.0)
            }
        }
        val robot = robot(provider)
        robot.submit("多步任务"); runCurrent()
        assertEquals(9, requests)
        assertEquals(9L, robot.world.value.task.resultSequence) // Eight successes and one terminal planning rejection.
        assertEquals(ActionResult.BLOCKED, robot.world.value.task.lastActionResult)
        assertNull(robot.world.value.task.currentTask)
        robot.close()
    }
    @Test fun lateSecondDecisionCannotExecuteAfterStop() = runTest {
        val provider = object : NextProvider() {
            override suspend fun nextDecision(request: BrainRequest): BrainDecision = if (request.step == 0)
                BrainDecision(Skill.Wait(0), confidence = 1.0)
            else withContext(NonCancellable) { delay(2000); BrainDecision(Skill.Move(.3), confidence = 1.0) }
        }
        val robot = robot(provider)
        robot.submit("稍后再行动"); runCurrent()
        robot.stop(); advanceTimeBy(3000); runCurrent()
        assertEquals(0.0, robot.body.state.value.pose.xM)
        assertEquals(BodyState.STOPPED, robot.body.state.value.motionState)
        assertTrue(robot.world.value.living.paused)
        assertFalse(robot.journal.events.value.any { it.event == "SkillStarted" && it.state == "move" })
        robot.close()
    }
    @Test fun invalidLegacySuffixBlocksFirstAction() = runTest {
        val invalid = object : BrainProvider {
            override val name = "invalid"; override val modelName: String? = null
            override suspend fun infer(request: BrainRequest) = BrainResult("invalid", listOf(Skill.Move(.03), Skill.Move(100.0)), confidence = 1.0)
        }
        val robot = robot(invalid)
        robot.submit("非法后续动作"); runCurrent()
        assertEquals(0.0, robot.body.state.value.pose.xM)
        assertEquals(ActionResult.BLOCKED, robot.world.value.task.lastActionResult)
        assertEquals(1L, robot.world.value.task.resultSequence) // Rejection is a fresh outcome, never an executed prefix.
        robot.close()
    }
    @Test fun wholeTaskHasTimeBudgetEvenWhenIndividualSkillsAreValid() = runTest {
        val provider = object : NextProvider() {
            override suspend fun nextDecision(request: BrainRequest) = BrainDecision(Skill.Wait(60_000), confidence = 1.0)
        }
        val robot = robot(provider)
        robot.submit("一直等下一步")
        advanceTimeBy(90_001); runCurrent()
        assertEquals(ActionResult.TIMEOUT, robot.world.value.task.lastActionResult)
        assertEquals(2L, robot.world.value.task.resultSequence) // One completed wait, then terminal task timeout.
        assertNull(robot.world.value.task.currentTask)
        robot.close()
    }
    @Test fun unavailableSkillEndsPlanningWithoutBlindRetry() = runTest {
        var requests = 0
        val provider = object : NextProvider() {
            override suspend fun nextDecision(request: BrainRequest): BrainDecision {
                requests++
                return BrainDecision(Skill.Inspect, confidence = 1.0)
            }
        }
        val robot = robot(provider)
        robot.submit("观察不明确的目标"); runCurrent()
        assertEquals(1, requests)
        assertTrue(robot.world.value.task.lastActionResult in setOf(ActionResult.UNAVAILABLE, ActionResult.BLOCKED))
        assertEquals(1L, robot.world.value.task.resultSequence)
        robot.close()
    }
    @Test fun silentMockAutonomyIsOptInAndExplicitInputPreemptsIt() = runTest {
        val spoken = mutableListOf<String>()
        val voice = object : SpeechOutputService {
            override suspend fun speak(text: String): Boolean { spoken += text; return true }
            override fun stop() {}
        }
        val robot = robot(voice = voice)
        assertNull(robot.executeAutonomous(Skill.Move(.3), "test"))
        robot.world.update { it.copy(living = it.living.copy(mockMotionEnabled = true)) }
        val autonomous = robot.executeAutonomous(Skill.Move(.3), "test")!!
        runCurrent()
        assertTrue(robot.world.value.task.autonomous)
        assertEquals(BodyState.MOVING, robot.body.state.value.motionState)
        assertTrue(spoken.isEmpty())
        robot.submit("前进十厘米"); runCurrent()
        assertTrue(autonomous.isCancelled)
        assertFalse(robot.world.value.task.autonomous)
        assertEquals("前进十厘米", robot.world.value.task.currentTask)
        robot.stop(); runCurrent()
        assertNull(robot.executeAutonomous(Skill.Move(.1), "paused"))
        assertEquals(0.0, robot.body.state.value.pose.xM)
        robot.close()
    }
    @Test fun replayNeverResumesFailedOrCancelledMotionAndReferencesExpire() {
        val memory = ShortTermMemory(EventJournal())
        memory.completeTask(listOf(Skill.Move(.1)), true)
        assertEquals(listOf(Skill.Move(.1)), memory.resolve("再来一次", WorldState(), 0))
        memory.cancelTask()
        assertIs<Skill.Speak>(memory.resolve("继续", WorldState(), 0)!!.single())
        memory.completeTask(listOf(Skill.Move(.1)), false)
        assertIs<Skill.Speak>(memory.resolve("再来一次", WorldState(), 0)!!.single())
        val target = DetectedObject("person", .9, BoundingBox(.1, .1, .3, .8), "person-1", 100, 100)
        val seen = WorldState(perception = PerceptionInfo(cameraHealthy = true, personVisible = true,
            primaryPerson = target, objects = listOf(target), lastFrameAtMs = 100))
        memory.remember(seen)
        val lost = seen.copy(perception = seen.perception.copy(personVisible = false, primaryPerson = null,
            objects = emptyList(), lastFrameAtMs = 200))
        val answer = memory.resolve("它去哪了", lost, 300)!!.single() as Skill.Speak
        assertTrue(answer.text.contains("左侧")); assertTrue(answer.text.contains("真实位置未知"))
        assertTrue((memory.resolve("刚才那个", lost, 21_000)!!.single() as Skill.Speak).text.contains("过期"))
        val ambiguous = seen.copy(perception = seen.perception.copy(objects = listOf(target, target.copy(id = "person-2"))))
        assertTrue((memory.resolve("刚才那个", ambiguous, 200)!!.single() as Skill.Speak).text.contains("多个"))
    }
    @Test fun livingObservationsJoinBoundedSemanticMemory() {
        val journal = EventJournal()
        val memory = ShortTermMemory(journal)
        journal.record("attention", "AttentionChanged", state = "PERSON/LEFT")
        journal.record("navigation", "LocationReached", state = "simulated:desk")
        repeat(40) { journal.record("living", "BehaviorChanged", state = "Idle:$it") }
        repeat(40) { journal.record("perception", "PerceptionFrame", state = "frame=$it") }
        assertEquals(30, memory.recent(100).size)
        assertTrue(memory.recent(3).all { it.contains("BehaviorChanged") })
    }
    @Test fun namedNavigationRulesNeverInventCoordinates() {
        val rules = RuleEngine()
        assertIs<Skill.Speak>(rules.match("模拟去桌边")!!.skills.single())
        val location = NavLocation("桌边", .2, .1)
        val known = WorldState(navigation = NavigationInfo(lastKnownTargets = listOf(NavTarget("desk", "桌边", location))))
        assertEquals(Skill.GoTo(location), rules.match("模拟去桌边", known)!!.skills.single())
        assertEquals(Skill.Stop, rules.match("模拟去桌边然后停止", known)!!.skills.single())
    }
}
