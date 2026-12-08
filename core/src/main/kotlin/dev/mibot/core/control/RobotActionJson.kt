package dev.mibot.core.control

import com.google.gson.JsonObject
import com.google.gson.JsonPrimitive
import com.google.gson.Strictness
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import dev.mibot.core.state.FaceExpression
import java.io.StringReader

/** v1 flat JSON. Reject duplicate/unknown keys, coercion, nesting and trailing data. */
object RobotActionJson {
    private const val MAX_JSON_CHARS = 4096
    /** JSON integer literal: an optional minus followed by digits, no fraction, no exponent. */
    private val INTEGER_LITERAL = Regex("-?(?:0|[1-9][0-9]*)")

    fun decode(json: String): RobotAction = try {
        require(json.length <= MAX_JSON_CHARS)
        val fields = mutableMapOf<String, JsonPrimitive>()
        // Raw number literals are kept so integer fields can reject 10.0 / 1e1 instead of losing that distinction.
        val literals = mutableMapOf<String, String>()
        JsonReader(StringReader(json)).use { reader ->
            reader.strictness = Strictness.STRICT
            reader.beginObject()
            while (reader.hasNext()) {
                val key = reader.nextName()
                require(key !in fields)
                fields[key] = when (reader.peek()) {
                    JsonToken.STRING -> JsonPrimitive(reader.nextString())
                    JsonToken.NUMBER -> reader.nextString().also { literals[key] = it }.let { JsonPrimitive(it.toBigDecimal()) }
                    else -> error("Primitive string/number required")
                }
            }
            reader.endObject()
            require(reader.peek() == JsonToken.END_DOCUMENT)
        }
        fun string(key: String): String { val v = fields.getValue(key); require(v.isString); return v.asString }
        fun number(key: String): Double { val v = fields.getValue(key); require(v.isNumber); return v.asDouble.also { require(it.isFinite()) } }
        fun integer(key: String): Long {
            val v = fields.getValue(key)
            require(v.isNumber && literals.getValue(key).matches(INTEGER_LITERAL))
            return v.asBigDecimal.longValueExact()
        }
        require(integer("version") == 1L)
        val action = when (string("type")) {
            "STOP" -> RobotAction.Stop
            "MOVE" -> RobotAction.Move(number("distanceM"), number("speedMps"))
            "TURN" -> RobotAction.Turn(number("angleRad"))
            "LOOK_AT" -> RobotAction.LookAt(number("x"), number("y"), integer("holdMs"))
            "HEAD_MOVE" -> RobotAction.HeadMove(number("panRad"), number("tiltRad"))
            "SET_EXPRESSION" -> RobotAction.SetExpression(FaceExpression.valueOf(string("expression")), integer("holdMs"))
            "SPEAK" -> RobotAction.Speak(string("text"))
            "WAIT" -> RobotAction.Wait(integer("durationMs"))
            else -> error("Unknown action")
        }
        require(fields.keys == objectFor(action).keySet())
        require(action.invalid() == null)
        action
    } catch (e: Exception) { throw IllegalArgumentException("Invalid RobotAction JSON", e) }

    fun encode(action: RobotAction): String {
        require(action.invalid() == null)
        return objectFor(action).toString()
    }
    private fun objectFor(action: RobotAction) = JsonObject().apply {
        addProperty("version", 1)
        addProperty("type", when (action) {
            RobotAction.Stop -> "STOP"
            is RobotAction.Move -> "MOVE"
            is RobotAction.Turn -> "TURN"
            is RobotAction.LookAt -> "LOOK_AT"
            is RobotAction.HeadMove -> "HEAD_MOVE"
            is RobotAction.SetExpression -> "SET_EXPRESSION"
            is RobotAction.Speak -> "SPEAK"
            is RobotAction.Wait -> "WAIT"
        })
        when (action) {
            is RobotAction.Move -> { addProperty("distanceM", action.distanceM); addProperty("speedMps", action.speedMps) }
            is RobotAction.Turn -> addProperty("angleRad", action.angleRad)
            is RobotAction.LookAt -> { addProperty("x", action.x); addProperty("y", action.y); addProperty("holdMs", action.holdMs) }
            is RobotAction.HeadMove -> { addProperty("panRad", action.panRad); addProperty("tiltRad", action.tiltRad) }
            is RobotAction.SetExpression -> { addProperty("expression", action.expression.name); addProperty("holdMs", action.holdMs) }
            is RobotAction.Speak -> addProperty("text", action.text)
            is RobotAction.Wait -> addProperty("durationMs", action.durationMs)
            RobotAction.Stop -> Unit
        }
    }
}
