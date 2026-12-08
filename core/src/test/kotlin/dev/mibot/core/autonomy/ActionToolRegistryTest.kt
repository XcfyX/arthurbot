package dev.mibot.core.autonomy

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 工具注册表单测：schema 完整性、参数校验、权限分级、超时与幂等性说明。
 * 纯 JVM，不接设备。
 */
class ActionToolRegistryTest {

    private val registry = ActionToolRegistry.default

    @Test
    fun `默认工具集覆盖任务书要求的每一类`() {
        val names = registry.names()
        listOf(
            ActionToolRegistry.MOVE, ActionToolRegistry.TURN, ActionToolRegistry.STOP,
            ActionToolRegistry.START_MAPPING, ActionToolRegistry.STOP_MAPPING,
            ActionToolRegistry.START_EXPLORATION, ActionToolRegistry.STOP_EXPLORATION,
            ActionToolRegistry.RETURN_HOME,
            ActionToolRegistry.GIMBAL_LOOK, ActionToolRegistry.GIMBAL_SCAN, ActionToolRegistry.GIMBAL_RECENTER,
            ActionToolRegistry.EXPRESSION, ActionToolRegistry.SPEAK,
        ).forEach { assertTrue(it in names, "缺少工具 $it") }
    }

    @Test
    fun `每个工具都有权限分级 超时 幂等性说明 且描述非空`() {
        for (tool in registry.tools) {
            assertNotNull(tool.permission, tool.name)
            assertTrue(tool.timeoutMs > 0L, "${tool.name} 超时必须为正")
            assertTrue(tool.idempotencyNote.isNotBlank(), "${tool.name} 缺少幂等性说明")
            assertTrue(tool.description.isNotBlank(), "${tool.name} 缺少描述")
        }
    }

    @Test
    fun `权限分级覆盖三档且危险工具全部禁止自主调用`() {
        val readOnly = registry.forPermission(ToolPermission.READ_ONLY).map { it.name }
        val armed = registry.forPermission(ToolPermission.REQUIRES_ARMED).map { it.name }
        val forbidden = registry.forPermission(ToolPermission.FORBIDDEN_AUTONOMOUS).map { it.name }

        assertTrue(readOnly.isNotEmpty() && armed.isNotEmpty() && forbidden.isNotEmpty())
        listOf(
            "arm_motion", "set_control_authority", "set_safety_limits",
            "calibrate_motion", "save_calibration", "flash_firmware", "erase_map",
        ).forEach { assertTrue(it in forbidden, "危险工具 $it 必须禁止自主调用") }
        assertFalse(ActionToolRegistry.STOP in forbidden, "STOP 必须可用")
        assertTrue(ActionToolRegistry.MOVE in armed)
        assertTrue(ActionToolRegistry.MOVE !in readOnly, "移动工具绝不能是只读")
    }

    @Test
    fun `运动类工具标记 producesMotion 而只读工具不标记`() {
        listOf(ActionToolRegistry.MOVE, ActionToolRegistry.TURN, ActionToolRegistry.START_MAPPING,
            ActionToolRegistry.START_EXPLORATION, ActionToolRegistry.RETURN_HOME, ActionToolRegistry.GIMBAL_LOOK,
        ).forEach { tool ->
            assertTrue(assertNotNull(registry.tool(tool)).producesMotion, "$tool 应标记 producesMotion")
        }
        listOf(ActionToolRegistry.SPEAK, ActionToolRegistry.EXPRESSION, "get_status").forEach { tool ->
            assertFalse(assertNotNull(registry.tool(tool)).producesMotion, "$tool 不应标记 producesMotion")
        }
        assertTrue(assertNotNull(registry.tool(ActionToolRegistry.STOP)).producesMotion, "STOP 是运动类但安全豁免")
    }

    @Test
    fun `合法调用通过校验并归一化数字类型`() {
        val result = registry.validate(
            ToolCall(ActionToolRegistry.MOVE, mapOf("distance_m" to 1, "speed_mps" to 0.2)),
        )
        val ok = assertNotNull(result as? ToolValidation.Ok)
        assertEquals(1.0, ok.normalized["distance_m"], "Int 必须归一化为 Double")
        assertEquals(0.2, ok.normalized["speed_mps"])
        assertEquals(ActionToolRegistry.MOVE, ok.tool.name)
    }

    @Test
    fun `缺必选参数被拒绝`() {
        val result = registry.validate(ToolCall(ActionToolRegistry.MOVE, emptyMap()))
        val invalid = assertNotNull(result as? ToolValidation.Invalid)
        assertEquals(ToolErrorCode.MISSING_PARAM, invalid.code)
        assertEquals("distance_m", invalid.field)
    }

    @Test
    fun `可选参数缺省不影响校验`() {
        val result = registry.validate(ToolCall(ActionToolRegistry.MOVE, mapOf("distance_m" to 0.5)))
        val ok = assertNotNull(result as? ToolValidation.Ok)
        assertEquals(0.5, ok.normalized["distance_m"])
        assertFalse("angle_deg" in ok.normalized, "缺省的可选参数不应被编造")
    }

    @Test
    fun `多出的参数被拒绝而不是忽略`() {
        val result = registry.validate(ToolCall(ActionToolRegistry.MOVE, mapOf("distance_m" to 0.5, "foo" to 1)))
        val invalid = assertNotNull(result as? ToolValidation.Invalid)
        assertEquals(ToolErrorCode.UNKNOWN_PARAM, invalid.code)
        assertEquals("foo", invalid.field)
    }

    @Test
    fun `类型错误被拒绝且不做隐式转换`() {
        val args = mapOf<String, Any?>("distance_m" to "0.5")
        val result = registry.validate(ToolCall(ActionToolRegistry.MOVE, args))
        val invalid = assertNotNull(result as? ToolValidation.Invalid)
        assertEquals(ToolErrorCode.PARAM_TYPE, invalid.code)
        assertEquals("distance_m", invalid.field)

        val boolAsString = registry.validate(ToolCall("track_person", mapOf("enable" to "true")))
        assertEquals(ToolErrorCode.PARAM_TYPE, (boolAsString as ToolValidation.Invalid).code)
    }

    @Test
    fun `显式 null 参数被拒绝`() {
        val args = mapOf<String, Any?>("distance_m" to null)
        val result = registry.validate(ToolCall(ActionToolRegistry.MOVE, args))
        assertEquals(ToolErrorCode.PARAM_TYPE, (result as ToolValidation.Invalid).code)
    }

    @Test
    fun `越界数字被拒绝且不做静默裁剪`() {
        val result = registry.validate(ToolCall(ActionToolRegistry.MOVE, mapOf("distance_m" to 3.0)))
        val invalid = assertNotNull(result as? ToolValidation.Invalid)
        assertEquals(ToolErrorCode.PARAM_OUT_OF_RANGE, invalid.code)
        assertTrue(invalid.detail.contains("3.0"))

        val nan = registry.validate(ToolCall(ActionToolRegistry.MOVE, mapOf("distance_m" to Double.NaN)))
        assertEquals(ToolErrorCode.PARAM_OUT_OF_RANGE, (nan as ToolValidation.Invalid).code)
        val inf = registry.validate(ToolCall(ActionToolRegistry.MOVE, mapOf("distance_m" to Double.POSITIVE_INFINITY)))
        assertEquals(ToolErrorCode.PARAM_OUT_OF_RANGE, (inf as ToolValidation.Invalid).code)
    }

    @Test
    fun `字符串超长与非法枚举被拒绝`() {
        // speak 上界与 CanonicalDecision / RobotActionJson / Skills.kt 统一为 500。
        val at500 = registry.validate(
            ToolCall(ActionToolRegistry.SPEAK, mapOf("text" to "字".repeat(500))),
        )
        assertTrue(at500 is ToolValidation.Ok, "500 字必须被接受")
        val long = registry.validate(ToolCall(ActionToolRegistry.SPEAK, mapOf("text" to "字".repeat(501))))
        assertEquals(ToolErrorCode.PARAM_STRING_TOO_LONG, (long as ToolValidation.Invalid).code)

        val badEnum = registry.validate(
            ToolCall(ActionToolRegistry.EXPRESSION, mapOf("expression" to "DANCING")),
        )
        assertEquals(ToolErrorCode.PARAM_VALUE_NOT_ALLOWED, (badEnum as ToolValidation.Invalid).code)

        val blank = registry.validate(ToolCall(ActionToolRegistry.SPEAK, mapOf("text" to "   ")))
        assertEquals(ToolErrorCode.PARAM_OUT_OF_RANGE, (blank as ToolValidation.Invalid).code)
    }

    @Test
    fun `未注册工具返回 UNKNOWN_TOOL`() {
        val result = registry.validate(ToolCall("dance", emptyMap()))
        assertEquals(ToolErrorCode.UNKNOWN_TOOL, (result as ToolValidation.Invalid).code)
        assertNull(registry.tool("dance"))
    }

    @Test
    fun `危险工具即使 schema 合法也通过校验 但权限分级拦在执行前`() {
        val result = registry.validate(
            ToolCall("set_safety_limits", mapOf("max_speed_mps" to 0.5, "max_distance_m" to 3.0)),
        )
        val ok = assertNotNull(result as? ToolValidation.Ok)
        assertEquals(ToolPermission.FORBIDDEN_AUTONOMOUS, ok.tool.permission)
    }

    @Test
    fun `云台参数只有 yaw 且范围是正负 180`() {
        val yawOk = registry.validate(ToolCall(ActionToolRegistry.GIMBAL_LOOK, mapOf("yaw_deg" to 180.0)))
        assertTrue(yawOk is ToolValidation.Ok)
        val yawMin = registry.validate(ToolCall(ActionToolRegistry.GIMBAL_LOOK, mapOf("yaw_deg" to -180.0)))
        assertTrue(yawMin is ToolValidation.Ok)
        val yawBad = registry.validate(ToolCall(ActionToolRegistry.GIMBAL_LOOK, mapOf("yaw_deg" to 181.0)))
        assertEquals(ToolErrorCode.PARAM_OUT_OF_RANGE, (yawBad as ToolValidation.Invalid).code)
    }

    @Test
    fun `参数 schema 定义本身拒绝非法组合`() {
        assertFailsWith<IllegalArgumentException> {
            ToolParamSpec("x", ToolParamKind.BOOLEAN, min = 0.0, max = 1.0)
        }
        assertFailsWith<IllegalArgumentException> {
            ToolParamSpec("x", ToolParamKind.STRING, maxLength = 0)
        }
        assertFailsWith<IllegalArgumentException> {
            ToolParamSpec("x", ToolParamKind.NUMBER, min = 1.0, max = 0.0)
        }
        assertFailsWith<IllegalArgumentException> {
            ActionTool("dup", "d", ToolPermission.READ_ONLY, 10L, true, "n",
                params = listOf(ToolParamSpec("a", ToolParamKind.NUMBER), ToolParamSpec("a", ToolParamKind.NUMBER)))
        }
    }

    @Test
    fun `重复工具名的注册表拒绝构造`() {
        val tool = ActionTool("only", "d", ToolPermission.READ_ONLY, 10L, true, "n")
        assertFailsWith<IllegalArgumentException> { ActionToolRegistry(listOf(tool, tool)) }
    }

    @Test
    fun `可裁剪子集注册表不影响默认定义`() {
        val subset = ActionToolRegistry(
            ActionToolRegistry.defaultTools().filter { it.permission == ToolPermission.READ_ONLY },
        )
        assertTrue(subset.tool(ActionToolRegistry.MOVE) == null)
        assertNotNull(subset.tool(ActionToolRegistry.SPEAK))
        assertNotNull(ActionToolRegistry.default.tool(ActionToolRegistry.MOVE))
    }
}
