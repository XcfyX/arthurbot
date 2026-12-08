package dev.mibot.core.brain

import dev.mibot.core.skills.Skill
import dev.mibot.core.state.*
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import java.io.File
import kotlin.math.PI
import kotlin.test.*

/**
 * The **provider contract** of canonical v1.1: what the real [ProductSequenceProvider] hands to the Runtime
 * for a fixed model answer.
 *
 * Scope note, so this file does not duplicate its neighbours: the *execution* half — what
 * [dev.mibot.core.behavior.RobotRuntime] does with a claimed plan (ordering, pose, STOP, whole-plan refusal,
 * the step axis) — belongs to `BrainToRuntimeSequenceTest` (#186) and `WiringRehearsalTest` (#191) and is
 * deliberately **not** re-tested here. This file pins only what those cannot see: the three fields the
 * Runtime's `orderedPlan()` gate and the `if (decision.complete)` return read, the default-off switch, the
 * cancel intent the Runtime reads, and that a refused payload produces no claim at all.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class CanonicalSequenceExecutionTest {
    private val initial = WorldState().copy(navigation = NavigationInfo(lastKnownTargets = listOf(
        NavTarget("living", "客厅", location = NavLocation("客厅", .3, .0)))))

    /** A provider built the way a composition root must build it: v1.1 explicitly on. */
    private fun v11(json: String): ProductSequenceProvider =
        ProductSequenceProvider(contract(), sequences = CanonicalSequenceContract.V11,
            name = "product-sequence-fake", transport = { _: String -> json })

    private fun steps(vararg body: String) = """{"mode":"act","steps":[${body.joinToString(",")}]}"""
    private fun step(skill: String, args: String = "{}") = """{"skill":"$skill","args":$args}"""

    /**
     * The three fields the Runtime reads — and `complete` is the non-obvious one.
     *
     * `RobotRuntime` returns on `if (decision.complete)` **before** it reaches `orderedPlan(...)`, so a claim
     * carrying `complete = true` is answered and never executed. That is measured behaviour, pinned on the
     * Runtime side by `WiringRehearsalTest`; here it is pinned from the point of view of the producer.
     */
    @Test fun aMultiStepAnswerCarriesTheExactFieldsTheRuntimeGateReads() = runTest {
        val provider = v11(steps(step("move_forward", """{"distance_cm":30}"""), step("rotate", """{"angle_deg":90}""")))
        val decision = provider.nextDecision(BrainRequest("请处理这个组合请求", initial, emptyList()))
        assertEquals("canonical_sequence", decision.intent)
        assertFalse(decision.complete, "complete=true would be answered before orderedPlan() ever runs")
        assertEquals(listOf(Skill.Move(.3, .15), Skill.Rotate(-PI / 2)), decision.validationPlan)
        assertEquals(2, decision.validationPlan.size)
        // The first step stays a legal single action for a consumer that predates the claim.
        assertEquals(Skill.Move(.3, .15), decision.nextAction)
        assertEquals("sequence:2", decision.reasonSummary)
        assertNull(decision.feedback)
    }

    /** A one-step answer keeps v1's shape: no claim, so nothing about v1 turns becomes a sequence. */
    @Test fun aOneStepAnswerMakesNoSequenceClaim() = runTest {
        val decision = v11(steps(step("move_forward", """{"distance_cm":20}""")))
            .nextDecision(BrainRequest("请处理这个请求", initial, emptyList()))
        assertEquals("canonical_act", decision.intent)
        assertEquals("next_step", decision.reasonSummary)
        assertEquals(listOf(Skill.Move(.2, .15)), decision.validationPlan)
    }

    /** The default construction is v1-only: a `steps` payload is refused and therefore claims nothing. */
    @Test fun theDefaultConstructionNeverClaimsASequence() = runTest {
        val provider = ProductSequenceProvider(contract(), transport = { _: String ->
            steps(step("move_forward", """{"distance_cm":30}"""), step("rotate", """{"angle_deg":90}"""))
        })
        val decision = provider.nextDecision(BrainRequest("请处理这个组合请求", initial, emptyList()))
        assertNull(decision.nextAction)
        assertEquals(BrainFeedbackMode.REJECTED, decision.feedback!!.mode)
        assertTrue(decision.feedback!!.text.contains("V11_DISABLED"), decision.feedback!!.text)
        assertNotEquals("canonical_sequence", decision.intent)
        assertTrue(decision.validationPlan.isEmpty())
    }

    /**
     * A refused payload produces no claim at all, so the Runtime never sees a partial plan.
     *
     * The kinds differ on purpose: an unimplemented capability is `UNSUPPORTED`, an envelope escape is
     * `REJECTED`, and neither one carries skills.
     */
    @Test fun aRefusedPayloadProducesNoClaim() = runTest {
        for ((json, mode) in listOf(
            steps(step("move_forward", """{"distance_cm":30}"""), step("detect_person")) to BrainFeedbackMode.UNSUPPORTED,
            steps(step("move_forward", """{"distance_cm":30}"""), step("move_forward", """{"distance_cm":150}""")) to BrainFeedbackMode.REJECTED)) {
            val decision = v11(json).nextDecision(BrainRequest("请处理这个组合请求", initial, emptyList()))
            assertNull(decision.nextAction, json)
            assertNotEquals("canonical_sequence", decision.intent, json)
            assertTrue(decision.validationPlan.isEmpty(), json)
            assertEquals(mode, decision.feedback!!.mode, json)
        }
    }

    /** `cancel` declares the exact intent the Runtime reads to close the task axis, and carries no Skill. */
    @Test fun aCancelDeclaresTheCanonicalCancelIntentAndCarriesNoSkill() = runTest {
        val decision = v11("""{"mode":"cancel","reason":"用户放弃任务"}""")
            .nextDecision(BrainRequest("请处理这个请求", initial, emptyList()))
        // Pinned against the literal the Runtime compares, not only against our own constant.
        assertEquals("canonical_cancel", decision.intent)
        assertEquals("canonical_cancel", ProductSequenceProvider.CANONICAL_CANCEL)
        assertNull(decision.nextAction)
        assertTrue(decision.validationPlan.isEmpty())
        assertEquals(BrainFeedbackMode.NOOP, decision.feedback!!.mode)
        // The latch sentence is safety semantics and is never replaced by the model's own wording.
        assertTrue(decision.feedback!!.text.contains("STOP 锁定未解除"), decision.feedback!!.text)
    }

    private fun contract(): ProductBrainContract {
        fun read(name: String) = File("../app/src/main/assets/brain/$name").readText(Charsets.UTF_8)
        return ProductBrainContract(read("MIBOT_PRODUCT_SYSTEM_PROMPT.md"), read("SKILL_SET_FROZEN.json"), read("mibot_canonical_v1.gbnf"))
    }
}
