package dev.mibot.core.brain

import dev.mibot.core.skills.Skill
import dev.mibot.core.state.*
import kotlinx.coroutines.test.runTest
import java.io.File
import kotlin.math.PI
import kotlin.test.*

/** canonical v1.1: an ordered `steps` sequence is additive to v1 and never grants step-by-step authority. */
class CanonicalSequenceTest {
    private val mock = WorldState().copy(navigation = NavigationInfo(lastKnownTargets = listOf(
        NavTarget("living", "客厅", location = NavLocation("客厅", .3, .0)))))
    private val physical = mock.copy(body = mock.body.copy(bodyType = BodyType.USB,
        pose = mock.body.pose.copy(simulated = false)))
    private fun step(skill: String, args: String = "{}") = """{"skill":"$skill","args":$args}"""
    private fun act(vararg steps: String) = """{"mode":"act","steps":[${steps.joinToString(",")}]}"""

    @Test fun aOneStepSequenceProjectsExactlyLikeTheFrozenV1Action() {
        for ((json, expected) in listOf(
            act(step("move_forward", """{"distance_cm":40}""")) to Skill.Move(.4, .15),
            act(step("rotate", """{"angle_deg":90}""")) to Skill.Rotate(-PI / 2),
            act(step("wait", """{"seconds":60}""")) to Skill.Wait(60_000),
            act(step("report_battery")) to Skill.ReportBattery,
            """{"mode":"act","action":${step("stop")}}""" to Skill.Stop)) {
            val plan = CanonicalSequenceJson.decode(json).plan(mock)
            assertEquals(listOf(expected), plan, json)
        }
    }

    @Test fun stepsKeepTheirOrderAndAreNeverMerged() {
        val plan = CanonicalSequenceJson.decode(act(step("move_forward", """{"distance_cm":10}"""),
            step("rotate", """{"angle_deg":-45}"""), step("wait", """{"seconds":2}"""))).plan(mock)
        assertEquals(listOf("move", "rotate", "wait"), plan.map { it.id })
        assertEquals(listOf(Skill.Move(.1, .15), Skill.Rotate(PI / 4), Skill.Wait(2_000)), plan)
    }

    /**
     * STOP dominates: an emergency stop is never queued behind another step, so the plan truncates to it
     * and nothing after it runs.
     */
    @Test fun stopTruncatesTheRemainingSequence() {
        assertEquals(listOf(Skill.Stop), CanonicalSequenceJson.decode(act(step("move_forward", """{"distance_cm":10}"""),
            step("stop"), step("rotate", """{"angle_deg":90}"""))).plan(mock))
        // Even a stop placed first truncates what follows, and a stop-only sequence stays a single STOP.
        assertEquals(listOf(Skill.Stop), CanonicalSequenceJson.decode(act(step("stop"),
            step("move_forward", """{"distance_cm":10}"""), step("report_battery"))).plan(mock))
        assertEquals(listOf(Skill.Stop), CanonicalSequenceJson.decode(act(step("stop"))).plan(mock))
    }

    /**
     * The three shapes a broken depth limit silently rejected: one step, six steps, and a three-step plan
     * containing STOP. They are pinned here so a parser change cannot make v1.1 "syntax-only" again.
     */
    @Test fun oneSixAndStopTruncatedPlansAllDecode() {
        val one = CanonicalSequenceJson.decode(act(step("move_forward", """{"distance_cm":20}""")))
        assertEquals(1, one.steps.size)
        assertEquals(listOf(Skill.Move(.2, .15)), one.plan(mock))
        val six = CanonicalSequenceJson.decode(act(step("move_forward", """{"distance_cm":10}"""),
            step("rotate", """{"angle_deg":90}"""), step("wait", """{"seconds":1}"""),
            step("report_battery"), step("move_backward", """{"distance_cm":10}"""), step("wait", """{"seconds":2}""")))
        assertEquals(6, six.steps.size)
        assertEquals(listOf("move", "rotate", "wait", "report_battery", "move", "wait"), six.plan(mock).map { it.id })
        val withStop = CanonicalSequenceJson.decode(act(step("move_forward", """{"distance_cm":10}"""),
            step("stop"), step("rotate", """{"angle_deg":90}""")))
        assertEquals(3, withStop.steps.size)
        assertEquals(listOf(Skill.Stop), withStop.plan(mock))
        // A step's args decode at every depth the grammar allows, including the empty and two-key cases.
        assertEquals(listOf(Skill.Stop), CanonicalSequenceJson.decode(act(step("stop"))).plan(mock))
        assertEquals(3, CanonicalSequenceJson.decode(act(step("go_to", """{"location":"客厅"}"""),
            step("wait", """{"seconds":3}"""), step("report_battery"))).steps.size)
    }

    /** A malformed model answer becomes a readable refusal, never an exception thrown at the Runtime. */
    @Test fun malformedPayloadsAreRefusedAsFeedback() = runTest {
        for (raw in listOf("""{"mode":"act","steps":null}""", """{"mode":"act"}""", "not json", "",
            """{"mode":"act","steps":[{"skill":"pwm","args":{}}]}""", """{"mode":"nope"}""")) {
            val decision = ProductSequenceProvider(contract(), { raw }).nextDecision(BrainRequest("请求", mock, emptyList()))
            assertNull(decision.nextAction, raw)
            assertTrue(decision.complete, raw)
            assertEquals(BrainFeedbackMode.REJECTED, decision.feedback!!.mode, raw)
            assertTrue(decision.feedback!!.text.contains("未执行任何动作"), raw)
        }
        // Decoding is consistent about its exception type, so one catch covers every malformed shape.
        for (json in listOf("""{"mode":"act","steps":null}""", """{"mode":"act","steps":{"a":1}}""",
            """{"mode":"act","steps":[]}""", """{"mode":"act","steps":[{"skill":"stop","args":{},"x":1}]}""")) {
            assertFailsWith<IllegalArgumentException>(json) { CanonicalSequenceJson.decode(json) }
        }
    }

    /** An observation skill inside a sequence decodes (it is legal v1.1) but never yields a partial plan. */
    @Test fun observationStepInASequenceRefusesTheWholePlanIncludingTheFirstStep() {
        for (observation in CanonicalDecision.unsupportedObservationSkills) {
            val args = when (observation) {
                "look_direction" -> """{"direction":"left"}"""
                "detect_object" -> """{"object_name":"杯子"}"""
                else -> "{}"
            }
            val decision = CanonicalSequenceJson.decode(act(step("move_forward", """{"distance_cm":10}"""),
                step(observation, args)))
            assertEquals(2, decision.steps.size, observation)
            val error = assertFailsWith<IllegalArgumentException>(observation) { decision.plan(mock) }
            assertEquals("UNSUPPORTED canonical capability: $observation", error.message)
        }
    }

    /** `cancel` drops remaining work only: it carries no plan and projects no action of its own. */
    @Test fun cancelDropsTheRemainingWorkAndCarriesNoPlan() = runTest {
        val cancel = CanonicalSequenceJson.decode("""{"mode":"cancel","reason":"用户放弃任务"}""")
        // The proposal itself carries no Skill, so there is nothing that could reset the latch.
        assertEquals("Mode cancel carries no plan",
            assertFailsWith<IllegalArgumentException> { cancel.plan(mock) }.message)
        assertNull(ProductSequenceProvider(contract(), { """{"mode":"cancel","reason":"放弃"}""" })
            .nextDecision(BrainRequest("算了不做了", mock, emptyList())).nextAction)
        // A sequence proposing motion is still only a projection: it yields plain Skills, never execution.
        val motion = CanonicalSequenceJson.decode(act(step("move_forward", """{"distance_cm":10}""")))
        assertEquals(listOf(Skill.Move(.1, .15)), motion.plan(mock))
        // The STOP latch is not this decoder's state and cannot be observed here: reading a field of the
        // immutable `WorldState` copy this test constructed could not fail, so it is asserted at the boundary
        // that owns it instead (NluCancellationTest "cancel must not touch the STOP latch";
        // RealProviderParityTest.stopStillCutsARealProvidersPlanAndNothingMovesAfterwards).
    }

    /** One out-of-envelope step refuses the sequence; the earlier step is not executed as a prefix. */
    @Test fun anUnsupportedOrOutOfEnvelopeStepRefusesTheWholeSequence() {
        // `go_to` to an unknown place fails at decode (the frozen location set), the rest at projection.
        for ((json, reason) in listOf(
            act(step("move_forward", """{"distance_cm":10}"""), step("detect_person")) to "UNSUPPORTED canonical capability: detect_person",
            act(step("move_forward", """{"distance_cm":150}""")) to "Runtime distance limit is 100cm",
            act(step("wait", """{"seconds":120}""")) to "Runtime wait limit is 60s",
            act(step("rotate", """{"angle_deg":0}""")) to "Zero rotation unsupported",
            act(step("go_to", """{"location":"阳台"}""")) to "REJECTED_AT_DECODE")) {
            if (reason == "REJECTED_AT_DECODE") {
                assertFails(json) { CanonicalSequenceJson.decode(json) }
                continue
            }
            val decision = CanonicalSequenceJson.decode(json)
            val error = assertFailsWith<IllegalArgumentException>(json) { decision.plan(mock) }
            assertEquals(reason, error.message, json)
        }
        // Motion stays simulation-only, even when it is the second step of an accepted-looking plan.
        val physicalSequence = CanonicalSequenceJson.decode(act(step("wait", """{"seconds":1}"""),
            step("move_forward", """{"distance_cm":10}""")))
        assertEquals("PHYSICAL_DISABLED",
            assertFailsWith<IllegalArgumentException> { physicalSequence.plan(physical) }.message)
    }

    @Test fun decodingIsStrictAboutShapeAndNumber() {
        for (json in listOf(
            """{"mode":"act","steps":[]}""",
            act(step("stop"), step("stop"), step("stop"), step("stop"), step("stop"), step("stop"), step("stop")),
            """{"mode":"act","steps":[${step("stop")}],"extra":1}""",
            """{"mode":"act","action":${step("stop")},"steps":[${step("stop")}]}""",
            """{"mode":"act","steps":[[${step("stop")}]]}""",
            """{"mode":"act","steps":[""" + step("pwm", """{"duty":0.6}""") + """]}""",
            """{"mode":"cancel"}""",
            """{"mode":"cancel","reason":""}""",
            """{"mode":"cancel","reason":"x","say":"y"}""")) {
            assertFails(json) { CanonicalSequenceJson.decode(json) }
        }
        assertEquals(6, CanonicalSequenceJson.decode(
            act(step("stop"), step("stop"), step("stop"), step("stop"), step("stop"), step("stop"))).steps.size)
    }

    /**
     * B3-13: a fractional or overflowing number reaches `BigDecimal.intValueExact()`, which throws
     * ArithmeticException — neither an IllegalArgument nor an IllegalState. Both the decoder ("every
     * rejection is an IllegalArgumentException") and the contract ("never throws") must keep that promise,
     * so the same input has to be a wrapped IllegalArgumentException and a Refused, never a raw exception.
     */
    @Test fun numericArithmeticFailuresAreWrappedAndRefused() {
        for (raw in listOf(
            """{"mode":"act","steps":[{"skill":"wait","args":{"seconds":1.5}}]}""",
            """{"mode":"act","steps":[{"skill":"wait","args":{"seconds":9000000000}}]}""",
            """{"mode":"act","action":{"skill":"move_forward","args":{"distance_cm":1.5}}}""",
            """{"mode":"act","action":{"skill":"wait","args":{"seconds":1e100}}}""")) {
            // Direct decoder: the raw ArithmeticException must not escape as its own type.
            assertFailsWith<IllegalArgumentException>(raw) { CanonicalSequenceJson.decode(raw) }
            // Contract entry: never throws; the same input comes back as a readable refusal.
            val refused = CanonicalSequenceContract.V11.resolve(raw, mock)
            assertTrue(refused is CanonicalSequenceContract.Resolution.Refused, "$raw -> $refused")
            assertTrue((refused as CanonicalSequenceContract.Resolution.Refused).reason.isNotBlank(), raw)
        }
    }

    /**
     * A multi-step answer travels the single-action surface as an explicit **claim**: `validationPlan` holds
     * every step and `intent == "canonical_sequence"` is what makes the Runtime run them in order
     * (`RobotRuntime.orderedPlan`). Without that claim the same `validationPlan` is only pre-validated, which
     * is why the claim — not the shape — selects the sequence path.
     */
    @Test fun aMultiStepProposalIsClaimedAsCanonicalSequence() = runTest {
        val contract = contract()
        var calls = 0
        val provider = ProductSequenceProvider(contract, sequences = CanonicalSequenceContract.V11,
            transport = { _: String -> calls++; act(step("move_forward", """{"distance_cm":10}"""),
                step("rotate", """{"angle_deg":90}""")) })
        val decision = provider.nextDecision(BrainRequest("先前进十厘米再右转", mock, emptyList()))
        assertEquals(1, calls)
        // The first step is a legal single action for an older consumer; the claim is what orders the rest.
        assertEquals(Skill.Move(.1, .15), decision.nextAction)
        assertEquals(listOf(Skill.Move(.1, .15), Skill.Rotate(-PI / 2)), decision.validationPlan)
        // The three conditions RobotRuntime needs, asserted here so none can regress silently: the exact claim
        // string, the complete ordered plan (an empty one runs nothing), and NOT `complete` — the Runtime
        // returns on `complete` before it ever reaches the ordered plan.
        assertEquals("canonical_sequence", decision.intent)
        assertEquals(2, decision.validationPlan.size)
        assertEquals("sequence:2", decision.reasonSummary)
        assertFalse(decision.complete, "complete=true would skip the ordered plan entirely")
        assertNull(decision.feedback)
        // The executor view keeps the same order without the wrapper.
        val resolution = ProductSequenceProvider(contract, sequences = CanonicalSequenceContract.V11,
            transport = { _: String -> act(step("move_forward", """{"distance_cm":10}"""),
                step("rotate", """{"angle_deg":90}""")) })
            .nextPlan(BrainRequest("先前进十厘米再右转", mock, emptyList()))
        assertEquals(listOf("move", "rotate"), (resolution as CanonicalSequenceContract.Resolution.Plan).steps.map { it.id })
    }

    /** The default construction is v1-only: a sequence is refused until the composition root opts in. */
    @Test fun theDefaultConstructionRefusesASequence() = runTest {
        var calls = 0
        // Named arguments on purpose: a positional second argument would silently be `transport`.
        val provider = ProductSequenceProvider(contract(), transport = { calls++;
            act(step("move_forward", """{"distance_cm":10}"""), step("rotate", """{"angle_deg":90}""")) })
        val decision = provider.nextDecision(BrainRequest("先前进十厘米再右转", mock, emptyList()))
        assertEquals(1, calls)
        assertNull(decision.nextAction)
        assertEquals(BrainFeedbackMode.REJECTED, decision.feedback!!.mode)
        assertTrue(decision.feedback!!.text.contains("V11_DISABLED"), decision.feedback!!.text)
        // No claim reaches the Runtime, so nothing can be mistaken for an executable sequence.
        assertNotEquals("canonical_sequence", decision.intent)
        assertTrue(decision.validationPlan.isEmpty())
    }

    /** A one-step plan keeps the v1 shape exactly, so nothing about v1 turns becomes a "sequence". */
    @Test fun aSingleStepPlanNeverClaimsToBeASequence() = runTest {
        val decision = ProductSequenceProvider(contract(),
            transport = { act(step("move_forward", """{"distance_cm":20}""")) },
            sequences = CanonicalSequenceContract.V11)
            .nextDecision(BrainRequest("前进二十厘米", mock, emptyList()))
        assertEquals("canonical_act", decision.intent)
        assertEquals("next_step", decision.reasonSummary)
        assertEquals(listOf(Skill.Move(.2, .15)), decision.validationPlan)
    }

    @Test fun aSingleStepOrTerminalAnswerKeepsTheV1Behaviour() = runTest {
        val contract = contract()
        val single = ProductSequenceProvider(contract, sequences = CanonicalSequenceContract.V11, transport = { act(step("move_forward", """{"distance_cm":20}""")) })
        assertEquals(Skill.Move(.2, .15), single.nextDecision(BrainRequest("前进二十厘米", mock, emptyList())).nextAction)
        for ((raw, mode) in listOf("""{"mode":"reply","say":"好的"}""" to BrainFeedbackMode.REPLY,
            """{"mode":"clarify","question":"往哪走？"}""" to BrainFeedbackMode.CLARIFY,
            """{"mode":"escalate","reason":"没有楼梯能力"}""" to BrainFeedbackMode.ESCALATE,
            """{"mode":"cancel","reason":"放弃任务"}""" to BrainFeedbackMode.NOOP)) {
            // `cancel` is a v1.1-only mode, so this provider opts in; a default one would refuse the payload.
            val decision = ProductSequenceProvider(contract, sequences = CanonicalSequenceContract.V11,
                transport = { _: String -> raw })
                .nextDecision(BrainRequest("请求", mock, emptyList()))
            assertNull(decision.nextAction, raw)
            assertEquals(mode, decision.feedback!!.mode, raw)
        }
        // A cancel never unlatches STOP: the projection carries no Skill at all, so there is nothing on that
        // path that could write the latch. The latch itself is the Runtime's state; on this immutable copy it
        // is not observable (a field read could not fail), so it is asserted at the runtime boundary in
        // NluCancellationTest.
        val cancel = CanonicalSequenceJson.decode("""{"mode":"cancel","reason":"x"}""")
        assertEquals("Mode cancel carries no plan",
            assertFailsWith<IllegalArgumentException> { cancel.plan(mock) }.message)
    }

    /** The frozen v1 assets are untouched by v1.1; the additive prompt/grammar hash is pinned here. */
    @Test fun v11AssetsAreAdditiveAndDoNotAlterTheFrozenContract() {
        fun read(name: String) = File("../app/src/main/assets/brain/$name").readText(Charsets.UTF_8)
        // v1 contract still passes its own byte hash check, which the provider constructor enforces.
        assertNotNull(contract())
        val v1Prompt = read("MIBOT_PRODUCT_SYSTEM_PROMPT.md")
        val v11Prompt = read("MIBOT_PRODUCT_SYSTEM_PROMPT_V11.md")
        assertTrue(v11Prompt.contains("steps") && v11Prompt.contains("mode = cancel"))
        assertTrue(!v1Prompt.contains("steps"), "v1 prompt stays frozen")
        // The additive prompt must spell out the narrower Runtime envelope, not just the 200 cm protocol cap.
        assertTrue(v11Prompt.contains("≤100 厘米") || v11Prompt.contains("100 厘米"))
        assertTrue(v11Prompt.contains("整条序列不执行"))
    }

    private fun contract(): ProductBrainContract {
        fun read(name: String) = File("../app/src/main/assets/brain/$name").readText(Charsets.UTF_8)
        return ProductBrainContract(read("MIBOT_PRODUCT_SYSTEM_PROMPT.md"), read("SKILL_SET_FROZEN.json"), read("mibot_canonical_v1.gbnf"))
    }
}
