package dev.mibot.runtime.esp.gimbal

import kotlin.math.abs
import kotlin.math.roundToLong

/**
 * 云台软件限位与"估算偏航角"。
 *
 * 云台没有绝对角度回读：`0x02` 完成回包只说明"转完了"，不带累计角度。因此应用侧维护一个
 * **估算值**，每次成功下发后按同一符号累加；软限位的意义是**保护云台的排线不被同方向无限绕死**，
 * 而不是宣称知道了真实角度。
 *
 * 符号约定与 `Skill.LookDirection` / `GazeService` 一致：
 * **正值 = 向左（CCW）**，负值 = 向右（CW）。`clockwise = false` 对应正方向。
 *
 * 到达限位时的处理：
 * - 还有余量 → 裁到边界（`clamped = true`），这次只转到限位；
 * - 已贴边且还要往外转 → 拒绝并返回「已达限位」，由调用方回退底盘旋转或提示用户。
 * 两种都不会让云台继续同方向绕。
 */
class GimbalYaw(
    minDeg: Double = DEFAULT_MIN_DEG,
    maxDeg: Double = DEFAULT_MAX_DEG,
) {
    companion object {
        const val DEFAULT_MIN_DEG = -90.0
        const val DEFAULT_MAX_DEG = 90.0
        /**
         * Hard physical bound for a soft limit, independent of what the settings page saves.
         *
         * A soft limit is the only protection against winding the ribbon cable, so a corrupt or
         * hostile saved value (for example ±100000°) must not become an effectively unlimited
         * range. The same half-turn contract the arbiter layer defaults to (±180°) is the ceiling.
         */
        const val PHYSICAL_LIMIT_DEG = 180.0
        /** 小于这个角度认为"没有可见动作"，直接当作已到位。 */
        private const val EPSILON_DEG = 0.01
    }

    private var minLimit = minDeg
    private var maxLimit = maxDeg

    @get:Synchronized
    @set:Synchronized
    var softMinDeg: Double
        get() = minLimit
        set(value) { minLimit = value; normalize() }

    @get:Synchronized
    @set:Synchronized
    var softMaxDeg: Double
        get() = maxLimit
        set(value) { maxLimit = value; normalize() }

    /** 估算偏航角；只在本 App 进程内有效，重启后从 0 开始（真机断电同理）。 */
    @get:Synchronized
    var estimatedYawDeg: Double = 0.0
        private set

    init {
        normalize()
    }

    /** 一次要被下发到设备的动作。`turnDeg` 恒为正，方向由 [clockwise] 给出。 */
    data class TurnPlan(val turnDeg: Double, val clockwise: Boolean, val clamped: Boolean)

    sealed interface Plan {
        /** `plan == null` 表示角度已经是目标值，无需下发。 */
        data class Ok(val plan: TurnPlan?) : Plan
        data class ReachedLimit(val message: String) : Plan
    }

    /**
     * 计算相对当前估算值转 [deltaDeg] 的动作。
     *
     * @return [Plan.Ok] 可下发（或无需下发），[Plan.ReachedLimit] 表示已到软限位。
     */
    @Synchronized
    fun plan(deltaDeg: Double): Plan {
        if (!deltaDeg.isFinite()) return Plan.ReachedLimit("角度无效")
        if (abs(deltaDeg) < EPSILON_DEG) return Plan.Ok(null)
        val target = (estimatedYawDeg + deltaDeg).coerceIn(minLimit, maxLimit)
        if (abs(target - estimatedYawDeg) < EPSILON_DEG) {
            return Plan.ReachedLimit(
                "已达限位（当前 ${fmt(estimatedYawDeg)}°，限位 ${fmt(minLimit)}°~${fmt(maxLimit)}°）"
            )
        }
        val signed = target - estimatedYawDeg
        return Plan.Ok(TurnPlan(
            turnDeg = abs(signed),
            clockwise = signed < 0,
            clamped = abs(abs(signed) - abs(deltaDeg)) > EPSILON_DEG,
        ))
    }

    /** 设备已受理本次动作：按同一符号累加估算值。 */
    @Synchronized
    fun commit(plan: TurnPlan) {
        estimatedYawDeg = (estimatedYawDeg + if (plan.clockwise) -plan.turnDeg else plan.turnDeg)
            .coerceIn(minLimit, maxLimit)
    }

    /**
     * 回中：算出回到 0 的动作。**不**在这里把估算值归零——只有设备真的受理了这次动作，
     * 调用方才通过 [commit] 把估算值写成 0，否则"拒绝/写失败"会凭空丢掉真实角度。
     */
    @Synchronized
    fun recenter(): Plan {
        val yaw = estimatedYawDeg
        if (abs(yaw) < EPSILON_DEG) return Plan.Ok(null)
        // yaw 为正（向左）时，回中需要向右（clockwise = true）。
        return Plan.Ok(TurnPlan(turnDeg = abs(yaw), clockwise = yaw > 0, clamped = false))
    }

    /** 把当前估算值定义为零点。不产生任何设备动作。 */
    @Synchronized
    fun setZeroPoint() {
        estimatedYawDeg = 0.0
    }

    @Synchronized
    private fun normalize() {
        if (!minLimit.isFinite()) minLimit = DEFAULT_MIN_DEG
        if (!maxLimit.isFinite()) maxLimit = DEFAULT_MAX_DEG
        minLimit = minLimit.coerceIn(-PHYSICAL_LIMIT_DEG, PHYSICAL_LIMIT_DEG)
        maxLimit = maxLimit.coerceIn(-PHYSICAL_LIMIT_DEG, PHYSICAL_LIMIT_DEG)
        if (minLimit > maxLimit) { val t = minLimit; minLimit = maxLimit; maxLimit = t }
        estimatedYawDeg = estimatedYawDeg.coerceIn(minLimit, maxLimit)
    }

    private fun fmt(value: Double): String = ((value * 10).roundToLong() / 10.0).toString()
}
