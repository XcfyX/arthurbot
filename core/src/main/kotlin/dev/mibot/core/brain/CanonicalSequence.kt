package dev.mibot.core.brain

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonPrimitive
import com.google.gson.Strictness
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import dev.mibot.core.skills.Skill
import dev.mibot.core.state.WorldState
import java.io.StringReader

/**
 * Canonical **v1.1**: an ordered sequence of the same single actions v1 already accepts.
 *
 * This is additive. A payload **without** `steps` is decoded by the frozen [CanonicalDecisionJson] and
 * behaves exactly as v1 did, byte for byte; v1 has no representation for a second action, which is why
 * [CanonicalDecision.action] refuses `runtimeIndex > 0`, and v1.1 is the form that can say what to do
 * next without inventing a second proposal channel.
 *
 * ```
 * {"mode":"act","steps":[{"skill":"move_forward","args":{"distance_cm":30}},
 *                        {"skill":"rotate","args":{"angle_deg":90}}]}
 * ```
 *
 * What this type deliberately cannot express:
 * - any field outside the frozen skill set (`stop`, `move_forward`, `move_backward`, `rotate`, `wait`,
 *   `report_battery`, `go_to` — plus the four observation skills, which [plan] refuses outright), so no
 *   payload can name a PWM value, a duty cycle, a port or a voltage;
 * - more than [MAX_STEPS] steps;
 * - a resume of STOP.
 *
 * ## STOP and `cancel` are different things
 *
 * `cancel` (`{"mode":"cancel","reason":"…"}`) is a *proposal* to drop the remaining work of a task. It
 * carries no Skill, so it cannot unlatch anything: **a `motionStopLatch` stays latched after a cancel, and
 * an emergency stop is still `skill=stop`.** A cancel that appeared to release motion would be a second,
 * model-controlled path to resuming movement, which nothing here may create.
 *
 * An ordered plan that contains `stop` truncates to STOP alone ([plan]): an emergency stop is never
 * queued behind another step, and no later step of the same payload may run after it.
 *
 * Decoding still grants no execution authority: [plan] projects to existing [Skill]s only, and the
 * Runtime's own SafetyValidator, STOP latch, epoch and body gates run for every step as before.
 */
class CanonicalSequenceDecision internal constructor(
    val mode: String,
    val steps: List<CanonicalDecision> = emptyList(),
    val text: String? = null,
    /**
     * True when the payload used the v1.1 `steps` array, even for a single step.
     *
     * A v1 prompt's grammar has no `steps` field at all, so a v1-only reader must refuse this payload by
     * shape rather than by length: `[one step]` is still an out-of-protocol answer under v1.
     */
    val usesSteps: Boolean = false,
) {
    /** True when the model proposes dropping the remaining work. It carries no authority. */
    val cancelRequested: Boolean get() = mode == "cancel"

    /** The single action of a one-step payload, or null for anything the Runtime must not run as one. */
    fun singleStep(): CanonicalDecision? = steps.singleOrNull()

    /**
     * Capability intersection for the whole sequence, in order.
     *
     * Each step goes through v1's [CanonicalDecision.action], so no step unlocks a capability the single
     * action form does not already have; an unsupported or out-of-envelope step fails the **whole**
     * sequence instead of being skipped — a partially executed ordered plan would report success for work
     * the user asked to happen later. The `0` is deliberate: it is v1's single-action capability check, and
     * the sequence length is bounded by [CanonicalSequenceJson.MAX_STEPS] rather than by that argument.
     *
     * STOP dominates: a sequence containing it returns STOP alone, because an emergency stop must not wait
     * behind another step and nothing after it may run.
     *
     * Only `mode == "act"` has a plan. `reply`/`clarify`/`escalate`/`noop`/`cancel` are terminal model
     * answers with no steps and no Skill, so calling this on them throws.
     */
    fun plan(world: WorldState): List<Skill> {
        require(mode == "act") { "Mode $mode carries no plan" }
        val skills = steps.map { it.action(world, 0) }
        return if (skills.any { it == Skill.Stop }) listOf(Skill.Stop) else skills
    }
}

/**
 * The only decoder for canonical v1.1. Strict like v1: duplicate, unknown, missing or mistyped fields,
 * deep nesting, trailing data and out-of-contract values are all rejected rather than repaired.
 *
 * ## Call contract (three rules, for every downstream consumer)
 *
 * 1. [decode] is **protocol validation only** — shape, field set, modes, the six-step bound. It does not
 *    consult [WorldState], a body, a permission or a STOP latch, so a payload that decodes is still not
 *    an authorised action. Capability is decided in [CanonicalSequenceDecision.plan] alone.
 * 2. [CanonicalSequenceDecision.plan] requires `mode == "act"`: `cancel`/`clarify`/`reply`/`escalate`/
 *    `noop` are terminal answers and have no projection. A caller must handle the non-act modes before
 *    calling it, and must not treat a missing plan as "nothing to do".
 * 3. **Every rejection is an [IllegalArgumentException]**, including the shapes v1's own decoder reports
 *    with `error()` (an [IllegalStateException]), Gson's parse failures (an [IOException]) and numeric
 *    failures from `BigDecimal.intValueExact()` (an [ArithmeticException]), which are wrapped. A caller
 *    therefore needs to catch that one type; letting another escape would crash on one malformed payload
 *    out of many.
 *
 * `steps` is meaningful for `act` only, and a non-act payload carrying it is refused by the field-set check
 * (`{"mode":"reply","steps":[…]}` has an unknown field), so a non-act answer can never smuggle a plan. The v1
 * `action` form decodes to exactly one step — never a second steps parser — and is the only shape with
 * [CanonicalSequenceDecision.usesSteps] false.
 */
object CanonicalSequenceJson {
    /** Six ordered steps bound one model turn; the Runtime's own per-turn budget still applies. */
    const val MAX_STEPS = 6
    val modes = setOf("act", "reply", "clarify", "escalate", "noop", "cancel")

    /**
     * [vocabulary] is passed straight to [CanonicalDecisionJson.decode] for every step, so v1.3 adds
     * five skill names and retires four — the ordered-plan rules (six-step bound, `steps`/`action`
     * mutual exclusion, STOP domination) are unchanged. Default V12 keeps every existing caller
     * byte-compatible.
     */
    fun decode(text: String, vocabulary: CanonicalVocabulary = CanonicalVocabulary.V12): CanonicalSequenceDecision = try {
        decodeStrict(text, vocabulary)
    } catch (e: IllegalArgumentException) {
        throw e
    } catch (e: IllegalStateException) {
        throw IllegalArgumentException(e.message ?: "Malformed canonical payload", e)
    } catch (e: java.io.IOException) {
        throw IllegalArgumentException(e.message ?: "Malformed canonical payload", e)
    } catch (e: ArithmeticException) {
        // A fractional or overflowing JSON number reaches `BigDecimal.intValueExact()` in the frozen v1
        // decoder, which throws ArithmeticException — neither an IllegalArgument nor an IllegalState.
        // The call contract above promises exactly one exception type, so normalise it here; the range
        // checks still reject the payload, nothing is accepted that was not accepted before.
        throw IllegalArgumentException(e.message ?: "Malformed canonical payload", e)
    }

    private fun decodeStrict(text: String, vocabulary: CanonicalVocabulary): CanonicalSequenceDecision {
        require(text.length <= 4096) { "Canonical response too long" }
        val root = JsonReader(StringReader(text)).use { reader ->
            reader.strictness = Strictness.STRICT
            val value = readValue(reader, 0)
            require(reader.peek() == JsonToken.END_DOCUMENT) { "Trailing data" }
            value
        }
        require(root is JsonObject) { "Root must be an object" }
        val mode = string(root, "mode")
        require(mode in modes) { "Unknown mode" }
        if (mode != "act") {
            val key = when (mode) {
                "reply" -> "say"; "clarify" -> "question"; "escalate" -> "reason"
                "cancel" -> "reason"; else -> null
            }
            require(root.keySet() == listOfNotNull("mode", key).toSet()) { "Unknown/missing fields" }
            val message = key?.let { string(root, it).also { value -> require(value.isNotBlank() && value.length <= 1000) } }
            return CanonicalSequenceDecision(mode, text = message)
        }
        // `action` and `steps` are alternatives, never both: one payload must not name two plans.
        require(root.has("steps") != root.has("action")) { "act carries exactly one of action/steps" }
        if (!root.has("steps")) {
            // v1 form: the frozen decoder's verdict, unchanged. Capability is decided by [plan], exactly as
            // v1 decides it, so an unimplemented observation skill keeps its precise reason instead of
            // being downgraded to a generic parse failure.
            return CanonicalSequenceDecision("act", listOf(CanonicalDecisionJson.decode(text, vocabulary)))
        }
        require(root.keySet() == setOf("mode", "steps")) { "Unknown fields" }
        val array = root.get("steps")
        require(array is JsonArray && array.size() in 1..MAX_STEPS) { "steps must be 1..$MAX_STEPS" }
        val steps = array.map { element ->
            require(element is JsonObject) { "Step must be an object" }
            // Reuse the frozen v1 rules for each step: one source of truth for skill names, arg sets and
            // ranges. Capability (an unimplemented observation, a physical body) is decided by [plan], so
            // decoding stays a protocol check and a sequence's refusal is reported once, as a whole.
            CanonicalDecisionJson.decode("""{"mode":"act","action":$element}""", vocabulary)
        }
        return CanonicalSequenceDecision("act", steps, usesSteps = true)
    }

    private fun string(obj: JsonObject, key: String): String {
        val value = obj.get(key)
        require(value is JsonPrimitive && value.isString) { "String required: $key" }
        return value.asString
    }

    /**
     * Exactly the depth canonical v1.1 needs: root object (0) → `steps` array (1) → step object (2) →
     * `args` object (3) → one primitive value (4). Nothing deeper is a legal payload, so a nested tree
     * cannot hide in a step, and an array inside an array is refused at (2) instead of being flattened.
     */
    private const val MAX_DEPTH = 4

    private fun readValue(reader: JsonReader, depth: Int, inArray: Boolean = false): JsonElement {
        require(depth <= MAX_DEPTH) { "Excessive nesting" }
        return when (reader.peek()) {
            JsonToken.BEGIN_OBJECT -> {
                val result = JsonObject()
                reader.beginObject()
                while (reader.hasNext()) {
                    val key = reader.nextName()
                    require(!result.has(key)) { "Duplicate key" }
                    // The same ceiling the `args` object (depth 3) needs to read its value at depth 4;
                    // depth 5 is refused by the entry guard of the recursive call it would make.
                    require(depth + 1 <= MAX_DEPTH) { "Excessive nesting" }
                    result.add(key, readValue(reader, depth + 1))
                }
                reader.endObject()
                result
            }
            JsonToken.BEGIN_ARRAY -> {
                // A sequence has one flat layer: `steps` may not contain another array.
                require(!inArray) { "Arrays may not nest" }
                val result = JsonArray()
                reader.beginArray()
                while (reader.hasNext()) result.add(readValue(reader, depth + 1, inArray = true))
                reader.endArray()
                result
            }
            JsonToken.STRING -> JsonPrimitive(reader.nextString())
            JsonToken.NUMBER -> JsonPrimitive(reader.nextString().toBigDecimal())
            JsonToken.BOOLEAN -> JsonPrimitive(reader.nextBoolean())
            else -> error("Unexpected JSON type")
        }
    }
}
