package dev.mibot.core.link

import com.google.gson.JsonParser
import dev.mibot.core.ble.EspBleProtocol
import kotlin.math.abs

/** Count completion is encoder evidence only; no metre, pose or mechanical-stop claim. */
data class EspCountGoalFeedback(
    val reply: EspBleProtocol.CommandReply, val available: Boolean,
    val session: Long, val epoch: Long, val sequence: Long,
    val state: String, val reason: String, val delta: List<Int>, val progress: List<Int>,
) {
    fun completedFor(boot: Long, session: Long, epoch: Long, sequence: Long, expected: List<Int>): Boolean =
        reply.boot == boot && this.session == session && this.epoch == epoch && this.sequence == sequence &&
            state == "COMPLETED" && reason == "ENCODER_SETTLED" && expected == delta &&
            delta.zip(progress).all { (target, measured) -> abs(target - measured) <= 4 }

    companion object {
        fun parse(bytes: ByteArray): EspCountGoalFeedback? = runCatching {
            val reply = requireNotNull(EspBleProtocol.commandReply(bytes))
            require(reply.ok && reply.result == "GOALSTATUS")
            val obj = JsonParser.parseString(bytes.toString(Charsets.UTF_8)).asJsonObject
            val available = obj.get("available").asJsonPrimitive.also { require(it.isBoolean) }.asBoolean
            val goal = obj.getAsJsonObject("goal")
            fun number(key: String): Long = goal.get(key).asJsonPrimitive.let {
                require(it.isNumber && it.asString.matches(Regex("[0-9]+")))
                it.asString.toLong().also { value -> require(value in 0..Int.MAX_VALUE.toLong()) }
            }
            fun text(key: String): String = goal.get(key).asJsonPrimitive.let {
                require(it.isString && it.asString.matches(Regex("[A-Z_]{1,32}"))); it.asString
            }
            fun counts(key: String, range: IntRange): List<Int> = goal.getAsJsonArray(key).also {
                require(it.size() == 4)
            }.map {
                require(it.isJsonPrimitive && it.asJsonPrimitive.isNumber && it.asString.matches(Regex("-?[0-9]+")))
                it.asString.toLong().also { value -> require(value in range.first.toLong()..range.last.toLong()) }.toInt()
            }
            val state = text("state")
            require(state in setOf("IDLE", "RUNNING", "SETTLING", "COMPLETED", "CANCELLED", "FAULT"))
            EspCountGoalFeedback(reply, available, number("session"), number("epoch"), number("seq"),
                state, text("reason"), counts("delta", -20000..20000), counts("progress", -20020..20020))
                .also { if (state != "IDLE") require(it.session > 0 && it.epoch > 0 && it.sequence > 0) }
        }.getOrNull()
    }
}
