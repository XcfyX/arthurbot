package dev.mibot.core.brain

import com.google.gson.JsonObject
import com.google.gson.JsonPrimitive
import com.google.gson.Strictness
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import dev.mibot.core.skills.Skill
import dev.mibot.core.state.BodyType
import dev.mibot.core.state.WorldState
import java.io.StringReader
import kotlin.math.PI

/** Frozen canonical v1, not RobotAction JSON. Parsing grants no execution authority. */
class CanonicalDecision internal constructor(val mode: String, val text: String? = null, val skill: String? = null,
    private val args: JsonObject = JsonObject()) {
    /** Raw canonical-v1 fields for the Brain→C4 translation hop; reading them grants no authority. */
    val argsJson: JsonObject get() = args
    companion object {
        val unsupportedObservationSkills = setOf("look", "look_direction", "detect_person", "detect_object")
        private val explicitInvocation = Regex("^\\s*(?:请\\s*)?调用\\s*(${unsupportedObservationSkills.joinToString("|")})(?![A-Za-z0-9_])")
        // Only an explicit canonical invocation, never mentions in an information question.
        fun explicitlyUnsupported(input: String): String? = explicitInvocation.find(input)?.groupValues?.get(1)
    }
    /**
     * Capability intersection only; Runtime/SkillExecutor still validate every execution.
     * [runtimeIndex] counts actions already executed this turn; a positive value means the accepted
     * proposal would repeat itself, which canonical v1 has no representation for, so it is refused.
     */
    fun action(world: WorldState, runtimeIndex: Int = 0): Skill {
        require(mode == "act")
        require(skill !in unsupportedObservationSkills) { "UNSUPPORTED canonical capability: $skill" }
        // A second action after an accepted one would repeat this turn's proposal; canonical v1 cannot
        // express a sequence, so it is refused rather than executed twice.
        require(runtimeIndex <= 0) { "REPEATED_PROPOSAL" }
        // canonical v1.3：云台四件 + observe_scene。名字与参数面都和注册表一致，投影成独立的 Skill；
        // 它们不是底盘运动（不要求 MockBody），也不在此处判断"云台是否接线"——那是执行层要带原因报的事。
        val canonicalSkill = skill
        if (canonicalSkill != null && CanonicalV13.handles(canonicalSkill)) {
            return CanonicalV13.action(canonicalSkill, args)
        }
        fun mock() { require(world.body.bodyType == BodyType.MOCK && world.body.pose.simulated) { "PHYSICAL_DISABLED" } }
        fun integer(key: String) = args.getAsJsonPrimitive(key).asBigDecimal.intValueExact()
        return when (skill) {
            "stop" -> Skill.Stop
            "report_battery" -> Skill.ReportBattery
            "wait" -> Skill.Wait(integer("seconds").also { require(it <= 60) { "Runtime wait limit is 60s" } } * 1000L)
            "move_forward", "move_backward" -> {
                mock()
                val cm = integer("distance_cm").also { require(it <= 100) { "Runtime distance limit is 100cm" } }
                Skill.Move(cm / 100.0 * if (skill == "move_backward") -1 else 1, .15)
            }
            "rotate" -> {
                mock()
                val angle = integer("angle_deg").also { require(it != 0) { "Zero rotation unsupported" } }
                Skill.Rotate(-angle * PI / 180.0)
            }
            "go_to" -> {
                mock()
                val name = args.get("location").asString
                Skill.GoTo(world.navigation.lastKnownTargets.mapNotNull { it.location }.distinct()
                    .singleOrNull { it.name == name && it.simulated } ?: error("Unknown simulated location"))
            }
            // canonical v1.2 extension skills: project onto the existing Skill values (Skills.kt).
            // Movement/navigation extensions keep the frozen mock-body policy, exactly like go_to.
            "explore" -> { mock(); Skill.Explore }
            "inspect" -> Skill.Inspect
            "speak" -> Skill.Speak(args.get("text").asString)
            "back_away" -> {
                mock()
                val cm = integer("distance_cm").also { require(it in 1..30) { "Runtime back_away limit is 30cm" } }
                Skill.BackAway(cm / 100.0)
            }
            "rotate_to" -> {
                mock()
                // heading_deg is an absolute CCW-positive heading, matching odom headingDeg (-180..180].
                Skill.RotateTo(integer("heading_deg") * PI / 180.0)
            }
            "approach" -> { mock(); Skill.Approach(args.get("target_id").asString) }
            "follow" -> { mock(); Skill.Follow(args.get("target_id").asString) }
            "search" -> { mock(); Skill.Search(args.get("target_id").asString) }
            // Existing Inspect reads a snapshot; it does not implement canonical fresh observation.
            else -> error("UNSUPPORTED canonical capability: $skill")
        }
    }
}

object CanonicalDecisionJson {
    private val parameters = mapOf("stop" to null, "move_forward" to "distance_cm", "move_backward" to "distance_cm",
        "rotate" to "angle_deg", "look" to null, "look_direction" to "direction", "detect_person" to null,
        "detect_object" to "object_name", "go_to" to "location", "wait" to "seconds", "report_battery" to null)

    /**
     * canonical v1.2 (feat/brain-v2-protocol): the eight extension skills that already exist as
     * [Skill] values (Skills.kt / BrainRequest.availableSkills) and are now first-class canonical
     * citizens. Ranges mirror the real validators: speak <=500 chars (ExecutionValidator "语音文本
     * 过长"), back_away 1..30cm (Skill.BackAway 0.01..0.3 m), rotate_to ±180° (Skill.RotateTo ±pi),
     * approach/follow/search target_id <=100 chars (validTarget). Movement/navigation extensions keep
     * the frozen mock-body policy in [CanonicalDecision.action]; speak/inspect are software actions.
     */
    private val extensionParameters = mapOf(
        "explore" to null, "inspect" to null, "speak" to "text",
        "back_away" to "distance_cm", "rotate_to" to "heading_deg",
        "approach" to "target_id", "follow" to "target_id", "search" to "target_id")

    /**
     * [vocabulary] selects the accepted skill set only; the v1/v1.2 field sets, ranges and modes stay
     * frozen and byte-compatible. A default of [CanonicalVocabulary.V12] means every existing caller
     * (including the v1 and v1.2 fixtures) decodes exactly as before.
     *
     * B3-13 follow-up: a fractional or overflowing number reaches `BigDecimal.intValueExact()` below, which
     * throws [ArithmeticException] — neither an IllegalArgument nor an IllegalState. That type is normalised
     * to [IllegalArgumentException] here, at the one source every caller shares, so an entry whose catch
     * chain names only the documented parse types (e.g. [BrainCanonicalBridge.translate]) cannot miss it.
     * The range checks below still reject the payload; nothing is accepted that was not accepted before.
     */
    fun decode(text: String, vocabulary: CanonicalVocabulary = CanonicalVocabulary.V12): CanonicalDecision = try {
        decodeStrict(text, vocabulary)
    } catch (e: ArithmeticException) {
        throw IllegalArgumentException(e.message ?: "Malformed canonical payload", e)
    }

    private fun decodeStrict(text: String, vocabulary: CanonicalVocabulary): CanonicalDecision {
        require(text.length <= 4096) { "Canonical response too long" }
        val root = JsonReader(StringReader(text)).use { reader ->
            reader.strictness = Strictness.STRICT
            val result = readObject(reader, 0)
            require(reader.peek() == JsonToken.END_DOCUMENT) { "Trailing data" }
            result
        }
        fun string(obj: JsonObject, key: String): String {
            val value = obj.get(key)
            require(value is JsonPrimitive && value.isString) { "String required: $key" }
            return value.asString
        }
        val mode = string(root, "mode")
        if (mode != "act") {
            val key = when (mode) { "reply" -> "say"; "clarify" -> "question"; "escalate" -> "reason"; "noop" -> null; else -> error("Unknown mode") }
            require(root.keySet() == listOfNotNull("mode", key).toSet()) { "Unknown/missing fields" }
            val message = key?.let { string(root, it).also { v -> require(v.isNotBlank() && v.length <= 1000) } }
            return CanonicalDecision(mode, message)
        }
        require(root.keySet() == setOf("mode", "action"))
        val action = root.get("action")
        require(action is JsonObject && action.keySet() == setOf("skill", "args"))
        val skill = string(action, "skill")
        if (vocabulary.isV13) {
            // v1.3 正式退役的四个观测名：在 v1.3 载荷里是未知技能，不是"暂不支持"。
            require(skill !in CanonicalV13.RETIRED_OBSERVATION_SKILLS) { "Unknown skill" }
            if (CanonicalV13.handles(skill)) {
                val args = action.get("args")
                require(args is JsonObject) { "Invalid args" }
                // 单一 schema 源：参数由注册表判，这里不复制第二份范围表。
                CanonicalV13.validate(skill, CanonicalV13.arguments(args))?.let { error("Invalid args: $it") }
                return CanonicalDecision(mode, skill = skill, args = args)
            }
        }
        // "词表内但无参"与"词表外"是两回事：stop/look/explore 等的参数值是 null（无参），不是未知技能。
        val hasFrozen = parameters.containsKey(skill)
        val hasExtension = extensionParameters.containsKey(skill)
        require(hasFrozen || hasExtension) { "Unknown skill" }
        val spec = if (hasFrozen) parameters[skill] else extensionParameters[skill]
        val args = action.get("args")
        require(args is JsonObject && args.keySet() == listOfNotNull(spec).toSet()) { "Invalid args" }
        spec?.let { key ->
            when (key) {
                "distance_cm" -> {
                    val value = args.get(key)
                    require(value is JsonPrimitive && value.isNumber)
                    val integer = value.asBigDecimal.intValueExact()
                    // back_away carries the tighter 0.01–0.3 m envelope of Skill.BackAway (Skills.kt).
                    val range = if (skill == "back_away") 1..30 else 1..200
                    require(integer in range) { "Out of contract range" }
                }
                "angle_deg", "heading_deg" -> {
                    val value = args.get(key)
                    require(value is JsonPrimitive && value.isNumber)
                    val integer = value.asBigDecimal.intValueExact()
                    require(integer in -180..180) { "Out of contract range" }
                }
                "seconds" -> {
                    val value = args.get(key)
                    require(value is JsonPrimitive && value.isNumber)
                    val integer = value.asBigDecimal.intValueExact()
                    require(integer in 1..120) { "Out of contract range" }
                }
                "text" -> {
                    val value = string(args, key)
                    // Skill.Speak's own ceiling (ExecutionValidator: "语音文本过长").
                    require(value.isNotBlank() && value.length <= 500) { "Out of contract range" }
                }
                else -> {
                    val value = string(args, key)
                    require(value.isNotBlank() && value.length <= 100)
                    if (key == "direction") require(value in setOf("left", "right", "front"))
                    if (key == "location") require(value in setOf("客厅", "卧室", "厨房", "充电站", "门口"))
                }
            }
        }
        return CanonicalDecision(mode, skill = skill, args = args)
    }

    private fun readObject(reader: JsonReader, depth: Int): JsonObject {
        require(depth <= 2) { "Excessive nesting" }
        val result = JsonObject()
        reader.beginObject()
        while (reader.hasNext()) {
            val key = reader.nextName()
            require(!result.has(key)) { "Duplicate key" }
            result.add(key, when (reader.peek()) {
                JsonToken.BEGIN_OBJECT -> readObject(reader, depth + 1)
                JsonToken.STRING -> JsonPrimitive(reader.nextString())
                JsonToken.NUMBER -> JsonPrimitive(reader.nextString().toBigDecimal())
                // canonical v1.3: BOOLEAN is a legal argument type (the registry has BOOLEAN params);
                // without it any boolean argument was a parse error instead of a schema verdict.
                JsonToken.BOOLEAN -> JsonPrimitive(reader.nextBoolean())
                else -> error("Unexpected JSON type")
            })
        }
        reader.endObject()
        return result
    }
}
