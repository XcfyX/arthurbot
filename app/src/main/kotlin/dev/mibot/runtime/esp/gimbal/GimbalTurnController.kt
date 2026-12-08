package dev.mibot.runtime.esp.gimbal

import dev.mibot.runtime.esp.gimbal.PhilipsGimbalController.Channel

/**
 * 云台转向的唯一入口：先把「能不能下发」和「软限位」判完，再交给真正的 GATT 写。
 *
 * 之所以抽出来：手动按钮、大脑技能（`look_direction`）、配网页的「回中 / 设零点」都走同一套
 * 判断，不会出现"按钮能绕线、技能不能"这类两条路径各判一套的漏洞。
 *
 * 不参与 ARM / 250ms 租约 / 双链路仲裁：云台设备自带动作计时器，转满角度自动停并上报。
 * 但**手动入口会先撤销仲裁 owner**（见构造函数末尾），避免仲裁节拍与手动按钮并发下发。
 * [canDispatch] 为做 `State.READY || State.DONE` 判断的注入点（ROTATING / CONNECTING 必须拒绝，
 * 否则连点会覆盖当前动作）。
 *
 * 仲裁器自己的下发经 [PhilipsGimbalDrivePort] 以 `manual = false` 进入，不会撤销自己。
 */
class GimbalTurnController(
    val yaw: GimbalYaw,
    private val canDispatch: () -> Boolean,
    private val channel: () -> Channel,
    /** Must return whether the frame was actually accepted by the writer; `false` never commits. */
    private val sendFrame: (deg: Float, clockwise: Boolean, channel: Channel) -> Boolean,
    private val onManualTakeover: () -> Unit = {},
    private val isRotating: () -> Boolean = { false },
) {
    sealed interface Outcome {
        data class Sent(val turnDeg: Double, val clockwise: Boolean, val clamped: Boolean) : Outcome
        data class Refused(val reason: String) : Outcome
    }

    /**
     * 相对当前估算角度转 [deltaDeg]（正值向左 / CCW）。
     *
     * 估算值只在驱动真正受理这一帧之后才累加：这样"未连接 / 写失败"不会让估算值和真实角度脱节。
     */
    @Synchronized
    fun turn(deltaDeg: Double, channelOverride: Channel? = null, manual: Boolean = true): Outcome {
        if (manual) onManualTakeover()
        if (!canDispatch()) return Outcome.Refused("云台未就绪（连接中或正在转动）")
        return when (val plan = yaw.plan(deltaDeg)) {
            is GimbalYaw.Plan.ReachedLimit -> Outcome.Refused(plan.message)
            is GimbalYaw.Plan.Ok -> {
                val p = plan.plan ?: return Outcome.Sent(0.0, false, false)
                if (!sendFrame(p.turnDeg.toFloat(), p.clockwise, channelOverride ?: channel())) {
                    return Outcome.Refused("云台写入失败（估算 ${yaw.estimatedYawDeg.toInt()}° 未改变）")
                }
                yaw.commit(p)
                Outcome.Sent(p.turnDeg, p.clockwise, p.clamped)
            }
        }
    }

    /** 回中：下发一次反向动作，受理后估算值归零。 */
    @Synchronized
    fun recenter(manual: Boolean = true): Outcome {
        if (manual) onManualTakeover()
        if (!canDispatch()) {
            return Outcome.Refused("云台未就绪，无法回中（估算 ${yaw.estimatedYawDeg.toInt()}° 未改变）")
        }
        return when (val plan = yaw.recenter()) {
            is GimbalYaw.Plan.ReachedLimit -> Outcome.Refused(plan.message)
            is GimbalYaw.Plan.Ok -> {
                val p = plan.plan ?: run { yaw.setZeroPoint(); return Outcome.Sent(0.0, false, false) }
                if (!sendFrame(p.turnDeg.toFloat(), p.clockwise, channel())) {
                    return Outcome.Refused("云台写入失败（估算 ${yaw.estimatedYawDeg.toInt()}° 未改变）")
                }
                yaw.setZeroPoint()
                Outcome.Sent(p.turnDeg, p.clockwise, false)
            }
        }
    }

    /**
     * 把当前估算角定义为零点：纯软件操作，不下发任何帧。
     * 云台转动中拒绝重置，避免正在执行的动作导致软限位估算基准失效。
     */
    @Synchronized
    fun setZeroPoint(): Boolean {
        if (isRotating()) return false
        yaw.setZeroPoint()
        return true
    }
}
