package dev.mibot.core.gimbal

import kotlin.math.abs

/**
 * 云台控制来源的优先级。序号越小越高，顺序与 `docs/contracts/system-contract.md` §5.2 冻结表一致：
 * Manual Override > Safety/Recenter > Explicit AI Tool Call > Vision Tracking > Mood/Idle Motion。
 *
 * 这里是纯算法层：不引用 Android、BLE 或任何设备类型，输入是"谁想要转到哪个角度"，
 * 输出是"这一刻朝向哪里、是否真的下发成功"。
 */
enum class GimbalPriority {
    MANUAL,
    SAFETY,
    AI,
    TRACK,
    MOOD,
}

/** 绝对朝向目标（度）。正值 yaw = 向左（CCW），与现有 [GimbalYaw] / `look_direction` 符号一致。 */
data class GimbalTarget(val yawDeg: Double, val pitchDeg: Double) {
    val finite: Boolean get() = yawDeg.isFinite() && pitchDeg.isFinite()
}

/**
 * 输出级的全部可配置参数。
 *
 * - 角度夹紧：`yawMin/Max`、`pitchMin/Max`（契约 §5.3 的 AI 工具范围为默认值）；
 * - 速率限制：`max*RateDps`（度/秒），每次 tick 的位移不超过 `rate * dt`；
 * - 死区：目标与当前夹角小于 `*DeadZoneDeg` 时视为已到位，不再追，避免抖动；
 * - 阻尼：指数趋近系数，`1.0` = 瞬时到目标，`<1.0` = 每 tick 只走剩余误差的一部分；
 * - tick 时钟：`nominalTickMs`（首次 / 无历史时的 dt）、`maxTickGapMs`（间隔过长时的 dt 上限，
 *   防止卡顿一次之后云台按几秒的位移量猛甩）。
 *
 * 非法组合在构造时抛 [IllegalArgumentException]，不做静默纠正。
 */
data class GimbalLimits(
    val yawMinDeg: Double = -180.0,
    val yawMaxDeg: Double = 180.0,
    val pitchMinDeg: Double = -45.0,
    val pitchMaxDeg: Double = 45.0,
    val maxYawRateDps: Double = 45.0,
    val maxPitchRateDps: Double = 30.0,
    val yawDeadZoneDeg: Double = 1.0,
    val pitchDeadZoneDeg: Double = 0.5,
    val damping: Double = 0.35,
    val nominalTickMs: Long = 50L,
    val maxTickGapMs: Long = 250L,
) {
    init {
        require(yawMinDeg.isFinite() && yawMaxDeg.isFinite()) { "yaw 限位必须是有限值" }
        require(pitchMinDeg.isFinite() && pitchMaxDeg.isFinite()) { "pitch 限位必须是有限值" }
        require(yawMinDeg <= yawMaxDeg) { "yawMinDeg($yawMinDeg) 不能大于 yawMaxDeg($yawMaxDeg)" }
        require(pitchMinDeg <= pitchMaxDeg) { "pitchMinDeg($pitchMinDeg) 不能大于 pitchMaxDeg($pitchMaxDeg)" }
        require(maxYawRateDps.isFinite() && maxYawRateDps > 0.0) { "maxYawRateDps 必须为正的有限值" }
        require(maxPitchRateDps.isFinite() && maxPitchRateDps > 0.0) { "maxPitchRateDps 必须为正的有限值" }
        require(yawDeadZoneDeg.isFinite() && yawDeadZoneDeg >= 0.0) { "yawDeadZoneDeg 不能为负" }
        require(pitchDeadZoneDeg.isFinite() && pitchDeadZoneDeg >= 0.0) { "pitchDeadZoneDeg 不能为负" }
        require(damping.isFinite() && damping > 0.0 && damping <= 1.0) { "damping 必须在 (0, 1] 内" }
        require(nominalTickMs > 0L) { "nominalTickMs 必须为正" }
        require(maxTickGapMs > 0L) { "maxTickGapMs 必须为正" }
    }

    fun clamp(target: GimbalTarget): GimbalTarget = GimbalTarget(
        yawDeg = target.yawDeg.coerceIn(yawMinDeg, yawMaxDeg),
        pitchDeg = target.pitchDeg.coerceIn(pitchMinDeg, pitchMaxDeg),
    )

    fun isClamped(target: GimbalTarget): Boolean {
        val c = clamp(target)
        return c.yawDeg != target.yawDeg || c.pitchDeg != target.pitchDeg
    }
}

/**
 * 限位 + 速率 + 死区 + 阻尼的输出级，持有"应用侧估算角"。
 *
 * 不发送任何东西，只把目标变成一次允许的位移；谁去下发由 [GimbalAngleSink] 决定。
 * [yawDeg]/[pitchDeg] 是估算值，不是设备回读（飞利浦云台没有绝对角度回读）。
 */
class GimbalMotionLimiter(val limits: GimbalLimits = GimbalLimits()) {

    var yawDeg: Double = 0.0
        private set
    var pitchDeg: Double = 0.0
        private set

    private var lastTickMs: Long? = null

    data class Result(
        val yawDeg: Double,
        val pitchDeg: Double,
        val moved: Boolean,
        val clamped: Boolean,
        val dtMs: Long,
    )

    /** 重新定义零点：纯软件操作，下次 tick 以新位置为起点。 */
    fun reset(yawDeg: Double = 0.0, pitchDeg: Double = 0.0) {
        require(yawDeg.isFinite() && pitchDeg.isFinite()) { "零点必须是有限值" }
        this.yawDeg = yawDeg.coerceIn(limits.yawMinDeg, limits.yawMaxDeg)
        this.pitchDeg = pitchDeg.coerceIn(limits.pitchMinDeg, limits.pitchMaxDeg)
        lastTickMs = null
    }

    /**
     * 朝 [target] 走一步。目标先夹紧，再按死区/阻尼/速率生成位移。
     * 同一个 [nowMs] 重复调用不会产生额外位移（dt 被夹到 1 ms 以上，但 `dt=0` 不累加）。
     */
    fun step(target: GimbalTarget, nowMs: Long): Result {
        require(target.finite) { "目标角度必须有限" }
        val dtMs = advanceClock(nowMs)
        val clampedTarget = limits.clamp(target)
        val clamped = clampedTarget.yawDeg != target.yawDeg || clampedTarget.pitchDeg != target.pitchDeg

        val yawError = deadZoneError(clampedTarget.yawDeg - yawDeg, limits.yawDeadZoneDeg)
        val pitchError = deadZoneError(clampedTarget.pitchDeg - pitchDeg, limits.pitchDeadZoneDeg)
        if (yawError == 0.0 && pitchError == 0.0) {
            return Result(yawDeg, pitchDeg, moved = false, clamped = clamped, dtMs = dtMs)
        }

        val dtSec = dtMs / 1000.0
        val nextYaw = yawDeg + limitByRate(yawError * limits.damping, limits.maxYawRateDps * dtSec)
        val nextPitch = pitchDeg + limitByRate(pitchError * limits.damping, limits.maxPitchRateDps * dtSec)
        val moved = abs(nextYaw - yawDeg) > EPSILON_DEG || abs(nextPitch - pitchDeg) > EPSILON_DEG
        yawDeg = nextYaw.coerceIn(limits.yawMinDeg, limits.yawMaxDeg)
        pitchDeg = nextPitch.coerceIn(limits.pitchMinDeg, limits.pitchMaxDeg)
        return Result(yawDeg, pitchDeg, moved, clamped, dtMs)
    }

    private fun advanceClock(nowMs: Long): Long {
        val previous = lastTickMs
        lastTickMs = nowMs
        if (previous == null) return limits.nominalTickMs
        return (nowMs - previous).coerceIn(0L, limits.maxTickGapMs)
    }

    private fun deadZoneError(error: Double, deadZone: Double): Double =
        if (abs(error) <= deadZone) 0.0 else error

    private fun limitByRate(delta: Double, maxDelta: Double): Double =
        delta.coerceIn(-maxDelta, maxDelta)

    private companion object {
        const val EPSILON_DEG = 1e-6
    }
}

/** 真正把角度交给设备的一侧；返回 false 表示未受理（断链、ROTATING、写失败）。 */
fun interface GimbalAngleSink {
    fun apply(yawDeg: Double, pitchDeg: Double): Boolean
}

/**
 * 云台优先级仲裁器（契约 §5.2）。
 *
 * 规则：
 * - 高优先级请求**抢占**当前 owner，低优先级被直接释放，不排队；
 * - 同级请求只有来源 `ownerId` 与当前 owner 相同时才更新目标（手动按住即属于这种连续输入），
 *   不同 owner 的后来者返回 [Decision.Rejected]（`SAME_PRIORITY_HELD`）；
 * - Manual Override 带释放超时：最后一次 MANUAL 请求后 [GimbalArbiterConfig.manualReleaseMs] 内没有
 *   新的 MANUAL 输入，owner 自动清空，[tick] 回到 Idle；超时后同一来源重新请求才能再接管；
 * - 仲裁输出带 `reason`（优先级），供 UI 回显。
 *
 * 线程约定：单线程调用（UI/调度线程），不做同步。所有角度均为估算角，不是设备回读。
 */
class GimbalArbiter(
    private val config: GimbalArbiterConfig = GimbalArbiterConfig(),
    private val sink: GimbalAngleSink? = null,
) {

    private data class Owner(
        val priority: GimbalPriority,
        val ownerId: String,
        /** 调用方提交的原始目标；夹紧在每次读取时按当前限位计算。 */
        val rawTarget: GimbalTarget,
        /** 仅 MANUAL 有值：到这个时刻还没有新的 MANUAL 输入就自动释放。 */
        val manualDeadlineMs: Long?,
    )

    private var owner: Owner? = null
    val limiter = GimbalMotionLimiter(config.limits)

    val currentYawDeg: Double get() = limiter.yawDeg
    val currentPitchDeg: Double get() = limiter.pitchDeg
    val currentPriority: GimbalPriority? get() = owner?.priority
    val currentOwnerId: String? get() = owner?.ownerId
    val currentTarget: GimbalTarget? get() = owner?.let { config.limits.clamp(it.rawTarget) }

    sealed interface Decision {
        /** [preempted] 是被本次请求挤掉的优先级；无抢占时为 null。[updated] 表示同级同来源的目标刷新。 */
        data class Accepted(
            val priority: GimbalPriority,
            val ownerId: String,
            val target: GimbalTarget,
            val preempted: GimbalPriority?,
            val updated: Boolean,
        ) : Decision

        data class Rejected(val code: String, val detail: String) : Decision
    }

    /**
     * 仲裁输出。`active=false` 表示当前没有 owner（空闲或手动超时已释放），此时不产生任何动作。
     * `degraded=true` 表示没有执行器（或执行器拒绝），角度只在算法内计算，没有真的动。
     */
    data class Output(
        val active: Boolean,
        val reason: GimbalPriority?,
        val ownerId: String?,
        val target: GimbalTarget?,
        val yawDeg: Double,
        val pitchDeg: Double,
        val moved: Boolean,
        val clamped: Boolean,
        val delivered: Boolean,
        val degraded: Boolean,
        val note: String? = null,
    )

    /**
     * 提交一条请求。
     *
     * @param priority 来源优先级
     * @param target 绝对目标角度（有限值；非有限值直接 Rejected）
     * @param nowMs 调用方单调时钟（毫秒）
     * @param ownerId 来源标识，用于同级"后来者不抢占"与手动连续输入刷新
     * @param holdMs 仅 MANUAL 生效，覆盖 [GimbalArbiterConfig.manualReleaseMs]，必须为正
     */
    fun request(
        priority: GimbalPriority,
        target: GimbalTarget,
        nowMs: Long,
        ownerId: String = "",
        holdMs: Long? = null,
    ): Decision {
        if (!target.finite) return Decision.Rejected("NOT_FINITE", "目标包含 NaN/Infinity：$target")
        if (holdMs != null && holdMs <= 0L) {
            return Decision.Rejected("INVALID_HOLD", "holdMs 必须为正，收到 $holdMs")
        }
        val expiration = expireIfNeeded(nowMs)
        val current = owner
        val deadline = if (priority == GimbalPriority.MANUAL) {
            nowMs + (holdMs ?: config.manualReleaseMs)
        } else {
            null
        }
        return when {
            current == null -> accept(priority, ownerId, target, deadline, preempted = null, updated = false)
            priority.ordinal < current.priority.ordinal ->
                accept(priority, ownerId, target, deadline, preempted = current.priority, updated = false)
            priority == current.priority && ownerId == current.ownerId ->
                accept(priority, ownerId, target, deadline, preempted = null, updated = true)
            priority == current.priority -> Decision.Rejected(
                "SAME_PRIORITY_HELD",
                "同级 ${priority.name} 已由 ${current.ownerId.ifEmpty { "匿名" }} 持有，后来者不抢占（expired=$expiration）",
            )
            else -> Decision.Rejected(
                "LOWER_PRIORITY_HELD",
                "${priority.name} 低于当前 owner ${current.priority.name}，必须先等它释放或超时",
            )
        }
    }

    /** 主动释放。[ownerId] 非空时要求来源一致；不匹配返回 false。 */
    fun release(priority: GimbalPriority, nowMs: Long = 0L, ownerId: String = ""): Boolean {
        expireIfNeeded(nowMs)
        val current = owner ?: return false
        if (current.priority != priority) return false
        if (ownerId.isNotEmpty() && current.ownerId != ownerId) return false
        owner = null
        return true
    }

    /** 紧急取消（STOP）：清空 owner，冻结当前估算角。设备停止帧由调用方另行下发。 */
    fun cancelAll(): Boolean {
        val had = owner != null
        owner = null
        return had
    }

    /** 纯软件零点（与物理回中区分）：只重置估算角，不影响 owner。 */
    fun setZeroPoint(yawDeg: Double = 0.0, pitchDeg: Double = 0.0) {
        limiter.reset(yawDeg, pitchDeg)
    }

    /**
     * 推进一拍。没有 owner（空闲/超时）返回 `active=false`，不产生位移。
     * 有 owner 且没有执行器时 `degraded=true`、`delivered=false`，估算角不前进。
     */
    fun tick(nowMs: Long): Output {
        val expirationNote = expireIfNeeded(nowMs)
        val current = owner
        if (current == null) {
            return Output(
                active = false,
                reason = null,
                ownerId = null,
                target = null,
                yawDeg = limiter.yawDeg,
                pitchDeg = limiter.pitchDeg,
                moved = false,
                clamped = false,
                delivered = false,
                degraded = false,
                note = expirationNote,
            )
        }
        val clampedTarget = config.limits.clamp(current.rawTarget)
        val actuator = sink
        if (actuator == null) {
            return Output(
                active = true,
                reason = current.priority,
                ownerId = current.ownerId,
                target = clampedTarget,
                yawDeg = limiter.yawDeg,
                pitchDeg = limiter.pitchDeg,
                moved = false,
                clamped = config.limits.isClamped(current.rawTarget),
                delivered = false,
                degraded = true,
                note = "NO_ACTUATOR",
            )
        }
        val result = limiter.step(clampedTarget, nowMs)
        val delivered = runCatching { actuator.apply(result.yawDeg, result.pitchDeg) }.getOrDefault(false)
        return Output(
            active = true,
            reason = current.priority,
            ownerId = current.ownerId,
            target = clampedTarget,
            yawDeg = result.yawDeg,
            pitchDeg = result.pitchDeg,
            moved = result.moved,
            clamped = config.limits.isClamped(current.rawTarget),
            delivered = delivered,
            degraded = !delivered,
            note = if (delivered) null else "ACTUATOR_REFUSED",
        )
    }

    private fun accept(
        priority: GimbalPriority,
        ownerId: String,
        rawTarget: GimbalTarget,
        deadline: Long?,
        preempted: GimbalPriority?,
        updated: Boolean,
    ): Decision {
        owner = Owner(priority, ownerId, rawTarget, deadline)
        return Decision.Accepted(priority, ownerId, config.limits.clamp(rawTarget), preempted, updated)
    }

    private fun expireIfNeeded(nowMs: Long): String? {
        val current = owner ?: return null
        val deadline = current.manualDeadlineMs ?: return null
        if (nowMs < deadline) return null
        owner = null
        return "MANUAL_RELEASED_TIMEOUT"
    }
}

/** 仲裁器配置：除限位/平滑参数外的行为参数。 */
data class GimbalArbiterConfig(
    val limits: GimbalLimits = GimbalLimits(),
    /** 最后一次 MANUAL 输入后多久没有新输入就交还控制权。契约默认 3 s。 */
    val manualReleaseMs: Long = 3_000L,
) {
    init {
        require(manualReleaseMs > 0L) { "manualReleaseMs 必须为正" }
    }
}
