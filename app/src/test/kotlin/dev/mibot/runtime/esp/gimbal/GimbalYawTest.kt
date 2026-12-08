package dev.mibot.runtime.esp.gimbal

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 云台软限位与估算角的纯逻辑测试（不需要设备）。
 *
 * 重点覆盖任务书要求的四条：超限截断、贴边拒绝（「已达限位」）、回中后估算为 0、设零点后从 0 重新计数。
 */
class GimbalYawTest {

    private fun sent(plan: GimbalYaw.Plan): GimbalYaw.TurnPlan {
        assertTrue("expected an Ok plan, got $plan", plan is GimbalYaw.Plan.Ok)
        return (plan as GimbalYaw.Plan.Ok).plan!!
    }

    @Test
    fun `default soft limits are minus ninety to plus ninety`() {
        val yaw = GimbalYaw()
        assertEquals(-90.0, yaw.softMinDeg, 0.0001)
        assertEquals(90.0, yaw.softMaxDeg, 0.0001)
        assertEquals(0.0, yaw.estimatedYawDeg, 0.0001)
    }

    @Test
    fun `a positive delta turns left and commits with the same sign`() {
        val yaw = GimbalYaw()
        val plan = sent(yaw.plan(45.0))
        assertEquals(45.0, plan.turnDeg, 0.0001)
        assertFalse(plan.clockwise) // positive = CCW = left
        assertFalse(plan.clamped)
        yaw.commit(plan)
        assertEquals(45.0, yaw.estimatedYawDeg, 0.0001)
    }

    @Test
    fun `a negative delta turns right`() {
        val yaw = GimbalYaw()
        val plan = sent(yaw.plan(-30.0))
        assertEquals(30.0, plan.turnDeg, 0.0001)
        assertTrue(plan.clockwise)
        yaw.commit(plan)
        assertEquals(-30.0, yaw.estimatedYawDeg, 0.0001)
    }

    @Test
    fun `a turn that crosses the boundary is clamped to the limit`() {
        val yaw = GimbalYaw()
        yaw.commit(sent(yaw.plan(60.0)))
        val plan = sent(yaw.plan(45.0)) // 60 + 45 = 105 -> clamped to 90
        assertEquals(30.0, plan.turnDeg, 0.0001)
        assertFalse(plan.clockwise)
        assertTrue(plan.clamped)
        yaw.commit(plan)
        assertEquals(90.0, yaw.estimatedYawDeg, 0.0001)
    }

    @Test
    fun `turning further out at the boundary is refused as reached limit`() {
        val yaw = GimbalYaw()
        yaw.commit(sent(yaw.plan(90.0)))
        val plan = yaw.plan(45.0)
        assertTrue(plan is GimbalYaw.Plan.ReachedLimit)
        assertTrue((plan as GimbalYaw.Plan.ReachedLimit).message.contains("已达限位"))
        // The estimate must not move on a refusal, or the same-direction winding would be hidden.
        assertEquals(90.0, yaw.estimatedYawDeg, 0.0001)
    }

    @Test
    fun `a negligible delta needs no frame at all`() {
        val yaw = GimbalYaw()
        assertNull((yaw.plan(0.004) as GimbalYaw.Plan.Ok).plan)
    }

    @Test
    fun `a non finite delta is rejected`() {
        val yaw = GimbalYaw()
        assertTrue(yaw.plan(Double.NaN) is GimbalYaw.Plan.ReachedLimit)
    }

    @Test
    fun `recenter plans the reverse turn without zeroing the estimate itself`() {
        val yaw = GimbalYaw()
        yaw.commit(sent(yaw.plan(45.0)))
        val plan = sent(yaw.recenter())
        assertEquals(45.0, plan.turnDeg, 0.0001)
        assertTrue(plan.clockwise) // from +45 back to 0 needs a clockwise turn
        assertFalse("recenter must not zero before the frame is accepted", 0.0 == yaw.estimatedYawDeg)
        assertEquals(45.0, yaw.estimatedYawDeg, 0.0001)
    }

    @Test
    fun `recenter at zero asks for no frame`() {
        val yaw = GimbalYaw()
        assertNull((yaw.recenter() as GimbalYaw.Plan.Ok).plan)
    }

    @Test
    fun `yaw is zero after a recenter committed`() {
        val yaw = GimbalYaw()
        yaw.commit(sent(yaw.plan(-45.0)))
        yaw.setZeroPoint() // the controller zeroes only after the frame is accepted
        assertEquals(0.0, yaw.estimatedYawDeg, 0.0001)
    }

    @Test
    fun `counting starts from zero again after setZeroPoint`() {
        val yaw = GimbalYaw()
        yaw.commit(sent(yaw.plan(30.0)))
        assertEquals(30.0, yaw.estimatedYawDeg, 0.0001)
        yaw.setZeroPoint()
        val plan = sent(yaw.plan(45.0)) // 0 + 45, not 30 + 45
        assertEquals(45.0, plan.turnDeg, 0.0001)
        assertFalse(plan.clamped)
    }

    @Test
    fun `tightening the soft limit clamps the stored estimate`() {
        val yaw = GimbalYaw()
        yaw.commit(sent(yaw.plan(80.0)))
        yaw.softMaxDeg = 30.0
        assertEquals("estimate must be pulled inside the new limit", 30.0, yaw.estimatedYawDeg, 0.0001)
    }

    @Test
    fun `swapped limits are normalized instead of used backwards`() {
        val yaw = GimbalYaw(minDeg = 30.0, maxDeg = -30.0)
        assertEquals(-30.0, yaw.softMinDeg, 0.0001)
        assertEquals(30.0, yaw.softMaxDeg, 0.0001)
    }

    @Test
    fun `soft limits are clamped to the physical half turn`() {
        val wide = GimbalYaw(minDeg = -1000.0, maxDeg = 1000.0)
        assertEquals(-GimbalYaw.PHYSICAL_LIMIT_DEG, wide.softMinDeg, 0.0001)
        assertEquals(GimbalYaw.PHYSICAL_LIMIT_DEG, wide.softMaxDeg, 0.0001)

        // A corrupt/edited preference must not turn the soft limit into "unlimited".
        val saved = GimbalYaw()
        saved.softMaxDeg = 100_000.0
        assertEquals(GimbalYaw.PHYSICAL_LIMIT_DEG, saved.softMaxDeg, 0.0001)
        saved.softMinDeg = -100_000.0
        assertEquals(-GimbalYaw.PHYSICAL_LIMIT_DEG, saved.softMinDeg, 0.0001)
    }
}
