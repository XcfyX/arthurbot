package dev.mibot.runtime.esp.gimbal

import dev.mibot.core.gimbal.GimbalDriveState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [PhilipsGimbalDrivePort] 的 JVM 单测：不接 BLE、不接 Android。
 *
 * 只验证"适配层 ↔ 现网驱动"这一接缝：状态映射、符号方向、软限位夹紧、估算角一致、
 * 停止必须经传入的驱动 stop 动作。
 */
class PhilipsGimbalDrivePortTest {

    private class Recorder {
        var ready = true
        val frames = mutableListOf<Triple<Float, Boolean, PhilipsGimbalController.Channel>>()
        var stopCount = 0
        var stopAccepted = true
        var controllerState = PhilipsGimbalController.State.READY
        fun port(yaw: GimbalYaw) = PhilipsGimbalDrivePort(
            turns = GimbalTurnController(
                yaw,
                canDispatch = { ready },
                channel = { PhilipsGimbalController.Channel.FAST },
                sendFrame = { deg, cw, ch -> frames += Triple(deg, cw, ch); true },
            ),
            yaw = yaw,
            stateProvider = { controllerState },
            channel = { PhilipsGimbalController.Channel.FAST },
            stopAction = { stopCount += 1; stopAccepted },
        )
    }

    @Test
    fun `controller states map to the three drive states`() {
        val recorder = Recorder()
        val port = recorder.port(GimbalYaw())

        recorder.controllerState = PhilipsGimbalController.State.READY
        assertEquals(GimbalDriveState.READY, port.state())
        recorder.controllerState = PhilipsGimbalController.State.DONE
        assertEquals(GimbalDriveState.READY, port.state())
        recorder.controllerState = PhilipsGimbalController.State.ROTATING
        assertEquals(GimbalDriveState.ROTATING, port.state())
        for (s in listOf(
            PhilipsGimbalController.State.CONNECTING,
            PhilipsGimbalController.State.DISCONNECTED,
            PhilipsGimbalController.State.ERROR,
        )) {
            recorder.controllerState = s
            assertEquals(GimbalDriveState.UNAVAILABLE, port.state())
        }
    }

    @Test
    fun `positive turn is counter-clockwise and commits the shared estimate`() {
        val yaw = GimbalYaw()
        val recorder = Recorder()
        val port = recorder.port(yaw)

        assertTrue(port.rotate(10.0, clockwise = false))
        assertEquals(false, recorder.frames.single().second)
        assertEquals(10f, recorder.frames.single().first, 0.01f)
        assertEquals(10.0, yaw.estimatedYawDeg, 1e-9)
        assertEquals(10.0, port.estimatedYawDeg(), 1e-9)
    }

    @Test
    fun `negative turn is clockwise`() {
        val recorder = Recorder()
        val port = recorder.port(GimbalYaw())

        assertTrue(port.rotate(10.0, clockwise = true))
        assertTrue(recorder.frames.single().second)
        assertEquals(-10.0, port.estimatedYawDeg(), 1e-9)
    }

    @Test
    fun `the GimbalYaw soft limit still clamps through the port`() {
        val yaw = GimbalYaw()
        val recorder = Recorder()
        val port = recorder.port(yaw)

        port.rotate(60.0, clockwise = false)
        // 已在 60°，再要 45° 只能给 30° 余量——夹紧来自 GimbalYaw，不是端口自创。
        assertTrue(port.rotate(45.0, clockwise = false))
        assertEquals(30f, recorder.frames.last().first, 0.01f)
        assertEquals(90.0, yaw.estimatedYawDeg, 1e-9)
    }

    @Test
    fun `a non-dispatchable controller refuses without moving the estimate`() {
        val yaw = GimbalYaw()
        val recorder = Recorder().apply { ready = false }
        val port = recorder.port(yaw)

        assertFalse(port.rotate(10.0, clockwise = false))
        assertEquals(0, recorder.frames.size)
        assertEquals(0.0, yaw.estimatedYawDeg, 1e-9)
    }

    @Test
    fun `stop goes through the injected driver action`() {
        val recorder = Recorder()
        val port = recorder.port(GimbalYaw())

        assertTrue(port.stop())
        assertEquals(1, recorder.stopCount)
        assertEquals(0, recorder.frames.size)
    }

    @Test
    fun `a refused stop is not reported as delivered`() {
        val recorder = Recorder().apply { stopAccepted = false }
        val port = recorder.port(GimbalYaw())

        assertFalse(port.stop())
        assertEquals(1, recorder.stopCount)
    }

    @Test
    fun `duration estimate follows the active channel`() {
        val recorder = Recorder()
        val port = recorder.port(GimbalYaw())

        // FAST 34.3°/s：90° 约 2624ms + 400ms 余量。
        val estimate = port.estimateDurationMs(90.0)
        assertEquals(GimbalProtocol.estimateDurationMs(90f, PhilipsGimbalController.Channel.FAST.dps), estimate)
        assertTrue(estimate > 0)
    }
}
