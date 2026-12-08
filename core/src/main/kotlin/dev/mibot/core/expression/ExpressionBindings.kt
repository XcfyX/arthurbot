package dev.mibot.core.expression

import dev.mibot.core.gimbal.GimbalLimits
import dev.mibot.core.gimbal.GimbalPriority
import dev.mibot.core.gimbal.GimbalTarget

/**
 * 表达参数 → 运行时设备接口的**绑定层**（`EXPR-BIND/1`）。
 *
 * 这里只做映射，产出请求对象；**不调用任何 `sink`、不写 PWM、不碰 BLE/串口**。
 * 运行时（app）负责把 [GimbalExpressionRequest] 交给 `GimbalArbiter.request(priority, target, nowMs, ownerId)`
 * （`MOOD` 优先级，低于 Manual/Safety/AI/Track，天然会被它们抢占），把
 * [LightEffectSink] 的实现接到灯效执行器。
 */
object ExpressionBindings {

    /** 云台请求的来源标识；同一 ownerId 的同级刷新不会被当作「后来者抢占」。 */
    const val OWNER_ID = "expression-mood"

    /** 把表达输出映射成云台请求：`MOOD` 优先级 + 按 [GimbalLimits] 夹紧后的绝对目标。 */
    fun gimbalRequest(
        output: ExpressionOutput,
        limits: GimbalLimits = GimbalLimits(),
    ): GimbalExpressionRequest {
        val target = limits.clamp(
            GimbalTarget(output.gimbal.yawDeg, output.gimbal.pitchDeg),
        )
        return GimbalExpressionRequest(
            priority = GimbalPriority.MOOD,
            ownerId = OWNER_ID,
            target = target,
            clamped = limits.isClamped(GimbalTarget(output.gimbal.yawDeg, output.gimbal.pitchDeg)),
        )
    }

    /** 灯效参数原样交给灯效执行器；本函数不调用执行器。 */
    fun lightRequest(output: ExpressionOutput): LightParams = output.light
}

/** 云台请求：字段与 `GimbalArbiter.request` 的参数一一对应。 */
data class GimbalExpressionRequest(
    val priority: GimbalPriority,
    val ownerId: String,
    val target: GimbalTarget,
    /** 表达系统给出的角度是否被 [GimbalLimits] 夹紧过。 */
    val clamped: Boolean,
)

/**
 * 灯效执行器的边界（由 app 运行时实现并接入 LED/氛围灯）。表达系统与 [ExpressionBindings]
 * 只产出 [LightParams]，从不变现调用；测试用假实现验证参数传递，不涉及任何设备。
 */
fun interface LightEffectSink {
    fun apply(params: LightParams): Boolean
}
