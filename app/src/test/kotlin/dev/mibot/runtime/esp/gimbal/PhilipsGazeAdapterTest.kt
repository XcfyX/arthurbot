package dev.mibot.runtime.esp.gimbal

import dev.mibot.core.skills.GazeOutcome
import dev.mibot.runtime.esp.gimbal.PhilipsGimbalController.Channel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 云台作为"眼睛"时的降级路径：断链、限位、异常都必须返回 false，让调用方无感回退到原底盘旋转。
 */
class PhilipsGazeAdapterTest {

    private class Rig(val ready: Boolean = true) {
        val frames = mutableListOf<Triple<Float, Boolean, Channel>>()
        var available = ready
        var throwOnSend = false
        var stops = 0
        fun adapter(sweepDeg: Double = 45.0): PhilipsGazeAdapter {
            val turns = GimbalTurnController(
                GimbalYaw(),
                canDispatch = { available },
                channel = { Channel.FAST },
                sendFrame = { deg, cw, ch ->
                    if (throwOnSend) throw IllegalStateException("link dropped mid-write")
                    frames += Triple(deg, cw, ch)
                    true
                },
            )
            return PhilipsGazeAdapter(turns, availability = { available }, sweepDeg = sweepDeg,
                stopHook = { stops++ })
        }
    }

    @Test
    fun `look converts radians to degrees and dispatches one turn`() = runBlocking {
        val rig = Rig()
        val gaze = rig.adapter()
        // 45° = 0.7854 rad, positive = left/CCW.
        assertTrue(gaze.look(Math.toRadians(45.0)))
        assertEquals(1, rig.frames.size)
        assertEquals(45f, rig.frames.single().first, 0.01f)
        assertFalse(rig.frames.single().second)
    }

    @Test
    fun `look refuses before touching the gimbal when it is disconnected`() = runBlocking {
        val rig = Rig(ready = false)
        assertFalse(rig.adapter().look(Math.toRadians(45.0)))
        assertEquals(0, rig.frames.size)
    }

    @Test
    fun `a throwing link never propagates out of look or sweep`() = runBlocking {
        val rig = Rig()
        rig.throwOnSend = true
        assertFalse(rig.adapter().look(Math.toRadians(45.0)))
        assertFalse(rig.adapter().sweep())
        assertTrue(rig.frames.isEmpty())
    }

    @Test
    fun `a non finite angle is refused locally`() = runBlocking {
        val rig = Rig()
        assertFalse(rig.adapter().look(Double.NaN))
        assertFalse(rig.adapter().look(Double.POSITIVE_INFINITY))
        assertTrue(rig.frames.isEmpty())
    }

    @Test
    fun `a soft limit refusal degrades instead of throwing`() = runBlocking {
        val rig = Rig()
        val gaze = rig.adapter()
        assertTrue(gaze.look(Math.toRadians(45.0)))
        assertTrue(gaze.look(Math.toRadians(45.0)))
        // Now at +90, the hard soft limit: the third look is refused and returns false.
        assertFalse(gaze.look(Math.toRadians(45.0)))
        assertEquals(2, rig.frames.size)
    }

    @Test
    fun `sweep goes one side then across then back`() = runBlocking {
        val rig = Rig()
        val gaze = rig.adapter(sweepDeg = 45.0)
        assertTrue(gaze.sweep())
        assertEquals(3, rig.frames.size)
        assertEquals(45f, rig.frames[0].first, 0.01f)
        assertFalse(rig.frames[0].second)
        assertEquals(90f, rig.frames[1].first, 0.01f)
        assertTrue(rig.frames[1].second)
        assertEquals(45f, rig.frames[2].first, 0.01f)
        assertFalse(rig.frames[2].second)
        // +45, -90, +45 lands back on 0: the sweep does not leave the gimbal offset.
        assertEquals(0.0, gaze.estimatedYawDeg()!!, 0.0001)
    }

    @Test
    fun `a sweep refused at the limit reports false and sends nothing more`() = runBlocking {
        val rig = Rig()
        val gaze = rig.adapter(sweepDeg = 45.0)
        assertTrue(gaze.look(Math.toRadians(90.0))) // exactly at the +90 soft limit
        // The first sweep step has no allowance left, so the whole sweep degrades to false.
        assertFalse(gaze.sweep())
        assertEquals(1, rig.frames.size)
        assertEquals(90.0, gaze.estimatedYawDeg()!!, 0.0001)
    }

    @Test
    fun `a disconnected gimbal is simply not available`() = runBlocking {
        val rig = Rig(ready = false)
        val gaze = rig.adapter()
        assertFalse(gaze.available())
        assertFalse(gaze.sweep())
        assertEquals(0, rig.frames.size)
    }

    @Test
    fun `the yaw label distinguishes left from right`() {
        assertEquals("0.0°", gimbalYawLabel(0.0))
        assertEquals("+45.0°（向左）", gimbalYawLabel(45.0))
        assertEquals("-12.0°（向右）", gimbalYawLabel(-12.0))
        assertEquals("估算角未知", gimbalYawLabel(null))
    }

    // ---------------------------------------------------------------- canonical v1.3 云台四件

    @Test
    fun `lookAtDeg turns by the delta from the estimated yaw`() = runBlocking {
        val rig = Rig()
        val gaze = rig.adapter()
        assertTrue(gaze.lookAtDeg(30.0) is GazeOutcome.Accepted)
        assertEquals(30f, rig.frames.single().first, 0.01f)
        assertFalse(rig.frames.single().second)
        // 现在估算 30°，再转到 10° 只需要回 20°，而不是再转 10°。
        assertTrue(gaze.lookAtDeg(10.0) is GazeOutcome.Accepted)
        assertEquals(20f, rig.frames[1].first, 0.01f)
        assertTrue(rig.frames[1].second)
    }

    @Test
    fun `a target beyond the soft limit is refused not clamped`() = runBlocking {
        val rig = Rig()
        val gaze = rig.adapter()
        val refused = gaze.lookAtDeg(170.0) as GazeOutcome.Refused
        assertTrue(refused is GazeOutcome.Refused)
        assertTrue(refused.reason.contains("软限位"))
        assertTrue(rig.frames.isEmpty())
    }

    @Test
    fun `a disconnected gimbal reports unavailable instead of pretending`() = runBlocking {
        val rig = Rig(ready = false)
        assertTrue(rig.adapter().lookAtDeg(0.0) is GazeOutcome.Unavailable)
        assertTrue(rig.adapter().recenter() is GazeOutcome.Unavailable)
        assertTrue(rig.adapter().scan() is GazeOutcome.Unavailable)
        assertTrue(rig.frames.isEmpty())
    }

    @Test
    fun `scan walks the reachable arc and returns to centre`() = runBlocking {
        val rig = Rig()
        val gaze = rig.adapter()
        assertTrue(gaze.scan() is GazeOutcome.Accepted)
        // +90 → -90 → 0：三次下发，方向依次向左、向右、向左。
        assertEquals(3, rig.frames.size)
        assertEquals(90f, rig.frames[0].first, 0.01f); assertFalse(rig.frames[0].second)
        assertEquals(180f, rig.frames[1].first, 0.01f); assertTrue(rig.frames[1].second)
        assertEquals(90f, rig.frames[2].first, 0.01f); assertFalse(rig.frames[2].second)
        assertEquals(0.0, gaze.estimatedYawDeg()!!, 0.0001)
    }

    @Test
    fun `recenter reports the device answer and never claims a measured angle`() = runBlocking {
        val rig = Rig()
        val gaze = rig.adapter()
        assertTrue(gaze.lookAtDeg(45.0) is GazeOutcome.Accepted)
        assertTrue(gaze.recenter() is GazeOutcome.Accepted)
        assertEquals(45f, rig.frames[1].first, 0.01f)
        assertTrue(rig.frames[1].second)
    }

    @Test
    fun `track reports unavailable because no visual loop is wired`() = runBlocking {
        val outcome = Rig().adapter().track("person_1") as GazeOutcome.Unavailable
        assertTrue(outcome.reason.contains("未接线"))
    }

    @Test
    fun `stop only fires the injected stop hook and never claims the motor stopped`() {
        val rig = Rig()
        rig.adapter().stop()
        assertEquals(1, rig.stops)
        assertTrue(rig.frames.isEmpty())
    }
}
