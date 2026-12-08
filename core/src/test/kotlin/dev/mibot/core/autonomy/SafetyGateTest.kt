package dev.mibot.core.autonomy

import dev.mibot.core.control.ActionDispatcher
import dev.mibot.core.events.EventJournal
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 安全闸门单测：**逐条拒绝路径**。最关键的一条是「被拒绝时绝不产生执行意图」，
 * 本类直接断言 `SafetyGate` 自身没有执行器/下发通道——它不持有也不调用任何执行器。
 */
class SafetyGateTest {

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
        deadline: Long? = null,
        snapshot: VehicleEnvironmentSnapshot? = snapshot(),
    ) = GateContext(nowMs, armed, manual, stopLatched, deadline, snapshot)

    private fun reject(context: GateContext, call: ToolCall): GateDecision.Reject {
        val decision = gate.evaluate(call, context)
        return assertNotNull(decision as? GateDecision.Reject, "本应拒绝：$call")
    }

    private fun allow(context: GateContext, call: ToolCall): ExecutionIntent {
        val decision = gate.evaluate(call, context)
        return assertNotNull((decision as? GateDecision.Allow)?.intent, "本应放行：$call")
    }

    @Test
    fun `未注册工具直接拒绝`() {
        val rejection = reject(context(), ToolCall("teleport", emptyMap()))
        assertEquals(GateErrorCode.UNKNOWN_TOOL, rejection.code)
    }

    @Test
    fun `禁止自主调用的工具一律拒绝 即使已 armed 且参数合法`() {
        val armedContext = context(armed = true)
        listOf(
            ToolCall("arm_motion", mapOf("enable" to true)),
            ToolCall("set_control_authority", mapOf("owner" to "AI")),
            ToolCall("set_safety_limits", mapOf("max_speed_mps" to 0.2, "max_distance_m" to 1.0)),
            ToolCall("calibrate_motion"),
            ToolCall("save_calibration"),
            ToolCall("flash_firmware"),
            ToolCall("erase_map"),
        ).forEach { call ->
            val rejection = reject(armedContext, call)
            assertEquals(GateErrorCode.FORBIDDEN_AUTONOMOUS, rejection.code, call.tool)
        }
    }

    @Test
    fun `armed 为 false 时运动工具被拒绝`() {
        val rejection = reject(context(armed = false), ToolCall(ActionToolRegistry.MOVE, mapOf("distance_m" to 0.5)))
        assertEquals(GateErrorCode.NOT_ARMED, rejection.code)
    }

    @Test
    fun `armed 未知时运动工具被拒绝 而不是默认允许`() {
        val rejection = reject(context(armed = null), ToolCall(ActionToolRegistry.TURN, mapOf("angle_deg" to 30.0)))
        assertEquals(GateErrorCode.ARM_STATE_UNKNOWN, rejection.code)
    }

    @Test
    fun `未 ARM 时只读工具仍放行 运动工具被拒`() {
        // 权限契约（ActionToolRegistry §6.2）：READ_ONLY 不驱动电机，armed 与它无关（B2-14）。
        // 旧版本这里断言 speak/get_status 也被 NOT_ARMED 拒绝，是把运动授权误套到只读工具上。
        val rejection = reject(context(armed = false), ToolCall(ActionToolRegistry.MOVE, mapOf("distance_m" to 0.2)))
        assertEquals(GateErrorCode.NOT_ARMED, rejection.code)
        val speak = allow(context(armed = false), ToolCall(ActionToolRegistry.SPEAK, mapOf("text" to "你好")))
        assertEquals(ActionToolRegistry.SPEAK, speak.tool)
        val status = allow(context(armed = false), ToolCall("get_status"))
        assertEquals("get_status", status.tool)
        // armed 未知同样只挡运动：未知授权不阻止读状态。
        assertEquals("get_status", allow(context(armed = null, stopLatched = false), ToolCall("get_status")).tool)
        assertEquals(
            GateErrorCode.ARM_STATE_UNKNOWN,
            reject(context(armed = null), ToolCall(ActionToolRegistry.TURN, mapOf("angle_deg" to 30.0))).code,
        )
    }

    @Test
    fun `armed 为 false 时 stop_motion 仍然放行 因为 STOP 是安全方向`() {
        val intent = allow(context(armed = false), ToolCall(ActionToolRegistry.STOP))
        assertEquals(ActionToolRegistry.STOP, intent.tool)
    }

    @Test
    fun `armed 未知且 STOP 已锁存时 stop_motion 仍放行`() {
        val intent = allow(context(armed = null, stopLatched = true), ToolCall(ActionToolRegistry.STOP))
        assertEquals(ActionToolRegistry.STOP, intent.tool)
    }

    @Test
    fun `STOP 锁存时只挡运动 只读工具仍可查询与说话`() {
        val rejection = reject(context(stopLatched = true), ToolCall(ActionToolRegistry.MOVE, mapOf("distance_m" to 0.1)))
        assertEquals(GateErrorCode.STOP_LATCHED, rejection.code)
        // 锁存期间操作者仍需要看到状态、让机器人说明情况（B2-14）。
        assertEquals("get_status", allow(context(stopLatched = true), ToolCall("get_status")).tool)
        assertEquals(ActionToolRegistry.SPEAK,
            allow(context(stopLatched = true), ToolCall(ActionToolRegistry.SPEAK, mapOf("text" to "hi"))).tool)
        assertEquals(ActionToolRegistry.EXPRESSION,
            allow(context(stopLatched = true), ToolCall(ActionToolRegistry.EXPRESSION, mapOf("expression" to "ALERT"))).tool)
    }

    @Test
    fun `READ_ONLY 工具仍要经过人工接管与截止时间策略`() {
        // 只读不等于绕过闸门：人工接管优先于一切 AI 动作（ActionToolRegistry 注释的“策略拒绝”）。
        assertEquals(
            GateErrorCode.MANUAL_OVERRIDE,
            reject(context(manual = true), ToolCall("get_status")).code,
        )
    }

    @Test
    fun `人工接管优先于一切 AI 动作`() {
        val rejection = reject(context(manual = true), ToolCall(ActionToolRegistry.TURN, mapOf("angle_deg" to 10.0)))
        assertEquals(GateErrorCode.MANUAL_OVERRIDE, rejection.code)
        val stop = reject(context(manual = true), ToolCall(ActionToolRegistry.STOP))
        assertEquals(GateErrorCode.MANUAL_OVERRIDE, stop.code, "人工接管时 AI 连 STOP 也不越权")
    }

    @Test
    fun `非法时钟被拒绝`() {
        val rejection = reject(context(nowMs = -5L), ToolCall(ActionToolRegistry.STOP))
        assertEquals(GateErrorCode.CLOCK_INVALID, rejection.code)
    }

    @Test
    fun `截止时间已过被拒绝`() {
        val rejection = reject(context(deadline = 1_050L), ToolCall(ActionToolRegistry.TURN, mapOf("angle_deg" to 10.0)))
        assertEquals(GateErrorCode.DEADLINE_EXPIRED, rejection.code)
    }

    @Test
    fun `运动工具缺快照被拒绝 只读工具不需要快照`() {
        val rejection = reject(context(snapshot = null), ToolCall(ActionToolRegistry.MOVE, mapOf("distance_m" to 0.2)))
        assertEquals(GateErrorCode.ENVIRONMENT_MISSING, rejection.code)
        val speak = allow(context(snapshot = null), ToolCall(ActionToolRegistry.SPEAK, mapOf("text" to "hi")))
        assertEquals(ActionToolRegistry.SPEAK, speak.tool)
    }

    @Test
    fun `快照过期被拒绝`() {
        val stale = snapshot(atMs = 500L)
        val rejection = reject(context(nowMs = 5_000L, snapshot = stale), ToolCall(ActionToolRegistry.MOVE, mapOf("distance_m" to 0.2)))
        assertEquals(GateErrorCode.ENVIRONMENT_STALE, rejection.code)
    }

    @Test
    fun `快照时间戳在未来被判为过期`() {
        val future = snapshot(atMs = 9_000L)
        val rejection = reject(context(nowMs = 1_000L, snapshot = future), ToolCall(ActionToolRegistry.MOVE, mapOf("distance_m" to 0.2)))
        assertEquals(GateErrorCode.ENVIRONMENT_STALE, rejection.code)
    }

    @Test
    fun `参数缺失 类型错误 越界都映射到稳定错误码`() {
        val ctx = context()
        assertEquals(GateErrorCode.PARAM_MISSING, reject(ctx, ToolCall(ActionToolRegistry.MOVE, emptyMap())).code)
        assertEquals(
            GateErrorCode.PARAM_TYPE,
            reject(ctx, ToolCall(ActionToolRegistry.MOVE, mapOf("distance_m" to "1.0"))).code,
        )
        assertEquals(
            GateErrorCode.PARAM_OUT_OF_RANGE,
            reject(ctx, ToolCall(ActionToolRegistry.MOVE, mapOf("distance_m" to 9.0))).code,
        )
        assertEquals(
            GateErrorCode.PARAM_UNKNOWN,
            reject(ctx, ToolCall(ActionToolRegistry.MOVE, mapOf("distance_m" to 0.1, "x" to 1))).code,
        )
        assertEquals(
            GateErrorCode.PARAM_STRING_TOO_LONG,
            reject(ctx, ToolCall(ActionToolRegistry.SPEAK, mapOf("text" to "a".repeat(501)))).code,
        )
        assertEquals(
            GateErrorCode.PARAM_VALUE_NOT_ALLOWED,
            reject(ctx, ToolCall(ActionToolRegistry.EXPRESSION, mapOf("expression" to "DANCING"))).code,
        )
    }

    @Test
    fun `合法但超包络的值被钳制并记录字段名`() {
        // schema 允许 [-2,2]，闸门 maxDistanceM 配成 0.6，1.5 应被钳到 0.6
        val tight = SafetyGate(config = SafetyGateConfig(maxDistanceM = 0.6))
        val decision = tight.evaluate(
            ToolCall(ActionToolRegistry.MOVE, mapOf("distance_m" to 1.5, "speed_mps" to 0.24)),
            context(nowMs = 1_100L),
        )
        val intent = assertNotNull((decision as? GateDecision.Allow)?.intent)
        assertEquals(0.6, intent.args["distance_m"])
        assertTrue("distance_m" in intent.clampedFields)
    }

    @Test
    fun `速度上限取闸门配置与硬件上限的较小值`() {
        val tight = SafetyGate(config = SafetyGateConfig(maxSpeedMps = 0.10))
        val decision = tight.evaluate(
            ToolCall(ActionToolRegistry.MOVE, mapOf("distance_m" to 0.5, "speed_mps" to 0.25)),
            context(),
        )
        val intent = assertNotNull((decision as? GateDecision.Allow)?.intent)
        assertEquals(0.10, intent.args["speed_mps"])
        assertTrue("speed_mps" in intent.clampedFields)
    }

    @Test
    fun `目标坐标越界直接拒绝 不吸附到最近点`() {
        val bounded = SafetyGate(config = SafetyGateConfig(goalBounds = GateBounds(-1.0, -1.0, 1.0, 1.0)))
        val rejection = assertNotNull(
            bounded.evaluate(
                ToolCall("navigate_to_point", mapOf("x" to 5.0, "y" to 0.0)),
                context(),
            ) as? GateDecision.Reject,
        )
        assertEquals(GateErrorCode.GOAL_OUT_OF_BOUNDS, rejection.code)
        assertTrue(rejection.detail.contains("不吸附"))
    }

    @Test
    fun `目标坐标在范围内放行`() {
        val bounded = SafetyGate(config = SafetyGateConfig(goalBounds = GateBounds(-1.0, -1.0, 1.0, 1.0)))
        val decision = bounded.evaluate(
            ToolCall("navigate_to_point", mapOf("x" to 0.9, "y" to -0.9)),
            context(),
        )
        val intent = assertNotNull((decision as? GateDecision.Allow)?.intent)
        assertEquals(0.9, intent.args["x"])
        assertEquals(-0.9, intent.args["y"])
    }

    @Test
    fun `超时按工具定义与闸门上限取小`() {
        val short = SafetyGate(config = SafetyGateConfig(maxTimeoutMs = 3_000L))
        val intent = assertNotNull(
            (short.evaluate(ToolCall(ActionToolRegistry.RETURN_HOME), context()) as GateDecision.Allow).intent,
        )
        assertEquals(3_000L, intent.timeoutMs, "return_home 的 60s 应被闸门钳到 3s")
    }

    @Test
    fun `执行意图没有执行器通道 只有纯数据字段`() {
        val intent = allow(context(), ToolCall(ActionToolRegistry.MOVE, mapOf("distance_m" to 0.3)))
        assertEquals(false, intent.idempotent)
        val fieldNames = ExecutionIntent::class.java.declaredFields.map { it.name.lowercase() }
        assertTrue(fieldNames.none { "pwm" in it || "actuator" in it || "port" in it || "sink" in it },
            "执行意图不得携带 PWM/执行器/串口通道：$fieldNames")
    }

    @Test
    fun `被拒绝时不调用任何执行器`() {
        // `evaluate` takes no executor and the gate holds no dispatch channel: the refusal path cannot call
        // anything because there is nothing to call through — and nothing it could turn into a call either.
        // Checked by TYPE, not by field name: renaming a field cannot smuggle a dispatch path past this.
        val fields = SafetyGate::class.java.declaredFields.filterNot { it.isSynthetic }
        // auditJournal 只写审计日志、不下发任何东西，不属于执行器/下发通道；白名单拦的是执行器与下发通道。
        // B2 added it purely as a log sink (EventJournal), so it is allowed here; the forbidden-type check
        // below still rejects any field that could execute or dispatch.
        val allowedHoldings = setOf(
            ActionToolRegistry::class.java,
            SafetyGateConfig::class.java,
            EventJournal::class.java,
        )
        assertTrue(fields.all { it.type in allowedHoldings },
            "SafetyGate 只能持有工具表、配置与审计日志，不得持有执行器/下发通道：" +
                fields.map { "${it.name}:${it.type.simpleName}" })
        val forbidden = listOf(ActionExecutor::class.java, ActionDispatcher::class.java)
        val offending = fields.filter { field -> forbidden.any { it.isAssignableFrom(field.type) } }
        assertTrue(offending.isEmpty(),
            "闸门不得持有执行器/下发通道：" + offending.map { "${it.name}:${it.type.simpleName}" })

        // Each case is rejected for its OWN rule, with the environment armed wherever arming is not the rule
        // under test — otherwise a gate that rejects everything while unarmed would pass all four.
        assertEquals(GateErrorCode.NOT_ARMED,
            reject(context(armed = false), ToolCall(ActionToolRegistry.MOVE, mapOf("distance_m" to 0.5))).code,
            "合法参数 + 未 armed：拒绝只能来自授权规则，且不产生任何 ExecutionIntent")
        assertEquals(GateErrorCode.FORBIDDEN_AUTONOMOUS,
            reject(context(armed = true), ToolCall("flash_firmware")).code,
            "已 armed 仍拒绝：拒绝来自禁止自主调用规则")
        assertEquals(GateErrorCode.UNKNOWN_TOOL,
            reject(context(armed = true), ToolCall("nope")).code,
            "已 armed 仍拒绝：拒绝来自未注册工具规则")
        assertEquals(GateErrorCode.PARAM_OUT_OF_RANGE,
            reject(context(armed = true), ToolCall(ActionToolRegistry.TURN, mapOf("angle_deg" to 500.0))).code,
            "已 armed 仍拒绝：拒绝来自参数越界规则")
    }

    @Test
    fun `配置非法直接抛错`() {
        assertFailsWith<IllegalArgumentException> { SafetyGateConfig(maxSpeedMps = 5.0) }
        assertFailsWith<IllegalArgumentException> { SafetyGateConfig(maxTimeoutMs = 0L) }
        assertFailsWith<IllegalArgumentException> { GateBounds(1.0, 0.0, -1.0, 1.0) }
    }

    @Test
    fun `拒绝理由总是非空且带错误码`() {
        val ctx = context(armed = false)
        val rejection = reject(ctx, ToolCall(ActionToolRegistry.MOVE, mapOf("distance_m" to 0.1)))
        assertTrue(rejection.detail.isNotBlank())
        assertNull(rejection.field, "非参数类拒绝不应带字段名")
    }

    @Test
    fun `放行时未钳制的字段列表为空`() {
        val intent = allow(context(), ToolCall(ActionToolRegistry.TURN, mapOf("angle_deg" to -90.0)))
        assertTrue(intent.clampedFields.isEmpty())
        assertEquals(-90.0, intent.args["angle_deg"])
    }
}
