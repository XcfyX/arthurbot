package dev.mibot.core.navigation.mapping

/**
 * Reasons a lidar frame never reaches the grid. Every reason is a real,
 * checkable condition from the firmware document, the frame timing, or the
 * odometry pose — never a guess about the scene.
 */
enum class SweepDropReason {
    MALFORMED_INPUT,
    SUMMARY_ONLY,
    WRONG_BIN_COUNT,
    NOT_FRESH,
    AGE_UNKNOWN,
    NO_VALID_RANGE,
    COVERAGE_LOW,
    OUT_OF_ORDER,
    POSE_STALE,
    SESSION_CHANGED,
    /** The pose is outside the grid, so the sweep could not write a single cell. */
    POSE_OUT_OF_BOUNDS,
    /** Scan alignment against existing walls was poor (likely wheel slip) and local recovery failed. */
    SCAN_MISALIGNED,
    /** EKF Mahalanobis outlier gate rejected the scan-match pose jump. */
    EKF_REJECTED,
}

/** Epoch/freshness bookkeeping the gate needs from the mapper. */
data class SweepGateState(
    val lastAcceptedSweepAtMs: Long? = null,
    val boot: Long? = null,
    val originId: Long? = null,
)

/**
 * Defaults mirror the frozen contract: a sweep must be fresh (`fresh=true`),
 * must state its own age (`ageMs >= 0`; a missing age is unknown, not fresh),
 * coverage below 90% is down-weighted (degraded but mapped), below 70% is
 * dropped, the sweep timestamp must strictly increase, and the pose used for
 * the sweep may be at most 250 ms older than the sweep (the firmware's own
 * sample-gap bound).
 */
data class SweepGateLimits(
    val degradedCoveragePct: Int = 90,
    val minCoveragePct: Int = 70,
    val maxPoseSkewMs: Long = 250,
    val minValidBins: Int = 8,
)

data class SweepDecision(
    val accepted: Boolean,
    val reason: SweepDropReason?,
    val degraded: Boolean = false,
    /** boot/originId changed; the caller must reset grid + odometry, then re-evaluate. */
    val restartEpoch: Boolean = false,
)

object SweepGate {

    fun evaluate(
        sweep: LidarSweep,
        pose: Pose2D?,
        poseAtMs: Long?,
        state: SweepGateState,
        limits: SweepGateLimits = SweepGateLimits(),
        /**
         * True when [pose] is the firmware's same-revolution pose carried by the
         * sweep itself. Such a pose is contemporaneous with the scan by
         * construction, so the live-pose skew test does not apply; the epoch and
         * finiteness checks still do.
         */
        poseIsPaired: Boolean = false,
    ): SweepDecision {
        if (!sweep.hasRanges) return SweepDecision(false, SweepDropReason.SUMMARY_ONLY)
        if (sweep.binCount != LIDAR_BIN_COUNT) {
            return SweepDecision(false, SweepDropReason.WRONG_BIN_COUNT)
        }
        if (!sweep.fresh) return SweepDecision(false, SweepDropReason.NOT_FRESH)
        // A missing `ageMs` is an unknown age; treating it as 0 would let a stale
        // frame in on the strength of a flag alone (fail-open, B2b-18).
        if (!sweep.hasAge) return SweepDecision(false, SweepDropReason.AGE_UNKNOWN)

        val knownBoot = state.boot
        val knownOrigin = state.originId
        if (knownBoot != null && knownOrigin != null &&
            (sweep.boot != knownBoot || sweep.originId != knownOrigin)
        ) {
            return SweepDecision(false, SweepDropReason.SESSION_CHANGED, restartEpoch = true)
        }

        val lastAccepted = state.lastAcceptedSweepAtMs
        if (lastAccepted != null && sweep.sweepAtMs <= lastAccepted) {
            return SweepDecision(false, SweepDropReason.OUT_OF_ORDER)
        }

        if (sweep.validBins < limits.minValidBins) {
            return SweepDecision(false, SweepDropReason.NO_VALID_RANGE)
        }
        if (sweep.coveragePct < limits.minCoveragePct) {
            return SweepDecision(false, SweepDropReason.COVERAGE_LOW)
        }

        if (pose == null || !pose.isFinite) {
            return SweepDecision(false, SweepDropReason.POSE_STALE)
        }
        if (!poseIsPaired &&
            (poseAtMs == null || sweep.sweepAtMs - poseAtMs > limits.maxPoseSkewMs ||
                poseAtMs - sweep.sweepAtMs > limits.maxPoseSkewMs)
        ) {
            return SweepDecision(false, SweepDropReason.POSE_STALE)
        }

        val degraded = sweep.coveragePct < limits.degradedCoveragePct ||
            sweep.rejectedPoints > 0
        return SweepDecision(true, null, degraded = degraded)
    }
}
