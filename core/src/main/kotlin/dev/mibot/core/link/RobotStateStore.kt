package dev.mibot.core.link

/**
 * Bounded, boot-fenced cache of ESP-reported state that all three clients render from.
 *
 * It only ever stores what the ESP sent. Merging is by `seq` for trajectory points (a later page
 * can overlap or skip), and every list is capped, so a long mission cannot grow the UI's memory.
 *
 * Two invalidation rules the UI depends on:
 *
 *  - **Different boot == different session.** `boot` changing (device reboot, or a different device
 *    answering on the same address) drops everything, so a new trajectory is never joined to the
 *    old one.
 *  - **[markStale] / [clear] keep the distinction explicit.** Stale keeps the last snapshot for
 *    display but flags it with the timestamp of the data; clear removes it, so the UI shows
 *    "unknown" rather than a frozen value that looks live.
 */
class RobotStateStore(
    private val maxTrajectoryPoints: Int = 2_000,
    private val maxPowerPoints: Int = 600,
    private val maxTasks: Int = 100,
) {
    var snapshot: RobotSnapshot? = null
        private set
    var trajectory: List<TrajectoryPoint> = emptyList()
        private set
    var powerHistory: List<PowerHistoryPoint> = emptyList()
        private set
    var tasks: List<TaskRecord> = emptyList()
        private set

    /** ESP said the trajectory is an estimate (dead reckoning), not measured ground truth. */
    var trajectoryEstimated: Boolean = true
        private set
    var trajectoryTruncated: Boolean = false
        private set
    var trajectoryOriginId: Long? = null
        private set
    val trajectoryCursor: Long get() = trajectory.lastOrNull()?.seq ?: 0L

    /** Set when a poll failed or the link dropped; [snapshot] is then history, not live data. */
    var stale: Boolean = false
        private set
    var staleReason: String? = null
        private set

    /** Wall-clock of the last successful read (client clock), for the "as of" label. */
    var lastSuccessAtMs: Long? = null
        private set

    /** Non-`Ok` result of the most recent read, so the UI can show "unsupported firmware" etc. */
    var lastError: RobotStateResult<*>? = null
        private set

    val boot: String? get() = snapshot?.boot

    fun acceptSnapshot(result: RobotStateResult<RobotSnapshot>, nowMs: Long): Boolean {
        val fresh = result.valueOrNull ?: run { fail(result, nowMs); return false }
        resetIfBootChanged(fresh.boot)
        snapshot = fresh
        succeeded(nowMs)
        return true
    }

    fun acceptTrajectory(result: RobotStateResult<TrajectoryPage>, nowMs: Long): Boolean {
        val page = result.valueOrNull ?: run { fail(result, nowMs); return false }
        resetIfBootChanged(page.boot)
        if (page.originId != null && trajectoryOriginId != null && page.originId != trajectoryOriginId) {
            // RESET /api/odom/reset changes the coordinate frame without rebooting.
            trajectory = emptyList()
            trajectoryTruncated = false
        }
        if (page.originId != null) trajectoryOriginId = page.originId
        val previousSeq = trajectoryCursor
        val newPoints = page.points.map { point ->
            if (point.seq > previousSeq && (page.truncated || previousSeq != 0L && point.seq > previousSeq + 1)) {
                // First unseen point after a skipped history range must not join old history.
                if (point.seq == page.points.firstOrNull { it.seq > previousSeq }?.seq)
                    point.copy(breakBefore = true) else point
            } else point
        }
        trajectory = mergeTrajectory(newPoints)
        trajectoryEstimated = page.estimated
        trajectoryTruncated = trajectoryTruncated || page.truncated
        succeeded(nowMs)
        return true
    }

    fun acceptPowerHistory(result: RobotStateResult<PowerHistoryPage>, nowMs: Long): Boolean {
        val page = result.valueOrNull ?: run { fail(result, nowMs); return false }
        resetIfBootChanged(page.boot)
        powerHistory = mergePower(page.points)
        succeeded(nowMs)
        return true
    }

    fun acceptHistory(result: RobotStateResult<HistoryPage>, nowMs: Long): Boolean {
        val page = result.valueOrNull ?: run { fail(result, nowMs); return false }
        resetIfBootChanged(page.boot)
        tasks = page.tasks.takeLast(maxTasks)
        succeeded(nowMs)
        return true
    }

    /** Clear only the relative trajectory after ESP acknowledged its origin reset. */
    fun clearTrajectory() {
        trajectory = emptyList()
        trajectoryOriginId = null
        trajectoryTruncated = false
    }

    /** Link dropped or poll failed: keep data visible but labelled stale. */
    fun markStale(reason: String?) {
        stale = true
        staleReason = reason
    }

    /** Nothing trustworthy is known any more (disconnect with data cleared, or boot mismatch). */
    fun clear() {
        snapshot = null
        trajectory = emptyList()
        powerHistory = emptyList()
        tasks = emptyList()
        trajectoryEstimated = true
        trajectoryTruncated = false
        trajectoryOriginId = null
        stale = false
        staleReason = null
        lastSuccessAtMs = null
        lastError = null
    }

    fun errorOf(): RobotStateResult<*>? = lastError

    private fun fail(result: RobotStateResult<*>, nowMs: Long) {
        lastError = result
        stale = true
        staleReason = result.message
    }

    private fun succeeded(nowMs: Long) {
        stale = false
        staleReason = null
        lastError = null
        lastSuccessAtMs = nowMs
    }

    /** Another boot means another session (reboot or different device): drop everything first. */
    private fun resetIfBootChanged(incoming: String) {
        val current = boot
        if (current != null && current != incoming) clear()
    }

    private fun mergeTrajectory(incoming: List<TrajectoryPoint>): List<TrajectoryPoint> {
        if (incoming.isEmpty()) return trajectory.takeLast(maxTrajectoryPoints)
        val merged = LinkedHashMap<Long, TrajectoryPoint>()
        trajectory.forEach { merged[it.seq] = it }
        incoming.forEach { merged[it.seq] = it }
        return merged.values.sortedBy { it.seq }.takeLast(maxTrajectoryPoints)
    }

    private fun mergePower(incoming: List<PowerHistoryPoint>): List<PowerHistoryPoint> {
        if (incoming.isEmpty()) return powerHistory
        val merged = ArrayList<PowerHistoryPoint>(powerHistory.size + incoming.size)
        merged += powerHistory
        merged += incoming
        return merged.takeLast(maxPowerPoints)
    }
}