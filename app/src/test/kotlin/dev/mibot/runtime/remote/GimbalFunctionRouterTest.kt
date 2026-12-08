package dev.mibot.runtime.remote

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import dev.mibot.host.protocol.AckStatus
import dev.mibot.runtime.esp.gimbal.GimbalTurnController
import dev.mibot.runtime.esp.gimbal.PhilipsGimbalController
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 远程云台 FUNCTION 的参数校验与路由：把 `GIMBAL_STEP` / `GIMBAL_RECENTER` / `GIMBAL_SET_MODE`
 * 钉在“合法才下发、非法回 REJECTED + 原因、未就绪不假装成功、俯仰方向明确拒绝”上。
 * 用假 [GimbalFunctionRouter.GimbalOps]，不碰 Android BLE，也不碰真机。
 */
class GimbalFunctionRouterTest {

    private class FakeOps(
        var state: String = "READY",
        private var readyState: Boolean = true,
        var mode: String = "FAST",
        var yaw: Double = 0.0,
        var rotateOutcome: GimbalTurnController.Outcome =
            GimbalTurnController.Outcome.Sent(turnDeg = 15.0, clockwise = false, clamped = false),
        var recenterOutcome: GimbalTurnController.Outcome =
            GimbalTurnController.Outcome.Sent(turnDeg = 15.0, clockwise = true, clamped = false),
        var persistOk: Boolean = true,
    ) : GimbalFunctionRouter.GimbalOps {
        val rotations = mutableListOf<Triple<Float, Boolean, PhilipsGimbalController.Channel?>>()
        var recenters = 0
        val modes = mutableListOf<PhilipsGimbalController.Channel>()

        override val stateName: String get() = state
        override val ready: Boolean get() = readyState
        override val modeName: String get() = mode
        override val yawDeg: Double get() = yaw

        override fun rotate(
            deg: Float,
            clockwise: Boolean,
            channel: PhilipsGimbalController.Channel?,
        ): GimbalTurnController.Outcome {
            rotations += Triple(deg, clockwise, channel)
            yaw += if (clockwise) -deg.toDouble() else deg.toDouble()
            return rotateOutcome
        }

        override fun recenter(): GimbalTurnController.Outcome {
            recenters += 1
            yaw = 0.0
            return recenterOutcome
        }

        override fun setMode(channel: PhilipsGimbalController.Channel): Boolean {
            if (persistOk) { modes += channel; mode = channel.name }
            return persistOk
        }
    }

    private fun params(raw: String): JsonObject =
        JsonParser.parseString(raw).asJsonObject

    private fun GimbalFunctionRouter.handleTo(name: String, raw: String = "{}") =
        handle(name, params(raw))

    // ------------------------------------------------------------- dispatch

    @Test fun `只认领三个云台指令 其它名字交回原有分支`() {
        val router = GimbalFunctionRouter(FakeOps())
        assertTrue(router.handles("GIMBAL_STEP"))
        assertTrue(router.handles("GIMBAL_RECENTER"))
        assertTrue(router.handles("GIMBAL_SET_MODE"))
        assertFalse(router.handles("LOOK_AT"))
        assertNull(router.handleTo("LOOK_AT", """{"x":0.1,"y":0.0}"""))
        assertNull(router.handleTo("GIMBAL_UNKNOWN"))
    }

    // ------------------------------------------------------------- GIMBAL_STEP

    @Test fun `左转合法参数下发 方向为正且不带通道覆盖`() {
        val ops = FakeOps()
        val outcome = GimbalFunctionRouter(ops)
            .handleTo("GIMBAL_STEP", """{"direction":"LEFT","stepDeg":15}""")!!
        assertEquals(AckStatus.ACCEPTED, outcome.status)
        assertTrue(outcome.detail.startsWith("GIMBAL_SENT: left 15"))
        assertEquals(listOf(Triple(15f, false, null)), ops.rotations)
    }

    @Test fun `右转带通道覆盖 原样传到真实入口`() {
        val ops = FakeOps()
        val outcome = GimbalFunctionRouter(ops)
            .handleTo("GIMBAL_STEP", """{"direction":"RIGHT","stepDeg":7.5,"channel":"SLOW"}""")!!
        assertEquals(AckStatus.ACCEPTED, outcome.status)
        assertEquals(listOf(Triple(7.5f, true, PhilipsGimbalController.Channel.SLOW)), ops.rotations)
    }

    @Test fun `方向缺失或不在枚举内 拒绝且不下发`() {
        val ops = FakeOps()
        val router = GimbalFunctionRouter(ops)
        val missing = router.handleTo("GIMBAL_STEP", """{"stepDeg":15}""")!!
        assertEquals(AckStatus.REJECTED, missing.status)
        assertTrue(missing.detail.startsWith("GIMBAL_BAD_DIRECTION"))
        val bogus = router.handleTo("GIMBAL_STEP", """{"direction":"SIDEWAYS","stepDeg":15}""")!!
        assertEquals(AckStatus.REJECTED, bogus.status)
        assertTrue(bogus.detail.startsWith("GIMBAL_BAD_DIRECTION"))
        assertTrue(ops.rotations.isEmpty())
    }

    @Test fun `步长缺失不是数字或越界 明确拒绝`() {
        val ops = FakeOps()
        val router = GimbalFunctionRouter(ops)
        for (bad in listOf("""{"direction":"LEFT"}""", """{"direction":"LEFT","stepDeg":"15"}""",
            """{"direction":"LEFT","stepDeg":0.1}""", """{"direction":"LEFT","stepDeg":181}""")) {
            val outcome = router.handleTo("GIMBAL_STEP", bad)!!
            assertEquals("payload=$bad", AckStatus.REJECTED, outcome.status)
            assertTrue("payload=$bad detail=${outcome.detail}", outcome.detail.startsWith("GIMBAL_BAD_STEP"))
        }
        assertTrue(ops.rotations.isEmpty())
    }

    @Test fun `未知参数键不被静默忽略`() {
        val ops = FakeOps()
        val outcome = GimbalFunctionRouter(ops)
            .handleTo("GIMBAL_STEP", """{"direction":"LEFT","stepDeg":10,"speed":3}""")!!
        assertEquals(AckStatus.REJECTED, outcome.status)
        assertTrue(outcome.detail.startsWith("GIMBAL_BAD_PARAM"))
        assertTrue(outcome.detail.contains("speed"))
        assertTrue(ops.rotations.isEmpty())
    }

    @Test fun `未知通道名拒绝`() {
        val ops = FakeOps()
        val outcome = GimbalFunctionRouter(ops)
            .handleTo("GIMBAL_STEP", """{"direction":"LEFT","stepDeg":10,"channel":"TURBO"}""")!!
        assertEquals(AckStatus.REJECTED, outcome.status)
        assertTrue(outcome.detail.startsWith("GIMBAL_BAD_CHANNEL"))
        assertTrue(ops.rotations.isEmpty())
    }

    @Test fun `俯仰方向物理不可达 回 GIMBAL_NO_PITCH_AXIS 且不下发`() {
        val ops = FakeOps()
        val router = GimbalFunctionRouter(ops)
        for (dir in listOf("UP", "DOWN")) {
            val outcome = router.handleTo("GIMBAL_STEP", """{"direction":"$dir","stepDeg":10}""")!!
            assertEquals(AckStatus.REJECTED, outcome.status)
            assertTrue(outcome.detail.startsWith("GIMBAL_NO_PITCH_AXIS"))
        }
        assertTrue(ops.rotations.isEmpty())
    }

    @Test fun `云台未就绪时回 GIMBAL_NOT_READY 而不是假装转动`() {
        val ops = FakeOps(state = "DISCONNECTED", readyState = false)
        val outcome = GimbalFunctionRouter(ops)
            .handleTo("GIMBAL_STEP", """{"direction":"LEFT","stepDeg":10}""")!!
        assertEquals(AckStatus.REJECTED, outcome.status)
        assertTrue(outcome.detail.startsWith("GIMBAL_NOT_READY"))
        assertTrue(outcome.detail.contains("DISCONNECTED"))
        assertTrue(ops.rotations.isEmpty())
    }

    @Test fun `软限位拒绝的原因原样回传`() {
        val ops = FakeOps(
            rotateOutcome = GimbalTurnController.Outcome.Refused("已达限位（当前 90.0°，限位 -90.0°~90.0°）")
        )
        val outcome = GimbalFunctionRouter(ops)
            .handleTo("GIMBAL_STEP", """{"direction":"LEFT","stepDeg":10}""")!!
        assertEquals(AckStatus.REJECTED, outcome.status)
        assertTrue(outcome.detail.startsWith("GIMBAL_REFUSED"))
        assertTrue(outcome.detail.contains("已达限位"))
    }

    @Test fun `无需转动的步进回 DONE 而不是伪造 ACCEPTED 动作`() {
        val ops = FakeOps(rotateOutcome = GimbalTurnController.Outcome.Sent(0.0, false, false))
        val outcome = GimbalFunctionRouter(ops)
            .handleTo("GIMBAL_STEP", """{"direction":"RIGHT","stepDeg":10}""")!!
        assertEquals(AckStatus.DONE, outcome.status)
        assertTrue(outcome.detail.startsWith("GIMBAL_AT_TARGET"))
    }

    // ---------------------------------------------------------- GIMBAL_RECENTER

    @Test fun `回中走真实入口`() {
        val ops = FakeOps(yaw = 42.0)
        val outcome = GimbalFunctionRouter(ops).handleTo("GIMBAL_RECENTER")!!
        assertEquals(AckStatus.ACCEPTED, outcome.status)
        assertTrue(outcome.detail.startsWith("GIMBAL_SENT: recenter 15"))
        assertEquals(1, ops.recenters)
    }

    @Test fun `已在中位时回中回 DONE`() {
        val ops = FakeOps(recenterOutcome = GimbalTurnController.Outcome.Sent(0.0, false, false))
        val outcome = GimbalFunctionRouter(ops).handleTo("GIMBAL_RECENTER")!!
        assertEquals(AckStatus.DONE, outcome.status)
        assertTrue(outcome.detail.startsWith("GIMBAL_AT_TARGET"))
    }

    @Test fun `回中未就绪或带多余参数都拒绝`() {
        val notReady = GimbalFunctionRouter(FakeOps(state = "CONNECTING", readyState = false))
            .handleTo("GIMBAL_RECENTER")!!
        assertEquals(AckStatus.REJECTED, notReady.status)
        assertTrue(notReady.detail.startsWith("GIMBAL_NOT_READY"))

        val ops = FakeOps()
        val extra = GimbalFunctionRouter(ops).handleTo("GIMBAL_RECENTER", """{"deg":10}""")!!
        assertEquals(AckStatus.REJECTED, extra.status)
        assertTrue(extra.detail.startsWith("GIMBAL_BAD_PARAM"))
        assertEquals(0, ops.recenters)
    }

    // ---------------------------------------------------------- GIMBAL_SET_MODE

    @Test fun `切换模式写真实通道 未连接也可持久化`() {
        val ops = FakeOps(state = "DISCONNECTED", readyState = false)
        val outcome = GimbalFunctionRouter(ops).handleTo("GIMBAL_SET_MODE", """{"mode":"SLOWEST"}""")!!
        assertEquals(AckStatus.DONE, outcome.status)
        assertTrue(outcome.detail.startsWith("GIMBAL_MODE_SET: mode=SLOWEST"))
        assertEquals(listOf(PhilipsGimbalController.Channel.SLOWEST), ops.modes)
    }

    @Test fun `模式名缺失非法或带未知键都拒绝`() {
        val ops = FakeOps()
        val router = GimbalFunctionRouter(ops)
        for (bad in listOf("""{}""", """{"mode":"TURBO"}""", """{"mode":"FAST","dps":9}""")) {
            val outcome = router.handleTo("GIMBAL_SET_MODE", bad)!!
            assertEquals("payload=$bad", AckStatus.REJECTED, outcome.status)
            assertTrue("payload=$bad", outcome.detail.startsWith("GIMBAL_BAD_MODE") ||
                outcome.detail.startsWith("GIMBAL_BAD_PARAM"))
        }
        assertTrue(ops.modes.isEmpty())
    }

    @Test fun `持久化失败不报成功`() {
        val ops = FakeOps(persistOk = false)
        val outcome = GimbalFunctionRouter(ops).handleTo("GIMBAL_SET_MODE", """{"mode":"FAST"}""")!!
        assertEquals(AckStatus.FAILED, outcome.status)
        assertTrue(outcome.detail.startsWith("GIMBAL_MODE_NOT_PERSISTED"))
    }
}
