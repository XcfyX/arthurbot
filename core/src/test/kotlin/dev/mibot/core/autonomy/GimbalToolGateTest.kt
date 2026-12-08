package dev.mibot.core.autonomy

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * P2 云台工具（契约 §5.3 / §14.2）与安全闸门拒绝路径。
 * 纯 JVM，不接设备、不接 UI。
 */
class GimbalToolGateTest {

    private val registry = ActionToolRegistry.default
    private val gate = SafetyGate()

    private fun snapshot(atMs: Long = 1_000L, armed: Boolean? = true, stopLatched: Boolean = false) =
        VehicleEnvironmentSnapshot(
            capturedAtMs = atMs,
            chassis = ChassisSnapshot(connected = true, armed = armed, stopLatched = stopLatched),
        )

    private fun context(
        nowMs: Long = 1_100L,
        armed: Boolean? = true,
        manual: Boolean = false,
        stopLatched: Boolean = false,
        snapshot: VehicleEnvironmentSnapshot? = snapshot(),
    ) = GateContext(nowMs, armed, manual, stopLatched, null, snapshot)

    private fun reject(context: GateContext, call: ToolCall): GateDecision.Reject {
        val decision = gate.evaluate(call, context)
        return assertNotNull(decision as? GateDecision.Reject, "本应拒绝：$call")
    }

    private fun allow(context: GateContext, call: ToolCall): ExecutionIntent {
        val decision = gate.evaluate(call, context)
        return assertNotNull((decision as? GateDecision.Allow)?.intent, "本应放行：$call")
    }

    // ------------------------------------------------------------ 注册表

    @Test
    fun `契约 5_3 的四个云台工具都已注册`() {
        val names = registry.names()
        assertEquals(
            setOf(
                ActionToolRegistry.GIMBAL_LOOK, ActionToolRegistry.GIMBAL_SCAN,
                ActionToolRegistry.GIMBAL_TRACK_TARGET, ActionToolRegistry.GIMBAL_RECENTER,
            ),
            ActionToolRegistry.GIMBAL_TOOLS,
        )
        ActionToolRegistry.GIMBAL_TOOLS.forEach { assertTrue(it in names, "缺少云台工具 $it") }
        assertEquals("gimbal_look_at", ActionToolRegistry.GIMBAL_LOOK)
        assertEquals("gimbal_scan_surroundings", ActionToolRegistry.GIMBAL_SCAN)
        assertEquals("gimbal_track_target", ActionToolRegistry.GIMBAL_TRACK_TARGET)
        assertEquals("gimbal_recenter", ActionToolRegistry.GIMBAL_RECENTER)
    }

    @Test
    fun `云台工具权限为 REQUIRES_ARMED 且没有一个是禁止自主`() {
        val forbidden = registry.forPermission(ToolPermission.FORBIDDEN_AUTONOMOUS).map { it.name }.toSet()
        for (name in ActionToolRegistry.GIMBAL_TOOLS) {
            val tool = assertNotNull(registry.tool(name), name)
            assertEquals(ToolPermission.REQUIRES_ARMED, tool.permission, name)
            assertTrue(tool.producesMotion, "$name 应标记 producesMotion")
            assertFalse(name in forbidden, "$name 不能被降级为禁止自主")
        }
    }

    @Test
    fun `旧名 gimbal_scan 解析到同一个 gimbal_scan_surroundings 定义`() {
        val canonical = assertNotNull(registry.tool(ActionToolRegistry.GIMBAL_SCAN))
        assertSame(canonical, registry.tool("gimbal_scan"), "旧名必须解析到同一份定义")
        assertFalse("gimbal_scan" in registry.names(), "旧名不是第四个可调用工具")
    }

    @Test
    fun `gimbal_look_at 的 schema 只有 yaw 带俯仰参数按未知参数拒绝`() {
        val yawOnly = registry.validate(ToolCall(ActionToolRegistry.GIMBAL_LOOK, mapOf("yaw_deg" to 90.0)))
        val ok = assertNotNull(yawOnly as? ToolValidation.Ok)
        assertEquals(90.0, ok.normalized["yaw_deg"])
        assertEquals(setOf("yaw_deg"), ok.tool.paramNames.toSet(), "云台参数面只剩偏航：本机没有物理俯仰轴")

        listOf(0.0, 15.0).forEach { pitch ->
            val rejection = assertNotNull(
                registry.validate(
                    ToolCall(ActionToolRegistry.GIMBAL_LOOK, mapOf("yaw_deg" to 0.0, "pitch_deg" to pitch)),
                ) as? ToolValidation.Invalid,
                "pitch=$pitch 必须被拒绝",
            )
            assertEquals(ToolErrorCode.UNKNOWN_PARAM, rejection.code, "pitch=$pitch")
            assertEquals("pitch_deg", rejection.field)
        }
    }

    @Test
    fun `gimbal_track_target 必须带 label 且长度受限`() {
        val missing = registry.validate(ToolCall(ActionToolRegistry.GIMBAL_TRACK_TARGET, emptyMap()))
        val invalid = assertNotNull(missing as? ToolValidation.Invalid)
        assertEquals(ToolErrorCode.MISSING_PARAM, invalid.code)
        assertEquals("label", invalid.field)

        val long = registry.validate(
            ToolCall(ActionToolRegistry.GIMBAL_TRACK_TARGET, mapOf("label" to "人".repeat(65))),
        )
        assertEquals(ToolErrorCode.PARAM_STRING_TOO_LONG, (long as ToolValidation.Invalid).code)

        val ok = registry.validate(
            ToolCall(ActionToolRegistry.GIMBAL_TRACK_TARGET, mapOf("label" to "person")),
        )
        assertTrue(ok is ToolValidation.Ok)
    }

    // ------------------------------------------------------------ 闸门

    @Test
    fun `armed 且有新鲜快照时四个云台工具放行`() {
        val ctx = context(armed = true)
        val look = allow(ctx, ToolCall(ActionToolRegistry.GIMBAL_LOOK, mapOf("yaw_deg" to -45.0)))
        assertEquals("gimbal_look_at", look.tool)
        allow(ctx, ToolCall(ActionToolRegistry.GIMBAL_SCAN))
        allow(ctx, ToolCall("gimbal_scan"))
        allow(ctx, ToolCall(ActionToolRegistry.GIMBAL_TRACK_TARGET, mapOf("label" to "person")))
        allow(ctx, ToolCall(ActionToolRegistry.GIMBAL_RECENTER))
    }

    @Test
    fun `任何俯仰参数都被 PARAM_UNKNOWN 拒绝 不钳位也不当作 0`() {
        val ctx = context(armed = true)
        listOf(0.0, 15.0).forEach { pitch ->
            val rejection = reject(
                ctx,
                ToolCall(ActionToolRegistry.GIMBAL_LOOK, mapOf("yaw_deg" to 10.0, "pitch_deg" to pitch)),
            )
            assertEquals(GateErrorCode.PARAM_UNKNOWN, rejection.code, "pitch=$pitch")
            assertEquals("pitch_deg", rejection.field)
        }
    }

    @Test
    fun `未 armed 时云台工具先被 NOT_ARMED 拦下 带俯仰参数也不越权`() {
        val ctx = context(armed = false)
        val notArmed = reject(ctx, ToolCall(ActionToolRegistry.GIMBAL_LOOK, mapOf("yaw_deg" to 0.0)))
        assertEquals(GateErrorCode.NOT_ARMED, notArmed.code)
        val pitch = reject(
            ctx,
            ToolCall(ActionToolRegistry.GIMBAL_LOOK, mapOf("yaw_deg" to 0.0, "pitch_deg" to 0.0)),
        )
        assertEquals(GateErrorCode.NOT_ARMED, pitch.code, "armed 检查在参数校验之前")

        val unknown = reject(context(armed = null), ToolCall(ActionToolRegistry.GIMBAL_TRACK_TARGET, mapOf("label" to "person")))
        assertEquals(GateErrorCode.ARM_STATE_UNKNOWN, unknown.code)
    }

    @Test
    fun `人工接管与 STOP 锁存同样拦下云台工具`() {
        val manual = reject(context(manual = true), ToolCall(ActionToolRegistry.GIMBAL_RECENTER))
        assertEquals(GateErrorCode.MANUAL_OVERRIDE, manual.code)
        val latched = reject(context(stopLatched = true), ToolCall(ActionToolRegistry.GIMBAL_SCAN))
        assertEquals(GateErrorCode.STOP_LATCHED, latched.code)
    }

    @Test
    fun `云台工具缺快照或快照过期被拒绝`() {
        val missing = reject(context(snapshot = null), ToolCall(ActionToolRegistry.GIMBAL_RECENTER))
        assertEquals(GateErrorCode.ENVIRONMENT_MISSING, missing.code)

        val stale = reject(
            context(nowMs = 5_000L, snapshot = snapshot(atMs = 1_000L)),
            ToolCall(ActionToolRegistry.GIMBAL_LOOK, mapOf("yaw_deg" to 0.0)),
        )
        assertEquals(GateErrorCode.ENVIRONMENT_STALE, stale.code)

        val future = reject(
            context(nowMs = 1_000L, snapshot = snapshot(atMs = 2_000L)),
            ToolCall(ActionToolRegistry.GIMBAL_SCAN),
        )
        assertEquals(GateErrorCode.ENVIRONMENT_STALE, future.code)
    }

    @Test
    fun `危险工具仍是禁止自主 云台工具没有绕过它`() {
        val ctx = context(armed = true)
        val forbidden = reject(ctx, ToolCall("flash_firmware"))
        assertEquals(GateErrorCode.FORBIDDEN_AUTONOMOUS, forbidden.code)
        assertTrue(ActionToolRegistry.GIMBAL_TOOLS.none { it in registry.forPermission(ToolPermission.FORBIDDEN_AUTONOMOUS).map { t -> t.name } })
    }
}
