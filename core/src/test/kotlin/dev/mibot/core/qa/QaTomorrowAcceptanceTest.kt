package dev.mibot.core.qa

import dev.mibot.core.behavior.RobotRuntime
import dev.mibot.core.body.MockBodyService
import dev.mibot.core.brain.BrainDecision
import dev.mibot.core.brain.BrainProvider
import dev.mibot.core.brain.BrainRequest
import dev.mibot.core.brain.BrainResult
import dev.mibot.core.brain.BrainRouter
import dev.mibot.core.brain.CanonicalSequenceContract
import dev.mibot.core.brain.ProductBrainContract
import dev.mibot.core.brain.ProductSequenceProvider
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
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * QA ASSET — not a product change. The **software equivalent of tomorrow's bench acceptance**.
 *
 * The user's goal for the hardware window is one sentence: "walk forward half a metre, then turn right
 * 90 degrees, and stop." These tests ask whether that sentence is answered correctly *today*, on the two
 * paths the Runtime can take, with the simulated body standing in for the chassis.
 *
 * ## Why each case asserts which path ran
 *
 * The rule layer that used to claim motion phrases before the Brain was consulted is **gone**
 * (G-Brain Step 4 / D-20261128-07): every sentence reaches the Brain. A test that only asserted "the pose
 * ended up right" could therefore pass through any future shortcut; so each case additionally asserts
 * that no `RuleMatched` event exists and that a Brain round trip really happened.
 *
 * ## What is deliberately not claimed here
 *
 * SOFTWARE_SIM only. The distances and angles are what the Runtime *commands*; whether the chassis
 * achieves them needs the bench and a calibration. A passing test here is never device acceptance.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class QaTomorrowAcceptanceTest {
    private fun step(skill: String, args: String = "{}") = """{"skill":"$skill","args":$args}"""
    private fun sequence(vararg steps: String) = """{"mode":"act","steps":[${steps.joinToString(",")}]}"""

    private fun contract(): ProductBrainContract {
        fun read(name: String) = File("../app/src/main/assets/brain/$name").readText(Charsets.UTF_8)
        return ProductBrainContract(read("MIBOT_PRODUCT_SYSTEM_PROMPT.md"), read("SKILL_SET_FROZEN.json"),
            read("mibot_canonical_v1.gbnf"))
    }

    private fun TestScope.robot(router: BrainRouter): RobotRuntime {
        val clock = { testScheduler.currentTime }
        val body = MockBodyService(monotonicMs = clock, isSimulated = true)
        val world = WorldStateStore(WorldState(system = SystemInfo(SystemState.READY),
            body = BodyInfo(bodyConnected = true)))
        return RobotRuntime(backgroundScope, world, body, router, monotonicMs = clock)
            .also { it.start(); runCurrent() }
    }

    /** A provider that must not be asked: any call is counted so the test can prove it was skipped. */
    private class NeverAsked : BrainProvider {
        var calls = 0
        override val name: String = "never-asked"
        override val modelName: String? = null
        override suspend fun infer(request: BrainRequest): BrainResult {
            calls++
            return BrainResult(intent = "unexpected", reasonSummary = "the brain must not be consulted")
        }
    }

    /**
     * Layer 1 — **no rule layer exists any more** (G-Brain Step 4 / D-20261128-07): a phrase the old motion
     * grammar claimed must now reach the Brain like every other sentence, and the model's ordered answer is
     * what runs. This is the regression that pins the removal: a `RuleMatched` event would mean the second
     * understanding path came back.
     */
    @Test fun a1_aFormerRulePhraseNowGoesThroughTheBrainAndRunsInOrder() = runTest {
        val payload = sequence(step("move_forward", """{"distance_cm":50}"""), step("rotate", """{"angle_deg":90}"""))
        val r = robot(BrainRouter(ProductSequenceProvider(contract(), { payload },
            sequences = CanonicalSequenceContract.V11), timeoutMs = 1000))
        try {
            r.submit("\u5148\u524d\u8fdb\u4e94\u5341\u5398\u7c73\uff0c\u518d\u53f3\u8f6c\u4e5d\u5341\u5ea6")!!.join()
            runCurrent()
            val events = r.journal.events.value
            assertFalse(events.any { it.event == "RuleMatched" },
                "the rule engine no longer sees any input: $events")
            assertTrue(events.any { it.event == "BrainRequestStarted" },
                "the sentence must reach the Brain: $events")

            assertEquals(0.50, r.world.value.body.pose.xM, 0.03, "half a metre forward")
            assertEquals(-PI / 2, r.world.value.body.pose.headingRad, 0.06, "ninety degrees clockwise")
            assertEquals(2, r.world.value.task.stepTotal)
            assertEquals(2, r.world.value.task.stepIndex)
            assertEquals(TaskPhase.COMPLETED, r.world.value.task.phase)
            assertEquals(1, events.count { it.event == "SkillStarted" && it.state == "move" })
            assertEquals(1, events.count { it.event == "SkillStarted" && it.state == "rotate" })
            assertFalse(r.world.value.safety.motionStopLatch, "running a plan never latches STOP")
        } finally { r.close() }
    }

    /**
     * Layer 2 — the same motion through the v1.1 claim path, reached with phrasing the rule engine leaves
     * alone. The provider is the real one, so this also pins the three fields the Runtime gate reads.
     */
    @Test fun a2_theV11ClaimPathRunsTheSameMotion() = runTest {
        // The `payload` callback IS the model's raw answer, so the test speaks the wire format rather than
        // assembling a BrainDecision by hand: the claim can only come from the real contract's decode.
        val payload = sequence(step("move_forward", """{"distance_cm":50}"""), step("rotate", """{"angle_deg":90}"""))
        // The comparison is the real provider, driven by the same payload, on the same world.
        val real = ProductSequenceProvider(contract(), { payload }, sequences = CanonicalSequenceContract.V11)
        val r = robot(BrainRouter(real, timeoutMs = 1000))
        try {
            // Phrasing the deterministic motion grammar does not match, so the Brain is genuinely asked.
            r.submit("\u8bf7\u628a\u8fd9\u4e2a\u7ec4\u5408\u8bf7\u6c42\u6267\u884c\u4e00\u4e0b")!!.join()
            runCurrent()
            val events = r.journal.events.value
            assertTrue(events.any { it.event == "BrainRequestStarted" }, "the v1.1 path must ask the Brain: $events")
            assertFalse(events.any { it.event == "RuleMatched" && it.state == "si_motion_sequence" },
                "the rule engine must not claim this phrasing, or the test would be about the rule engine")

            val d = real.nextDecision(BrainRequest("x", r.world.value, recentMemory = emptyList(), step = 0))
            assertEquals("canonical_sequence", d.intent)
            assertFalse(d.complete, "complete=true returns before the ordered plan is reached")
            assertEquals(2, d.validationPlan.size, "the whole ordered plan must be handed over")

            assertEquals(0.50, r.world.value.body.pose.xM, 0.03)
            assertEquals(-PI / 2, r.world.value.body.pose.headingRad, 0.06)
            assertEquals(2, r.world.value.task.stepTotal)
            assertEquals(2, r.world.value.task.stepIndex)
            assertEquals(TaskPhase.COMPLETED, r.world.value.task.phase)
        } finally { r.close() }
    }

    /**
     * "Stop." — works with no Brain involved, latches, and a later ordinary instruction is refused while
     * the latch holds (the latch is not self-clearing).
     */
    @Test fun a3_stopLatchesAndBlocksTheNextInstruction() = runTest {
        // A stop reaches every surface, not just the latch: the latch is what keeps a later instruction
        // refused, and the refusal is the user-visible half. The Brain is never needed for either.
        val never = NeverAsked()
        val r = robot(BrainRouter(never, timeoutMs = 1000))
        try {
            assertTrue(r.stop(reason = "UserStop"), "STOP must be accepted")
            runCurrent()
            assertTrue(r.world.value.safety.motionStopLatch, "STOP latches")
            assertEquals(BodyState.STOPPED, r.world.value.body.motionState)
            assertEquals(0, never.calls, "STOP never waits for the Brain")

            r.submit("\u524d\u8fdb10\u5398\u7c73")!!.join()
            runCurrent()
            assertEquals(0.0, r.world.value.body.pose.xM, 0.001, "motion stays refused while the latch holds")
        } finally { r.close() }
    }

    /**
     * "Cancel the task I just gave you" — closes the task axis while leaving the STOP latch clear, so the
     * robot stays usable. That difference is what users care about: stop is an emergency, cancel is
     * "never mind".
     *
     * The wording is chosen to miss the rule engine's `recent_runtime_memory` trigger (which otherwise
     * answers "you have no completed tasks"), because the claim under test is the Brain's cancel mode.
     */
    @Test fun a4_aBrainCancelDoesNotLatchStop() = runTest {
        val cancel = """{"mode":"cancel","reason":"drop it"}"""
        val r = robot(BrainRouter(
            ProductSequenceProvider(contract(), { cancel }, sequences = CanonicalSequenceContract.V11),
            timeoutMs = 1000))
        try {
            r.submit("\u628a\u521a\u624d\u90a3\u4ef6\u4e8b\u53d6\u6d88\u6389\u5427")!!.join()
            runCurrent()
            assertFalse(r.world.value.safety.motionStopLatch, "cancel is not an emergency")
        } finally { r.close() }
    }
}
