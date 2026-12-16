package dev.mibot.core.navigation.planning

/**
 * Pure policy for universal roam-to-relocalize when map pose is lost (applies to goto,
 * patrol, auto-dock, and boot/post-pickup recovery).
 */
data class RelocalizationRoamConfig(
    val stationaryAttemptsBeforeRoam: Int = 2,
    val maxRoamSteps: Int = 8,
    val maxTotalDurationMs: Long = 90_000L,
    val stepForwardDistanceM: Double = 0.35,
    val scanTurnAngleDeg: Double = 45.0,
    val avoidTurnAngleDeg: Double = 70.0,
    val minForwardClearanceMm: Int = 340,
    val minChassisVoltsFloor: Double = 10.5,
)

data class RelocalizationRoamInput(
    val relocalized: Boolean,
    val frontClearanceMm: Int? = null,
    val leftClearanceMm: Int? = null,
    val rightClearanceMm: Int? = null,
    val chassisVolts: Double? = null,
    val safetyStopActive: Boolean = false,
    val liftedOrTilted: Boolean = false,
    val nowMs: Long,
)

sealed interface RelocalizationRoamAction {
    data class Localized(val reason: String) : RelocalizationRoamAction
    data class TryStationary(val attemptIndex: Int) : RelocalizationRoamAction
    data class MoveForward(val distanceM: Double, val stepIndex: Int, val reason: String) : RelocalizationRoamAction
    data class RotateInPlace(val angleDeg: Double, val stepIndex: Int, val reason: String) : RelocalizationRoamAction
    data class Abort(val reason: String) : RelocalizationRoamAction
}

class RelocalizationRoamPolicy(
    private val config: RelocalizationRoamConfig = RelocalizationRoamConfig(),
) {
    private var startedAtMs: Long? = null
    private var stationaryAttempts: Int = 0
    private var roamSteps: Int = 0
    private var lastActionWasMove: Boolean = false

    fun reset() {
        startedAtMs = null
        stationaryAttempts = 0
        roamSteps = 0
        lastActionWasMove = false
    }

    fun nextAction(input: RelocalizationRoamInput): RelocalizationRoamAction {
        val start = startedAtMs ?: input.nowMs.also { startedAtMs = it }
        if (input.relocalized) {
            return RelocalizationRoamAction.Localized("relocalized_after_${roamSteps}_steps")
        }
        if (input.safetyStopActive) {
            return RelocalizationRoamAction.Abort("SAFETY_STOP_ACTIVE")
        }
        if (input.liftedOrTilted) {
            return RelocalizationRoamAction.Abort("LIFTED_OR_TILTED")
        }
        val volts = input.chassisVolts
        if (volts != null && volts.isFinite() && volts > 0.0 && volts <= config.minChassisVoltsFloor) {
            return RelocalizationRoamAction.Abort("CHASSIS_VOLTAGE_FLOOR")
        }
        if ((input.nowMs - start).coerceAtLeast(0L) >= config.maxTotalDurationMs) {
            return RelocalizationRoamAction.Abort("ROAM_RELOC_TIMEOUT")
        }

        if (stationaryAttempts < config.stationaryAttemptsBeforeRoam) {
            stationaryAttempts += 1
            return RelocalizationRoamAction.TryStationary(stationaryAttempts)
        }

        if (roamSteps >= config.maxRoamSteps) {
            return RelocalizationRoamAction.Abort("ROAM_RELOC_MAX_STEPS")
        }

        roamSteps += 1
        val front = input.frontClearanceMm ?: 0
        val left = input.leftClearanceMm ?: 0
        val right = input.rightClearanceMm ?: 0
        val preferLeftSign = if (left >= right) 1.0 else -1.0

        // Alternate between advancing into open space and rotating to widen LiDAR/visual coverage.
        val canMoveForward = front >= config.minForwardClearanceMm
        return if (canMoveForward && !lastActionWasMove) {
            lastActionWasMove = true
            RelocalizationRoamAction.MoveForward(
                distanceM = config.stepForwardDistanceM,
                stepIndex = roamSteps,
                reason = "open_front_${front}mm_explore_step_$roamSteps",
            )
        } else {
            lastActionWasMove = false
            val angle = if (canMoveForward) {
                config.scanTurnAngleDeg * preferLeftSign
            } else {
                config.avoidTurnAngleDeg * preferLeftSign
            }
            RelocalizationRoamAction.RotateInPlace(
                angleDeg = angle,
                stepIndex = roamSteps,
                reason = if (canMoveForward) "scan_heading_step_$roamSteps" else "avoid_front_${front}mm_step_$roamSteps",
            )
        }
    }
}
