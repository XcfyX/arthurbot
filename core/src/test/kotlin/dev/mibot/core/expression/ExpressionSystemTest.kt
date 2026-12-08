package dev.mibot.core.expression

import dev.mibot.core.state.FaceExpression
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 表达系统：`Mood × Activity × CurrentGoal` 纯函数。
 * 重点覆盖**非法输入回落默认**（null 心情/活动、超长目标文本、控制字符、越界电量），
 * 以及「只产参数、不驱动设备」的可重放性：同一输入两次输出完全一致。
 */
class ExpressionSystemTest {

    private fun out(
        mood: Mood? = Mood.CALM,
        activity: Activity? = Activity.IDLE,
        goal: CurrentGoal? = CurrentGoal(),
        battery: Int? = null,
    ) = ExpressionSystem.resolve(mood, activity, goal, battery)

    // ---- 非法输入回落 ----------------------------------------------------------------

    @Test
    fun `心情与活动为 null 时回落 CALM IDLE`() {
        val result = out(mood = null, activity = null)
        assertTrue(result.usedFallback)
        assertEquals(FaceExpression.IDLE, result.expression)
        assertTrue(result.reason.contains("mood_null→CALM"), result.reason)
        assertTrue(result.reason.contains("activity_null→IDLE"), result.reason)
        assertEquals(0.0, result.gimbal.yawDeg)
        assertEquals(0.0, result.gimbal.pitchDeg)
    }

    @Test
    fun `目标为 null 时回落空文本 IDLE 图标`() {
        val result = out(goal = null)
        assertTrue(result.usedFallback)
        assertEquals("", result.goalText)
        assertEquals(GoalIcon.IDLE, result.goalIcon)
        assertTrue(result.reason.contains("goal_null→default"), result.reason)
    }

    @Test
    fun `目标文本超长回落为空 而不是截断或抛异常`() {
        val tooLong = "目".repeat(ExpressionSystem.MAX_GOAL_TEXT_CHARS + 5)
        val result = out(goal = CurrentGoal(tooLong, GoalIcon.SEARCH))
        assertTrue(result.usedFallback)
        assertEquals("", result.goalText)
        assertEquals(GoalIcon.SEARCH, result.goalIcon, "超长只清文本，不改图标")
        assertTrue(result.reason.contains("goal_text_too_long"), result.reason)
    }

    @Test
    fun `目标文本正好 40 字保留`() {
        val exact = "目".repeat(ExpressionSystem.MAX_GOAL_TEXT_CHARS)
        val result = out(goal = CurrentGoal(exact, GoalIcon.SEARCH))
        assertEquals(exact, result.goalText)
    }

    @Test
    fun `目标文本含控制字符被剥离`() {
        val result = out(goal = CurrentGoal("去找猫\u0000\u0007", GoalIcon.SEARCH))
        assertTrue(result.usedFallback)
        assertEquals("去找猫", result.goalText)
        assertTrue(result.reason.contains("control_chars"), result.reason)
    }

    @Test
    fun `越界电量视为未知 不触发低电规则`() {
        val over = out(battery = 101)
        assertTrue(over.usedFallback)
        assertTrue(over.reason.contains("battery_out_of_range"), over.reason)
        assertEquals(Activity.IDLE, activityOf(over), "越界电量不能把活动改成 LOW_BATTERY")

        val negative = out(battery = -1)
        assertTrue(negative.usedFallback)
        assertEquals(FaceExpression.IDLE, negative.expression)
    }

    // ---- §7 低电规则 -------------------------------------------------------------------

    @Test
    fun `电量 19 强制 LOW_BATTERY 且 HAPPY 降为 CALM`() {
        val result = out(mood = Mood.HAPPY, activity = Activity.SPEAKING, battery = 19)
        assertTrue(result.reason.contains("low_battery"), result.reason)
        assertTrue(result.reason.contains("HAPPY→CALM"), result.reason)
        // LOW_BATTERY × CALM → WAITING（不再 HAPPY）
        assertEquals(FaceExpression.WAITING, result.expression)
        assertEquals(-20.0, result.gimbal.pitchDeg, "低电低头")
    }

    @Test
    fun `电量 20 不算低电 边界不含`() {
        val result = out(mood = Mood.HAPPY, activity = Activity.IDLE, battery = 20)
        assertFalse(result.reason.contains("low_battery"))
        assertEquals(FaceExpression.HAPPY, result.expression)
    }

    @Test
    fun `低电时 TIRED 显示 SLEEPY`() {
        val result = out(mood = Mood.TIRED, activity = Activity.EXPLORING, battery = 5)
        assertEquals(FaceExpression.SLEEPY, result.expression)
        assertEquals(-20.0, result.gimbal.pitchDeg)
    }

    // ---- 二维查表 ----------------------------------------------------------------------

    @Test
    fun `避险活动无论心情都显示 ALERT`() {
        for (mood in Mood.values()) {
            val result = ExpressionSystem.resolve(mood, Activity.AVOIDING)
            assertEquals(FaceExpression.ALERT, result.expression, "mood=$mood")
            assertEquals(-10.0, result.gimbal.pitchDeg, "mood=$mood")
        }
    }

    @Test
    fun `导航默认 FOCUSED 警戒时 ALERT`() {
        assertEquals(FaceExpression.FOCUSED, ExpressionSystem.resolve(Mood.CALM, Activity.NAVIGATING).expression)
        assertEquals(FaceExpression.ALERT, ExpressionSystem.resolve(Mood.ALERT, Activity.NAVIGATING).expression)
    }

    @Test
    fun `探索按心情区分 未知心情落 SEARCHING`() {
        assertEquals(FaceExpression.CURIOUS, ExpressionSystem.resolve(Mood.CURIOUS, Activity.EXPLORING).expression)
        assertEquals(FaceExpression.SEARCHING, ExpressionSystem.resolve(Mood.CALM, Activity.EXPLORING).expression)
    }

    // ---- 目标角标微调 ----------------------------------------------------------------

    @Test
    fun `回充低头 打招呼抬头 回程回中`() {
        val charge = out(activity = Activity.IDLE, goal = CurrentGoal("回充", GoalIcon.CHARGE))
        assertTrue(charge.gimbal.pitchDeg <= -20.0, "回充必须低头：${charge.gimbal.pitchDeg}")

        val greet = out(activity = Activity.IDLE, goal = CurrentGoal("你好", GoalIcon.GREET))
        assertTrue(greet.gimbal.pitchDeg >= 10.0, "打招呼必须抬头：${greet.gimbal.pitchDeg}")

        val home = out(activity = Activity.NAVIGATING, goal = CurrentGoal("回家", GoalIcon.GO_HOME))
        assertEquals(0.0, home.gimbal.yawDeg)
    }

    // ---- 灯效与限幅 --------------------------------------------------------------------

    @Test
    fun `灯效参数在合法区间内 且活动决定波形`() {
        val speaking = out(activity = Activity.SPEAKING)
        assertEquals(LightPattern.PULSE, speaking.light.pattern)
        assertEquals(600, speaking.light.periodMs)

        val thinking = out(activity = Activity.THINKING)
        assertEquals(LightPattern.BREATHE, thinking.light.pattern)

        val avoiding = out(mood = Mood.ALERT, activity = Activity.AVOIDING)
        assertEquals(LightPattern.BLINK, avoiding.light.pattern)
        assertEquals(1.0, avoiding.light.brightness)

        val tired = out(mood = Mood.TIRED)
        assertEquals(0.3, tired.light.brightness)
    }

    @Test
    fun `所有组合都产出有限且限幅的参数`() {
        for (mood in Mood.values()) {
            for (activity in Activity.values()) {
                for (icon in GoalIcon.values()) {
                    val result = ExpressionSystem.resolve(mood, activity, CurrentGoal("目标", icon))
                    assertTrue(result.gimbal.yawDeg.isFinite() && result.gimbal.pitchDeg.isFinite())
                    assertTrue(result.gimbal.yawDeg in -180.0..180.0, "yaw 限幅：$result")
                    assertTrue(result.gimbal.pitchDeg in -45.0..45.0, "pitch 限幅：$result")
                    assertTrue(result.light.brightness in 0.0..1.0)
                    assertTrue(result.light.colorRgb in 0..0xFFFFFF)
                    assertEquals(ExpressionSystem.DEFAULT_TRANSITION_MS, result.transitionMs)
                }
            }
        }
    }

    @Test
    fun `纯函数 同一输入重复调用结果一致`() {
        val goal = CurrentGoal("找猫", GoalIcon.SEARCH)
        val first = ExpressionSystem.resolve(Mood.CURIOUS, Activity.EXPLORING, goal, batteryPercent = 55)
        val second = ExpressionSystem.resolve(Mood.CURIOUS, Activity.EXPLORING, goal, batteryPercent = 55)
        assertEquals(first, second)
        assertFalse(first.usedFallback)
    }

    private fun activityOf(result: ExpressionOutput): Activity = when (result.expression) {
        // 只为断言「越界电量不改活动」：CALM×IDLE 与 CALM×LOW_BATTERY 的表情不同
        FaceExpression.WAITING, FaceExpression.SLEEPY -> Activity.LOW_BATTERY
        else -> Activity.IDLE
    }
}
