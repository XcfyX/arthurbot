package dev.mibot.runtime.esp.gimbal

import dev.mibot.runtime.esp.gimbal.PhilipsGimbalController.Channel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 云台下发入口：能不能发、发出去多少、拒绝时估算值动没动。
 *
 * 覆盖任务书点名的两条：DONE 之后还能连续下发（回归）、超软限位时截断或拒绝。
 */
class GimbalTurnControllerTest {

    private class Recorder {
        var ready = true
        var accepted = true
        var manualTakeovers = 0
        val frames = mutableListOf<Triple<Float, Boolean, Channel>>()
        var channel = Channel.FAST
        fun controller(yaw: GimbalYaw) = GimbalTurnController(
            yaw,
            canDispatch = { ready },
            channel = { channel },
            sendFrame = { deg, cw, ch -> frames += Triple(deg, cw, ch); accepted },
            onManualTakeover = { manualTakeovers += 1 },
        )
    }

    @Test
    fun `a second turn is dispatchable right after the first DONE`() {
        val recorder = Recorder()
        // DONE and READY both pass canDispatch; ROTATING would not. Two accepted turns in a row
        // is the regression: a dedup that swallowed the second press would leave frames == 1.
        val yaw = GimbalYaw()
        val turns = recorder.controller(yaw)
        assertTrue(turns.turn(45.0) is GimbalTurnController.Outcome.Sent)
        assertTrue(turns.turn(45.0) is GimbalTurnController.Outcome.Sent)
        assertEquals(2, recorder.frames.size)
        assertEquals(90.0, yaw.estimatedYawDeg, 0.0001)
    }

    @Test
    fun `a not-ready gimbal refuses without sending and without moving the estimate`() {
        val recorder = Recorder().apply { ready = false }
        val yaw = GimbalYaw()
        val outcome = recorder.controller(yaw).turn(45.0)
        assertTrue(outcome is GimbalTurnController.Outcome.Refused)
        assertEquals(0, recorder.frames.size)
        assertEquals(0.0, yaw.estimatedYawDeg, 0.0001)
    }

    @Test
    fun `a rejected write does not move the yaw estimate`() {
        // B5e-16: the controller can still refuse after the readiness gate (e.g. GATT disappears);
        // committing first made the app's estimate drift away from the real gimbal.
        val recorder = Recorder()
        var accept = false
        val yaw = GimbalYaw()
        val turns = GimbalTurnController(
            yaw,
            canDispatch = { true },
            channel = { Channel.FAST },
            sendFrame = { deg, cw, ch -> if (accept) { recorder.frames += Triple(deg, cw, ch); true } else false },
        )
        val outcome = turns.turn(45.0)
        assertTrue(outcome is GimbalTurnController.Outcome.Refused)
        assertEquals(0.0, yaw.estimatedYawDeg, 0.0001)
        accept = true
        assertTrue(turns.turn(45.0) is GimbalTurnController.Outcome.Sent)
        assertEquals(45.0, yaw.estimatedYawDeg, 0.0001)
    }

    @Test
    fun `a rejected recenter does not reset the estimate`() {
        val yaw = GimbalYaw()
        val recorder = Recorder()
        val turns = recorder.controller(yaw)
        assertTrue(turns.turn(45.0) is GimbalTurnController.Outcome.Sent)
        var accept = false
        val rejecting = GimbalTurnController(
            yaw,
            canDispatch = { true },
            channel = { Channel.FAST },
            sendFrame = { _, _, _ -> accept },
        )
        val outcome = rejecting.recenter()
        assertTrue(outcome is GimbalTurnController.Outcome.Refused)
        assertEquals(45.0, yaw.estimatedYawDeg, 0.0001)
    }

    @Test
    fun `crossing the soft limit sends only the remaining allowance`() {
        val recorder = Recorder()
        val yaw = GimbalYaw()
        val turns = recorder.controller(yaw)
        turns.turn(60.0)
        val outcome = turns.turn(45.0) as GimbalTurnController.Outcome.Sent
        assertEquals(30.0, outcome.turnDeg, 0.0001)
        assertTrue(outcome.clamped)
        assertEquals(30f, recorder.frames.last().first, 0.01f)
        assertEquals(90.0, yaw.estimatedYawDeg, 0.0001)
    }

    @Test
    fun `going further at the boundary is refused with a readable reason`() {
        val recorder = Recorder()
        val yaw = GimbalYaw()
        val turns = recorder.controller(yaw)
        turns.turn(90.0)
        val outcome = turns.turn(45.0)
        assertTrue(outcome is GimbalTurnController.Outcome.Refused)
        assertTrue((outcome as GimbalTurnController.Outcome.Refused).reason.contains("已达限位"))
        assertEquals(1, recorder.frames.size) // nothing extra was written
        assertEquals(90.0, yaw.estimatedYawDeg, 0.0001)
    }

    @Test
    fun `a channel override is used for that one turn only`() {
        val recorder = Recorder().apply { channel = Channel.SLOWEST }
        val turns = recorder.controller(GimbalYaw())
        turns.turn(10.0, channelOverride = Channel.FAST)
        assertEquals(Channel.FAST, recorder.frames.last().third)
    }

    @Test
    fun `recenter sends the reverse frame and only then zeroes the estimate`() {
        val recorder = Recorder()
        val yaw = GimbalYaw()
        val turns = recorder.controller(yaw)
        turns.turn(45.0)
        val outcome = turns.recenter() as GimbalTurnController.Outcome.Sent
        assertEquals(45.0, outcome.turnDeg, 0.0001)
        assertTrue(recorder.frames.last().second) // clockwise back to zero
        assertEquals(0.0, yaw.estimatedYawDeg, 0.0001)
    }

    @Test
    fun `a refused recenter keeps the real estimate`() {
        val recorder = Recorder()
        val yaw = GimbalYaw()
        val turns = recorder.controller(yaw)
        turns.turn(45.0)
        recorder.ready = false
        val outcome = turns.recenter()
        assertTrue(outcome is GimbalTurnController.Outcome.Refused)
        assertEquals("the estimate must survive a refusal", 45.0, yaw.estimatedYawDeg, 0.0001)
        assertEquals(1, recorder.frames.size)
    }

    @Test
    fun `setZeroPoint is software only`() {
        val recorder = Recorder()
        val yaw = GimbalYaw()
        val turns = recorder.controller(yaw)
        turns.turn(30.0)
        turns.setZeroPoint()
        assertEquals(0.0, yaw.estimatedYawDeg, 0.0001)
        assertEquals(1, recorder.frames.size)
    }

    @Test
    fun `a rejected write refuses the turn and never advances the estimate`() {
        val recorder = Recorder().apply { accepted = false }
        val yaw = GimbalYaw()
        val outcome = recorder.controller(yaw).turn(45.0)
        assertTrue(outcome is GimbalTurnController.Outcome.Refused)
        assertEquals("a write that did not land must not move the soft-limit basis", 0.0, yaw.estimatedYawDeg, 0.0001)
        assertEquals(1, recorder.frames.size)
    }

    @Test
    fun `a rejected recenter write keeps the estimate`() {
        val recorder = Recorder()
        val yaw = GimbalYaw()
        val turns = recorder.controller(yaw)
        assertTrue(turns.turn(45.0) is GimbalTurnController.Outcome.Sent)
        recorder.accepted = false
        val outcome = turns.recenter()
        assertTrue(outcome is GimbalTurnController.Outcome.Refused)
        assertEquals(45.0, yaw.estimatedYawDeg, 0.0001)
        assertEquals(2, recorder.frames.size)
    }

    @Test
    fun `a manual turn takes the arbiter owner away, the arbiter path does not`() {
        val recorder = Recorder()
        val turns = recorder.controller(GimbalYaw())
        assertTrue(turns.turn(10.0) is GimbalTurnController.Outcome.Sent)
        assertEquals("manual input must preempt the arbiter owner", 1, recorder.manualTakeovers)
        // The arbiter's own sink (PhilipsGimbalDrivePort) passes manual = false, otherwise every
        // 50 ms tick would cancel the owner that is driving it.
        assertTrue(turns.turn(10.0, manual = false) is GimbalTurnController.Outcome.Sent)
        assertEquals(1, recorder.manualTakeovers)
    }
}
