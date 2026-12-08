package dev.mibot.core.expression

import dev.mibot.core.state.FaceExpression

/**
 * 表达系统（`EXPR-MOOD/1`）：`Mood × Activity × CurrentGoal` 的**纯函数**映射，
 * 产出一组「云台朝向 / 灯效 / 表情 / 过渡时间」参数。
 *
 * 对齐 `docs/contracts/system-contract.md` §7（MOOD-1）：
 * - 表情由 `Mood × Activity` 二维查表决定；`Goal` 只做角标与朝向微调，不改表情；
 * - 过渡时间默认 300 ms；
 * - 低电（`soc < 20%`）强制 `Activity=LOW_BATTERY` 且 `Mood` 不得为 `HAPPY`。
 *
 * **只产参数，不驱动设备。** 输出的 [ExpressionOutput.gimbal] 是静态目标角（度），
 * 需要由运行时经 `GimbalArbiter`（`MOOD` 优先级）下发；[ExpressionOutput.light] 是颜色/亮度/波形，
 * 由灯效执行器消费；表情交给 FaceEngine。本类不引用任何 GIMBAL/Android/BLE 类型。
 *
 * **非法输入回落默认，不抛异常。** 传入 null 心情/活动、超长或含控制字符的目标文本、
 * 越界电量，都不抛出，而是落到 `CALM` / `IDLE` / 空目标，并在 [ExpressionOutput.usedFallback]
 * 与 [ExpressionOutput.reason] 里标出。
 */
object ExpressionSystem {

    const val MAX_GOAL_TEXT_CHARS = 40
    const val DEFAULT_TRANSITION_MS = 300
    /** 低电阈值，与 §7 一致。 */
    const val LOW_BATTERY_PCT = 20

    /** 解析：返回一个完整、有限、限幅在云台范围内的参数集。 */
    fun resolve(
        mood: Mood?,
        activity: Activity?,
        goal: CurrentGoal? = null,
        batteryPercent: Int? = null,
    ): ExpressionOutput {
        val notes = mutableListOf<String>()
        var usedFallback = false

        var effectiveMood = mood
        if (effectiveMood == null) {
            effectiveMood = Mood.CALM
            usedFallback = true
            notes += "mood_null→CALM"
        }
        var effectiveActivity = activity
        if (effectiveActivity == null) {
            effectiveActivity = Activity.IDLE
            usedFallback = true
            notes += "activity_null→IDLE"
        }
        var effectiveGoal = goal
        if (effectiveGoal == null) {
            effectiveGoal = CurrentGoal()
            usedFallback = true
            notes += "goal_null→default"
        }

        // 目标文本校验：超长或含控制字符视为非法，回落为空文本（不改图标）。
        var goalText = effectiveGoal.text
        if (goalText.length > MAX_GOAL_TEXT_CHARS) {
            goalText = ""
            usedFallback = true
            notes += "goal_text_too_long→\"\""
        }
        if (goalText.any { it.isISOControl() }) {
            goalText = goalText.filter { !it.isISOControl() }
            usedFallback = true
            notes += "goal_text_control_chars_stripped"
        }

        // 电量：越界视为未知（不触发低电规则）；<20% 强制 LOW_BATTERY 且 HAPPY→CALM。
        var lowBattery = false
        if (batteryPercent != null) {
            if (batteryPercent !in 0..100) {
                usedFallback = true
                notes += "battery_out_of_range→ignored"
            } else if (batteryPercent < LOW_BATTERY_PCT) {
                lowBattery = true
                effectiveActivity = Activity.LOW_BATTERY
                if (effectiveMood == Mood.HAPPY) {
                    effectiveMood = Mood.CALM
                    notes += "low_battery: HAPPY→CALM"
                }
            }
        }

        val expression = expressionFor(effectiveMood, effectiveActivity)
        val gimbal = gimbalFor(effectiveMood, effectiveActivity, effectiveGoal.icon)
        val light = lightFor(effectiveMood, effectiveActivity)
        val reason = buildString {
            append(effectiveMood.name).append('×').append(effectiveActivity.name)
            if (lowBattery) append(" (low_battery)")
            if (notes.isNotEmpty()) append(" [").append(notes.joinToString("; ")).append(']')
        }
        return ExpressionOutput(
            expression = expression,
            gimbal = gimbal,
            light = light,
            goalText = goalText,
            goalIcon = effectiveGoal.icon,
            transitionMs = DEFAULT_TRANSITION_MS,
            reason = reason,
            usedFallback = usedFallback,
        )
    }

    /** `Mood × Activity` → 表情。二维查表的核心；未列举的组合落到保守默认。 */
    fun expressionFor(mood: Mood, activity: Activity): FaceExpression = when (activity) {
        Activity.AVOIDING -> FaceExpression.ALERT
        Activity.LOW_BATTERY -> if (mood == Mood.TIRED) FaceExpression.SLEEPY else FaceExpression.WAITING
        Activity.TRACKING -> FaceExpression.TRACKING
        Activity.THINKING -> if (mood == Mood.CONFUSED) FaceExpression.CONFUSED else FaceExpression.THINKING
        Activity.NAVIGATING -> if (mood == Mood.ALERT) FaceExpression.ALERT else FaceExpression.FOCUSED
        Activity.SPEAKING -> when (mood) {
            Mood.HAPPY -> FaceExpression.HAPPY
            Mood.ALERT -> FaceExpression.ALERT
            Mood.CONFUSED -> FaceExpression.CONFUSED
            Mood.TIRED -> FaceExpression.SLEEPY
            else -> FaceExpression.ATTENTIVE
        }
        Activity.EXPLORING -> when (mood) {
            Mood.HAPPY -> FaceExpression.EXCITED
            Mood.CURIOUS -> FaceExpression.CURIOUS
            Mood.CONFUSED -> FaceExpression.CONFUSED
            Mood.ALERT -> FaceExpression.ALERT
            Mood.TIRED -> FaceExpression.SLEEPY
            else -> FaceExpression.SEARCHING
        }
        Activity.LISTENING -> when (mood) {
            Mood.HAPPY -> FaceExpression.HAPPY
            Mood.CONFUSED -> FaceExpression.CONFUSED
            Mood.ALERT -> FaceExpression.ALERT
            Mood.TIRED -> FaceExpression.SLEEPY
            else -> FaceExpression.ATTENTIVE
        }
        Activity.IDLE -> when (mood) {
            Mood.HAPPY -> FaceExpression.HAPPY
            Mood.CURIOUS -> FaceExpression.CURIOUS
            Mood.FOCUSED -> FaceExpression.FOCUSED
            Mood.ALERT -> FaceExpression.ALERT
            Mood.CONFUSED -> FaceExpression.CONFUSED
            Mood.TIRED -> FaceExpression.SLEEPY
            else -> FaceExpression.IDLE
        }
    }

    /** 云台静态目标（度）：只产参数，限幅在 `GimbalLimits` 默认范围内。 */
    fun gimbalFor(mood: Mood, activity: Activity, icon: GoalIcon): GimbalExpressionParams {
        val base = when (activity) {
            Activity.IDLE -> GimbalExpressionParams(0.0, 0.0)
            Activity.LISTENING -> GimbalExpressionParams(0.0, 8.0)
            Activity.THINKING -> GimbalExpressionParams(0.0, 15.0)
            Activity.SPEAKING -> GimbalExpressionParams(0.0, 5.0)
            Activity.EXPLORING -> GimbalExpressionParams(if (icon == GoalIcon.SEARCH) 20.0 else 0.0, 5.0)
            Activity.NAVIGATING -> GimbalExpressionParams(0.0, -5.0)
            Activity.TRACKING -> GimbalExpressionParams(0.0, 5.0)
            Activity.AVOIDING -> GimbalExpressionParams(0.0, -10.0)
            Activity.LOW_BATTERY -> GimbalExpressionParams(0.0, -20.0)
        }
        // Goal 只做朝向微调：回充低头、打招呼抬头、回程回中。
        return when (icon) {
            GoalIcon.CHARGE -> GimbalExpressionParams(base.yawDeg, minOf(base.pitchDeg, -20.0))
            GoalIcon.GREET -> GimbalExpressionParams(base.yawDeg, maxOf(base.pitchDeg, 10.0))
            GoalIcon.GO_HOME -> GimbalExpressionParams(0.0, base.pitchDeg)
            else -> base
        }.let { clampGimbal(it) }
    }

    /** 灯效参数：颜色/亮度按心情，波形按时序。 */
    fun lightFor(mood: Mood, activity: Activity): LightParams {
        val color = when (mood) {
            Mood.CALM -> 0x2E7DFF
            Mood.HAPPY -> 0xFFC83D
            Mood.CURIOUS -> 0x38D39F
            Mood.FOCUSED -> 0x9B6BFF
            Mood.ALERT -> 0xFF4D4D
            Mood.CONFUSED -> 0xFF9F1C
            Mood.TIRED -> 0x6C7A89
        }
        val brightness = when (mood) {
            Mood.ALERT -> 1.0
            Mood.HAPPY -> 0.9
            Mood.TIRED -> 0.3
            else -> 0.6
        }
        val (pattern, periodMs) = when (activity) {
            Activity.SPEAKING -> LightPattern.PULSE to 600
            Activity.THINKING -> LightPattern.BREATHE to 2_000
            Activity.AVOIDING -> LightPattern.BLINK to 400
            Activity.LOW_BATTERY -> LightPattern.SLOW_PULSE to 3_000
            else -> LightPattern.STEADY to 0
        }
        return LightParams(colorRgb = color, brightness = brightness, pattern = pattern, periodMs = periodMs)
    }

    private fun clampGimbal(params: GimbalExpressionParams): GimbalExpressionParams = GimbalExpressionParams(
        yawDeg = params.yawDeg.coerceIn(MIN_YAW_DEG, MAX_YAW_DEG),
        pitchDeg = params.pitchDeg.coerceIn(MIN_PITCH_DEG, MAX_PITCH_DEG),
    )

    private const val MIN_YAW_DEG = -180.0
    private const val MAX_YAW_DEG = 180.0
    private const val MIN_PITCH_DEG = -45.0
    private const val MAX_PITCH_DEG = 45.0
}

/** 心情，取值与 §7 一致。 */
enum class Mood { CALM, HAPPY, CURIOUS, FOCUSED, ALERT, CONFUSED, TIRED }

/** 活动，取值与 §7 一致。 */
enum class Activity { IDLE, LISTENING, THINKING, SPEAKING, EXPLORING, NAVIGATING, TRACKING, AVOIDING, LOW_BATTERY }

/** 目标图标键，取值与 §7 一致。 */
enum class GoalIcon { SEARCH, GO_HOME, GREET, IDLE, CHARGE }

/** 当前目标：自由文本 ≤40 字 + 图标键。构造不校验（非法的由 [ExpressionSystem.resolve] 回落）。 */
data class CurrentGoal(val text: String = "", val icon: GoalIcon = GoalIcon.IDLE)

/** 灯效波形。 */
enum class LightPattern { STEADY, PULSE, BREATHE, BLINK, SLOW_PULSE }

/** 云台静态目标（度）。正值 yaw = 向左（CCW），与 GimbalArbiter 符号一致。 */
data class GimbalExpressionParams(val yawDeg: Double, val pitchDeg: Double)

/** 灯效参数：颜色 RGB、亮度 0..1、波形与周期。 */
data class LightParams(
    val colorRgb: Int,
    val brightness: Double,
    val pattern: LightPattern,
    val periodMs: Int,
) {
    init {
        require(colorRgb in 0..0xFFFFFF) { "colorRgb 必须在 [0, 0xFFFFFF]" }
        require(brightness.isFinite() && brightness in 0.0..1.0) { "brightness 必须在 [0, 1]"}
        require(periodMs >= 0) { "periodMs 不能为负" }
    }
}

/** 表达系统输出。只含参数，没有任何执行入口。 */
data class ExpressionOutput(
    val expression: FaceExpression,
    val gimbal: GimbalExpressionParams,
    val light: LightParams,
    val goalText: String,
    val goalIcon: GoalIcon,
    val transitionMs: Int,
    val reason: String,
    val usedFallback: Boolean,
)
