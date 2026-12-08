package dev.mibot.core.brain

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import dev.mibot.core.state.BodyType
import dev.mibot.core.state.NavLocation
import dev.mibot.core.state.NavTarget
import dev.mibot.core.state.NavigationInfo
import dev.mibot.core.state.WorldState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The **executable-plan matrix**: one table that fixes, for every fixture utterance, what the whole chain
 * actually produces on today's Runtime:
 *
 * ```
 * utterance → canonical JSON → CanonicalSequenceContract.resolve(world) → List<Skill> | refusal | answer
 * ```
 *
 * This is the shared reconciliation asset for Agent 4 (NLU), Agent 5 (execution) and QA: the NLU side can
 * assert it emits the row's JSON, the execution side can assert it receives the row's skill list, and a
 * change to either the protocol or the capability envelope breaks exactly the rows it should.
 *
 * The matrix is asserted through the production [CanonicalSequenceContract], never a reimplementation, so
 * these rows describe the shipping behaviour rather than a test's opinion of it.
 */
class CanonicalExecutablePlanMatrixTest {
    private val contract = CanonicalSequenceContract.V11
    private val simulated = WorldState().copy(navigation = NavigationInfo(lastKnownTargets = listOf(
        NavTarget("living", "客厅", location = NavLocation("客厅", .3, .0)),
        NavTarget("bedroom", "卧室", location = NavLocation("卧室", -.4, .2)))))
    private val physical = simulated.copy(body = simulated.body.copy(bodyType = BodyType.USB,
        pose = simulated.body.pose.copy(simulated = false)))

    private val fixtures: JsonArray by lazy {
        val stream = requireNotNull(javaClass.classLoader.getResourceAsStream("canonical-fixtures/utterances.json")) {
            "canonical-fixtures/utterances.json must be on the test classpath"
        }
        JsonParser.parseString(stream.use { it.readBytes().toString(Charsets.UTF_8) }).asJsonArray
    }

    /** [id] → the projected skill ids, `REFUSED:<reason>` or `ANSWER:<mode>`. */
    private fun resolve(id: JsonObject): String {
        val world = if (id.get("world")?.asString == "usb") physical else simulated
        return when (val r = contract.resolve(canonical(id.getAsJsonObject("expected")), world)) {
            is CanonicalSequenceContract.Resolution.Plan -> r.steps.joinToString(",", "[", "]") { it.id }
            is CanonicalSequenceContract.Resolution.Answer -> "ANSWER:${r.mode}"
            is CanonicalSequenceContract.Resolution.Refused -> "REFUSED:${r.reason}"
        }
    }

    private fun row(id: String): JsonObject = fixtures.map { it.asJsonObject }
        .single { it.get("id").asString == id }

    /**
     * The table itself. Every row is one utterance's real outcome; reading this list is the fastest way to
     * know what the robot will actually do for that sentence today.
     */
    @Test fun theMatrixMatchesEveryFixture() {
        val expected = mapOf(
            // --- single actions: one step, one Skill ---
            "single-forward" to "[move]",
            "single-forward-colloquial" to "[move]",
            "single-backward" to "[move]",
            "single-rotate-right" to "[rotate]",
            "single-rotate-left" to "[rotate]",
            "single-stop" to "[stop]",
            "single-stop-while-moving" to "[stop]",
            "single-wait" to "[wait]",
            "single-battery" to "[report_battery]",
            "single-go-to-living-room" to "[go_to]",
            // --- ordered sequences: the whole plan, in payload order ---
            "sequence-forward-then-turn" to "[move,rotate]",
            "sequence-turn-move-turn" to "[rotate,move,rotate]",
            "sequence-go-then-wait" to "[go_to,wait]",
            "sequence-back-off-then-report" to "[move,report_battery]",
            // STOP dominates: a plan containing it truncates to STOP, so nothing after it can run.
            "sequence-containing-stop-collapses" to "[stop]",
            // --- terminal answers: no plan, no Skill, no motion ---
            "ambiguous-direction" to "ANSWER:clarify",
            "ambiguous-distance" to "ANSWER:clarify",
            "ambiguous-which-room" to "ANSWER:clarify",
            "cancel-bare-word-is-ambiguous" to "ANSWER:clarify",
            "chat-greeting" to "ANSWER:reply",
            "chat-capability-question-with-skill-mention" to "ANSWER:reply",
            "escalate-stairs" to "ANSWER:escalate",
            "escalate-arm" to "ANSWER:escalate",
            "cancel-abandon-task" to "ANSWER:cancel",
            // --- capability refusals: the whole request is refused, nothing runs ---
            "out-of-capability-look" to "REFUSED:UNSUPPORTED canonical capability: look",
            "out-of-capability-look-direction" to "REFUSED:UNSUPPORTED canonical capability: look_direction",
            "out-of-capability-detect-person" to "REFUSED:UNSUPPORTED canonical capability: detect_person",
            "out-of-capability-detect-object" to "REFUSED:UNSUPPORTED canonical capability: detect_object",
            // The first step is legal and still never runs: an ordered plan is not partially executed.
            "sequence-with-unsupported-step-fails-whole" to "REFUSED:UNSUPPORTED canonical capability: detect_person",
            "runtime-distance-limit" to "REFUSED:Runtime distance limit is 100cm",
            "runtime-wait-limit" to "REFUSED:Runtime wait limit is 60s",
            "runtime-zero-rotation" to "REFUSED:Zero rotation unsupported",
            "physical-body-refusal" to "REFUSED:PHYSICAL_DISABLED",
            // --- protocol refusals: never reach a Skill or a body ---
            // v1's frozen decoder emits a bare `require` message for an unknown `location`; the matrix
            // records what actually ships rather than inventing a nicer string for it.
            "unknown-location" to "REFUSED:Failed requirement.",
            "forged-pwm" to "REFUSED:Invalid args",
            "forged-wheel-speed" to "REFUSED:Unknown skill",
            "too-many-steps" to "REFUSED:steps must be 1..6",
        )
        val ids = fixtures.map { it.asJsonObject.get("id").asString }
        assertEquals(ids.sorted(), expected.keys.sorted(), "the matrix covers every fixture exactly once")
        for ((id, outcome) in expected) assertEquals(outcome, resolve(row(id)), id)
    }

    /** The refusals in the matrix are capability refusals only where the robot truly lacks the capability. */
    @Test fun unsupportedAndRejectedAreToldApart() {
        fun unsupported(id: String): Boolean {
            val r = contract.resolve(canonical(row(id).getAsJsonObject("expected")), simulated)
            return (r as? CanonicalSequenceContract.Resolution.Refused)?.unsupported == true
        }
        // An unimplemented capability keeps its own wording; a bad parameter is a different verdict.
        assertTrue(unsupported("out-of-capability-look"), "an unimplemented look is unsupported")
        assertTrue(unsupported("sequence-with-unsupported-step-fails-whole"), "and so is one inside a plan")
        assertTrue(!unsupported("runtime-distance-limit"), "150cm is a legal request outside the envelope")
        assertTrue(!unsupported("runtime-zero-rotation"))
        assertTrue(!unsupported("forged-pwm"), "a forged field is malformed, not unsupported")
    }

    /** A v1-only contract refuses what only v1.1 can express, so the switch cannot be bypassed by a payload. */
    @Test fun theMatrixDependsOnTheExplicitV11Switch() {
        val v1 = CanonicalSequenceContract.DEFAULT
        assertTrue(!v1.v11Enabled && !CanonicalSequenceContract.V11_ENABLED_BY_DEFAULT, "v1.1 is off by default")
        // `steps` is refused by *shape*, not by length: every fixture writes the array, even for one action,
        // and a v1 grammar has no such field at all.
        for (id in listOf("sequence-forward-then-turn", "sequence-containing-stop-collapses", "cancel-abandon-task",
            "single-forward", "single-stop")) {
            val raw = canonical(row(id).getAsJsonObject("expected"))
            val refused = v1.resolve(raw, simulated) as? CanonicalSequenceContract.Resolution.Refused
            assertEquals("V11_DISABLED: this contract reads canonical v1 only", refused?.reason, id)
        }
        // The v1 `action` form is still accepted with v1.1 off: turning the switch off does not break v1.
        for ((id, action) in listOf(
            "single-forward" to """{"skill":"move_forward","args":{"distance_cm":30}}""",
            "single-stop" to """{"skill":"stop","args":{}}""",
            "single-battery" to """{"skill":"report_battery","args":{}}""")) {
            val raw = """{"mode":"act","action":$action}"""
            assertEquals(resolve(row(id)),
                (v1.resolve(raw, simulated) as CanonicalSequenceContract.Resolution.Plan)
                    .steps.joinToString(",", "[", "]") { it.id }, id)
        }
    }

    /** A non-act answer cannot smuggle a plan: the field-set check refuses `steps` there. */
    @Test fun aNonActModeMayNotCarrySteps() {
        for (raw in listOf(
            """{"mode":"reply","say":"好的","steps":[{"skill":"stop","args":{}}]}""",
            """{"mode":"clarify","question":"哪边？","steps":[{"skill":"stop","args":{}}]}""",
            """{"mode":"cancel","reason":"x","steps":[{"skill":"stop","args":{}}]}""")) {
            val refused = contract.resolve(raw, simulated) as? CanonicalSequenceContract.Resolution.Refused
            assertEquals("Unknown/missing fields", refused?.reason, raw)
        }
    }

    /** The same utterance against a non-simulated body yields a refusal, never a motion skill. */
    @Test fun everyMotionRowIsRefusedOnAPhysicalBody() {
        val motionRows = fixtures.map { it.asJsonObject }.filter { obj ->
            val r = contract.resolve(canonical(obj.getAsJsonObject("expected")), simulated)
            (r as? CanonicalSequenceContract.Resolution.Plan)?.steps?.any { it.id in setOf("move", "rotate", "go_to") } == true
        }
        assertTrue(motionRows.size >= 8, "motion rows are under-covered: ${motionRows.size}")
        for (obj in motionRows) {
            val r = contract.resolve(canonical(obj.getAsJsonObject("expected")), physical)
            val refused = r as? CanonicalSequenceContract.Resolution.Refused
            assertEquals("PHYSICAL_DISABLED", refused?.reason, obj.get("id").asString)
        }
    }

    /** A canonical payload without the fixture-only annotations. */
    private fun canonical(expected: JsonObject): String {
        val copy = expected.deepCopy()
        copy.remove("planCollapsesTo")
        return copy.toString()
    }
}
