package dev.mibot.runtime.esp.gimbal

import dev.mibot.core.gimbal.GimbalDrivePort
import dev.mibot.core.gimbal.GimbalDriveState

/**
 * 把现网飞利浦云台接成 `core.gimbal.GimbalDrivePort`，供仲裁层的 `GimbalDriveAdapter` 使用。
 *
 * 设计约束：这里**不新增任何下发路径**——
 * - [rotate] 仍走 [GimbalTurnController.turn]，即现网唯一的动作入口：`READY/DONE` 闸门、
 *   `GimbalYaw` 软限位夹紧与估算角 [GimbalYaw.commit] 全部沿用；
 * - [stop] 仍由调用方传入的 `PhilipsGimbalController.stop()` 执行，停止帧不在此类里构造，
 *   也不会被适配层绕过；
 * - [estimatedYawDeg] 直接读 [GimbalYaw] 的估算值，保证手动按钮 / 回中 / 仲裁三条路径共用
 *   同一个估算角，不会出现两份互相漂移的角度。
 *
 * 状态映射：驱动 `DONE` 与 `READY` 在"能否下发"上等价（`canDispatchTurn`），都映射成
 * [GimbalDriveState.READY]；`DISCONNECTED/CONNECTING/ERROR` 一律 [GimbalDriveState.UNAVAILABLE]。
 */
class PhilipsGimbalDrivePort(
    private val turns: GimbalTurnController,
    private val yaw: GimbalYaw,
    private val stateProvider: () -> PhilipsGimbalController.State,
    private val channel: () -> PhilipsGimbalController.Channel,
    private val stopAction: () -> Boolean,
    private val durationEstimator: (Double, PhilipsGimbalController.Channel) -> Long =
        { deg, ch -> GimbalProtocol.estimateDurationMs(deg.toFloat(), ch.dps) },
) : GimbalDrivePort {

    override fun state(): GimbalDriveState = when (stateProvider()) {
        PhilipsGimbalController.State.READY,
        PhilipsGimbalController.State.DONE -> GimbalDriveState.READY
        PhilipsGimbalController.State.ROTATING -> GimbalDriveState.ROTATING
        else -> GimbalDriveState.UNAVAILABLE
    }

    override fun estimatedYawDeg(): Double = yaw.estimatedYawDeg

    /**
     * 相对转动 [turnDeg]（正值向左 / CCW）。返回 true = [GimbalTurnController.turn] 返回 `Sent`
     * （帧已被写入受理，估算角才累加）；false = 拒绝（未就绪、已达软限位、写入失败）。
     */
    override fun rotate(turnDeg: Double, clockwise: Boolean): Boolean {
        val delta = if (clockwise) -turnDeg else turnDeg
        // manual = false: the arbiter's own tick must not cancel the owner that drives it.
        val outcome = turns.turn(delta, channel(), manual = false)
        return outcome is GimbalTurnController.Outcome.Sent
    }

    override fun estimateDurationMs(turnDeg: Double): Long =
        durationEstimator(turnDeg, channel())

    /**
     * 把停止交给 `PhilipsGimbalController.stop()`。返回 true 只表示控制器已受理停止帧；
     * 未连接/无写特征值时返回 false，不再虚构"已送达"。
     */
    override fun stop(): Boolean = stopAction()
}
