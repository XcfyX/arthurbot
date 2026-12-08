package dev.mibot.runtime.remote

import dev.mibot.host.protocol.AckStatus
import dev.mibot.runtime.esp.EspTaskSubmission
import dev.mibot.runtime.esp.EspTaskSubmissionState

/**
 * Settlement of an asynchronous remote command.
 *
 * A function/action is answered from a coroutine, so the host-side STOP fence has already been
 * passed when the coroutine actually runs. Comparing the runtime motion epoch closes that window
 * without adding a second stop path.
 */
internal object RemoteAsyncCommandFence {
    fun stale(epochAtEntry: Long, currentEpoch: Long): Boolean = currentEpoch != epochAtEntry
}

/**
 * ACK semantics for remote FINITE_GOAL.
 *
 * `UNKNOWN` means "no commit ACK"; the goal may still be running. Mapping it to `FAILED` made a
 * console treat a possibly-live goal as a hard failure and invite a duplicate submission. Keep it
 * non-terminal (`ACCEPTED`) but say explicitly that the result is unknown and must be queried by
 * task id.
 */
internal object RemoteFiniteGoalSettlement {
    fun status(state: EspTaskSubmissionState): AckStatus = when (state) {
        EspTaskSubmissionState.ACCEPTED -> AckStatus.ACCEPTED
        EspTaskSubmissionState.REJECTED -> AckStatus.REJECTED
        EspTaskSubmissionState.UNKNOWN -> AckStatus.ACCEPTED
    }

    fun detail(submission: EspTaskSubmission): String = when (submission.state) {
        EspTaskSubmissionState.ACCEPTED -> submission.displayText()
        EspTaskSubmissionState.REJECTED -> submission.displayText()
        EspTaskSubmissionState.UNKNOWN ->
            "任务 ${submission.taskId ?: "?"} · 提交结果未知（${submission.reason}）；" +
                "请按任务 ID 查询当前状态，勿重复下发"
    }
}
