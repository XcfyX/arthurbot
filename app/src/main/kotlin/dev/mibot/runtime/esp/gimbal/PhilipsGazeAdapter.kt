package dev.mibot.runtime.esp.gimbal

import dev.mibot.core.skills.GazeOutcome
import dev.mibot.core.skills.GazeService
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * 把飞利浦云台接到大脑技能层（`:core` 的 [GazeService]）。
 *
 * ## 两条不同性质的通道
 *
 * 1. **观察类回退**（[look] / [sweep]，给 `look_direction` / `inspect` / `search` 用）：云台 READY/DONE
 *    就转云台、底盘一动不动；不可用或抛异常返回 false，调用方无感回退到原底盘旋转。
 * 2. **canonical v1.3 云台四件**（[lookAtDeg] / [scan] / [track] / [recenter]）：**没有回退**。一次云台
 *    动作要么被受理、要么带原因拒绝/报不可用——绝不能被悄悄改成"转整车"，否则"云台看看左边"
 *    会把底盘转 90°。返回 [GazeOutcome] 三态，而不是 Boolean。
 *
 * 共同约定：永远不抛；只判断"是否受理"，不等机械转完（设备自带动作计时器）。
 * 符号：正值 = 向左（CCW）。
 */
class PhilipsGazeAdapter(
    private val turns: GimbalTurnController,
    /** 用 [availability] 而非 `available`：同名会让方法体调到自己，递归后恒为 false。 */
    private val availability: () -> Boolean,
    /** 观察类技能的默认扫视半角（度）；任务书要求 ±45°。 */
    private val sweepDeg: Double = 45.0,
    /**
     * 扫视每一步之间的等待。设备在转动时会拒绝新动作（ROTATING），所以真机上必须按估算时长停一下；
     * 单测注入空实现就能同步验证指令序列。
     */
    private val stepPause: suspend (turnDeg: Double) -> Unit = {},
    /** 急停通道：只下发停止帧，不宣称机械已停；未连接时什么都不做。 */
    private val stopHook: () -> Unit = {},
) : GazeService {

    override fun available(): Boolean = runCatching { availability() }.getOrDefault(false)

    override fun estimatedYawDeg(): Double? = runCatching { turns.yaw.estimatedYawDeg }.getOrNull()

    /** 设备软限位（度，左正）。它保护排线，不是"真实角度可信范围"。 */
    override fun yawLimitsDeg(): ClosedFloatingPointRange<Double>? = runCatching {
        turns.yaw.softMinDeg..turns.yaw.softMaxDeg
    }.getOrNull()

    override suspend fun look(angleRad: Double): Boolean {
        return try {
            if (!available()) return false
            val deg = Math.toDegrees(angleRad)
            if (!deg.isFinite()) return false
            val outcome = turns.turn(deg, manual = false)
            outcome is GimbalTurnController.Outcome.Sent
        } catch (_: Exception) {
            false
        }
    }

    override suspend fun sweep(): Boolean {
        return try {
            if (!available()) return false
            val side = turns.turn(sweepDeg, manual = false)
            if (side !is GimbalTurnController.Outcome.Sent) return false
            stepPause(side.turnDeg)
            val across = turns.turn(-sweepDeg * 2, manual = false)
            if (across !is GimbalTurnController.Outcome.Sent) {
                // 反向失败时尽力回到原位，让云台不歪着；失败也不抛。
                runCatching { turns.turn(sweepDeg, manual = false) }
                return false
            }
            stepPause(across.turnDeg)
            turns.turn(sweepDeg, manual = false)
            true
        } catch (_: Exception) {
            false
        }
    }

    /**
     * 绝对偏航目标。先判软限位再算相对增量：目标越界是**拒绝**，不是夹紧到边界——夹紧会让
     * "转到 170°"悄悄变成"转到 90°"却报告成功。
     */
    override suspend fun lookAtDeg(yawDeg: Double): GazeOutcome = try {
        val limits = yawLimitsDeg()
        when {
            !yawDeg.isFinite() -> GazeOutcome.Refused("偏航角无效")
            limits == null -> GazeOutcome.Unavailable("云台没有可用的软限位信息，拒绝绝对偏航")
            yawDeg !in limits -> GazeOutcome.Refused(
                "目标 ${fmt(yawDeg)}° 超出软限位 ${fmt(limits.start)}°~${fmt(limits.endInclusive)}°；未下发，也不静默钳位")
            !available() -> GazeOutcome.Unavailable("云台未就绪（未连接或正在转动）")
            else -> {
                val delta = yawDeg - turns.yaw.estimatedYawDeg
                when (val outcome = turns.turn(delta)) {
                    is GimbalTurnController.Outcome.Sent ->
                        GazeOutcome.Accepted("云台已下发 ${fmt(outcome.turnDeg)}° ${if (outcome.clockwise) "向右" else "向左"}；" +
                            "估算 ${fmt(turns.yaw.estimatedYawDeg)}°（设备自带动作计时器，未等待机械完成）")
                    is GimbalTurnController.Outcome.Refused -> GazeOutcome.Refused(outcome.reason)
                }
            }
        }
    } catch (e: Exception) {
        GazeOutcome.Refused("云台异常：${e.javaClass.simpleName}")
    }

    /**
     * 软限位内左右环视：转到左限位 → 转到右限位 → 回中。
     *
     * 这是**可达弧**上的往返，不是整圈：设备软限位默认 ±90°，声称"扫了一圈"会是假话。
     * 任何一步被拒就停下并如实返回原因（不重试、不把它当成完成）。
     */
    override suspend fun scan(): GazeOutcome = try {
        val limits = yawLimitsDeg()
        when {
            limits == null -> GazeOutcome.Unavailable("云台没有可用的软限位信息，拒绝环视")
            !available() -> GazeOutcome.Unavailable("云台未就绪（未连接或正在转动）")
            else -> {
                var refusal: String? = null
                for (target in listOf(limits.endInclusive, limits.start, 0.0)) {
                    val delta = target - turns.yaw.estimatedYawDeg
                    if (abs(delta) < 0.01) continue
                    when (val outcome = turns.turn(delta)) {
                        is GimbalTurnController.Outcome.Sent -> stepPause(outcome.turnDeg)
                        is GimbalTurnController.Outcome.Refused -> {
                            refusal = outcome.reason
                            break
                        }
                    }
                }
                // 中途失败也尽量回中，让云台停在一个已知角度；回中失败不再覆盖原始原因。
                if (refusal != null) runCatching { turns.recenter() }
                refusal?.let { GazeOutcome.Refused(it) }
                    ?: GazeOutcome.Accepted("云台已在软限位内往返环视并回中（${fmt(limits.start)}°~${fmt(limits.endInclusive)}°）")
            }
        }
    } catch (e: Exception) {
        GazeOutcome.Refused("云台异常：${e.javaClass.simpleName}")
    }

    /**
     * 目标跟踪需要视觉闭环（每一帧重新算偏航目标）。本适配器只接 BLE 转向，没有闭环控制器，
     * 因此如实报**不可用**：宁可让技能显示"未接线"，也不假装已经在跟。
     */
    override suspend fun track(label: String): GazeOutcome =
        GazeOutcome.Unavailable("云台跟踪未接线：没有视觉闭环控制器（目标 $label 未跟踪）")

    override suspend fun recenter(): GazeOutcome = try {
        if (!available()) GazeOutcome.Unavailable("云台未就绪（未连接或正在转动），无法回中")
        else when (val outcome = turns.recenter()) {
            is GimbalTurnController.Outcome.Sent -> GazeOutcome.Accepted("云台已下发回中；估算 ${fmt(turns.yaw.estimatedYawDeg)}°")
            is GimbalTurnController.Outcome.Refused -> GazeOutcome.Refused(outcome.reason)
        }
    } catch (e: Exception) {
        GazeOutcome.Refused("云台异常：${e.javaClass.simpleName}")
    }

    /** 只下发停止请求；返回后不宣称机械已停（云台没有到位确认）。 */
    override fun stop() {
        runCatching { stopHook() }
    }

    private fun fmt(value: Double): String {
        val rounded = (value * 10).roundToInt() / 10.0
        return if (rounded == rounded.toLong().toDouble()) rounded.toLong().toString() else rounded.toString()
    }
}

/** 把云台的估算值格式化成 UI 文案：`+45.0°（向左）` / `-12.0°（向右）` / `0.0°`。 */
internal fun gimbalYawLabel(yaw: Double?): String {
    if (yaw == null || !yaw.isFinite()) return "估算角未知"
    val rounded = (yaw * 10).roundToInt() / 10.0
    val sign = when {
        abs(rounded) < 0.05 -> ""
        rounded > 0 -> "向左 "
        else -> "向右 "
    }
    val magnitude = abs(rounded)
    return if (sign.isEmpty()) "0.0°" else "${if (rounded > 0) "+" else "-"}${magnitude}°（${sign.trim()}）"
}
