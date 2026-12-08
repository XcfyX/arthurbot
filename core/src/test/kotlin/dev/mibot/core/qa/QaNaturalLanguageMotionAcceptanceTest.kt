package dev.mibot.core.qa

import dev.mibot.core.behavior.RobotRuntime
import dev.mibot.core.body.MockBodyService
import dev.mibot.core.brain.BrainRequest
import dev.mibot.core.brain.BrainRouter
import dev.mibot.core.brain.CanonicalSequenceContract
import dev.mibot.core.brain.ProductBrainContract
import dev.mibot.core.brain.ProductSequenceProvider
import dev.mibot.core.state.ActionResult
import dev.mibot.core.state.BodyInfo
import dev.mibot.core.state.BodyState
import dev.mibot.core.state.SystemInfo
import dev.mibot.core.state.SystemState
import dev.mibot.core.state.TaskPhase
import dev.mibot.core.state.WorldState
import dev.mibot.core.state.WorldStateStore
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import java.io.File
import kotlin.math.PI
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * QA ASSET — not a product change. The **software equivalent of the on-site acceptance**:
 *
 * > "向前走半米，然后向右转 90 度，停下来。"
 *
 * That sentence has to survive three different ways of reaching the Runtime, and the user standing next
 * to the robot does not care which one ran:
 *
 * 1. **The rule path** — [dev.mibot.core.rules.RuleEngine] recognises the frozen motion vocabulary and
 *    answers without the Brain. Fast, deterministic, and the Brain is **never** called.
 * 2. **The Brain path (canonical v1.1)** — wording the rule tokeniser refuses falls through to the
 *    model, whose answer becomes an ordered `canonical_sequence` claim.
 * 3. **Stopping and canceling** — `停下来` is a STOP (latch), `取消刚才的任务` is a cancel (no latch).
 *
 * Which path ran is not a detail: a regression where the rule engine silently swallows every motion
 * request would make the whole Brain path unreachable for a user, and every "it moved" assertion below
 * would still pass. So each test asserts **which path was taken** through the journal, not only that the
 * robot ended up in the right place.
 *
 * Everything is SOFTWARE_SIM: [MockBodyService] is the simulated body. Nothing here opens a device and
 * none of it is hardware evidence — the mock pose is explicitly the mock's.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class QaNaturalLanguageMotionAcceptanceTest {
    private fun step(skill: String, args: String = "{}") = """{"skill":"$skill","args":$args}"""
    private fun sequence(vararg steps: String) = """{"mode":"act","steps":[${steps.joinToString(",")}]}"""

    private fun contract(): ProductBrainContract {
        fun read(name: String) = File("../app/src/main/assets/brain/$name").readText(Charsets.UTF_8)
        return ProductBrainContract(read("MIBOT_PRODUCT_SYSTEM_PROMPT.md"), read("SKILL_SET_FROZEN.json"),
            read("mibot_canonical_v1.gbnf"))
    }

    /**
     * A Runtime over the simulated body whose Brain answers [raw] for every round.
     *
     * v1.1 is passed explicitly: the provider defaults to the v1-only reader, and enabling the new
     * protocol is the composition root's decision, never a default.
     */
    private fun TestScope.robot(raw: String): RobotRuntime {
        val clock = { testScheduler.currentTime }
        val body = MockBodyService(monotonicMs = clock, isSimulated = true)
        val world = WorldStateStore(WorldState(system = SystemInfo(SystemState.READY),
            body = BodyInfo(bodyConnected = true)))
        val provider = ProductSequenceProvider(contract(), { raw }, sequences = CanonicalSequenceContract.V11)
        return RobotRuntime(backgroundScope, world, body, BrainRouter(provider, timeoutMs = 1_000), monotonicMs = clock)
            .also { it.start(); runCurrent() }
    }

    private suspend fun TestScope.ask(runtime: RobotRuntime, text: String) {
        runtime.submit(text)!!.join()
        runCurrent()
    }

    private fun RobotRuntime.events() = journal.events.value
    /** 规则通道已经不在管线里（D-20261128-07）：这个事件必须永远为 0。 */
    private fun RobotRuntime.ruleEvents() = events().filter { it.event == "RuleMatched" }
    private fun RobotRuntime.sawBrainRequest() = events().any { it.event == "BrainRequestStarted" }
    private fun RobotRuntime.skillStarts(id: String) =
        events().count { it.event == "SkillStarted" && it.state == id }

    /**
     * 1. 一句纯动作语言（"先前进二十厘米，再右转九十度"）现在只走**一条**管线：交给 Brain，
     * 由它给出整份有序计划，Runtime 按序执行。旧的"规则先答、模型不问"旁路已经删除——
     * 这正是本单"单一 canonical 管线"的验收点：没有任何规则事件，且模型确实被问了。
     */
    @Test fun aMotionSentenceReachesTheBrainAndRunsItsOrderedAnswer() = runTest {
        val r = robot(sequence(step("move_forward", """{"distance_cm":20}"""), step("rotate", """{"angle_deg":90}""")))
        ask(r, "先前进二十厘米，再右转九十度")
        assertTrue(r.sawBrainRequest(), "every sentence goes to the Brain: there is no rule short-circuit left")
        assertEquals(0, r.ruleEvents().size, "no rule-match event may exist any more")
        assertEquals(.20, r.world.value.body.pose.xM, .02, "the move really happened")
        assertEquals(-PI / 2, r.world.value.body.pose.headingRad, .06, "then the right turn")
        assertEquals(TaskPhase.COMPLETED, r.world.value.task.phase)
        assertEquals(1, r.skillStarts("move"))
        assertEquals(1, r.skillStarts("rotate"))
        r.close()
    }

    /**
     * 2. The Brain path: an ordered answer must execute every step.
     *
     * The payload here is fixed rather than produced by a language model — this file tests the chain,
     * not the model's comprehension. What is asserted is the part that used to be broken: the claim
     * (`intent`, `complete = false`, full `validationPlan`) and the execution it selects.
     */
    @Test fun theBrainPathExecutesAnOrderedClaim() = runTest {
        val raw = sequence(step("move_forward", """{"distance_cm":50}"""), step("rotate", """{"angle_deg":90}"""))
        val r = robot(raw)
        // The provider's own contract, checked before the Runtime is involved: this is the gate that
        // makes the ordered plan executable at all (`complete = true` would return before orderedPlan).
        val decision = ProductSequenceProvider(contract(), { raw }, sequences = CanonicalSequenceContract.V11)
            .nextDecision(BrainRequest("今天天气适合出门走走到那边", r.world.value, emptyList()))
        assertEquals("canonical_sequence", decision.intent)
        assertEquals(false, decision.complete, "complete=true would be read as 'done talking' and no step would run")
        assertEquals(2, decision.validationPlan.size, "the claim carries every step, not just the first")

        ask(r, "今天天气适合出门走走到那边")
        assertEquals(0, r.ruleEvents().size, "the rule channel is gone; only the Brain answers")
        assertTrue(r.sawBrainRequest(), "the request must reach the Brain")
        assertEquals(.50, r.world.value.body.pose.xM, .03, "step 1 moved half a metre")
        assertEquals(-PI / 2, r.world.value.body.pose.headingRad, .06, "step 2 turned right 90 degrees")
        assertEquals(2, r.world.value.task.stepTotal)
        assertEquals(2, r.world.value.task.stepIndex)
        assertEquals(TaskPhase.COMPLETED, r.world.value.task.phase)
        r.close()
    }

    /**
     * 3. "停下来" reaches the Brain like any other sentence (there is no stop-word hardline) and the model's
     * `stop` answer latches STOP, stops the body, and keeps later motion refused until an explicit resume.
     */
    @Test fun stopTextLatchesAndBlocksLaterMotion() = runTest {
        val r = robot("""{"mode":"act","action":{"skill":"stop","args":{}}}""")
        // 没有停词硬线：这句话照样起一轮 Brain。模型答 stop，Runtime 走既有的 STOP 路径。
        assertNotNull(r.submit("停下来"), "a stop sentence is a normal Brain turn, not a rule shortcut")
        runCurrent()
        assertTrue(r.world.value.safety.motionStopLatch, "stop must latch")
        assertEquals(BodyState.STOPPED, r.world.value.body.motionState)
        // A later instruction is refused: motion needs an explicit resume, never an accidental one.
        r.submit("前进10厘米")?.join()
        runCurrent()
        assertEquals(0.0, r.world.value.body.pose.xM, "no motion may happen while the latch is set")
        assertEquals(0, r.skillStarts("move"))
        r.close()
    }

    /**
     * 4. "取消刚才的任务" is a **cancel**, not a STOP: the task axis closes as CANCELLED and the latch is
     * untouched, so the next request still runs.
     *
     * This is the acceptance for the cancel bug: `finishTask` used to overwrite the CANCELLED the cancel
     * had just written, turning it into FAILED. The assertions below are the ones the interface reads.
     */
    @Test fun cancelTextClosesTheTaskWithoutLatchingStop() = runTest {
        // Every sentence now reaches the Brain (no rule short-circuit), so this payload is the only answer.
        val r = robot("""{"mode":"cancel","reason":"用户取消"}""")
        ask(r, "算了不用做了")
        val task = r.world.value.task
        assertEquals(TaskPhase.CANCELLED, task.phase, "a cancel closes the task on its own axis")
        assertTrue(task.detail.orEmpty().startsWith("CANCELLED"), "the axis says why, detail=${task.detail}")
        assertFalse(r.world.value.safety.motionStopLatch, "a cancel is not an emergency")
        assertEquals(0.0, r.world.value.body.pose.xM)
        assertTrue(r.events().any { it.event == "TaskCancelled" }, "the cancellation is observable")
        r.close()

        // And nothing is locked afterwards: a fresh request still runs.
        val after = robot(sequence(step("move_forward", """{"distance_cm":10}""")))
        ask(after, "先前进十厘米")
        assertEquals(.10, after.world.value.body.pose.xM, .02, "a request after a cancel must still run")
        after.close()
    }

    /** 5. STOP in the middle of an ordered plan: the remaining steps never reach the body. */
    @Test fun stopMidSequenceLeavesTheRemainingStepsUnrun() = runTest {
        val r = robot(sequence(step("move_forward", """{"distance_cm":50}"""),
            step("rotate", """{"angle_deg":90}"""), step("move_forward", """{"distance_cm":50}""")))
        val turn = r.submit("今天随便走两步再转个身")!!
        runCurrent()
        assertTrue(r.stop(reason = "UserStop"))
        runCurrent()
        val rotatesAtStop = r.skillStarts("rotate")
        turn.join()
        runCurrent()
        assertEquals(rotatesAtStop, r.skillStarts("rotate"), "no step may start after STOP")
        assertEquals(1, r.skillStarts("move"), "the third step must never reach the body")
        assertTrue(r.world.value.safety.motionStopLatch, "STOP keeps its latch")
        assertEquals(BodyState.STOPPED, r.world.value.body.motionState)
        assertTrue(r.world.value.task.lastActionResult != ActionResult.SUCCESS,
            "an interrupted plan is not a success, got ${r.world.value.task.lastActionResult}")
        r.close()
    }
}
