package dev.mibot.core.autonomy

import dev.mibot.core.brain.CanonicalDecisionJson
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * G-Brain 跨层一致性守卫（ActionToolRegistry ↔ CanonicalDecision）。
 *
 * 三条防线：
 *  A 契约账本：注册表里的每个工具必须且只能落入 [SUPPORTED_CANONICAL] /
 *    [EXPLICITLY_DEFERRED]（附单号）/ FORBIDDEN_AUTONOMOUS 之一。新增、改名工具而不同步账本会直接失败。
 *  B Schema 镜像：同一能力在注册表与 CanonicalDecision 两层对同一 payload 的结论必须一致
 *    （边界 / 超长 / 缺参 / 未知参 / 错类型）。canonical v1.3（G-Brain Step 2）落地后，
 *    [SUPPORTED_CANONICAL] 的六个工具**全部**已是真镜像：`speak` 走 v1.2 的冻结参数表，云台四件与
 *    `observe_scene` 走 v1.3（[CANONICAL_MIRRORS] → V13 解码 + 注册表同一份 schema）。
 *    完整矩阵（20 技能词表 ↔ GBNF ↔ 解码器闭环）在 `CanonicalV13ContractTest`。
 *  C 无俯仰不变式：云台只有偏航。静态扫描注册表源码（去掉注释后不得出现 pitch），
 *    动态注入 `pitch_deg=0/15` 必须被注册表与闸门拒绝。
 *
 * 纯 JVM；不接设备、不读模型资产、不跑 Gradle 以外的任何东西。
 */
class CrossLayerContractGuardTest {

    private val registry = ActionToolRegistry.default

    private data class Deferral(val ticket: String, val reason: String)

    private data class MirrorCase(
        val label: String,
        val registryArgs: Map<String, Any?>,
        val canonicalArgs: String,
        val accepted: Boolean,
    )

    private companion object {
        /** G-Brain 收尾方案里负责 v1.3 契约收口的那一单（本 WorkTree 无 GitHub issue 号，先用计划单号）。 */
        const val BRAIN_CONTRACT_TICKET = "GBRAIN-S2"

        /** 本次 Step 1 明确覆盖、且 schema 已按当前裁定对齐的工具：云台四件 + observe_scene + speak。 */
        val SUPPORTED_CANONICAL: Set<String> = setOf(
            ActionToolRegistry.GIMBAL_LOOK,
            ActionToolRegistry.GIMBAL_SCAN,
            ActionToolRegistry.GIMBAL_TRACK_TARGET,
            ActionToolRegistry.GIMBAL_RECENTER,
            "observe_scene",
            ActionToolRegistry.SPEAK,
        )

        /** 本次不展开实现的非禁用工具；只登记归属与理由，不做实现。 */
        val EXPLICITLY_DEFERRED: Map<String, Deferral> = mapOf(
            "get_status" to Deferral(BRAIN_CONTRACT_TICKET, "只读状态查询；canonical 词表没有对应技能"),
            "set_expression" to Deferral(BRAIN_CONTRACT_TICKET, "屏幕表情动作；未进入 canonical 词表"),
            "set_mood_and_goal" to Deferral(BRAIN_CONTRACT_TICKET, "心情/角标文案；未进入 canonical 词表"),
            "move_relative" to Deferral(BRAIN_CONTRACT_TICKET, "canonical 用 move_forward/move_backward 表达，名称映射未收口"),
            "turn_in_place" to Deferral(BRAIN_CONTRACT_TICKET, "canonical 用 rotate 表达，名称映射未收口"),
            "stop_motion" to Deferral(BRAIN_CONTRACT_TICKET, "canonical 用 stop 表达，名称映射未收口"),
            "start_mapping" to Deferral(BRAIN_CONTRACT_TICKET, "建图开关；canonical 没有建图技能"),
            "stop_mapping" to Deferral(BRAIN_CONTRACT_TICKET, "建图开关；canonical 没有建图技能"),
            "start_exploration" to Deferral(BRAIN_CONTRACT_TICKET, "canonical 只有 explore，开关语义未收口"),
            "stop_exploration" to Deferral(BRAIN_CONTRACT_TICKET, "canonical 没有停止探索技能"),
            "return_home" to Deferral(BRAIN_CONTRACT_TICKET, "canonical 没有回程技能"),
            "navigate_to_point" to Deferral(BRAIN_CONTRACT_TICKET, "canonical 只有 go_to（命名地点），坐标导航未收口"),
            "navigate_to_landmark" to Deferral(BRAIN_CONTRACT_TICKET, "canonical 只有 go_to（命名地点），地标导航未收口"),
            "track_person" to Deferral(BRAIN_CONTRACT_TICKET, "canonical 只有 follow，开关语义未收口"),
        )

        /** 两层同名同参、可做 schema 镜像的能力：注册表工具名 → canonical skill 名。 */
        val CANONICAL_MIRRORS: Map<String, String> = mapOf(
            ActionToolRegistry.SPEAK to "speak",
            ActionToolRegistry.GIMBAL_LOOK to ActionToolRegistry.GIMBAL_LOOK,
            ActionToolRegistry.GIMBAL_SCAN to ActionToolRegistry.GIMBAL_SCAN,
            ActionToolRegistry.GIMBAL_TRACK_TARGET to ActionToolRegistry.GIMBAL_TRACK_TARGET,
            ActionToolRegistry.GIMBAL_RECENTER to ActionToolRegistry.GIMBAL_RECENTER,
            "observe_scene" to "observe_scene",
        )

        /** 已声明支持、但 canonical 侧投影还没落地的工具。v1.3 落地后为空，保留结构以便下一次新增时登记。 */
        val CANONICAL_MIRROR_PENDING: Map<String, String> = emptyMap()

        /** v1.3 词表里的五个新技能（解码需要 V13；v1.2 的冻结词表不含它们）。 */
        val V13_SKILLS: Set<String> = setOf(
            ActionToolRegistry.GIMBAL_LOOK, ActionToolRegistry.GIMBAL_SCAN,
            ActionToolRegistry.GIMBAL_TRACK_TARGET, ActionToolRegistry.GIMBAL_RECENTER, "observe_scene",
        )
    }

    // ------------------------------------------------------------------ A 契约账本

    @Test
    fun `A 注册表工具必须且只能落入三类账本之一`() {
        val names = registry.names().toSet()
        val forbidden = registry.forPermission(ToolPermission.FORBIDDEN_AUTONOMOUS).map { it.name }.toSet()

        assertEquals(
            names,
            SUPPORTED_CANONICAL + EXPLICITLY_DEFERRED.keys + forbidden,
            "注册表工具集与跨层账本不一致：新增/改名工具必须在本单测登记 SUPPORTED_CANONICAL、" +
                "EXPLICITLY_DEFERRED（附单号）或 FORBIDDEN_AUTONOMOUS，不允许未分类",
        )
        assertTrue(SUPPORTED_CANONICAL.intersect(EXPLICITLY_DEFERRED.keys).isEmpty(), "同一工具不能既支持又延后")
        assertTrue(SUPPORTED_CANONICAL.intersect(forbidden).isEmpty(), "支持的工具不能是禁止自主调用的")
        assertTrue(EXPLICITLY_DEFERRED.keys.intersect(forbidden).isEmpty(), "延后的工具不能是禁止自主调用的")

        SUPPORTED_CANONICAL.forEach { name ->
            val tool = assertNotNull(registry.tool(name), "$name 声明为支持，但注册表里没有")
            assertFalse(tool.permission == ToolPermission.FORBIDDEN_AUTONOMOUS, "$name 不能是禁止自主调用的")
        }
        EXPLICITLY_DEFERRED.forEach { (name, deferral) ->
            assertNotNull(registry.tool(name), "$name 登记为延后，但注册表里没有")
            assertTrue(
                Regex("GBRAIN-S\\d+").matches(deferral.ticket),
                "$name 的延后必须有单号（当前为 ${deferral.ticket}）",
            )
            assertTrue(deferral.reason.isNotBlank(), "$name 的延后必须写理由")
        }
        // 别名不是可调用工具，不占账本名额（见 DEFAULT_ALIASES 与 GimbalToolGateTest 的别名用例）。
        assertTrue("gimbal_scan" !in names, "别名 gimbal_scan 不应出现在工具名清单里")
    }

    @Test
    fun `A 已声明支持的工具都明确登记了 canonical 镜像状态`() {
        assertEquals(
            SUPPORTED_CANONICAL,
            CANONICAL_MIRRORS.keys + CANONICAL_MIRROR_PENDING.keys,
            "每个 SUPPORTED_CANONICAL 工具必须显式标注：已镜像（CANONICAL_MIRRORS）或待 Step 2 投影" +
                "（CANONICAL_MIRROR_PENDING）；补了投影就要同时在 B 里加镜像用例",
        )
        assertTrue(
            CANONICAL_MIRRORS.keys.intersect(CANONICAL_MIRROR_PENDING.keys).isEmpty(),
            "同一工具不能同时标为已镜像和待投影",
        )
    }

    // ------------------------------------------------------------------ B Schema 镜像

    @Test
    fun `B speak 的 schema 在注册表与 CanonicalDecision 两层判定一致`() {
        val text200 = "x".repeat(200)
        val text201 = "x".repeat(201)
        val text500 = "x".repeat(500)
        val text501 = "x".repeat(501)
        val cases = listOf(
            MirrorCase("1 字下界", mapOf("text" to "a"), """{"text":"a"}""", accepted = true),
            MirrorCase("200 字（旧注册表上限）", mapOf("text" to text200), """{"text":"$text200"}""", accepted = true),
            MirrorCase("201 字（旧上限 +1，现应两层都接受）", mapOf("text" to text201), """{"text":"$text201"}""", accepted = true),
            MirrorCase("500 字上界", mapOf("text" to text500), """{"text":"$text500"}""", accepted = true),
            MirrorCase("501 字超长", mapOf("text" to text501), """{"text":"$text501"}""", accepted = false),
            MirrorCase("空串", mapOf("text" to ""), """{"text":""}""", accepted = false),
            MirrorCase("全空白", mapOf("text" to "   "), """{"text":"   "}""", accepted = false),
            MirrorCase("缺参", emptyMap<String, Any?>(), "{}", accepted = false),
            MirrorCase(
                "未知参", mapOf("text" to "hi", "speed_mps" to 1.0),
                """{"text":"hi","speed_mps":1}""", accepted = false,
            ),
            MirrorCase("错类型 数字", mapOf("text" to 1), """{"text":1}""", accepted = false),
            MirrorCase("显式 null", mapOf("text" to null), """{"text":null}""", accepted = false),
        )

        for (case in cases) {
            val registryVerdict = registryAccepts(ActionToolRegistry.SPEAK, case.registryArgs)
            val canonicalVerdict = canonicalAccepts(CANONICAL_MIRRORS.getValue(ActionToolRegistry.SPEAK), case.canonicalArgs)
            assertEquals(case.accepted, registryVerdict, "注册表判定与契约不一致：${case.label}")
            assertEquals(
                registryVerdict,
                canonicalVerdict,
                "两层判定不一致（注册表=$registryVerdict，CanonicalDecision=$canonicalVerdict）：${case.label}",
            )
        }
    }

    @Test
    fun `B 支持工具的注册表层边界仍然严格`() {
        listOf(-180.0, 180.0).forEach { yaw ->
            assertTrue(
                registryAccepts(ActionToolRegistry.GIMBAL_LOOK, mapOf("yaw_deg" to yaw)),
                "yaw=$yaw 在 [-180,180] 内应通过",
            )
        }
        listOf(-181.0, 181.0).forEach { yaw ->
            assertFalse(
                registryAccepts(ActionToolRegistry.GIMBAL_LOOK, mapOf("yaw_deg" to yaw)),
                "yaw=$yaw 越界必须拒绝，不静默钳位",
            )
        }
        assertTrue(
            registryAccepts(ActionToolRegistry.GIMBAL_TRACK_TARGET, mapOf("label" to "人".repeat(64))),
            "label 64 字应通过",
        )
        assertFalse(
            registryAccepts(ActionToolRegistry.GIMBAL_TRACK_TARGET, mapOf("label" to "人".repeat(65))),
            "label 65 字必须拒绝",
        )
    }

    @Test
    fun `B 云台四件与 observe_scene 的 schema 在两层判定一致`() {
        // 与 CanonicalV13ContractTest 的完整矩阵互补：这里只钉住"注册表 ↔ 解码器"的边界口径。
        val cases = listOf(
            MirrorCase("yaw -180 下界", mapOf("yaw_deg" to -180.0), """{"yaw_deg":-180}""", accepted = true),
            MirrorCase("yaw 180 上界", mapOf("yaw_deg" to 180.0), """{"yaw_deg":180}""", accepted = true),
            MirrorCase("yaw 181 越界", mapOf("yaw_deg" to 181.0), """{"yaw_deg":181}""", accepted = false),
            MirrorCase("缺参", emptyMap<String, Any?>(), "{}", accepted = false),
            MirrorCase("未知参", mapOf("yaw_deg" to 0.0, "speed" to 1.0), """{"yaw_deg":0,"speed":1}""", accepted = false),
            MirrorCase("错类型", mapOf("yaw_deg" to "0"), """{"yaw_deg":"0"}""", accepted = false),
            MirrorCase("显式 null", mapOf("yaw_deg" to null), """{"yaw_deg":null}""", accepted = false),
        )
        for (case in cases) {
            val registryVerdict = registryAccepts(ActionToolRegistry.GIMBAL_LOOK, case.registryArgs)
            val canonicalVerdict = v13Accepts(ActionToolRegistry.GIMBAL_LOOK, case.canonicalArgs)
            assertEquals(case.accepted, registryVerdict, "注册表判定与契约不一致：${case.label}")
            assertEquals(registryVerdict, canonicalVerdict, "两层判定不一致（${case.label}）")
        }
        // observe_scene 的 prompt 可选；track 的 label 1..64（65 必须拒绝）。
        assertTrue(registryAccepts("observe_scene", emptyMap<String, Any?>()))
        assertTrue(v13Accepts("observe_scene", "{}"))
        assertFalse(v13Accepts("observe_scene", """{"prompt":"${"x".repeat(201)}"}"""))
        assertFalse(registryAccepts(ActionToolRegistry.GIMBAL_TRACK_TARGET, mapOf("label" to "人".repeat(65))))
        assertFalse(v13Accepts(ActionToolRegistry.GIMBAL_TRACK_TARGET, """{"label":"${"人".repeat(65)}"}"""))
    }

    // ------------------------------------------------------------------ C 无俯仰不变式

    @Test
    fun `C 注册表源码（注释外）不再出现任何 pitch`() {
        val source = registrySourceFile().readText()
        assertTrue(source.isNotBlank(), "读到空的 ActionToolRegistry.kt")
        val code = sourceWithoutComments(source)
        assertFalse(
            code.contains("pitch", ignoreCase = true),
            "ActionToolRegistry.kt 的代码（注释外）不得再出现 pitch：云台只有 yaw_deg，" +
                "带俯仰参数的调用必须走 UNKNOWN_PARAM",
        )
    }

    @Test
    fun `C 所有注册工具的参数面都不含俯仰轴`() {
        registry.tools.forEach { tool ->
            tool.params.forEach { param ->
                assertFalse(
                    param.name.contains("pitch", ignoreCase = true),
                    "${tool.name} 声明了俯仰参数 ${param.name}：本机云台只有偏航",
                )
            }
        }
        assertEquals(
            listOf("yaw_deg"),
            assertNotNull(registry.tool(ActionToolRegistry.GIMBAL_LOOK)).paramNames,
            "gimbal_look_at 的参数面只剩 yaw_deg",
        )
    }

    @Test
    fun `C 动态注入 pitch_deg 0 和 15 必被注册表拒绝`() {
        listOf(0.0, 15.0).forEach { pitch ->
            val invalid = assertNotNull(
                registry.validate(
                    ToolCall(ActionToolRegistry.GIMBAL_LOOK, mapOf("yaw_deg" to 10.0, "pitch_deg" to pitch)),
                ) as? ToolValidation.Invalid,
                "pitch=$pitch 必须被注册表拒绝",
            )
            assertEquals(ToolErrorCode.UNKNOWN_PARAM, invalid.code, "pitch=$pitch 必须按未知参数拒绝，不自造错误码")
            assertEquals("pitch_deg", invalid.field, "pitch=$pitch 的错误必须指向 pitch_deg")
        }
    }

    @Test
    fun `C 带 pitch_deg 的云台调用在闸门处同样被拒绝`() {
        val gate = SafetyGate()
        val snapshot = VehicleEnvironmentSnapshot(
            capturedAtMs = 1_000L,
            chassis = ChassisSnapshot(connected = true, armed = true, stopLatched = false),
        )
        val context = GateContext(nowMs = 1_100L, armed = true, snapshot = snapshot)
        listOf(0.0, 15.0).forEach { pitch ->
            val rejection = assertNotNull(
                gate.evaluate(
                    ToolCall(ActionToolRegistry.GIMBAL_LOOK, mapOf("yaw_deg" to 0.0, "pitch_deg" to pitch)),
                    context,
                ) as? GateDecision.Reject,
                "pitch=$pitch 必须被闸门拒绝",
            )
            assertEquals(GateErrorCode.PARAM_UNKNOWN, rejection.code, "pitch=$pitch")
            assertEquals("pitch_deg", rejection.field)
        }
    }

    // ------------------------------------------------------------------ 工具

    private fun registryAccepts(tool: String, args: Map<String, Any?>): Boolean =
        registry.validate(ToolCall(tool, args)) is ToolValidation.Ok

    private fun canonicalAccepts(skill: String, argsJson: String): Boolean = runCatching {
        CanonicalDecisionJson.decode("""{"mode":"act","action":{"skill":"$skill","args":$argsJson}}""")
    }.isSuccess

    /** v1.3 词表下的同一判定（云台四件与 observe_scene 只在 v1.3 里存在）。 */
    private fun v13Accepts(skill: String, argsJson: String): Boolean = runCatching {
        CanonicalDecisionJson.decode("""{"mode":"act","action":{"skill":"$skill","args":$argsJson}}""",
            dev.mibot.core.brain.CanonicalVocabulary.V13)
    }.isSuccess

    private fun registrySourceFile(): File {
        // Gradle 单元测试的工作目录是模块目录（:core → core/）；也兼容从仓库根目录运行。
        val candidates = listOf(
            File("src/main/kotlin/dev/mibot/core/autonomy/ActionToolRegistry.kt"),
            File("core/src/main/kotlin/dev/mibot/core/autonomy/ActionToolRegistry.kt"),
        )
        return candidates.firstOrNull { it.isFile }
            ?: throw AssertionError("找不到 ActionToolRegistry.kt，已尝试：${candidates.map { it.absolutePath }}")
    }

    private fun sourceWithoutComments(source: String): String =
        source.replace(Regex("/\\*[\\s\\S]*?\\*/"), "")
            .lineSequence()
            .joinToString("\n") { it.substringBefore("//") }
}
