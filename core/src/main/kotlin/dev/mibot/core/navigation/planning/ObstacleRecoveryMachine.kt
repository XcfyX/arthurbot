package dev.mibot.core.navigation.planning

/**
 * Implements the agreed local-avoidance escalation:
 *
 *     [CLEAR] --blocked--> [BLOCKED] --timeout--> [REPLANNING]
 *                            ^                         |
 *                            |---- failure, retries left
 *                            |                         v
 *                            +--------------- [REPLANNED] --still blocked--> back to BLOCKED
 *
 * After `maxReplans` failed attempts the machine reports [RecoveryState.STUCK]
 * once and stays there until [reset]. It never issues motion itself: every
 * action is a suggestion for the caller, and STOP / watchdog / ARM remain
 * outside this class.
 */
enum class RecoveryState { CLEAR, BLOCKED, REPLANNING, REPLANNED, STUCK }

enum class RecoveryAction {
    /** Nothing to do; keep following the current path. */
    NONE,
    /** Stop advancing along the path and wait for the timeout, then replan. */
    HOLD,
    /** Call the replan strategy now and feed the outcome back with [onReplan]. */
    REPLAN,
    /** Local avoidance exhausted: report the blockage upward and stay stopped. */
    REPORT_STUCK,
    /** A usable path exists again; resume executing it. */
    RESUME,
}

data class RecoveryConfig(
    /** How long a persistent blockage is tolerated before the first replan. */
    val blockedTimeoutMs: Long = 1_200,
    /** Retry spacing after a failed replan. */
    val replanCooldownMs: Long = 500,
    /** Maximum replan attempts per blocked episode. */
    val maxReplans: Int = 3,
)

data class RecoveryStatus(
    val state: RecoveryState,
    val action: RecoveryAction,
    val replansAttempted: Int,
    val blockedSinceMs: Long?,
    val lastPath: List<PlannedWaypoint>?,
    val reason: String,
)

class ObstacleRecoveryMachine(private val config: RecoveryConfig = RecoveryConfig()) {

    var status: RecoveryStatus = RecoveryStatus(
        state = RecoveryState.CLEAR,
        action = RecoveryAction.NONE,
        replansAttempted = 0,
        blockedSinceMs = null,
        lastPath = null,
        reason = "",
    )
        private set

    val isStuck: Boolean get() = status.state == RecoveryState.STUCK

    /**
     * Feed the newest blockage report. A report that is not [BlockageStatus.OK]
     * (no sweep / stale / lidar off) never clears or creates a blockage; it
     * only records the reason so an operator can tell "clear" from "no data".
     */
    fun observe(report: BlockageReport, nowMs: Long): RecoveryStatus {
        when (status.state) {
            RecoveryState.STUCK -> {
                status = status.copy(
                    action = RecoveryAction.NONE,
                    reason = "STUCK 需 reset 后才能恢复：${status.reason}",
                )
                return status
            }
            RecoveryState.REPLANNING -> {
                status = status.copy(action = RecoveryAction.HOLD)
                return status
            }
            else -> Unit
        }

        if (report.status != BlockageStatus.OK) {
            // No trustworthy measurement: keep the current phase unchanged.
            status = status.copy(
                action = if (status.state == RecoveryState.BLOCKED) RecoveryAction.HOLD else RecoveryAction.NONE,
                reason = "雷达不可用：${report.status}",
            )
            return status
        }

        status = if (report.detected) {
            when (status.state) {
                RecoveryState.CLEAR -> status.copy(
                    state = RecoveryState.BLOCKED,
                    action = RecoveryAction.HOLD,
                    blockedSinceMs = nowMs,
                    lastPath = null,
                    reason = "雷达在期望方向 ${formatM(report.nearestRangeM)} m 处检测到阻挡",
                )
                RecoveryState.BLOCKED -> status.copy(action = RecoveryAction.HOLD)
                RecoveryState.REPLANNED -> status.copy(
                    state = RecoveryState.BLOCKED,
                    action = RecoveryAction.HOLD,
                    blockedSinceMs = nowMs,
                    reason = "重规划后仍有阻挡",
                )
                else -> status
            }
        } else {
            when (status.state) {
                RecoveryState.BLOCKED, RecoveryState.REPLANNED -> status.copy(
                    state = RecoveryState.CLEAR,
                    action = RecoveryAction.RESUME,
                    blockedSinceMs = null,
                    replansAttempted = 0,
                    reason = "阻挡解除",
                )
                else -> status.copy(action = RecoveryAction.NONE)
            }
        }
        return status
    }

    /**
     * Advance time. Only [RecoveryState.BLOCKED] reacts: once the timeout has
     * elapsed it asks for a replan, or reports STUCK when attempts are used up.
     */
    fun tick(nowMs: Long): RecoveryStatus {
        if (status.state != RecoveryState.BLOCKED) return status.copy(action = RecoveryAction.NONE)
        val since = status.blockedSinceMs ?: return status.copy(action = RecoveryAction.HOLD)
        // First replan waits out the full blocked timeout; retries wait the shorter cooldown.
        val requiredMs =
            if (status.replansAttempted > 0) config.replanCooldownMs else config.blockedTimeoutMs
        val elapsed = nowMs - since
        if (elapsed < requiredMs) return status.copy(action = RecoveryAction.HOLD)

        if (config.maxReplans <= 0 || status.replansAttempted >= config.maxReplans) {
            status = status.copy(
                state = RecoveryState.STUCK,
                action = RecoveryAction.REPORT_STUCK,
                reason = "重规划次数已用尽（${status.replansAttempted}/${config.maxReplans}）",
            )
            return status
        }
        status = status.copy(
            state = RecoveryState.REPLANNING,
            action = RecoveryAction.REPLAN,
            replansAttempted = status.replansAttempted + 1,
            reason = "受阻 ${elapsed} ms，发起第 ${status.replansAttempted + 1} 次重规划",
        )
        return status
    }

    /**
     * Feed a replan outcome. Ignored unless the machine is currently
     * [RecoveryState.REPLANNING]; a stale outcome cannot resurrect a cleared
     * episode.
     */
    fun onReplan(outcome: LocalReplanOutcome, nowMs: Long): RecoveryStatus {
        if (status.state != RecoveryState.REPLANNING) return status

        return when (outcome) {
            is LocalReplanOutcome.Replanned -> {
                status = status.copy(
                    state = RecoveryState.REPLANNED,
                    action = RecoveryAction.RESUME,
                    blockedSinceMs = null,
                    lastPath = outcome.path,
                    reason = "重规划成功（${outcome.strategyId}，注入 ${outcome.injectedCells} 个动态障碍格）",
                )
                status
            }
            is LocalReplanOutcome.Failed -> {
                if (status.replansAttempted >= config.maxReplans) {
                    status = status.copy(
                        state = RecoveryState.STUCK,
                        action = RecoveryAction.REPORT_STUCK,
                        reason = "重规划失败：${outcome.code} ${outcome.detail}",
                    )
                } else {
                    status = status.copy(
                        state = RecoveryState.BLOCKED,
                        action = RecoveryAction.HOLD,
                        blockedSinceMs = nowMs,
                        reason = "重规划失败（${outcome.code}），冷却 ${config.replanCooldownMs} ms 后重试",
                    )
                }
                status
            }
        }
    }

    /** Explicit recovery after a STUCK report has been delivered upward. */
    fun reset(): RecoveryStatus {
        status = RecoveryStatus(
            state = RecoveryState.CLEAR,
            action = RecoveryAction.NONE,
            replansAttempted = 0,
            blockedSinceMs = null,
            lastPath = null,
            reason = "手动复位",
        )
        return status
    }

    private fun formatM(value: Double): String =
        if (value.isFinite()) String.format(java.util.Locale.ROOT, "%.2f", value) else "未知"
}
