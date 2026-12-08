package dev.mibot.core

import com.google.gson.JsonParser
import dev.mibot.core.behavior.RobotRuntime
import dev.mibot.core.body.BodyService
import dev.mibot.core.brain.BrainRouter
import dev.mibot.core.brain.ProductBrainContract
import dev.mibot.core.brain.ProductBrainProvider
import dev.mibot.core.motion.CountGoalBodyService
import dev.mibot.core.motion.CountGoalIdentity
import dev.mibot.core.motion.SimulatedCountGoalEndpoint
import dev.mibot.core.rules.RuleEngine
import dev.mibot.core.skills.Skill
import dev.mibot.core.state.ActionResult
import dev.mibot.core.state.BodyInfo
import dev.mibot.core.state.BodyState
import dev.mibot.core.state.SystemInfo
import dev.mibot.core.state.SystemState
import dev.mibot.core.state.WorldState
import dev.mibot.core.state.WorldStateStore
import dev.mibot.core.voice.SilentSpeechOutput
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import java.io.File
import kotlin.math.PI
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * AI natural-language motion control: text → bounded structured actions → Runtime → count-goal body.
 *
 * Everything here runs on the real Runtime, Real [RuleEngine] and the software count-goal body; no
 * device, port or model service is touched. Motion is therefore labelled simulated by the body itself.
 *
 * The acceptance scenarios are explicit: one forward move, one right turn, a three-step ordered
 * sequence, STOP mid-sequence (current step cancelled, remaining steps never executed) and status that
 * names what happened. The Brain path is exercised separately: a canonical proposal from the product
 * provider reaches the same Runtime authority and the same body.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class MotionSequenceTest {

    // ---- natural language → actions -------------------------------------------------------------

    @Test fun singleMotionPhrasesProduceOneBoundedSkill() {
        val rules = RuleEngine()
        val forward = rules.match("向前走 30 厘米")!!
        assertEquals("si_move", forward.reason)
        assertEquals(0.30, (forward.skills.single() as Skill.Move).distanceM, 1e-9)

        val right = rules.match("向右转 90 度")!!
        assertEquals("si_rotate", right.reason)
        assertEquals(-PI / 2, (right.skills.single() as Skill.Rotate).angleRad, 1e-9)

        val left = rules.match("左转九十度")!!
        assertEquals(PI / 2, (left.skills.single() as Skill.Rotate).angleRad, 1e-9)
    }

    @Test fun chainedSentenceBecomesAnOrderedPlan() {
        val rules = RuleEngine()
        val plan = rules.match("向前走 20 厘米，然后左转 90 度")!!
        assertEquals("si_motion_sequence", plan.reason)
        assertEquals(2, plan.skills.size)
        assertEquals(0.20, (plan.skills[0] as Skill.Move).distanceM, 1e-9)
        assertEquals(PI / 2, (plan.skills[1] as Skill.Rotate).angleRad, 1e-9)

        val three = rules.match("前进 30 厘米，右转 90 度，再前进 20 厘米")!!
        assertEquals(3, three.skills.size)
        assertEquals(0.30, (three.skills[0] as Skill.Move).distanceM, 1e-9)
        assertEquals(-PI / 2, (three.skills[1] as Skill.Rotate).angleRad, 1e-9)
        assertEquals(0.20, (three.skills[2] as Skill.Move).distanceM, 1e-9)
    }

    @Test fun chineseNumeralsAndPunctuationSeparateTheSamePlan() {
        val plan = RuleEngine().match("前进三十厘米，然后右转九十度，再后退十厘米")!!
        assertEquals(3, plan.skills.size)
        assertEquals(0.30, (plan.skills[0] as Skill.Move).distanceM, 1e-9)
        assertEquals(-PI / 2, (plan.skills[1] as Skill.Rotate).angleRad, 1e-9)
        assertEquals(-0.10, (plan.skills[2] as Skill.Move).distanceM, 1e-9)
    }

    @Test fun aPartiallyUnderstoodSentenceIsNeverHalfExecuted() {
        val rules = RuleEngine()
        assertNull(rules.match("前进30厘米然后吃苹果"))
        assertNull(rules.match("前进30厘米然后后退"))
        assertNull(rules.match("前进30厘米然后右转"))
        assertNull(rules.match("前进30厘米然后右转90度然后左转90度然后前进10厘米然后后退10厘米然后前进10厘米"))
    }

    @Test fun stopStillOutranksEveryMotionInstruction() {
        assertEquals(Skill.Stop, RuleEngine().match("前进30厘米然后停止")!!.skills.single())
        assertEquals(Skill.Stop, RuleEngine().match("前进30厘米，然后左转90度，停止")!!.skills.single())
    }

    // ---- Runtime execution ---------------------------------------------------------------------

    @Test fun oneForwardCommandReachesTheRuntimeAndMovesTheGoalBody() = runTest {
        val (runtime, body, _) = countGoalRig()
        try {
            runtime.submit("前进 20 厘米")!!.join()
            assertEquals(0.20, body.state.value.pose.xM, 0.005)
            assertEquals(BodyState.STOPPED, body.state.value.motionState)
            assertEquals(ActionResult.SUCCESS, runtime.world.value.task.lastActionResult)
            assertTrue(runtime.world.value.body.pose.simulated, "software count-goal motion must stay labelled simulated")
            // A single command keeps the ordinary task fields, not the sequence wording.
            assertTrue(!runtime.world.value.task.detail.orEmpty().startsWith("AI_SEQUENCE"))
        } finally {
            runtime.close()
        }
    }

    @Test fun oneRightTurnUsesTheRuntimeSignConvention() = runTest {
        val (runtime, body, _) = countGoalRig()
        try {
            runtime.submit("向右转 90 度")!!.join()
            assertEquals(-PI / 2, body.state.value.pose.headingRad, Math.toRadians(1.0))
            assertEquals(ActionResult.SUCCESS, runtime.world.value.task.lastActionResult)
        } finally {
            runtime.close()
        }
    }

    @Test fun threeStepsRunInOrderAndStatusNamesTheProgress() = runTest {
        val (runtime, body, _) = countGoalRig()
        try {
            val job = runtime.submit("前进 20 厘米，右转 90 度，再前进 20 厘米")!!
            // Let the first step finish: the task must already say which step the run is on.
            advanceTimeBy(1_600)
            runCurrent()
            assertTrue(runtime.world.value.task.detail.orEmpty().startsWith("AI_SEQUENCE"),
                "in-flight sequence status missing: ${runtime.world.value.task.detail}")
            job.join()
            assertEquals(0.20, body.state.value.pose.xM, 0.005, "third step must not move x")
            assertEquals(-0.20, body.state.value.pose.yM, 0.005, "third step must move along the new heading")
            assertEquals(-PI / 2, body.state.value.pose.headingRad, Math.toRadians(1.0))
            assertEquals(ActionResult.SUCCESS, runtime.world.value.task.lastActionResult)
            assertEquals("AI_SEQUENCE completed 3/3", runtime.world.value.task.detail)
            // Full step contents, not only the action types: each motion the body really received, with the
            // distance, the one frozen speed and the angle the plan named.
            assertEquals(listOf(0.20 to 0.15, 0.20 to 0.15), executed!!.moves,
                "the two moves must arrive with the plan's own 20 cm and the frozen 0.15 m/s")
            assertEquals(listOf(-PI / 2), executed!!.rotations, "the turn must be the plan's own -90°")
            val started = motionSteps(runtime)
            assertEquals(listOf("move", "rotate", "move"), started, "steps must execute in the submitted order")
        } finally {
            runtime.close()
        }
    }

    @Test fun stopMidSequenceCancelsTheCurrentAndRemainingSteps() = runTest {
        val (runtime, body, _) = countGoalRig()
        try {
            val job = runtime.submit("前进 20 厘米，右转 90 度，再前进 20 厘米")!!
            // Long enough for the first move to be really driving, far shorter than the whole plan.
            advanceTimeBy(400)
            runCurrent()
            assertEquals(BodyState.MOVING, body.state.value.motionState, "STOP must land while the robot is moving")
            val sequenceBefore = runtime.world.value.task.resultSequence

            val stopped = runtime.stop(reason = "UserStop")
            assertTrue(stopped)
            job.join()
            runCurrent()

            val task = runtime.world.value.task
            assertEquals(ActionResult.CANCELLED, task.lastActionResult, "STOP must publish the cancelled step's result")
            assertTrue(task.resultSequence > sequenceBefore, "a cancelled step must advance the result sequence")
            assertTrue(task.detail.orEmpty().contains("remaining"), "the result must say the rest was cancelled: ${task.detail}")
            assertTrue(task.detail.orEmpty().startsWith("STOP_CANCELLED"))
            assertNull(task.currentTask)
            assertNull(task.currentSkill)
            // Only the first step ever started; the rotation and the third move were never executed.
            val started = motionSteps(runtime)
            assertEquals(listOf("move"), started, "no step after the STOP may start")
            assertTrue(body.state.value.pose.xM < 0.20, "the robot must stop before completing the first step")
            assertTrue(body.state.value.pose.yM == 0.0, "no rotation may happen after STOP")
            assertEquals(BodyState.STOPPED, body.state.value.motionState)
            assertTrue(runtime.world.value.safety.motionStopLatch, "the existing STOP latch must stay set")
        } finally {
            runtime.close()
        }
    }

    @Test fun aFailedStepStopsTheSequenceAndSaysWhatDidNotRun() = runTest {
        val (runtime, body, endpoint) = countGoalRig()
        try {
            endpoint.refuseGoal = true
            runtime.submit("前进 20 厘米，右转 90 度，再前进 20 厘米")!!.join()
            val task = runtime.world.value.task
            // The count-goal task reports the firmware refusal as FAILED; what matters for the sequence is
            // that it is FAILED — not CANCELLED/TIMEOUT — and that the remaining steps never started.
            assertEquals(ActionResult.FAILED, task.lastActionResult, "a refused goal is a failure: ${task.lastActionResult}")
            assertTrue(task.detail.orEmpty().contains("remaining not executed"), "detail=${task.detail}")
            val started = motionSteps(runtime)
            assertEquals(listOf("move"), started, "a failed first step must stop the plan")
            assertEquals(0.0, body.state.value.pose.xM)
            assertEquals(0.0, body.state.value.pose.headingRad)
        } finally {
            runtime.close()
        }
    }

    // ---- Brain → Runtime action entry ------------------------------------------------------------

    /**
     * The AI hop that PR #163 introduced: a canonical proposal from the product provider goes through
     * the Runtime's single execution authority and the count-goal body, exactly as a typed action would.
     * The sentence is deliberately outside the deterministic grammar so the Brain path is the one used.
     */
    @Test fun canonicalBrainProposalReachesTheSameMotionBody() = runTest {
        val requests = java.util.concurrent.atomic.AtomicInteger(0)
        val provider = ProductBrainProvider(contract(), transport = { payload ->
            requests.incrementAndGet()
            val request = JsonParser.parseString(payload).asJsonObject
            assertTrue(request.getAsJsonArray("messages")[1].asJsonObject.get("content").asString.contains("userInput"))
            """{"mode":"act","action":{"skill":"move_forward","args":{"distance_cm":20}}}"""
        })
        val (runtime, body, _) = countGoalRig(provider)
        try {
            runtime.submit("往前走一点点，大约二十厘米")!!.join()
            assertEquals(1, requests.get())
            assertEquals(0.20, body.state.value.pose.xM, 0.005)
            assertEquals(ActionResult.SUCCESS, runtime.world.value.task.lastActionResult)
            assertTrue(runtime.world.value.body.pose.simulated)
        } finally {
            runtime.close()
        }
    }

    // ---- harness --------------------------------------------------------------------------------

    /**
     * The motions the body really received in the current rig, so a step's *parameters* can be asserted
     * instead of only its action type. Reset per rig.
     */
    private var executed: RecordingBody? = null

    /** Pass-through body that records the motion arguments the Skills handed it. */
    private class RecordingBody(private val target: BodyService) : BodyService by target {
        val moves = mutableListOf<Pair<Double, Double>>()
        val rotations = mutableListOf<Double>()
        override suspend fun move(distanceM: Double, speedMps: Double): ActionResult {
            moves += distanceM to speedMps
            return target.move(distanceM, speedMps)
        }
        override suspend fun rotate(angleRad: Double): ActionResult {
            rotations += angleRad
            return target.rotate(angleRad)
        }
    }

    /** Motion skills that actually started, in order; the spoken step announcements are not motion. */
    private fun motionSteps(runtime: RobotRuntime): List<String?> =
        runtime.journal.events.value.filter { it.event == "SkillStarted" && it.state != "speak" }.map { it.state }

    private fun contract(): ProductBrainContract {
        fun read(name: String) = File("../app/src/main/assets/brain/$name").readText(Charsets.UTF_8)
        return ProductBrainContract(read("MIBOT_PRODUCT_SYSTEM_PROMPT.md"), read("SKILL_SET_FROZEN.json"), read("mibot_canonical_v1.gbnf"))
    }

    private fun TestScope.countGoalRig(
        provider: ProductBrainProvider? = null,
    ): Triple<RobotRuntime, CountGoalBodyService, SimulatedCountGoalEndpoint> {
        val clock = { testScheduler.currentTime }
        val identity = CountGoalIdentity(boot = 7, session = 3, epoch = 1)
        val endpoint = SimulatedCountGoalEndpoint(identity, clock = clock)
        val body = CountGoalBodyService(endpoint, identity, clock = clock)
        val recording = RecordingBody(body).also { executed = it }
        val world = WorldStateStore(
            WorldState(system = SystemInfo(SystemState.READY), body = BodyInfo(bodyConnected = true)),
        )
        val runtime = RobotRuntime(
            backgroundScope, world, recording,
            router = if (provider == null) BrainRouter(TextPlanBrain(), timeoutMs = 1_000) else BrainRouter(provider, timeoutMs = 1_000),
            voice = SilentSpeechOutput(), monotonicMs = clock,
        )
        runtime.start()
        runCurrent()
        return Triple(runtime, body, endpoint)
    }
}
