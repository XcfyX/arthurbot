package dev.mibot.runtime.esp

/**
 * One ESP-owned task/control snapshot. No values are inferred from a successful send() call.
 * available means that a fresh, mode-eligible transport exists; readyToSubmit is stricter.
 */
data class EspTaskLinkStatus(
    val mode: EspControlMode,
    val taskLink: String?,
    val boot: Long?,
    val available: Boolean,
    val readyToSubmit: Boolean,
    val owner: String,
    val fault: Boolean,
    val armed: Boolean,
    val holding: Boolean,
    val stopAcknowledged: Boolean,
    val stopCounter: Long?,
    val stopAck: String,
    val reason: String,
    /**
     * WP-C2 C1 attribution, copied from the selected link's newest STATUS. Null = the firmware or
     * this link did not report it; never inferred from a STOP/send result.
     */
    val firmwareBootId: Long? = null,
    val activeGoalId: Long? = null,
    val lastFinishedGoalId: Long? = null,
    val lastGoalSuccess: Boolean? = null,
    val lastGoalReason: String? = null,
    val lastStopPath: String? = null,
    val lastStopOrigin: String? = null,
    val lastStopDetail: String? = null,
    val estopLatched: Boolean? = null,
)
