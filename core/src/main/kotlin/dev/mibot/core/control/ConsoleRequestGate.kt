package dev.mibot.core.control

import dev.mibot.core.rules.RuleEngine
import dev.mibot.core.state.WorldState

/** Console admission only; Runtime remains the sole execution and safety authority. */
object ConsoleRequestGate {
    enum class Result { ALLOW, STOP, EMPTY, TOO_LONG, BACKGROUND, BUSY, PREPARING, LOCAL_UNAVAILABLE }
    private val rules = RuleEngine()
    fun evaluate(text: String, world: WorldState, localWanted: Boolean, localEnabled: Boolean,
                 preparing: Boolean, foreground: Boolean = true): Result = when {
        rules.isStop(text) -> Result.STOP
        text.isBlank() -> Result.EMPTY
        text.trim().length > 240 -> Result.TOO_LONG
        !foreground -> Result.BACKGROUND
        rules.match(text, world) != null -> Result.ALLOW // Battery/safety/rules never depend on a model.
        preparing -> Result.PREPARING
        localWanted && !localEnabled -> Result.LOCAL_UNAVAILABLE // Never silently replace requested Qwen with Mock.
        world.task.currentTask != null -> Result.BUSY
        else -> Result.ALLOW
    }
}
