package dev.mibot.runtime.remote

import com.google.gson.JsonObject
import dev.mibot.host.protocol.AckStatus
import dev.mibot.host.protocol.CommandOutcome
import dev.mibot.runtime.esp.gimbal.GimbalTurnController
import dev.mibot.runtime.esp.gimbal.PhilipsGimbalController

/**
 * 远程 `FUNCTION` 里的云台指令：`GIMBAL_STEP` / `GIMBAL_RECENTER` / `GIMBAL_SET_MODE`。
 *
 * 云台是独立于 ESP 底盘的 BLE 硬件（`PhilipsGimbalController`），不经过 ARM / 250 ms 租约 /
 * DualLink 仲裁；这里只把远程参数校验完，转交给**与手机 App 手动按钮完全相同**的入口
 * （`RobotViewModel.rotateGimbal` / `recenterGimbal` / `setGimbalChannel`），因此远程不会多出
 * 第二条云台下发路径，也不会绕开软限位。
 *
 * 三条不妥协的语义：
 * 1. **非法参数回 REJECTED + 原因**，未知参数键也拒绝，不静默忽略；
 * 2. **云台未就绪（未连接 / 连接中 / 转动中）回 `GIMBAL_NOT_READY`**，绝不假装已转动；
 * 3. **本机云台没有俯仰轴**（`docs/audit/p2-gimbal-pitch-20261125.md`），`UP`/`DOWN` 显式回
 *    `GIMBAL_NO_PITCH_AXIS`，不钳位成 0、不改写成左右。
 *
 * [GimbalOps] 是注入点：`AppHostBridge` 把它接到真实的 `RobotViewModel`，单测用假实现验证解析与路由。
 */
class GimbalFunctionRouter(private val ops: GimbalOps) {

    /** 远程可用的云台能力。生产实现读 `RobotViewModel`，测试实现记录调用。 */
    interface GimbalOps {
        /** `DISCONNECTED` / `CONNECTING` / `READY` / `ROTATING` / `DONE` / `ERROR`。 */
        val stateName: String

        /** 与 `RobotViewModel.gimbalReady` 同义：`READY` 或 `DONE` 才允许下发。 */
        val ready: Boolean

        /** 当前转速通道名（`SLOW` / `SLOWEST` / `FAST` / `MEDIUM`）。 */
        val modeName: String

        /** 应用侧估算的偏航角（度，正 = 向左 / CCW）。设备没有绝对角度回读。 */
        val yawDeg: Double

        fun rotate(deg: Float, clockwise: Boolean, channel: PhilipsGimbalController.Channel?): GimbalTurnController.Outcome

        fun recenter(): GimbalTurnController.Outcome

        /** 持久化并立即生效；返回 false 表示没有写成功。 */
        fun setMode(channel: PhilipsGimbalController.Channel): Boolean
    }

    /** 是否是本路由负责的 FUNCTION 名；`AppHostBridge` 据此决定是否提前返回。 */
    fun handles(name: String): Boolean = name in NAMES

    /** 返回 null 仅当 [name] 不属于云台指令（由调用方的既有分支继续处理）。 */
    fun handle(name: String, params: JsonObject): CommandOutcome? = when (name) {
        NAME_STEP -> step(params)
        NAME_RECENTER -> recenter(params)
        NAME_SET_MODE -> setMode(params)
        else -> null
    }

    // ------------------------------------------------------------------ commands

    private fun step(params: JsonObject): CommandOutcome {
        unknownKeys(params, setOf("direction", "stepDeg", "channel"))?.let { return it }
        val direction = params.text("direction")
            ?: return reject("GIMBAL_BAD_DIRECTION: direction must be one of LEFT, RIGHT, UP, DOWN")
        if (direction !in DIRECTIONS) return reject("GIMBAL_BAD_DIRECTION: $direction")
        val stepDeg = params.number("stepDeg")
            ?: return reject("GIMBAL_BAD_STEP: stepDeg must be a number")
        if (!stepDeg.isFinite() || stepDeg < MIN_STEP_DEG || stepDeg > MAX_STEP_DEG) {
            return reject("GIMBAL_BAD_STEP: $stepDeg outside $MIN_STEP_DEG..$MAX_STEP_DEG degrees")
        }
        val channel: PhilipsGimbalController.Channel? = params.text("channel")?.let { name ->
            channelOf(name)
                ?: return reject("GIMBAL_BAD_CHANNEL: $name (SLOW, SLOWEST, FAST, MEDIUM)")
        }
        // 单轴云台：俯仰方向物理不可达，宁可回明确原因也不做水平方向的替代动作。
        if (direction == "UP" || direction == "DOWN") {
            return reject(
                "GIMBAL_NO_PITCH_AXIS: Philips DLK35102 has a single horizontal axis; " +
                    "$direction cannot be executed"
            )
        }
        if (!ops.ready) return notReady()
        // 正值 = 向左（CCW），与 `GimbalYaw` / `look_direction` 的符号约定一致。
        val outcome = ops.rotate(stepDeg.toFloat(), clockwise = direction == "RIGHT", channel = channel)
        return describe(outcome, if (direction == "LEFT") "left" else "right")
    }

    private fun recenter(params: JsonObject): CommandOutcome {
        unknownKeys(params, emptySet())?.let { return it }
        if (!ops.ready) return notReady()
        return describe(ops.recenter(), "recenter")
    }

    private fun setMode(params: JsonObject): CommandOutcome {
        unknownKeys(params, setOf("mode"))?.let { return it }
        val name = params.text("mode")
            ?: return reject("GIMBAL_BAD_MODE: mode must be one of SLOW, SLOWEST, FAST, MEDIUM")
        val channel = channelOf(name)
            ?: return reject("GIMBAL_BAD_MODE: $name (SLOW, SLOWEST, FAST, MEDIUM)")
        if (!ops.setMode(channel)) {
            return CommandOutcome(AckStatus.FAILED, "GIMBAL_MODE_NOT_PERSISTED: ${channel.name}")
        }
        return CommandOutcome(
            AckStatus.DONE,
            "GIMBAL_MODE_SET: mode=${channel.name} ${channel.label} ${channel.dps}deg/s (persisted)"
        )
    }

    // ------------------------------------------------------------------ helpers

    private fun describe(outcome: GimbalTurnController.Outcome, verb: String): CommandOutcome =
        when (outcome) {
            is GimbalTurnController.Outcome.Sent -> when {
                outcome.turnDeg <= 0.0 -> CommandOutcome(
                    AckStatus.DONE,
                    "GIMBAL_AT_TARGET: $verb needs no turn (yaw=${fmt(ops.yawDeg)}deg)"
                )
                else -> CommandOutcome(
                    AckStatus.ACCEPTED,
                    "GIMBAL_SENT: $verb ${fmt(outcome.turnDeg)}deg cw=${outcome.clockwise} " +
                        "clamped=${outcome.clamped} mode=${ops.modeName} yaw=${fmt(ops.yawDeg)}deg"
                )
            }
            is GimbalTurnController.Outcome.Refused ->
                reject("GIMBAL_REFUSED: ${outcome.reason}")
        }

    private fun notReady(): CommandOutcome = reject(
        "GIMBAL_NOT_READY: state=${ops.stateName} (connect the Philips gimbal in the Mi9 app first)"
    )

    private fun reject(detail: String) = CommandOutcome(AckStatus.REJECTED, detail)

    private fun unknownKeys(params: JsonObject, allowed: Set<String>): CommandOutcome? {
        val extra = params.keySet().filterNot { it in allowed }.sorted()
        return if (extra.isEmpty()) null
        else reject("GIMBAL_BAD_PARAM: unknown ${extra.joinToString(",")}")
    }

    private fun channelOf(name: String): PhilipsGimbalController.Channel? =
        PhilipsGimbalController.Channel.entries.firstOrNull { it.name == name }

    /** gson 的严格读取：类型不对也当作缺失，由调用方给出具体原因。 */
    private fun JsonObject.text(name: String): String? =
        get(name)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString

    private fun JsonObject.number(name: String): Double? =
        get(name)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }
            ?.let { runCatching { it.asDouble }.getOrNull() }

    private fun fmt(value: Double): String {
        val rounded = Math.round(value * 10.0) / 10.0
        return if (rounded == rounded.toLong().toDouble()) rounded.toLong().toString() else rounded.toString()
    }

    companion object {
        const val NAME_STEP = "GIMBAL_STEP"
        const val NAME_RECENTER = "GIMBAL_RECENTER"
        const val NAME_SET_MODE = "GIMBAL_SET_MODE"
        val NAMES = setOf(NAME_STEP, NAME_RECENTER, NAME_SET_MODE)
        val DIRECTIONS = setOf("LEFT", "RIGHT", "UP", "DOWN")
        const val MIN_STEP_DEG = 0.5
        const val MAX_STEP_DEG = 180.0
    }
}
