package dev.mibot.core.brain

import dev.mibot.core.behavior.RobotRuntime
import dev.mibot.core.body.MockBodyService
import dev.mibot.core.skills.Skill
import dev.mibot.core.state.*
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.*

/**
 * canonical v1.2 event-trigger scheduler: which Brain turn an observed state change wakes, and at what cadence.
 *
 * The scheduler is a pure decision over a sampled [WorldState]; nothing here touches a body, so every
 * assertion is about *when a turn is requested*, never about motion. The dispatch into the Runtime is
 * covered by [SystemTurnExecutionTest].
 */
@OptIn(ExperimentalCoroutinesApi::class)
class BrainTriggerSchedulerTest {
    private fun base() = WorldState(system = SystemInfo(SystemState.READY),
        body = BodyInfo(bodyConnected = true, bodyType = BodyType.MOCK, pose = Pose(simulated = true)))

    private fun idleState(now: Long) = base().copy(
        perception = PerceptionInfo(cameraRunning = false),
        living = LivingInfo(attention = AttentionInfo(AttentionType.NONE),
            pet = PetState(curiosity = .9, boredom = .8)))

    @Test fun firstPollSeedsBaselineAndRequestsNothing() {
        val scheduler = BrainTriggerScheduler()
        assertNull(scheduler.poll(base().copy(perception = PerceptionInfo(frameId = 5)), 1_000),
            "booting must not spend a model call")
    }

    @Test fun safetyPreemptsAndOnlyRefiresOnANewCondition() {
        val scheduler = BrainTriggerScheduler().apply { poll(base(), 0) }
        val latched = base().copy(safety = SafetyInfo(motionStopLatch = true))
        val first = scheduler.poll(latched, 10)
        assertEquals("SAFETY", first?.trigger)
        // The same latched STOP keeps being reported: it must not loop the model.
        assertNull(scheduler.poll(latched, 20))
        // A different hazard is a new safety event.
        val blocked = base().copy(body = base().body.copy(obstacleBlocked = true))
        assertEquals("SAFETY", scheduler.poll(blocked, 30)?.trigger)
    }

    @Test fun safetyDoesNotWaitForItsCooldownButAlsoDoesNotFlood() {
        val scheduler = BrainTriggerScheduler().apply { poll(base(), 0) }
        assertEquals("SAFETY", scheduler.poll(base().copy(system = SystemInfo(SystemState.FAULT)), 1)?.trigger)
        assertNull(scheduler.poll(base().copy(system = SystemInfo(SystemState.FAULT)), 2),
            "the same FAULT is not a new event")
    }

    @Test fun nearClearanceIsSafetyNotPerception() {
        val scheduler = BrainTriggerScheduler().apply { poll(base(), 0) }
        val near = base().copy(perception = PerceptionInfo(forwardClearance = dev.mibot.core.perception.ForwardClearance.simulated(
            dev.mibot.core.perception.DepthRange.Band.NEAR, 1_000, .12)))
        val event = scheduler.poll(near, 1_000) ?: fail("a fresh NEAR clearance is a safety event")
        assertEquals("SAFETY", event.trigger)
        assertTrue(event.reason.contains("NEAR"))
    }

    @Test fun perceptionIsThrottledToTheBandAndCollapsesManyFramesIntoOne() {
        val scheduler = BrainTriggerScheduler(perceptionCooldownMs = 4_000)
        var world = base().copy(perception = PerceptionInfo(cameraRunning = true, frameId = 1))
        scheduler.poll(world, 0)
        // Frames arriving every 100 ms for 3.9 s: after the first fire, none may pass until the cooldown.
        var fired = 0
        for (id in 2..40) {
            world = world.copy(perception = world.perception.copy(frameId = id.toLong()))
            if (scheduler.poll(world, (id - 1) * 100L)?.trigger == "PERCEPTION") fired++
        }
        assertEquals(1, fired, "a 4 s perception cooldown collapses ~39 frames into one request")
        // Once the cooldown has elapsed, the next frame fires.
        world = world.copy(perception = world.perception.copy(frameId = 41))
        assertEquals("PERCEPTION", scheduler.poll(world, 4_100)?.trigger)
    }

    @Test fun idleNeedsSustainedStillnessAndRespectsItsCooldown() {
        val scheduler = BrainTriggerScheduler(idleCooldownMs = 25_000, idleDwellMs = 20_000)
        scheduler.poll(idleState(0), 0)
        // A brief idle is not enough: the dwell must elapse.
        assertNull(scheduler.poll(idleState(0), 5_000))
        // Still idle after the dwell: IDLE fires exactly once.
        assertEquals("IDLE", scheduler.poll(idleState(0), 20_000)?.trigger)
        assertNull(scheduler.poll(idleState(0), 30_000), "inside the 25 s idle cool-down")
        // Not idle resets the dwell clock.
        val busy = idleState(0).copy(living = idleState(0).living.copy(
            attention = AttentionInfo(AttentionType.PERSON), pet = PetState(curiosity = .1, boredom = .1)))
        assertNull(scheduler.poll(busy, 31_000))
        assertNull(scheduler.poll(idleState(0), 45_000), "dwell restarted at 45 s")
        assertEquals("IDLE", scheduler.poll(idleState(0), 65_000)?.trigger)
    }

    @Test fun toolResultFiresOnANewResultSequenceOnly() {
        val scheduler = BrainTriggerScheduler()
        var world = base()
        scheduler.poll(world, 0)
        world = world.copy(task = TaskInfo(resultSequence = 1, lastActionResult = ActionResult.SUCCESS, lastAction = "move"))
        assertEquals("TOOL_RESULT", scheduler.poll(world, 5)?.trigger)
        assertNull(scheduler.poll(world, 6), "the same result sequence is not a new result")
        world = world.copy(task = world.task.copy(resultSequence = 2, lastActionResult = ActionResult.BLOCKED))
        assertEquals("TOOL_RESULT", scheduler.poll(world, 1_005)?.trigger, "a new result after its debounce")
    }

    @Test fun aUserTaskOrDisconnectedStopIsNeverIdle() {
        val scheduler = BrainTriggerScheduler(idleDwellMs = 1_000, idleCooldownMs = 20_000)
        scheduler.poll(idleState(0).copy(task = TaskInfo(currentTask = "忙碌")), 0)
        assertNull(scheduler.poll(idleState(0).copy(task = TaskInfo(currentTask = "忙碌")), 30_000))
        assertNull(scheduler.poll(idleState(0).copy(body = base().body.copy(bodyConnected = false)), 60_000))
        // A latched STOP is a SAFETY condition (it preempts), but it must never be mislabelled as IDLE.
        // `poll` returns null when nothing is due, so "not IDLE" alone would accept a latched STOP that
        // stopped pre-empting; the exact trigger is asserted instead.
        assertEquals("SAFETY",
            scheduler.poll(idleState(0).copy(safety = SafetyInfo(motionStopLatch = true)), 90_000)?.trigger)
        assertNull(scheduler.poll(idleState(0).copy(living = idleState(0).living.copy(paused = true)), 120_000))
    }

    @Test fun bandsAreEnforcedAtConstruction() {
        assertFailsWith<IllegalArgumentException> { BrainTriggerScheduler(perceptionCooldownMs = 2_000) }
        assertFailsWith<IllegalArgumentException> { BrainTriggerScheduler(perceptionCooldownMs = 6_000) }
        assertFailsWith<IllegalArgumentException> { BrainTriggerScheduler(idleCooldownMs = 19_000) }
        assertFailsWith<IllegalArgumentException> { BrainTriggerScheduler(idleCooldownMs = 31_000) }
    }
}

/**
 * The dispatch half: a system trigger reaches the Runtime as a real turn that still goes through every
 * gate, and a system turn can never carry human text.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SystemTurnExecutionTest {
    private class EchoBrain(private val answer: (BrainRequest) -> BrainDecision) : BrainProvider {
        override val name = "system-turn-fixture"
        override val modelName: String? = null
        val seen = ArrayList<String>()
        override suspend fun infer(request: BrainRequest): BrainResult = BrainResult("noop", confidence = 1.0)
        override suspend fun nextDecision(request: BrainRequest): BrainDecision {
            seen += "${request.trigger}:${request.userInput}"
            if (request.step > 0) return BrainDecision(complete = true, confidence = 1.0)
            return answer(request)
        }
    }

    @Test fun aSystemTurnRunsThroughTheSameGatesWithNoUserInput() = runTest {
        val brain = EchoBrain { BrainDecision(nextAction = Skill.Explore, confidence = 1.0, intent = "canonical_act") }
        val world = WorldStateStore(WorldState(system = SystemInfo(SystemState.READY),
            body = BodyInfo(bodyConnected = true, bodyType = BodyType.MOCK, pose = Pose(simulated = true))))
        val runtime = RobotRuntime(backgroundScope, world, MockBodyService(monotonicMs = { testScheduler.currentTime }, isSimulated = true),
            router = BrainRouter(brain, timeoutMs = 1_000), monotonicMs = { testScheduler.currentTime })
        runtime.start(); runCurrent()
        try {
            val job = runtime.submitSystemTurn("IDLE", "idle=20000ms")!!
            job.join()
            assertTrue(brain.seen.isNotEmpty(), "the Brain was actually asked")
            assertTrue(brain.seen.all { it == "IDLE:" }, "a system turn carries the trigger, never human words: ${brain.seen}")
            // The turn ran to its own end: the task axis completed and the last action's own result is a
            // success, not merely "some field was filled in".
            assertEquals(TaskPhase.COMPLETED, world.value.task.phase, "the system turn's task completed")
            assertEquals(ActionResult.SUCCESS, world.value.task.lastActionResult,
                "the explore step the Brain proposed really ran and succeeded")
        } finally { runtime.close() }
    }

    @Test fun userAndUnknownTriggersCannotUseTheSystemPath() = runTest {
        val world = WorldStateStore(WorldState(system = SystemInfo(SystemState.READY),
            body = BodyInfo(bodyConnected = true, bodyType = BodyType.MOCK, pose = Pose(simulated = true))))
        val runtime = RobotRuntime(backgroundScope, world, MockBodyService(monotonicMs = { testScheduler.currentTime }, isSimulated = true),
            monotonicMs = { testScheduler.currentTime })
        runtime.start(); runCurrent()
        try {
            assertNull(runtime.submitSystemTurn("USER", "human"))
            assertNull(runtime.submitSystemTurn("MAGIC", "unknown"))
            runtime.close()
        } finally { runtime.close() }
    }

    @Test fun safetyTriggerDoesNotBypassTheStopLatchItDescribes() = runTest {
        // A SAFETY-triggered turn that proposes a move is still refused by the latched STOP, exactly as a
        // user turn would be: the trigger labels why the Brain was asked; it never unlocks anything.
        val brain = EchoBrain { BrainDecision(nextAction = Skill.Move(.3), confidence = 1.0, intent = "canonical_act") }
        val world = WorldStateStore(WorldState(system = SystemInfo(SystemState.READY),
            body = BodyInfo(bodyConnected = true, bodyType = BodyType.MOCK, pose = Pose(simulated = true)),
            safety = SafetyInfo(motionStopLatch = true)))
        val runtime = RobotRuntime(backgroundScope, world, MockBodyService(monotonicMs = { testScheduler.currentTime }, isSimulated = true),
            router = BrainRouter(brain, timeoutMs = 1_000), monotonicMs = { testScheduler.currentTime })
        runtime.start(); runCurrent()
        try {
            runtime.submitSystemTurn("SAFETY", "MOTION_STOP_LATCHED")!!.join()
            assertEquals(0.0, world.value.body.pose.xM, "the latch still refuses the move")
            assertTrue(world.value.safety.motionStopLatch, "and it stays latched")
        } finally { runtime.close() }
    }

    /**
     * The precondition the refusal test above needs: the same SAFETY trigger and the same proposal must
     * actually execute when the latch is false. Without this control, a Runtime that rejected every
     * SAFETY-triggered turn outright would keep the refusal test green while proving nothing about the
     * latch.
     */
    @Test fun safetyTriggerWithoutALatchExecutesTheSameProposal() = runTest {
        val brain = EchoBrain { BrainDecision(nextAction = Skill.Move(.3), confidence = 1.0, intent = "canonical_act") }
        val world = WorldStateStore(WorldState(system = SystemInfo(SystemState.READY),
            body = BodyInfo(bodyConnected = true, bodyType = BodyType.MOCK, pose = Pose(simulated = true)),
            safety = SafetyInfo(motionStopLatch = false)))
        val runtime = RobotRuntime(backgroundScope, world, MockBodyService(monotonicMs = { testScheduler.currentTime }, isSimulated = true),
            router = BrainRouter(brain, timeoutMs = 1_000), monotonicMs = { testScheduler.currentTime })
        runtime.start(); runCurrent()
        try {
            runtime.submitSystemTurn("SAFETY", "CLEARANCE_NEAR")!!.join()
            assertEquals(0.3, world.value.body.pose.xM, 0.005,
                "an unlatched SAFETY turn must execute the proposal; the trigger itself is not a refusal")
            assertFalse(world.value.safety.motionStopLatch, "a normal turn must not latch STOP")
        } finally { runtime.close() }
    }
}
