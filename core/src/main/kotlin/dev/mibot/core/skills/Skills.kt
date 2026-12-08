package dev.mibot.core.skills

import dev.mibot.core.state.*
import kotlin.math.PI
import kotlin.math.abs

sealed interface Skill {
    val id: String
    data object Stop : Skill { override val id = "stop" }
    data class Move(val distanceM: Double, val speedMps: Double = 0.15) : Skill { override val id = "move" }
    data class Rotate(val angleRad: Double) : Skill { override val id = "rotate" }
    data class Speak(val text: String) : Skill { override val id = "speak" }
    data class Wait(val durationMs: Long) : Skill { override val id = "wait" }
    data object ReportBattery : Skill { override val id = "report_battery" }
    data object Inspect : Skill { override val id = "inspect" }
    data class LookDirection(val angleRad: Double) : Skill { override val id = "look_direction" }
    data object ReportRecent : Skill { override val id = "report_recent" }
    data class GoTo(val location: NavLocation) : Skill { override val id = "go_to" }
    data class Approach(val targetId: String) : Skill { override val id = "approach" }
    data class BackAway(val distanceM: Double = .1) : Skill { override val id = "back_away" }
    data class RotateTo(val headingRad: Double) : Skill { override val id = "rotate_to" }
    data class Search(val targetId: String) : Skill { override val id = "search" }
    data object Explore : Skill { override val id = "explore" }
    data class Follow(val targetId: String) : Skill { override val id = "follow" }
    /**
     * canonical v1.3 云台四件：只有偏航轴（D-20261128-04 无俯仰），参数与
     * [dev.mibot.core.autonomy.ActionToolRegistry] 同名工具逐项一致。正值 = 向左（CCW），
     * 与 [LookDirection] / `GazeService` 的符号约定相同。
     *
     * 它们是**独立于底盘**的运动：不走 [isMotion]（底盘 + MockBody 网关），也不回退成机身旋转。
     */
    data class GimbalLook(val yawRad: Double) : Skill { override val id = "gimbal_look_at" }
    data object GimbalScan : Skill { override val id = "gimbal_scan_surroundings" }
    data class GimbalTrack(val label: String) : Skill { override val id = "gimbal_track_target" }
    data object GimbalRecenter : Skill { override val id = "gimbal_recenter" }
    /** 只读观测：让视觉链路给出一次场景描述，prompt 可选（1–200 字）。不驱动任何电机。 */
    data class ObserveScene(val prompt: String? = null) : Skill { override val id = "observe_scene" }
}

/** 底盘运动（含导航）：要过 MockBody/evidence/前向净空那一整套。云台不在此列。 */
fun Skill.isNavigation() = this is Skill.GoTo || this is Skill.Approach || this is Skill.BackAway ||
    this is Skill.RotateTo || this is Skill.Search || this == Skill.Explore || this is Skill.Follow

/** 云台偏航运动：独立的运动类别，与底盘运动共用闸门/epoch，但不做底盘相关的身体与净空检查。 */
fun Skill.isGimbalMotion() = this is Skill.GimbalLook || this == Skill.GimbalScan ||
    this is Skill.GimbalTrack || this == Skill.GimbalRecenter

data class SkillResult(val result: ActionResult, val detail: String)
object ExecutionValidator {
    fun validate(skill: Skill, world: WorldState): String? {
        when (skill) {
            is Skill.Move -> {
                if (!skill.distanceM.isFinite() || abs(skill.distanceM) !in 0.01..1.0) return "距离必须在 0.01–1 米内"
                if (!skill.speedMps.isFinite() || skill.speedMps !in 0.02..0.25) return "速度必须在 0.02–0.25 米/秒内"
            }
            is Skill.Rotate -> if (!validAngle(skill.angleRad)) return "旋转角度必须大于零且不超过 180 度"
            is Skill.LookDirection -> if (!validAngle(skill.angleRad)) return "观察方向必须通过不超过 180 度的机身旋转实现"
            is Skill.Wait -> if (skill.durationMs !in 0..60_000) return "等待最多 60 秒"
            is Skill.Speak -> if (skill.text.length > 500) return "语音文本过长"
            is Skill.BackAway -> if (!skill.distanceM.isFinite() || skill.distanceM !in .01..0.3) return "后退距离必须在 0.01–0.3 米内"
            is Skill.RotateTo -> if (!skill.headingRad.isFinite() || skill.headingRad !in -PI..PI) return "目标朝向必须在 -180–180 度内"
            is Skill.Approach -> if (!validTarget(skill.targetId)) return "目标编号无效"
            is Skill.Follow -> if (!validTarget(skill.targetId)) return "目标编号无效"
            is Skill.Search -> if (!validTarget(skill.targetId)) return "目标编号无效"
            // canonical v1.3 与注册表同界：yaw_deg ±180、label 1..64、prompt 1..200（可省略）。
            is Skill.GimbalLook -> if (!skill.yawRad.isFinite() || abs(skill.yawRad) > PI) return "云台偏航角必须在 ±180 度内"
            is Skill.GimbalTrack -> if (skill.label.isBlank() || skill.label.length > 64) return "云台跟踪目标标签必须在 1–64 字内"
            is Skill.ObserveScene -> skill.prompt?.let {
                if (it.isBlank() || it.length > 200) return "观测提示词必须在 1–200 字内"
            }
            else -> Unit
        }
        if (skill is Skill.Move || skill is Skill.Rotate || skill is Skill.LookDirection || skill.isNavigation()) {
            motionStateDenial(world)?.let { return it }
        }
        // 云台是独立自由度：同样的 STOP 锁定与系统状态拒绝，但不需要底盘连接，也不做底盘净空判定。
        if (skill.isGimbalMotion()) {
            if (world.safety.motionStopLatch) return "MOTION_STOP_LATCHED; explicit resume required"
            if (world.system.runtimeState in setOf(SystemState.EMERGENCY, SystemState.FAULT, SystemState.SLEEP, SystemState.BOOT)) {
                return "系统状态禁止云台运动"
            }
        }
        return null
    }

    /**
     * The shared motion-state gate: stop latch, body link, obstacle block and system state.
     *
     * Motion skills use it through [validate]; an observation skill's *physical* actuator (the gimbal
     * sweep in [Skill.Inspect]) uses it directly so it cannot move while the chassis is latched, in
     * EMERGENCY/FAULT or otherwise barred from motion. A read-only observation has no such action and
     * never needs this gate.
     */
    fun motionStateDenial(world: WorldState): String? {
        if (world.safety.motionStopLatch) return "MOTION_STOP_LATCHED; explicit resume required"
        if (!world.body.bodyConnected) return "身体未连接"
        if (world.body.obstacleBlocked) return "障碍物阻挡，动作已拒绝"
        if (world.system.runtimeState in setOf(SystemState.EMERGENCY, SystemState.FAULT, SystemState.SLEEP, SystemState.BOOT))
            return "系统状态禁止运动"
        return null
    }
    fun validatePlan(skills: List<Skill>, world: WorldState): String? {
        if (skills.size > 8) return "动作计划过长"
        return skills.firstNotNullOfOrNull { validate(it, world) }
    }
    private fun validAngle(value: Double) = value.isFinite() && abs(value) in 0.001..PI
    private fun validTarget(value: String) = value.isNotBlank() && value.length <= 100
}
