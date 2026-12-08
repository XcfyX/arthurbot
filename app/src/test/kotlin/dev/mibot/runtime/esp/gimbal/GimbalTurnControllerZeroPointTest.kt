package dev.mibot.runtime.esp.gimbal

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GimbalTurnControllerZeroPointTest {

    @Test
    fun `B6a-16 setZeroPoint is refused while gimbal is rotating and keeps yaw estimate intact`() {
        val yaw = GimbalYaw(minDeg = -90.0, maxDeg = 90.0)
        var rotating = false
        val controller = GimbalTurnController(
            yaw = yaw,
            canDispatch = { !rotating },
            channel = { PhilipsGimbalController.Channel.FAST },
            sendFrame = { _, _, _ -> true },
            isRotating = { rotating },
        )

        val sent = controller.turn(45.0)
        assertTrue(sent is GimbalTurnController.Outcome.Sent)
        assertEquals(45.0, yaw.estimatedYawDeg, 0.0001)

        rotating = true
        assertFalse(controller.setZeroPoint())
        assertEquals(45.0, yaw.estimatedYawDeg, 0.0001)

        rotating = false
        assertTrue(controller.setZeroPoint())
        assertEquals(0.0, yaw.estimatedYawDeg, 0.0001)
    }

    @Test
    fun `B6a-16 setZeroPoint remains allowed when disconnected and not rotating`() {
        val yaw = GimbalYaw(minDeg = -90.0, maxDeg = 90.0)
        var ready = true
        val controller = GimbalTurnController(
            yaw = yaw,
            canDispatch = { ready },
            channel = { PhilipsGimbalController.Channel.FAST },
            sendFrame = { _, _, _ -> true },
            isRotating = { false },
        )

        controller.turn(30.0)
        assertEquals(30.0, yaw.estimatedYawDeg, 0.0001)

        // 未连接但未处于转动中时，仍允许重置软件估算零点
        ready = false
        assertTrue(controller.setZeroPoint())
        assertEquals(0.0, yaw.estimatedYawDeg, 0.0001)
    }
}
