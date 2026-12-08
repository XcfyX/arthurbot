package dev.mibot.runtime.remote

/**
 * Submission gate for remote `FINITE_GOAL` editor.
 *
 * The button used to read `armed` as if it were the STOP latch: a latched or faulty ESP reports
 * `armed=false`, so exactly when the robot must not take a task the button stayed enabled. The
 * gate now refuses on the real safety facts and on a submission that has not settled yet, and the
 * [SubmitInFlight] guard rejects a second tap that arrives before recomposition disables the
 * button.
 */
internal object RemoteFiniteGoalGate {
    data class Inputs(
        val activeLink: String,
        val telemetryFresh: Boolean,
        val goalActive: Boolean,
        val stopLatched: Boolean,
        val fault: Boolean,
        val armed: Boolean,
        val parametersValid: Boolean,
        val inFlight: Boolean,
    )

    fun refusal(inputs: Inputs): String? = when {
        inputs.activeLink == "NONE" -> "未连接 Host"
        !inputs.telemetryFresh -> "ESP 遥测未就绪"
        inputs.stopLatched -> "ESP 急停锁存中，先解除再提交"
        inputs.fault -> "ESP 故障中"
        inputs.goalActive -> "ESP 任务执行中"
        // `EspTaskLinkStatus.readyToSubmit` requires `!armed`: a live manual press owns the
        // motors, so the ESP would reject the task anyway.
        inputs.armed -> "ESP 已 ARM / 手控占用中"
        inputs.inFlight -> "上一任务尚未结算"
        !inputs.parametersValid -> "任务参数不完整或超出编码上限"
        else -> null
    }

    fun enabled(inputs: Inputs): Boolean = refusal(inputs) == null
}

/** Bounds a submit until an ACK (or control error) settles it, then expires so a lost ACK cannot lock the console. */
internal class SubmitInFlight(private val settleTimeoutMs: Long = 5_000L) {
    private var startedAtMs: Long? = null

    fun tryBegin(nowMs: Long): Boolean {
        if (isInFlight(nowMs)) return false
        startedAtMs = nowMs
        return true
    }

    fun isInFlight(nowMs: Long): Boolean {
        val started = startedAtMs ?: return false
        if (nowMs - started >= settleTimeoutMs) {
            startedAtMs = null
            return false
        }
        return true
    }

    fun settle() {
        startedAtMs = null
    }
}
