package dev.mibot.core.vision

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonPrimitive
import com.google.gson.Strictness
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import dev.mibot.core.state.Direction
import java.io.StringReader

/**
 * Canonical visual-observation commands.
 *
 * The frozen skill vocabulary already declares `look`, `look_direction`, `detect_person` and
 * `detect_object`, but the runtime hard-rejects all four because there was no way to actually
 * perform a fresh observation — `Skill.Inspect` only re-reads whatever snapshot happened to exist.
 * With [ObservationService] in place those four skills become genuinely implementable, so this file
 * parses them into a request the runtime can execute.
 *
 * Deliberate design choices:
 *  - Parsing is strict, mirroring `CanonicalDecisionJson`: unknown fields, wrong types, duplicate
 *    keys and out-of-range values are all rejected. A malformed model response must never be
 *    coerced into "look somewhere" by guessing.
 *  - Parsing grants **no execution authority**. The caller still routes through the observation
 *    service, which enforces rate limits, deadlines and freshness.
 *  - This type is separate from `CanonicalDecision` on purpose: that class is the Leader-owned
 *    canonical contract, and this is an additive adapter that does not modify it.
 */
sealed interface VisionCommand {
    /** `look` — observe whatever the camera currently covers. */
    data object Look : VisionCommand

    /** `look_direction` — observe toward a named direction. */
    data class LookDirection(val direction: Direction) : VisionCommand

    /** `detect_person` — look for people in the current view. */
    data object DetectPerson : VisionCommand

    /** `detect_object` — look for a named object class. */
    data class DetectObject(val objectName: String) : VisionCommand
}

/** The observation target this command corresponds to. Pure mapping, no side effects. */
fun VisionCommand.target(): ObservationTarget = when (this) {
    VisionCommand.Look -> ObservationTarget.Current
    is VisionCommand.LookDirection -> ObservationTarget.Directional(direction)
    VisionCommand.DetectPerson -> ObservationTarget.Named("person")
    is VisionCommand.DetectObject -> ObservationTarget.Named(objectName)
}

/**
 * Skills this adapter is responsible for. Kept explicit so a future vocabulary change cannot
 * silently widen what gets routed here.
 */
val VISION_SKILL_NAMES: Set<String> = setOf("look", "look_direction", "detect_person", "detect_object")

object VisionCommandJson {
    /** Direction words the model may emit, mapped to camera-space buckets. */
    private val directions = mapOf(
        "left" to Direction.LEFT,
        "right" to Direction.RIGHT,
        "front" to Direction.CENTER,
        "center" to Direction.CENTER,
        "centre" to Direction.CENTER,
    )

    /**
     * Decode a canonical response *only if* it is a visual observation command.
     *
     * @return the command, or null when the payload is not a visual act. Throws
     *   [IllegalArgumentException] on a payload that claims to be one of these skills but is
     *   malformed — a silent null there would let a broken response look like "the model chose not
     *   to look". JSON syntax errors are normalised to the same type so callers need one catch.
     */
    fun decodeOrNull(text: String): VisionCommand? {
        require(text.length <= 4096) { "Canonical response too long" }
        val root = try {
            JsonReader(StringReader(text)).use { reader ->
                reader.strictness = Strictness.STRICT
                // Only the root object's `steps` field may hold an array; nested objects keep the original
                // object/primitive-only shape.
                val result = readObject(reader, 0, arraysAllowed = true)
                require(reader.peek() == JsonToken.END_DOCUMENT) { "Trailing data" }
                result
            }
        } catch (e: IllegalArgumentException) {
            throw e
        } catch (e: Exception) {
            // Gson signals malformed syntax with an IOException subclass; unify the failure type.
            throw IllegalArgumentException("Malformed canonical JSON: ${e.javaClass.simpleName}", e)
        }
        if (string(root, "mode") != "act") return null
        // canonical v1.1/v1.2 also spell an action as a `steps` array, and the v1.2 grammar's product model
        // emits the one-step form even for a single action. A one-step array is therefore the same command
        // this adapter reads from `action`; a longer array is an ordered plan that no single [VisionCommand]
        // can represent, so it is not this adapter's to run and resolves to null (the sequence reader owns
        // it). The step shape is still checked exactly like the `action` form, so nothing is relaxed.
        val steps = root.get("steps")
        if (steps != null) {
            require(!root.has("action")) { "act carries exactly one of action/steps" }
            require(root.keySet() == setOf("mode", "steps")) { "Unknown fields" }
            require(steps is JsonArray && steps.size() in 1..MAX_STEPS) { "steps must be 1..$MAX_STEPS" }
            return steps.map { element ->
                require(element is JsonObject) { "Step must be an object" }
                decodeAction(element)
            }.singleOrNull()
        }
        val action = root.get("action")
        require(action is JsonObject) { "Invalid action shape" }
        return decodeAction(action)
    }

    /** The six-step bound of canonical v1.1/v1.2; decoding a longer `steps` array is not this adapter's job. */
    private const val MAX_STEPS = 6

    /**
     * One canonical action (`{"skill":…,"args":…}`) → the vision command it names, or null for an action
     * this adapter does not own. Shape and argument checks are the pre-existing strict ones.
     */
    private fun decodeAction(action: JsonObject): VisionCommand? {
        require(action.keySet() == setOf("skill", "args")) { "Invalid action shape" }
        val skill = string(action, "skill")
        if (skill !in VISION_SKILL_NAMES) return null
        val args = action.get("args")
        require(args is JsonObject) { "Args must be an object" }
        return when (skill) {
            "look", "detect_person" -> {
                require(args.keySet().isEmpty()) { "$skill takes no arguments" }
                if (skill == "look") VisionCommand.Look else VisionCommand.DetectPerson
            }
            "look_direction" -> {
                require(args.keySet() == setOf("direction")) { "look_direction requires only 'direction'" }
                val raw = string(args, "direction").lowercase()
                val direction = directions[raw] ?: throw IllegalArgumentException("Unknown direction: $raw")
                VisionCommand.LookDirection(direction)
            }
            else -> {
                require(args.keySet() == setOf("object_name")) { "detect_object requires only 'object_name'" }
                val name = string(args, "object_name")
                require(name.isNotBlank() && name.length <= 100) { "object_name must be 1-100 characters" }
                VisionCommand.DetectObject(name)
            }
        }
    }

    private fun string(obj: JsonObject, key: String): String {
        val value = obj.get(key)
        require(value is JsonPrimitive && value.isString) { "String required: $key" }
        return value.asString
    }

    private fun readObject(reader: JsonReader, depth: Int, arraysAllowed: Boolean = false): JsonObject {
        require(depth <= 2) { "Excessive nesting" }
        val result = JsonObject()
        reader.beginObject()
        while (reader.hasNext()) {
            val key = reader.nextName()
            require(!result.has(key)) { "Duplicate key" }
            // canonical v1.1/v1.2 `steps` is the one legal array; every other field is unchanged.
            result.add(key, readValue(reader, depth + 1, allowArray = arraysAllowed && key == "steps"))
        }
        reader.endObject()
        return result
    }

    /**
     * One parsed JSON value. An array is only accepted where [allowArray] says so (the root `steps`
     * field), and its elements are read with arrays forbidden so `steps` cannot nest.
     */
    private fun readValue(reader: JsonReader, depth: Int, allowArray: Boolean): JsonElement =
        when (reader.peek()) {
            JsonToken.BEGIN_OBJECT -> readObject(reader, depth)
            JsonToken.BEGIN_ARRAY -> {
                require(allowArray) { "Unexpected JSON type" }
                val array = JsonArray()
                reader.beginArray()
                while (reader.hasNext()) array.add(readValue(reader, depth, allowArray = false))
                reader.endArray()
                array
            }
            JsonToken.STRING -> JsonPrimitive(reader.nextString())
            JsonToken.NUMBER -> JsonPrimitive(reader.nextString().toBigDecimal())
            else -> throw IllegalArgumentException("Unexpected JSON type")
        }
}
