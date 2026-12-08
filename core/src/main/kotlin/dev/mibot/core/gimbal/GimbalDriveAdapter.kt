package dev.mibot.core.gimbal

import kotlin.math.abs
import kotlin.math.roundToLong

/**
 * 仲裁层与真实云台驱动之间的执行器适配（GIMBAL-DRIVE/1）。
 *
 * 背景：现有飞利浦 DLK35102 驱动只是"一次一帧、转完回 `DONE`"的相对转动接口
 * （`PhilipsGimbalController.rotate` + `GimbalTurnController.turn`），而仲裁器
 * [GimbalArbiter] 每 tick 输出一个平滑后的**绝对**偏航估算。两者节奏不同，必须有一层
 * 转换：把绝对目标折成 `target - estimatedYaw` 的相对增量，一帧发出去，等驱动回到
 * `READY`（即 `DONE`）再走下一拍。
 *
 * 本类是这个转换的**全部状态机**，跑在 `core` 纯 JVM 里，驱动只通过 [GimbalDrivePort]
 * 这个最小端口接触，因此时序、拒绝、断链、超时都能在 JVM 单测里复核，不需要 BLE。
 *
 * 时序约定（与驱动一致）：
 * - 一次只允许一个动作在途；在途期间新目标**丢弃**而不是排队 —— 见 [Action.HELD_IN_FLIGHT]；
 * - 下发以驱动受理（`rotate` 返回 true）为准，估算角由端口（`GimbalYaw.commit`）累加；
 * - 驱动 `State.DONE` 与 `State.READY` 在"能否下发"上等价，端口把它们都映射成 [GimbalDriveState.READY]；
 * - `rotate()` 只是把帧交给驱动的协程，状态翻到 `ROTATING` 有延迟，所以下发后至少
 *   [GimbalDriveConfig.minFlightGuardMs] 内不把 `READY` 当完成，避免一拍连发两帧。
 *
 * 角度约定与 [GimbalYaw] 一致：**正值 = 向左（CCW）**，[GimbalDrivePort.rotate] 的
 * `clockwise = true` 对应负方向。pitch 在现有硬件上没有物理轴，只做有限值校验，不下发。
 */
interface GimbalDrivePort {

    /** 驱动是否可下发。`ROTATING` 期间不得再发新帧。 */
    fun state(): GimbalDriveState

    /** 应用侧估算偏航角（驱动无绝对角度回读）。 */
    fun estimatedYawDeg(): Double

    /**
     * 相对转动 [turnDeg]（恒为正，方向由 [clockwise] 给出）。
     * 返回 true = 驱动受理入队（与 `GimbalTurnController.turn` 返回 `Sent` 等价）；
     * false = 拒绝（未就绪、写失败、已达软限位）。
     */
    fun rotate(turnDeg: Double, clockwise: Boolean): Boolean

    /** 按驱动当前档位估算这次转动的完成时长（毫秒），只用于本适配层的超时兜底。 */
    fun estimateDurationMs(turnDeg: Double): Long

    /** 急停：必须经驱动的停止帧实现（`PhilipsGimbalController.stop()`），不许在这里绕过。 */
    fun stop(): Boolean
}

/** 驱动可见的最小状态集合；`DISCONNECTED/CONNECTING/ERROR` 一律映射成 [UNAVAILABLE]。 */
enum class GimbalDriveState { READY, ROTATING, UNAVAILABLE }

/**
 * 适配层参数。
 *
 * - `minYawDeg/maxYawDeg`：兜底软限位；接线时应传 `GimbalYaw` 的 `±90°`（现网值），
 *   而不是契约 §5.3 的 AI 工具范围 `±180°`；
 * - `deadZoneDeg`：目标与估算角相差小于它视为到位，本拍不下发；
 * - `doneSlackMs`：驱动预计完成时长之外的额外容差，超过即判超时；
 * - `minFlightGuardMs`：下发后至少这么久才认 `READY` 为完成（防一拍连发）；
 * - `maxConsecutiveRejects`：连续拒绝达到该次数后熔断，停止尝试，直到 [GimbalDriveAdapter.reset]。
 *
 * 非法组合在构造时抛 [IllegalArgumentException]，不做静默纠正。
 */
data class GimbalDriveConfig(
    val minYawDeg: Double = -90.0,
    val maxYawDeg: Double = 90.0,
    val deadZoneDeg: Double = 1.0,
    val doneSlackMs: Long = 1_200L,
    val minFlightGuardMs: Long = 150L,
    val maxConsecutiveRejects: Int = 3,
) {
    init {
        require(minYawDeg.isFinite() && maxYawDeg.isFinite()) { "yaw 软限位必须是有限值" }
        require(minYawDeg <= maxYawDeg) { "minYawDeg($minYawDeg) 不能大于 maxYawDeg($maxYawDeg)" }
        require(deadZoneDeg.isFinite() && deadZoneDeg >= 0.0) { "deadZoneDeg 不能为负" }
        require(doneSlackMs >= 0L) { "doneSlackMs 不能为负" }
        require(minFlightGuardMs >= 0L) { "minFlightGuardMs 不能为负" }
        require(maxConsecutiveRejects >= 1) { "maxConsecutiveRejects 至少为 1" }
    }
}

/**
 * [GimbalAngleSink] 的实现：仲裁器每 tick 调用一次 [apply]，本类决定这一拍能不能下发一帧。
 *
 * 线程约定：与 [GimbalArbiter] 相同，单线程调用（UI/调度线程），内部不做同步。
 * 时钟可通过 [nowMs] 注入，默认单调时钟（不受系统改时间影响）。
 */
class GimbalDriveAdapter(
    private val port: GimbalDrivePort?,
    private val config: GimbalDriveConfig = GimbalDriveConfig(),
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000L },
    /** 运行时可变的软限位来源（现网接 `GimbalYaw.softMinDeg/softMaxDeg`）。 */
    private val minYawDeg: () -> Double = { config.minYawDeg },
    private val maxYawDeg: () -> Double = { config.maxYawDeg },
) : GimbalAngleSink {

    /** 本拍的处理结果；[apply] 的返回值只是它的 `delivered`。 */
    enum class Action {
        /** 本拍把一帧交给了驱动，进入在途等待。 */
        DISPATCHED,

        /** 目标已在死区内，无需动作（算正常处理）。 */
        NOOP_DEADZONE,

        /** 上一帧仍在途（含驱动尚未翻 `ROTATING` 的保护窗口），本拍丢弃，不排队。 */
        HELD_IN_FLIGHT,

        /** 在途超过"预计完成 + 容差"，驱动仍未回报完成；已解除在途，等待状态恢复。 */
        DONE_TIMEOUT,

        /** 驱动不可用（断链/连接中/错误）：不假装动作成功。 */
        LINK_LOST,

        /** 驱动拒绝本次下发（写失败、未就绪、软限位拒绝）。 */
        DRIVE_REJECTED,

        /** 连续拒绝达到上限，已熔断；调用 [GimbalDriveAdapter.reset] 才能重试。 */
        FAULT_LATCHED,

        /** 没有注入驱动端口。 */
        NO_PORT,

        /** 目标或 pitch 含 NaN/Infinity。 */
        INVALID_TARGET,

        /** 驱动回读的估算角不是有限值，不能据此算增量。 */
        ESTIMATE_INVALID,

        /** [GimbalDriveAdapter.stop] 已把停止交给驱动（实际结果以驱动状态回调为准）。 */
        STOPPED,
    }

    data class Outcome(
        /** 本拍是否算"已处理"；false 时 [GimbalArbiter] 会标 `degraded`。 */
        val delivered: Boolean,
        val action: Action,
        /** 上一帧是在本拍确认完成的（观察到了 `ROTATING` 或过了保护窗口后的 `READY`）。 */
        val completedPreviousTurn: Boolean = false,
        /** 上一帧是在本拍因超时被解除的。 */
        val previousTurnTimedOut: Boolean = false,
        val detail: String = "",
    ) {
        val token: String get() = action.name
    }

    private var inFlight = false
    private var inFlightDeg = 0.0
    private var inFlightStartedMs = 0L
    private var inFlightExpectedMs = 0L
    private var sawRotating = false

    private var consecutiveRejects = 0
    private var latched = false

    var lastOutcome: Outcome? = null
        private set

    /** 是否有一帧正在等驱动完成。 */
    val hasTurnInFlight: Boolean get() = inFlight

    /** 连续拒绝计数（测试 / 日志用）。 */
    val consecutiveRejectCount: Int get() = consecutiveRejects

    /** 是否已熔断。 */
    val isLatched: Boolean get() = latched

    override fun apply(yawDeg: Double, pitchDeg: Double): Boolean {
        val now = nowMs()
        if (!yawDeg.isFinite() || !pitchDeg.isFinite()) {
            return finish(Outcome(delivered = false, action = Action.INVALID_TARGET, detail = "yaw=$yawDeg pitch=$pitchDeg"))
        }
        val drive = port
            ?: return finish(Outcome(delivered = false, action = Action.NO_PORT, detail = "没有注入 GimbalDrivePort"))
        if (latched) {
            return finish(Outcome(delivered = false, action = Action.FAULT_LATCHED, detail = "连续拒绝 $consecutiveRejects 次，已熔断"))
        }

        var completedPrevious = false

        // 1. 先消化上一帧：完成 / 超时 / 断链，然后才允许考虑本拍新帧。
        if (inFlight) {
            when (drive.state()) {
                GimbalDriveState.UNAVAILABLE -> {
                    clearFlight()
                    return finish(
                        Outcome(
                            delivered = false,
                            action = Action.LINK_LOST,
                            detail = "在途 ${fmt(inFlightDeg)}° 时驱动不可用；估算角保留，设备按自身计时器收尾",
                        )
                    )
                }
                GimbalDriveState.ROTATING -> {
                    sawRotating = true
                    if (now - inFlightStartedMs > inFlightExpectedMs) {
                        clearFlight()
                        return finish(
                            Outcome(
                                delivered = false,
                                action = Action.DONE_TIMEOUT,
                                previousTurnTimedOut = true,
                                detail = "在途 ${fmt(inFlightDeg)}° 超过 ${inFlightExpectedMs}ms 未见完成",
                            )
                        )
                    }
                    return finish(
                        Outcome(
                            delivered = true,
                            action = Action.HELD_IN_FLIGHT,
                            detail = "驱动仍在 ROTATING（${now - inFlightStartedMs}ms）",
                        )
                    )
                }
                GimbalDriveState.READY -> {
                    val elapsed = now - inFlightStartedMs
                    if (sawRotating || elapsed >= config.minFlightGuardMs) {
                        clearFlight()
                        completedPrevious = true
                    } else {
                        // 驱动刚受理、还没翻 ROTATING：这一拍不能当完成，否则会连发第二帧。
                        return finish(
                            Outcome(
                                delivered = true,
                                action = Action.HELD_IN_FLIGHT,
                                detail = "等待驱动进入 ROTATING（${elapsed}ms < 保护窗口 ${config.minFlightGuardMs}ms）",
                            )
                        )
                    }
                }
            }
        }

        // 2. 本拍下发判定。
        when (drive.state()) {
            GimbalDriveState.UNAVAILABLE ->
                return finish(
                    Outcome(
                        delivered = false,
                        action = Action.LINK_LOST,
                        completedPreviousTurn = completedPrevious,
                        detail = "驱动不可用（未连接/连接中/错误）",
                    )
                )
            GimbalDriveState.ROTATING ->
                // A turn this adapter did not dispatch (manual button, or a previous turn that already
                // timed out and the device never finished) is not "delivered" by this beat. Reporting
                // delivered=true here told the arbiter a stuck/manual rotation was progressing.
                return finish(
                    Outcome(
                        delivered = false,
                        action = Action.HELD_IN_FLIGHT,
                        completedPreviousTurn = completedPrevious,
                        detail = "驱动正在执行其它动作，本拍未下发",
                    )
                )
            GimbalDriveState.READY -> Unit
        }

        val estimate = drive.estimatedYawDeg()
        if (!estimate.isFinite()) {
            return finish(
                Outcome(
                    delivered = false,
                    action = Action.ESTIMATE_INVALID,
                    completedPreviousTurn = completedPrevious,
                    detail = "估算角为 $estimate，拒绝据其算增量",
                )
            )
        }

        val a = minYawDeg()
        val b = maxYawDeg()
        val lo = minOf(a, b)
        val hi = maxOf(a, b)
        val target = yawDeg.coerceIn(lo, hi)
        val delta = target - estimate
        if (abs(delta) < EPSILON_DEG || abs(delta) <= config.deadZoneDeg) {
            return finish(
                Outcome(
                    delivered = true,
                    action = Action.NOOP_DEADZONE,
                    completedPreviousTurn = completedPrevious,
                    detail = "target=${fmt(target)}° estimate=${fmt(estimate)}° delta=${fmt(delta)}°",
                )
            )
        }

        val magnitude = abs(delta)
        val clockwise = delta < 0
        val accepted = runCatching { drive.rotate(magnitude, clockwise) }.getOrDefault(false)
        if (!accepted) {
            consecutiveRejects += 1
            if (consecutiveRejects >= config.maxConsecutiveRejects) {
                latched = true
                return finish(
                    Outcome(
                        delivered = false,
                        action = Action.FAULT_LATCHED,
                        detail = "驱动连续拒绝 $consecutiveRejects 次，已熔断（需 reset()）",
                    )
                )
            }
            return finish(
                Outcome(
                    delivered = false,
                    action = Action.DRIVE_REJECTED,
                    detail = "驱动拒绝 ${fmt(magnitude)}° cw=$clockwise（第 $consecutiveRejects 次）",
                )
            )
        }

        consecutiveRejects = 0
        inFlight = true
        inFlightDeg = magnitude
        inFlightStartedMs = now
        inFlightExpectedMs = drive.estimateDurationMs(magnitude) + config.doneSlackMs
        sawRotating = false
        return finish(
            Outcome(
                delivered = true,
                action = Action.DISPATCHED,
                completedPreviousTurn = completedPrevious,
                detail = "派发 ${fmt(magnitude)}° cw=$clockwise target=${fmt(target)}° estimate=${fmt(estimate)}°",
            )
        )
    }

    /**
     * 急停：只清在途标记并把停止交给驱动，**不自己构造停止帧**——必须走
     * `PhilipsGimbalController.stop()`。返回 true 表示停止帧已交给驱动，
     * 真正的"已停"以驱动状态回调为准。
     *
     * 熔断状态不清除：停止动作本身不修复链路，仍由 [reset] 重新使能。
     */
    fun stop(): Boolean {
        val drive = port
            ?: return finish(Outcome(delivered = false, action = Action.NO_PORT, detail = "stop: 没有注入 GimbalDrivePort"))
        clearFlight()
        val requested = runCatching { drive.stop() }.getOrDefault(false)
        return finish(
            Outcome(
                delivered = requested,
                action = Action.STOPPED,
                detail = if (requested) "停止帧已交给驱动" else "驱动拒绝停止请求",
            )
        )
    }

    /** 清除熔断、在途与连续拒绝计数；不发送任何帧。驱动重新 READY 后由上层调用。 */
    fun reset() {
        clearFlight()
        consecutiveRejects = 0
        latched = false
    }

    private fun clearFlight() {
        inFlight = false
        inFlightDeg = 0.0
        inFlightStartedMs = 0L
        inFlightExpectedMs = 0L
        sawRotating = false
    }

    private fun finish(outcome: Outcome): Boolean {
        lastOutcome = outcome
        return outcome.delivered
    }

    private fun fmt(value: Double): Double = (value * 10).roundToLong() / 10.0

    private companion object {
        const val EPSILON_DEG = 1e-6
    }
}
