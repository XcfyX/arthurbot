package dev.mibot.core.skills

import com.google.gson.JsonPrimitive
import com.google.gson.Strictness
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import dev.mibot.core.control.RobotAction
import dev.mibot.core.control.invalid
import java.io.StringReader
import kotlin.math.PI
import kotlin.math.abs

/**
 * C4 canonical action wire form, frozen 2026-10-16:
 *
 * ```
 * {"action":"move_distance","cm":20}
 * {"action":"turn_angle","deg":-90}
 * {"action":"stop"}
 * ```
 *
 * This is the Brain→Runtime contract, **not** the model's own output grammar. The model still emits
 * canonical v1 (`app/src/main/assets/brain/mibot_canonical_v1.gbnf`, parsed only by
 * [dev.mibot.core.brain.CanonicalDecisionJson]); this decoder is the second, deterministic hop.
 *
 * Decoding grants no execution authority. Runtime, SafetyValidator and SkillExecutor still validate
 * every action before any dispatch, and no PWM/port/wire primitive is constructible from this form.
 *
 * Sign convention: `deg > 0` is a left turn, matching [RobotAction.Turn]'s positive `angleRad`. This is
 * deliberately the opposite of the legacy canonical v1 `rotate` mapping, which negates `angle_deg`.
 *
 * Sign convention for `cm`: positive = forward, negative = backward, mirroring [RobotAction.Move]'s
 * signed `distanceM`. Backward distance is expressed by the sign of `cm`; the magnitude stays in the
 * 1..100 cm envelope. Canonical v1's `move_backward` carries a positive magnitude, so the
 * Brain→Runtime bridge prefixes the sign once, and this decoder accepts that same signed form.
 */
object CanonicalActionJson {
    private const val MAX_JSON_CHARS = 512
    private const val MAX_CM = 100.0
    private const val MAX_DEG = 180.0

    /** JSON number literal: optional minus, no leading zeros, no exponent, optional fraction. */
    private val NUMBER_LITERAL = Regex("-?(?:0|[1-9][0-9]*)(?:\\.[0-9]+)?")

    /** @throws IllegalArgumentException on any malformed, unknown or out-of-envelope action. */
    fun decode(json: String): RobotAction {
        require(json.length <= MAX_JSON_CHARS) { "Canonical action too long" }
        val fields = mutableMapOf<String, JsonPrimitive>()
        // Raw literals are kept so a quoted number ("20") can never be coerced into a parameter.
        val literals = mutableMapOf<String, String>()
        try {
            JsonReader(StringReader(json)).use { reader ->
                reader.strictness = Strictness.STRICT
                reader.beginObject()
                while (reader.hasNext()) {
                    val key = reader.nextName()
                    require(!fields.containsKey(key)) { "Duplicate key: $key" }
                    fields[key] = when (reader.peek()) {
                        JsonToken.STRING -> JsonPrimitive(reader.nextString())
                        JsonToken.NUMBER -> reader.nextString().also { literals[key] = it }
                            .let { JsonPrimitive(it.toBigDecimal()) }
                        else -> throw IllegalArgumentException("Primitive string/number required for $key")
                    }
                }
                reader.endObject()
                require(reader.peek() == JsonToken.END_DOCUMENT) { "Trailing data" }
            }
        } catch (e: java.io.IOException) {
            // Gson signals malformed input with MalformedJsonException, which is an IOException and not
            // the IllegalArgumentException this function promises. Callers are told to catch the latter;
            // letting the IOException through would turn "not JSON" into an uncaught crash.
            throw IllegalArgumentException("Malformed canonical action JSON", e)
        }

        fun string(key: String): String {
            val value = fields[key] ?: throw IllegalArgumentException("Missing field: $key")
            require(value.isString) { "$key must be a string" }
            return value.asString
        }

        fun number(key: String): Double {
            val value = fields[key] ?: throw IllegalArgumentException("Missing field: $key")
            require(value.isNumber && literals.getValue(key).matches(NUMBER_LITERAL)) { "$key must be a JSON number" }
            val parsed = value.asDouble
            require(parsed.isFinite()) { "$key must be finite" }
            return parsed
        }

        val action = when (val name = string("action")) {
            "move_distance" -> {
                require(fields.keys == setOf("action", "cm")) { "move_distance requires exactly cm" }
                val cm = number("cm")
                require(cm != 0.0 && abs(cm) in 1.0..MAX_CM) { "cm out of range ±1..$MAX_CM" }
                RobotAction.Move(cm / 100.0)
            }
            "turn_angle" -> {
                require(fields.keys == setOf("action", "deg")) { "turn_angle requires exactly deg" }
                val deg = number("deg")
                require(deg != 0.0 && deg in -MAX_DEG..MAX_DEG) { "deg out of range" }
                RobotAction.Turn(deg * PI / 180.0)
            }
            "stop" -> {
                require(fields.keys == setOf("action")) { "stop takes no parameters" }
                RobotAction.Stop
            }
            // Recognised C4 verbs that this round deliberately does not execute. They are refused with a
            // distinct reason instead of falling through to "unknown", so an operator can tell a
            // capability gap from a typo, and instead of being downgraded into some neighbouring action.
            // Neither has a RobotAction equivalent (RobotAction.kt:9-17): GoTo needs a navigation target
            // and ReportBattery is a query, not a motion. Filling that gap would mean widening the frozen
            // contract, which was explicitly declined; see docs/C4_ACTION_CONTRACT.md section 8.
            "go_to" -> throw UnsupportedActionException(
                "UNSUPPORTED_ACTION: go_to has no RobotAction equivalent in this round")
            "report_battery" -> throw UnsupportedActionException(
                "UNSUPPORTED_ACTION: report_battery is a query, not an executable action, in this round")
            else -> throw IllegalArgumentException("Unknown canonical action: $name")
        }
        require(action.invalid() == null) { "Outside executable envelope: ${action.invalid()}" }
        return action
    }
}

/**
 * A recognised C4 verb that this round refuses on purpose, as opposed to a malformed or unknown one.
 *
 * Callers can distinguish "I do not know that verb" (a plain [IllegalArgumentException]) from "I know it
 * and will not run it", which is what lets an operator see a capability gap rather than a typo.
 */
class UnsupportedActionException(message: String) : IllegalArgumentException(message)
