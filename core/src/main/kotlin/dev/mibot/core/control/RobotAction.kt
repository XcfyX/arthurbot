package dev.mibot.core.control

import dev.mibot.core.skills.*
import dev.mibot.core.state.*
import kotlin.math.PI

/** Semantic SI commands, never a wire protocol or renderer API. Validation is at dispatch. */
sealed interface RobotAction {
    data object Stop : RobotAction
    data class Move(val distanceM: Double, val speedMps: Double = .15) : RobotAction
    data class Turn(val angleRad: Double) : RobotAction
    /** Normalized screen gaze, not chassis rotation or physical target coordinates. */
    data class LookAt(val x: Double, val y: Double, val holdMs: Long = 2000) : RobotAction
    /**
     * 头部/云台的**偏航**动作。本机云台只有水平轴（D-20261128-04），[tiltRad] 只能是 0：非 0 的俯仰
     * 没有物理自由度，按 `GIMBAL_NO_PITCH_AXIS` 拒绝，绝不静默改写成左右转。
     */
    data class HeadMove(val panRad: Double, val tiltRad: Double) : RobotAction
    data class SetExpression(val expression: FaceExpression, val holdMs: Long = 2000) : RobotAction
    data class Speak(val text: String) : RobotAction
    data class Wait(val durationMs: Long) : RobotAction
}

enum class ControlStatus { SUCCESS, REJECTED, UNSUPPORTED, INVALID, DISCONNECTED, TIMEOUT, FAILED, CANCELLED }
data class ControlResult(val status: ControlStatus, val detail: String, val simulated: Boolean = false)

internal fun RobotAction.skill(): Skill? = when (this) {
    RobotAction.Stop -> Skill.Stop
    is RobotAction.Move -> Skill.Move(distanceM, speedMps)
    is RobotAction.Turn -> Skill.Rotate(angleRad)
    // 云台偏航：panRad 正 = 向左（CCW），与 Skill.GimbalLook / GazeService 同一约定。
    is RobotAction.HeadMove -> Skill.GimbalLook(panRad)
    is RobotAction.Speak -> Skill.Speak(text)
    is RobotAction.Wait -> Skill.Wait(durationMs)
    else -> null
}

internal fun RobotAction.invalid(): String? = when (this) {
    is RobotAction.LookAt -> if (!x.isFinite() || !y.isFinite() || x !in -1.0..1.0 || y !in -0.7..0.7 || holdMs !in 1..10_000) "Invalid gaze/hold" else null
    is RobotAction.SetExpression -> if (holdMs !in 1..10_000) "Invalid expression hold" else null
    // 只有偏航轴：俯仰非 0（或非有限值）一律按"本机没有俯仰轴"拒绝。
    is RobotAction.HeadMove -> when {
        !panRad.isFinite() || panRad !in -PI/2..PI/2 -> "Invalid head pan"
        !tiltRad.isFinite() || tiltRad != 0.0 -> "GIMBAL_NO_PITCH_AXIS: this gimbal has a single yaw axis; tiltRad must be 0"
        else -> null
    }
    is RobotAction.Speak -> if (text.isBlank() || text.length > 500) "Speech must contain 1–500 characters" else null
    else -> skill()?.let { ExecutionValidator.validate(it, WorldState(system = SystemInfo(SystemState.READY), body = BodyInfo(bodyConnected = true))) }
}
