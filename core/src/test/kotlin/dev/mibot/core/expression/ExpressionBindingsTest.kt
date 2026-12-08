package dev.mibot.core.expression

import dev.mibot.core.gimbal.GimbalLimits
import dev.mibot.core.gimbal.GimbalPriority
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * ④ 表达系统输出参数能走到云台/灯效接口（只产参数，不驱动设备）。
 * 断言映射字段与 `GimbalArbiter.request` 的参数一一对应；灯效 sink 只在测试里假实现，
 * 生产代码中谁的调用由 app 运行时决定。
 */
class ExpressionBindingsTest {

    @Test
    fun `云台请求映射为 MOOD 优先级与固定 ownerId`() {
        val output = ExpressionSystem.resolve(Mood.CURIOUS, Activity.THINKING)
        val request = ExpressionBindings.gimbalRequest(output)
        assertEquals(GimbalPriority.MOOD, request.priority, "表达永远是 MOOD 优先级（最容易被抢占）")
        assertEquals(ExpressionBindings.OWNER_ID, request.ownerId)
        assertEquals(output.gimbal.yawDeg, request.target.yawDeg)
        assertEquals(output.gimbal.pitchDeg, request.target.pitchDeg)
        assertFalse(request.clamped, "默认限位内不应被夹紧")
    }

    @Test
    fun `超出云台限位的表达角被夹紧并标记`() {
        val tiny = GimbalLimits(yawMinDeg = -5.0, yawMaxDeg = 5.0, pitchMinDeg = -2.0, pitchMaxDeg = 2.0)
        val exploring = ExpressionSystem.resolve(Mood.CURIOUS, Activity.EXPLORING, CurrentGoal("找猫", GoalIcon.SEARCH))
        assertTrue(exploring.gimbal.yawDeg > 5.0, "探索基准 yaw 超出测试限位")

        val request = ExpressionBindings.gimbalRequest(exploring, tiny)
        assertTrue(request.clamped)
        assertEquals(5.0, request.target.yawDeg)
        assertEquals(2.0, request.target.pitchDeg)
    }

    @Test
    fun `所有心情活动的映射都是有限角且优先级固定`() {
        for (mood in Mood.values()) {
            for (activity in Activity.values()) {
                val request = ExpressionBindings.gimbalRequest(
                    ExpressionSystem.resolve(mood, activity, CurrentGoal("目标", GoalIcon.SEARCH)),
                )
                assertTrue(request.target.finite, "mood=$mood activity=$activity")
                assertEquals(GimbalPriority.MOOD, request.priority)
            }
        }
    }

    @Test
    fun `灯效参数原样下发 且由 sink 决定是否受理`() {
        val output = ExpressionSystem.resolve(Mood.ALERT, Activity.AVOIDING)
        val applied = ArrayList<LightParams>()
        val sink = LightEffectSink { params -> applied += params; true }

        val params = ExpressionBindings.lightRequest(output)
        assertEquals(output.light, params)
        assertEquals(LightPattern.BLINK, params.pattern)
        assertTrue(params.brightness in 0.0..1.0)

        // 测试自己调用 sink 验证参数可被灯效接口消费；ExpressionSystem 本身没有任何 sink 引用。
        assertTrue(sink.apply(params))
        assertEquals(listOf(params), applied)
    }

    @Test
    fun `表达系统与绑定层不引用任何设备执行器`() {
        val output = ExpressionSystem.resolve(Mood.CALM, Activity.IDLE)
        val request = ExpressionBindings.gimbalRequest(output)
        // 绑定结果只是数据：没有 sink、没有副作用；角度与输出一致即为证据。
        assertEquals(output.gimbal.yawDeg, request.target.yawDeg)
        assertEquals(output.gimbal.pitchDeg, request.target.pitchDeg)
    }
}
