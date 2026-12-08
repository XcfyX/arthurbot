package dev.mibot.runtime.navigation

/**
 * The read-only ESP STATUS evidence used by the WP-C2 reconciliation.
 *
 * Every field is nullable on purpose: older firmware (or an older App parser)
 * may simply not report it, and "absent" must stay distinguishable from 0 /
 * "not latched". The reconciler never guesses a value.
 */
internal data class ExploreGoalEvidence(
    /** Firmware C1 random `bootId`; null when the board did not report it (never the encoder boot). */
    val bootId: Long? = null,
    val stopCounter: Long? = null,
    val activeGoalId: Long? = null,
    val lastFinishedGoalId: Long? = null,
    val lastGoalSuccess: Boolean? = null,
    val lastGoalReason: String? = null,
    val lastStopPath: String? = null,
    val lastStopOrigin: String? = null,
    val lastStopDetail: String? = null,
    /** Firmware e-stop latch as reported by STATUS; null = not reported. */
    val estopLatched: Boolean? = null,
)

/** What one reconciliation round concluded. */
internal sealed interface ReconcileVerdict {
    /** The ESP reports the same goal as still active: go back to normal monitoring. */
    data object Active : ReconcileVerdict

    /** The ESP reports the same goal in `lastFinished*`: consume its own result. */
    data class Finished(val success: Boolean, val reason: String) : ReconcileVerdict

    /** A STOP happened (stopCounter jumped or the e-stop is latched): the round is STOPPED. */
    data class StoppedByEsp(val detail: String) : ReconcileVerdict

    /** A terminal reconciliation failure; [code] is the operator-facing reason token. */
    data class Failed(val code: String, val detail: String) : ReconcileVerdict

    /** Confirmed not enqueued while standing still: the same goalId may be retried exactly once. */
    data object NotEnqueued : ReconcileVerdict
}

/**
 * Pure WP-C2 reconciliation classifier.
 *
 * Branch order is fixed by the verdict and must not be reordered: a reboot or a
 * STOP outranks an "active" report, because continuing to monitor a goal the
 * firmware has already dropped would be a blind replay.
 *
 * 1. bootId changed            -> FAILED / ESP_REBOOTED (never continue the round)
 * 2. stopCounter changed or e-stop latched -> STOPPED / ESP_STOP
 * 3. activeGoalId == sent      -> back to monitoring
 * 4. lastFinishedGoalId == sent -> consume the ESP's own result
 * 5. not enqueued and standing still -> retry the same goalId once (caller side)
 * 6. all polls exhausted       -> FAILED / TRANSPORT_LOST (caller side)
 *
 * [classify] returns null while no branch is conclusive (keep polling).
 */
internal object ExploreGoalReconciler {
    const val POLL_INTERVAL_MS = 300L
    const val MAX_POLLS = 5
    const val MAX_RETRIES = 1

    fun classify(
        sentBootId: Long?,
        sentStopCounter: Long?,
        sentGoalId: Int,
        evidence: ExploreGoalEvidence,
        /** Whether the chassis pose has not moved beyond the standing tolerance. */
        poseStill: Boolean,
        /** `found` from the read-only goal query, when it was answered. */
        goalFound: Boolean?,
    ): ReconcileVerdict? {
        // 1. ESP rebooted: the submitted task died with the old boot.
        val boot = evidence.bootId
        if (boot != null && sentBootId != null && boot != sentBootId) {
            return ReconcileVerdict.Failed(
                "ESP_REBOOTED",
                "ESP 启动标识 ${sentBootId.toString()} → $boot，对账目标 $sentGoalId 已随旧启动失效",
            )
        }
        // 2. A STOP happened while we were reconciling.
        val stopCounter = evidence.stopCounter
        if (stopCounter != null && sentStopCounter != null && stopCounter != sentStopCounter) {
            return ReconcileVerdict.StoppedByEsp(
                "stopCounter $sentStopCounter → $stopCounter",
            )
        }
        if (evidence.estopLatched == true) {
            return ReconcileVerdict.StoppedByEsp("ESP 急停锁存${evidence.lastStopPath?.let { " · $it" } ?: ""}")
        }
        // 3. The ESP is running this exact goal.
        if (evidence.activeGoalId != null && evidence.activeGoalId == sentGoalId.toLong()) {
            return ReconcileVerdict.Active
        }
        // 4. The ESP already finished this exact goal.
        if (evidence.lastFinishedGoalId != null &&
            evidence.lastFinishedGoalId == sentGoalId.toLong()
        ) {
            return ReconcileVerdict.Finished(
                success = evidence.lastGoalSuccess ?: false,
                reason = evidence.lastGoalReason ?: "UNKNOWN",
            )
        }
        // 5. Confirmed not enqueued and the chassis is still: the one sanctioned retry.
        if (goalFound == false && poseStill) return ReconcileVerdict.NotEnqueued
        return null
    }

    /** All polls came back without a conclusive branch. */
    fun exhausted(detail: String): ReconcileVerdict =
        ReconcileVerdict.Failed("TRANSPORT_LOST", detail)

    /** The single same-goal retry also failed to produce accepted/active evidence. */
    fun unconfirmed(detail: String): ReconcileVerdict =
        ReconcileVerdict.Failed("TRANSPORT_UNCONFIRMED", detail)
}
