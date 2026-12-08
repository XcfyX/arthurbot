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
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The shared offline fixture contract: real Chinese utterances paired with the canonical v1.1 answer they
 * must produce, plus the refusal each out-of-envelope request must earn.
 *
 * The fixtures are the interface Agent 4 (NLU) and Agent 5 (Runtime) align on, so this test asserts the
 * *contract*, not a particular model: it decodes each `expected` payload through the production decoder and
 * checks the projected plan or the refusal kind. Rewording an utterance may change the model that produced
 * it; changing what the Runtime accepts must break this test.
 *
 * `reject` kinds: `INVALID_JSON` (decoding refuses it), `UNSUPPORTED` (an unimplemented capability),
 * `REJECTED` (legal v1.1 but outside the Runtime envelope, e.g. 150 cm) and `PHYSICAL_DISABLED` (a
 * simulated-only action proposed for a non-simulated body).
 */
class CanonicalFixtureContractTest {
    private val fixtures: JsonArray by lazy {
        val stream = requireNotNull(javaClass.classLoader.getResourceAsStream("canonical-fixtures/utterances.json")) {
            "canonical-fixtures/utterances.json must be on the test classpath"
        }
        JsonParser.parseString(stream.use { it.readBytes().toString(Charsets.UTF_8) }).asJsonArray
    }
    private val simulated = WorldState().copy(navigation = NavigationInfo(lastKnownTargets = listOf(
        NavTarget("living", "客厅", location = NavLocation("客厅", .3, .0)),
        NavTarget("bedroom", "卧室", location = NavLocation("卧室", -.4, .2)))))
    private val physical = simulated.copy(body = simulated.body.copy(bodyType = BodyType.USB,
        pose = simulated.body.pose.copy(simulated = false)))

    @Test fun fixturesCoverEveryRequiredCategory() {
        val ids = fixtures.map { it.asJsonObject.get("id").asString }
        assertTrue(fixtures.size() >= 20, "at least 20 fixtures, found ${fixtures.size()}")
        for (required in listOf("single-", "sequence-", "ambiguous-", "out-of-capability-", "cancel-")) {
            assertTrue(ids.any { it.startsWith(required) }, "no fixture covers '$required': $ids")
        }
        // No duplicate id: a fixture is addressable by name in a failure report.
        assertEquals(ids.size, ids.distinct().size)
    }

    /** Every `expected` payload is legal canonical v1.1 except the ones that declare `INVALID_JSON`. */
    @Test fun everyExpectedPayloadDecodesAsCanonicalV11() {
        for (fixture in fixtures) {
            val obj = fixture.asJsonObject
            val id = obj.get("id").asString
            val reason = obj.get("reject")?.asString
            val payload = canonical(obj.getAsJsonObject("expected"))
            val decoded = runCatching { CanonicalSequenceJson.decode(payload) }
            if (reason == "INVALID_JSON") {
                assertTrue(decoded.isFailure, "$id must not decode")
                continue
            }
            val decision = decoded.getOrElse { throw AssertionError("$id: ${it.message}", it) }
            assertTrue(decision.mode in CanonicalSequenceJson.modes, "$id: ${decision.mode}")
            if (reason == null) assertTrue(decision.steps.isEmpty() || decision.mode == "act", id)
        }
    }

    /** The projected plan (or the refusal kind) is what the Runtime must actually see for each utterance. */
    @Test fun everyFixtureProjectsTheAgreedPlanOrRefusal() {
        for (fixture in fixtures) {
            val obj = fixture.asJsonObject
            val id = obj.get("id").asString
            val expected = obj.getAsJsonObject("expected")
            val reason = obj.get("reject")?.asString
            if (reason == "INVALID_JSON") continue // covered by the decoding test above
            val decision = CanonicalSequenceJson.decode(canonical(expected))
            // reply/clarify/escalate/cancel are terminal model answers: no plan, no action, no motion.
            if (decision.mode != "act") {
                assertEquals(expected.get("mode").asString, decision.mode, id)
                assertEquals("Mode ${decision.mode} carries no plan",
                    assertFailsWith<IllegalArgumentException>(id) { decision.plan(simulated) }.message,
                    "$id: ${decision.mode} has no plan")
                continue
            }
            val world = if (obj.get("world")?.asString == "usb") physical else simulated
            val plan = runCatching { decision.plan(world) }
            if (reason == null) {
                val skills = plan.getOrElse { throw AssertionError("$id was refused: ${it.message}", it) }
                val collapsed = expected.get("planCollapsesTo")?.asJsonArray?.map { it.asString }
                // STOP dominates an ordered plan: nothing after it may run.
                if (collapsed != null) assertEquals(collapsed, skills.map { it.id }, id)
                else assertEquals(decision.steps.size, skills.size, "$id: one skill per step")
            } else {
                val error = plan.exceptionOrNull()
                assertNotNull(error, "$id was expected to fail with $reason")
                assertEquals(reason, kind(error), "$id: ${error.message}")
            }
        }
    }

    /** The four observation skills are never executed as Skills, in v1 form nor anywhere inside a sequence. */
    @Test fun observationSkillsAreRefusedInsideSequencesToo() {
        val observation = fixtures.filter { it.asJsonObject.get("reject")?.asString == "UNSUPPORTED" }
        assertTrue(observation.isNotEmpty() && observation.size >= 5, "observation refusals are under-covered")
        for (fixture in observation) {
            val id = fixture.asJsonObject.get("id").asString
            val decision = CanonicalSequenceJson.decode(canonical(fixture.asJsonObject.getAsJsonObject("expected")))
            val error = assertFailsWith<IllegalArgumentException>(id) { decision.plan(simulated) }
            assertTrue(error.message!!.startsWith("UNSUPPORTED canonical capability:"), "$id: ${error.message}")
            // A sequence whose only defect is a later step still yields no partial plan: nothing ran.
            assertTrue(decision.steps.isNotEmpty(), id)
        }
    }

    /** Sequencing is additive for the Runtime: a one-step payload is exactly the v1 action. */
    @Test fun singleStepFixturesMatchTheFrozenV1Decoder() {
        for (fixture in fixtures) {
            val expected = fixture.asJsonObject.getAsJsonObject("expected")
            if (!expected.has("steps")) continue
            // A fixture declared illegal is refused by both decoders; equality of a decoded value is the
            // claim here, so those are covered by the refusal tests instead.
            if (fixture.asJsonObject.get("reject")?.asString == "INVALID_JSON") continue
            val id = fixture.asJsonObject.get("id").asString
            val steps = expected.getAsJsonArray("steps")
            if (steps.size() != 1) continue
            val single = CanonicalDecisionJson.decode("""{"mode":"act","action":${steps[0]}}""")
            val sequence = CanonicalSequenceJson.decode(canonical(expected)).steps.single()
            assertEquals(single.skill, sequence.skill, id)
            assertEquals(single.argsJson, sequence.argsJson, id)
        }
    }

    /** v1.1 adds `steps` and `cancel`; nothing may be able to name a PWM, duty cycle or port. */
    @Test fun v11GrammarKeepsTheClosedSkillSetAndTheSixStepBound() {
        // Check the *productions*, not the prose: a comment saying "no PWM field" is the safety statement
        // this contract needs, so only grammar lines can prove a forbidden field is absent.
        val grammar = java.io.File("../app/src/main/assets/brain/mibot_canonical_v11.gbnf").readText(Charsets.UTF_8)
        val rules = grammar.lines().filterNot { it.trimStart().startsWith("#") }.joinToString("\n")
        for (skill in listOf("stop", "move_forward", "move_backward", "rotate", "look", "look_direction",
            "detect_person", "detect_object", "go_to", "wait", "report_battery")) {
            assertTrue(rules.contains("\\\"$skill\\\""), "grammar lost skill $skill")
        }
        // Field names are quoted in the grammar, so a forbidden one is `\"port\"` — not the letters that
        // happen to occur inside a legitimate skill name such as report_battery.
        for (forbidden in listOf("pwm", "duty", "port", "voltage", "speed_mps", "rpm", "duty_cycle", "wheel")) {
            assertTrue(!rules.contains("\\\"$forbidden\\\""), "grammar must not admit the field '$forbidden'")
        }
        assertTrue(rules.contains("cancel-branch"), "grammar has no cancel mode")
        assertTrue(rules.contains("steps-6") && !rules.contains("steps-7"), "grammar bound is six steps")
        // The frozen v1 grammar stays untouched: v1.1 is additive, not a rewrite.
        val v1 = java.io.File("../app/src/main/assets/brain/mibot_canonical_v1.gbnf").readText(Charsets.UTF_8)
        assertTrue(!v1.contains("steps"), "v1 grammar must stay frozen without sequences")
        assertEquals(6, CanonicalSequenceJson.MAX_STEPS)
        val seven = (1..7).joinToString(",", "[", "]") { """{"skill":"stop","args":{}}""" }
        assertFailsWith<IllegalArgumentException> { CanonicalSequenceJson.decode("""{"mode":"act","steps":$seven}""") }
    }

    /** Actions and steps are alternatives: one payload may never name two plans. */
    @Test fun actCarriesExactlyOneOfActionOrSteps() {
        for (bad in listOf(
            """{"mode":"act","action":{"skill":"stop","args":{}},"steps":[{"skill":"stop","args":{}}]}""",
            """{"mode":"act"}""",
            """{"mode":"act","steps":[]}""",
            """{"mode":"act","steps":{"skill":"stop","args":{}}}""")) {
            assertFailsWith<IllegalArgumentException>(bad) { CanonicalSequenceJson.decode(bad) }
        }
    }

    /** `cancel` drops the remaining work; it is never an unlatch and never a STOP substitute. */
    @Test fun cancelIsAProposalOnlyAndStopStillLatchesElsewhere() {
        val decision = CanonicalSequenceJson.decode("""{"mode":"cancel","reason":"用户放弃任务"}""")
        assertEquals("cancel", decision.mode)
        assertTrue(decision.cancelRequested)
        assertEquals("用户放弃任务", decision.text)
        assertEquals("Mode cancel carries no plan",
            assertFailsWith<IllegalArgumentException> { decision.plan(simulated) }.message)
        // A `cancel` payload cannot smuggle an action field past the field-set check.
        assertFailsWith<IllegalArgumentException> {
            CanonicalSequenceJson.decode("""{"mode":"cancel","reason":"x","action":{"skill":"stop","args":{}}}""")
        }
        // And v1's own decoder still refuses the new mode, so a v1-only consumer stays on v1 semantics.
        assertFails { CanonicalDecisionJson.decode("""{"mode":"cancel","reason":"x"}""") }
    }

    /** The fixture is a shared asset, so its shape is pinned where the team will look for it. */
    @Test fun fixtureSchemaIsUtteranceAndExpectedPlusOptionalRefusal() {
        for (fixture in fixtures) {
            val obj = fixture.asJsonObject
            val allowed = setOf("id", "utterance", "expected", "reject", "note", "world")
            assertTrue(allowed.containsAll(obj.keySet()), "unexpected fixture keys: ${obj.keySet() - allowed}")
            assertTrue(obj.get("utterance").asString.isNotBlank())
            assertTrue(obj.get("expected").asJsonObject.has("mode"))
            obj.get("reject")?.let {
                assertTrue(it.asString in setOf("UNSUPPORTED", "REJECTED", "INVALID_JSON", "PHYSICAL_DISABLED"),
                    "unknown refusal kind ${it.asString}")
            }
        }
    }

    /** Classify a projection failure into the fixture's refusal kind. */
    private fun kind(error: Throwable): String {
        val message = error.message.orEmpty()
        return when {
            message.startsWith("UNSUPPORTED canonical capability:") -> "UNSUPPORTED"
            message == "PHYSICAL_DISABLED" -> "PHYSICAL_DISABLED"
            error is IllegalArgumentException -> "REJECTED"
            else -> "OTHER:${error.javaClass.simpleName}:$message"
        }
    }

    /** A canonical payload without the fixture-only annotations. */
    private fun canonical(expected: JsonObject): String {
        val copy = expected.deepCopy()
        copy.remove("planCollapsesTo")
        return copy.toString()
    }
}
