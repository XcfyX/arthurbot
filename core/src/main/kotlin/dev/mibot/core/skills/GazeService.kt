package dev.mibot.core.skills

/**
 * 云台（head/gimbal）在技能层的窄接口：`:core` 只认识它，实现放在 `:app`（飞利浦 BLE 云台）。
 *
 * ## 三条不可妥协的约定
 *
 * 1. **[look]/[sweep] 是观察类技能的"无感回退"通道**（`look_direction` / `inspect` / `search`）：
 *    不可用或抛异常时调用方回退到原有底盘行为，不阻塞决策循环。
 * 2. **canonical v1.3 的云台四件（[lookAtDeg] / [scan] / [track] / [recenter]）没有回退**：
 *    一次云台动作要么被受理、要么给出原因（[GazeOutcome]），绝不静默改成机身旋转——那会让
 *    "云台看看左边"实际把整车转过去。这条是防假绿测试 E 的核心。
 * 3. **[stop] 只下发停止请求，不宣称机械已停**：云台没有绝对角度回读，也没有到位确认协议。
 *
 * 角度约定：**正值 = 向左（CCW）**，与 [Skill.LookDirection] / `GimbalYaw` 一致。
 * [yawLimitsDeg] 返回的是设备软限位（保护排线），不是"真实角度的可信范围"。
 */
interface GazeService {
    fun available(): Boolean = false

    /** 当前估计偏航角（度，左正）；没有软件限位跟踪时为 null。 */
    fun estimatedYawDeg(): Double? = null

    suspend fun look(angleRad: Double): Boolean = false
    suspend fun sweep(): Boolean = false

    /** 软限位（度，左正）。null = 这个云台没有可用的绝对角度/限位信息，绝对目标一律拒绝。 */
    fun yawLimitsDeg(): ClosedFloatingPointRange<Double>? = null

    /** 转到**绝对**偏航角（度，左正）。超出软限位必须拒绝，不静默钳位。 */
    suspend fun lookAtDeg(yawDeg: Double): GazeOutcome = GazeOutcome.Unavailable("云台未接入：不能执行绝对偏航")

    /** 在软限位内左右环视一次（不是整圈，也不宣称整圈）。 */
    suspend fun scan(): GazeOutcome = GazeOutcome.Unavailable("云台未接入：不能环视")

    /** 跟随一个视觉目标标签；需要视觉闭环，未接线时如实返回 [GazeOutcome.Unavailable]。 */
    suspend fun track(label: String): GazeOutcome = GazeOutcome.Unavailable("云台跟踪未接线：没有视觉闭环控制器")

    /** 回中：回到估算 0°。 */
    suspend fun recenter(): GazeOutcome = GazeOutcome.Unavailable("云台未接入：不能回中")

    /** 急停：只下发停止请求（未连接则什么都不发），绝不宣称机械已停。 */
    fun stop() {}
}

/**
 * 一次云台动作的结果。三态而不是 Boolean：受理、被拒（带原因）、不可用必须能被上层分开报告，
 * 否则"未连接"会被写成"已完成"。
 */
sealed interface GazeOutcome {
    /** 设备已受理下发。云台自带动作计时器，这里**不**等待机械转完。 */
    data class Accepted(val detail: String) : GazeOutcome
    /** 有云台但这次不能做（未就绪 / 超出软限位 / 设备拒绝），[reason] 是给用户看的原因。 */
    data class Refused(val reason: String) : GazeOutcome
    /** 没有可用的云台通道（未接入 / 未连接 / 没有限位信息）。 */
    data class Unavailable(val reason: String) : GazeOutcome
}

/** 默认实现：没有云台。所有既有调用方保持原行为（纯底盘）。 */
object NoGazeService : GazeService
