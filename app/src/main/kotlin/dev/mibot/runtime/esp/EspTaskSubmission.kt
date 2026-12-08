package dev.mibot.runtime.esp

/** A finite task is never retried based on a transport timeout or a missing commit ACK. */
enum class EspTaskSubmissionState { ACCEPTED, REJECTED, UNKNOWN }

data class EspTaskSubmission(
    val state: EspTaskSubmissionState,
    val taskId: Int?,
    val boot: Long?,
    val transport: String,
    val reason: String,
) {
    val accepted: Boolean get() = state == EspTaskSubmissionState.ACCEPTED

    fun displayText(): String = when (state) {
        EspTaskSubmissionState.ACCEPTED -> "任务 ${taskId ?: "?"} · ESP 已接受（${transport}，${reason}）"
        EspTaskSubmissionState.REJECTED -> "任务 ${taskId ?: "?"} · ESP 拒绝：${reason}"
        EspTaskSubmissionState.UNKNOWN -> "任务 ${taskId ?: "?"} · 提交结果未知：${reason}，请按任务 ID 查询"
    }

    companion object {
        fun parseId(command: String): Int? {
            val words = command.trim().split(' ').filter { it.isNotEmpty() }
            if (words.isEmpty() || words.first() !in setOf("MOVE", "ROT", "ARC", "TASK")) return null
            val token = if (words.first() == "TASK") words.getOrNull(1) else words.lastOrNull()
            return token?.toIntOrNull()?.takeIf { it > 0 }
        }
    }
}
