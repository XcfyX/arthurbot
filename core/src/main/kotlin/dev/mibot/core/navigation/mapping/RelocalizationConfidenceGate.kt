package dev.mibot.core.navigation.mapping

import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.hypot

enum class RelocLockState {
    UNINITIALIZED,
    ACQUIRING,
    LOCKED,
    DRIFTED,
    LOST,
}

enum class RelocRecoveryAction {
    NONE,
    HOLD_AND_RESCAN,
    IN_PLACE_SLOW_SPIN_RELOC,
}

data class RelocHypothesis(
    val xM: Double,
    val yM: Double,
    val yawRad: Double,
    val matchScore: Double,
    val inlierRatio: Double,
    val timestampMs: Long,
) {
    val isFinite: Boolean
        get() = xM.isFinite() && yM.isFinite() && yawRad.isFinite() &&
            matchScore.isFinite() && inlierRatio.isFinite()
}

data class RelocGateConfig(
    val minLockScore: Double = 0.65,
    val minLockInlierRatio: Double = 0.55,
    val minTrackScore: Double = 0.45,
    val minTrackInlierRatio: Double = 0.40,
    val minConsecutiveLockFrames: Int = 3,
    val maxAcquirePoseJumpM: Double = 0.25,
    val maxAcquireYawJumpRad: Double = Math.toRadians(20.0),
    val maxTrackPoseJumpM: Double = 0.45,
    val maxTrackYawJumpRad: Double = Math.toRadians(35.0),
    val badFramesToDrift: Int = 2,
    val badFramesToLost: Int = 4,
    val poseStaleTimeoutMs: Long = 3_000L,
) {
    init {
        require(minLockScore in 0.0..1.0 && minTrackScore in 0.0..minLockScore) { "Invalid score thresholds" }
        require(minLockInlierRatio in 0.0..1.0 && minTrackInlierRatio in 0.0..minLockInlierRatio) {
            "Invalid inlier thresholds"
        }
        require(minConsecutiveLockFrames >= 1) { "minConsecutiveLockFrames must be >= 1" }
        require(badFramesToDrift >= 1 && badFramesToLost > badFramesToDrift) { "Invalid bad frame thresholds" }
        require(poseStaleTimeoutMs > 0L) { "poseStaleTimeoutMs must be > 0" }
    }
}

data class RelocalizationGateSnapshot(
    val state: RelocLockState,
    val lockedPose: RelocHypothesis?,
    val consecutiveGoodFrames: Int,
    val consecutiveBadFrames: Int,
    val requiresNavigationPause: Boolean,
    val recommendedAction: RelocRecoveryAction,
    val summary: String,
)

/**
 * Hysteresis relocalization lock & kidnapped-robot drift detector for 2D FM1828 lidar SLAM.
 *
 * - Prevents symmetric-room false locks by requiring [RelocGateConfig.minConsecutiveLockFrames]
 *   spatially consistent scan-match hypotheses before transitioning to [RelocLockState.LOCKED].
 * - Detects kidnapped-robot pose jumps, sustained poor scan matches, or stale pose updates and
 *   fails closed (`requiresNavigationPause = true`) on `UNINITIALIZED`, `ACQUIRING`, and `LOST`.
 * - Read-only over pose hypotheses: never alters or deletes saved indoor maps.
 */
class RelocalizationConfidenceGate(
    private val config: RelocGateConfig = RelocGateConfig(),
) {
    private var state: RelocLockState = RelocLockState.UNINITIALIZED
    private var lastConsistentPose: RelocHypothesis? = null
    private var lockedPose: RelocHypothesis? = null
    private var lastGoodAtMs: Long? = null
    private var consecutiveGoodFrames: Int = 0
    private var consecutiveBadFrames: Int = 0

    @Synchronized
    fun onHypothesis(hypothesis: RelocHypothesis): RelocalizationGateSnapshot {
        if (!hypothesis.isFinite || hypothesis.matchScore !in 0.0..1.0 || hypothesis.inlierRatio !in 0.0..1.0) {
            return handleBadFrame("非有限或越界匹配帧")
        }

        return when (state) {
            RelocLockState.UNINITIALIZED, RelocLockState.ACQUIRING, RelocLockState.LOST ->
                handleAcquiring(hypothesis)
            RelocLockState.LOCKED, RelocLockState.DRIFTED ->
                handleTracking(hypothesis)
        }
    }

    @Synchronized
    fun evaluateAt(nowMs: Long): RelocalizationGateSnapshot {
        val lastOk = lastGoodAtMs
        if ((state == RelocLockState.LOCKED || state == RelocLockState.DRIFTED) &&
            lastOk != null && (nowMs - lastOk) > config.poseStaleTimeoutMs
        ) {
            state = RelocLockState.LOST
            consecutiveGoodFrames = 0
            return buildSnapshot("位姿匹配超时(${nowMs - lastOk}ms > ${config.poseStaleTimeoutMs}ms)，已暂停导航")
        }
        return buildSnapshot(defaultSummaryForState())
    }

    @Synchronized
    fun reset() {
        state = RelocLockState.UNINITIALIZED
        lastConsistentPose = null
        lockedPose = null
        lastGoodAtMs = null
        consecutiveGoodFrames = 0
        consecutiveBadFrames = 0
    }

    private fun handleAcquiring(h: RelocHypothesis): RelocalizationGateSnapshot {
        val meetsLockFloor = h.matchScore >= config.minLockScore && h.inlierRatio >= config.minLockInlierRatio
        if (!meetsLockFloor) {
            consecutiveGoodFrames = 0
            lastConsistentPose = null
            if (state == RelocLockState.UNINITIALIZED) state = RelocLockState.ACQUIRING
            return buildSnapshot(
                String.format(
                    Locale.ROOT,
                    "重定位匹配偏低(score=%.2f,inlier=%.2f)",
                    h.matchScore,
                    h.inlierRatio,
                )
            )
        }

        val prev = lastConsistentPose
        val consistent = prev == null || isWithinJump(
            prev,
            h,
            config.maxAcquirePoseJumpM,
            config.maxAcquireYawJumpRad,
        )
        if (consistent) {
            consecutiveGoodFrames++
        } else {
            // Symmetric-room jump: restart streak from this new candidate
            consecutiveGoodFrames = 1
        }
        lastConsistentPose = h
        consecutiveBadFrames = 0

        if (consecutiveGoodFrames >= config.minConsecutiveLockFrames) {
            state = RelocLockState.LOCKED
            lockedPose = h
            lastGoodAtMs = h.timestampMs
            return buildSnapshot(
                String.format(
                    Locale.ROOT,
                    "重定位已锁定(%.2fm,%.2fm,score=%.2f)",
                    h.xM,
                    h.yM,
                    h.matchScore,
                )
            )
        }

        state = RelocLockState.ACQUIRING
        return buildSnapshot("重定位收敛中($consecutiveGoodFrames/${config.minConsecutiveLockFrames})")
    }

    private fun handleTracking(h: RelocHypothesis): RelocalizationGateSnapshot {
        val ref = lockedPose
        val meetsTrackFloor = h.matchScore >= config.minTrackScore && h.inlierRatio >= config.minTrackInlierRatio
        val jumpOk = ref == null || isWithinJump(
            ref,
            h,
            config.maxTrackPoseJumpM,
            config.maxTrackYawJumpRad,
        )

        if (meetsTrackFloor && jumpOk) {
            state = RelocLockState.LOCKED
            lockedPose = h
            lastConsistentPose = h
            lastGoodAtMs = h.timestampMs
            consecutiveBadFrames = 0
            consecutiveGoodFrames++
            return buildSnapshot(
                String.format(
                    Locale.ROOT,
                    "定位稳定(%.2fm,%.2fm,score=%.2f)",
                    h.xM,
                    h.yM,
                    h.matchScore,
                )
            )
        }

        val reason = if (!jumpOk) "疑似绑架/打滑位姿跳变" else "扫描匹配质量骤降"
        return handleBadFrame(reason)
    }

    private fun handleBadFrame(reason: String): RelocalizationGateSnapshot {
        if (state == RelocLockState.LOCKED || state == RelocLockState.DRIFTED) {
            consecutiveBadFrames++
            consecutiveGoodFrames = 0
            state = when {
                consecutiveBadFrames >= config.badFramesToLost -> RelocLockState.LOST
                consecutiveBadFrames >= config.badFramesToDrift -> RelocLockState.DRIFTED
                else -> state
            }
            return buildSnapshot("$reason(bad=$consecutiveBadFrames/${config.badFramesToLost})")
        }
        consecutiveGoodFrames = 0
        lastConsistentPose = null
        return buildSnapshot(reason)
    }

    private fun buildSnapshot(summary: String): RelocalizationGateSnapshot {
        val pause = state == RelocLockState.UNINITIALIZED ||
            state == RelocLockState.ACQUIRING ||
            state == RelocLockState.LOST
        val action = when (state) {
            RelocLockState.LOCKED -> RelocRecoveryAction.NONE
            RelocLockState.UNINITIALIZED, RelocLockState.ACQUIRING, RelocLockState.DRIFTED ->
                RelocRecoveryAction.HOLD_AND_RESCAN
            RelocLockState.LOST -> RelocRecoveryAction.IN_PLACE_SLOW_SPIN_RELOC
        }
        return RelocalizationGateSnapshot(
            state = state,
            lockedPose = lockedPose,
            consecutiveGoodFrames = consecutiveGoodFrames,
            consecutiveBadFrames = consecutiveBadFrames,
            requiresNavigationPause = pause,
            recommendedAction = action,
            summary = summary,
        )
    }

    private fun defaultSummaryForState(): String = when (state) {
        RelocLockState.UNINITIALIZED -> "尚未启动重定位"
        RelocLockState.ACQUIRING -> "重定位收敛中($consecutiveGoodFrames/${config.minConsecutiveLockFrames})"
        RelocLockState.LOCKED -> "定位稳定"
        RelocLockState.DRIFTED -> "定位轻微漂移，建议原地复核"
        RelocLockState.LOST -> "定位丢失，建议原地慢速自转重定位"
    }

    companion object {
        private fun isWithinJump(
            a: RelocHypothesis,
            b: RelocHypothesis,
            maxDistM: Double,
            maxYawRad: Double,
        ): Boolean {
            val dist = hypot(b.xM - a.xM, b.yM - a.yM)
            val yawDiff = abs(normalizeAngleDiff(b.yawRad - a.yawRad))
            return dist <= maxDistM && yawDiff <= maxYawRad
        }

        private fun normalizeAngleDiff(rad: Double): Double {
            var a = rad % (2.0 * PI)
            if (a > PI) a -= 2.0 * PI
            if (a < -PI) a += 2.0 * PI
            return a
        }
    }
}
