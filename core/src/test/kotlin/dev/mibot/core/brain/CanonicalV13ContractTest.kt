package dev.mibot.core.brain

import com.google.gson.JsonParser
import dev.mibot.core.autonomy.ActionToolRegistry
import dev.mibot.core.autonomy.ToolCall
import dev.mibot.core.autonomy.ToolValidation
import dev.mibot.core.skills.Skill
import dev.mibot.core.state.GimbalInfo
import dev.mibot.core.state.WorldState
import java.io.File
import kotlin.math.PI
import kotlin.test.*

/**
 * canonical **v1.3** 契约：云台四件 + observe_scene，旧四个观测名退役。
 *
 * 这是 G-Brain Step 2 的验收面（防假绿 B/D 的 v1.3 部分）：
 *  - 新契约三元组必须被 `ProductBrainContract` 认证，混搭三元组必须拒绝；
 *  - 注册表（唯一 schema 源）与解码器对同一个 payload 的结论必须一致（边界/越界/缺参/未知参/错类型/显式 null）；
 *  - 词表 JSON ↔ GBNF ↔ 解码器三者闭环（每个词表技能都能被语法写出、被解码器接受）；
 *  - 云台**没有俯仰**：资产里不出现 pitch 字段，动态注入 `pitch_deg` 两层都拒绝；
 *  - v1.1/v1.2 的冻结结论不变（默认词表仍是 V12，退役名在 V12 里保持原语义）。
 */
class CanonicalV13ContractTest {
    private val mock = WorldState()

    private fun asset(name: String): String {
        val candidates = listOf(File("../app/src/main/assets/brain/$name"), File("app/src/main/assets/brain/$name"))
        return candidates.first { it.isFile }.readText(Charsets.UTF_8)
    }

    private fun contract() = ProductBrainContract(
        asset("MIBOT_PRODUCT_SYSTEM_PROMPT_V13.md"),
        asset("SKILL_SET_FROZEN_V13.json"),
        asset("mibot_canonical_v13.gbnf"),
    )

    private fun act(skill: String, args: String = "{}") = """{"mode":"act","action":{"skill":"$skill","args":$args}}"""
    private fun step(skill: String, args: String = "{}") = """{"skill":"$skill","args":$args}"""

    private fun v13(skill: String, args: String = "{}") =
        CanonicalDecisionJson.decode(act(skill, args), CanonicalVocabulary.V13)

    private fun registryAccepts(tool: String, args: Map<String, Any?>) =
        ActionToolRegistry.default.validate(ToolCall(tool, args)) is ToolValidation.Ok

    private fun decoderAccepts(skill: String, args: String) =
        runCatching { v13(skill, args) }.isSuccess

    // ------------------------------------------------------------------ 契约三元组

    @Test fun theV13TripleIsCertifiedAndMixedTriplesAreRefused() {
        val c = contract()
        assertEquals(CanonicalVocabulary.V13, c.canonicalVocabulary, "the v1.3 vocabulary asset selects v1.3")
        assertTrue(c.promptBody.startsWith("你是MiBot"), "the metadata header must not reach the model")
        assertEquals("mibot_skill_set_v13", JsonParser.parseString(c.vocabulary).asJsonObject.get("set").asString)
        // 混搭：v1.3 的 prompt + v1.2 的词表 —— 拒绝。
        assertFails {
            ProductBrainContract(asset("MIBOT_PRODUCT_SYSTEM_PROMPT_V13.md"), asset("SKILL_SET_FROZEN_V12.json"),
                asset("mibot_canonical_v13.gbnf"))
        }
        assertFails {
            ProductBrainContract(asset("MIBOT_PRODUCT_SYSTEM_PROMPT_V12.md"), asset("SKILL_SET_FROZEN_V13.json"),
                asset("mibot_canonical_v13.gbnf"))
        }
        // v1.2 remains the default vocabulary for the certified v1.2 triple.
        val v12 = ProductBrainContract(asset("MIBOT_PRODUCT_SYSTEM_PROMPT_V12.md"), asset("SKILL_SET_FROZEN_V12.json"),
            asset("mibot_canonical_v12.gbnf"))
        assertEquals(CanonicalVocabulary.V12, v12.canonicalVocabulary)
    }

    // ------------------------------------------------------------------ 新技能 → Skill 投影

    @Test fun theFiveNewSkillsProjectOntoGimbalAndObservationSkills() {
        assertEquals(Skill.GimbalLook(30.0 * PI / 180), v13("gimbal_look_at", """{"yaw_deg":30}""").action(mock))
        // 左正：负角就是向右。
        assertEquals(Skill.GimbalLook(-90.0 * PI / 180), v13("gimbal_look_at", """{"yaw_deg":-90}""").action(mock))
        assertEquals(Skill.GimbalScan, v13("gimbal_scan_surroundings").action(mock))
        assertEquals(Skill.GimbalTrack("cat"), v13("gimbal_track_target", """{"label":"cat"}""").action(mock))
        assertEquals(Skill.GimbalRecenter, v13("gimbal_recenter").action(mock))
        assertEquals(Skill.ObserveScene(null), v13("observe_scene").action(mock))
        assertEquals(Skill.ObserveScene("看看桌上"), v13("observe_scene", """{"prompt":"看看桌上"}""").action(mock))
        // 云台/观测不是底盘运动：不需要 MockBody 的位姿声明也能投影（授权在 Runtime 闸门里判）。
        val physical = WorldState()
        assertEquals(Skill.GimbalRecenter, v13("gimbal_recenter").action(physical))
    }

    @Test fun theRetiredObservationNamesAreUnknownUnderV13AndKeepTheirV12Meaning() {
        for (retired in CanonicalV13.RETIRED_OBSERVATION_SKILLS) {
            val args = when (retired) {
                "look_direction" -> """{"direction":"left"}"""
                "detect_object" -> """{"object_name":"cup"}"""
                else -> "{}"
            }
            // v1.3：未知技能（连参数都不再解析）。
            assertFailsWith<IllegalArgumentException>("$retired must be unknown under v1.3") { v13(retired, args) }
            // v1.2 冻结语义不变：解码放行、能力检查说 UNSUPPORTED（原样保留）。
            assertEquals("UNSUPPORTED canonical capability: $retired",
                runCatching { CanonicalDecisionJson.decode(act(retired, args)).action(mock) }.exceptionOrNull()?.message)
        }
    }

    // ------------------------------------------------------------------ B: schema 镜像（注册表 = 唯一来源）

    private class SchemaCase(
        val tool: String,
        val registryArgs: Map<String, Any?>,
        val canonicalArgs: String,
        val accepted: Boolean,
    )

    @Test fun theRegistryAndTheDecoderAgreeOnEveryNewSkillSchema() {
        val cases = listOf(
            // gimbal_look_at: yaw_deg 必填、[-180,180]、数字
            SchemaCase(ActionToolRegistry.GIMBAL_LOOK, mapOf("yaw_deg" to -180.0), """{"yaw_deg":-180}""", true),
            SchemaCase(ActionToolRegistry.GIMBAL_LOOK, mapOf("yaw_deg" to 180.0), """{"yaw_deg":180}""", true),
            SchemaCase(ActionToolRegistry.GIMBAL_LOOK, mapOf("yaw_deg" to 180.5), """{"yaw_deg":180.5}""", false),
            SchemaCase(ActionToolRegistry.GIMBAL_LOOK, mapOf("yaw_deg" to -180.5), """{"yaw_deg":-180.5}""", false),
            SchemaCase(ActionToolRegistry.GIMBAL_LOOK, emptyMap(), "{}", false),
            SchemaCase(ActionToolRegistry.GIMBAL_LOOK, mapOf("yaw_deg" to 10.0, "pitch_deg" to 0.0),
                """{"yaw_deg":10,"pitch_deg":0}""", false),
            SchemaCase(ActionToolRegistry.GIMBAL_LOOK, mapOf("yaw_deg" to "10"), """{"yaw_deg":"10"}""", false),
            // gimbal_scan_surroundings / gimbal_recenter: 无参
            SchemaCase(ActionToolRegistry.GIMBAL_SCAN, emptyMap(), "{}", true),
            SchemaCase(ActionToolRegistry.GIMBAL_SCAN, mapOf("deg" to 90.0), """{"deg":90}""", false),
            SchemaCase(ActionToolRegistry.GIMBAL_RECENTER, emptyMap(), "{}", true),
            SchemaCase(ActionToolRegistry.GIMBAL_RECENTER, mapOf("speed" to 1.0), """{"speed":1}""", false),
            // gimbal_track_target: label 1..64
            SchemaCase(ActionToolRegistry.GIMBAL_TRACK_TARGET, mapOf("label" to "a"), """{"label":"a"}""", true),
            SchemaCase(ActionToolRegistry.GIMBAL_TRACK_TARGET, mapOf("label" to "a".repeat(64)),
                """{"label":"${"a".repeat(64)}"}""", true),
            SchemaCase(ActionToolRegistry.GIMBAL_TRACK_TARGET, mapOf("label" to "a".repeat(65)),
                """{"label":"${"a".repeat(65)}"}""", false),
            SchemaCase(ActionToolRegistry.GIMBAL_TRACK_TARGET, mapOf("label" to ""), """{"label":""}""", false),
            // observe_scene: prompt 可选、1..200
            SchemaCase("observe_scene", emptyMap(), "{}", true),
            SchemaCase("observe_scene", mapOf("prompt" to "看看"), """{"prompt":"看看"}""", true),
            SchemaCase("observe_scene", mapOf("prompt" to "x".repeat(200)), """{"prompt":"${"x".repeat(200)}"}""", true),
            SchemaCase("observe_scene", mapOf("prompt" to "x".repeat(201)), """{"prompt":"${"x".repeat(201)}"}""", false),
            SchemaCase("observe_scene", mapOf("prompt" to "  "), """{"prompt":"  "}""", false),
        )
        for (case in cases) {
            assertEquals(case.accepted, registryAccepts(case.tool, case.registryArgs),
                "registry verdict: ${case.tool} ${case.registryArgs}")
            assertEquals(case.accepted, decoderAccepts(case.tool, case.canonicalArgs),
                "decoder verdict: ${case.tool} ${case.canonicalArgs}")
        }
    }

    @Test fun explicitJsonNullIsRefusedByTheDecoderNotSilentlyCoerced() {
        // readObject 不接受 JSON null：显式 null 是解析错误，而不是"当作缺参"。
        assertFails { v13("gimbal_look_at", """{"yaw_deg":null}""") }
        assertFails { v13("observe_scene", """{"prompt":null}""") }
    }

    // ------------------------------------------------------------------ C: 云台无俯仰

    @Test fun theV13AssetsMentionNoPitchFieldAtAll() {
        // 词表 JSON 没有注释，整份文件都不该出现 pitch；GBNF 的注释里可以解释"没有俯仰轴"，
        // 但**规则**里不许出现 pitch（注释行以 # 开头，先剥掉再查）。
        assertFalse(asset("SKILL_SET_FROZEN_V13.json").contains("pitch", ignoreCase = true),
            "SKILL_SET_FROZEN_V13.json must not declare a pitch field")
        val grammarRules = asset("mibot_canonical_v13.gbnf").lines().filterNot { it.trimStart().startsWith("#") }
            .joinToString("\n")
        assertFalse(grammarRules.contains("pitch", ignoreCase = true), "the v1.3 grammar must not admit a pitch field")
        assertFalse(decoderAccepts("gimbal_look_at", """{"yaw_deg":0,"pitch_deg":15}"""))
        assertFalse(registryAccepts(ActionToolRegistry.GIMBAL_LOOK, mapOf("yaw_deg" to 0.0, "pitch_deg" to 15.0)))
    }

    // ------------------------------------------------------------------ D: 词表 ↔ 语法 ↔ 解码器闭环

    @Test fun everyVocabularySkillIsWritableByTheGrammarAndDecodable() {
        val vocabulary = JsonParser.parseString(asset("SKILL_SET_FROZEN_V13.json")).asJsonObject
            .getAsJsonObject("skills")
        val names = vocabulary.keySet()
        assertEquals(20, names.size, "15 kept + 4 gimbal + observe_scene")
        val grammar = asset("mibot_canonical_v13.gbnf")
        for (name in names) {
            val spec = vocabulary.getAsJsonObject(name)
            val args = buildArgs(spec)
            assertTrue(grammar.contains("\\\"$name\\\""), "grammar cannot express $name")
            // 语法写得出的，解码器就必须接受（否则模型合法输出会被当成畸形载荷）。
            CanonicalDecisionJson.decode(act(name, args), CanonicalVocabulary.V13)
            // 单步序列形式同样要能解码。
            CanonicalSequenceJson.decode("""{"mode":"act","steps":[${step(name, args)}]}""", CanonicalVocabulary.V13)
        }
        for (retired in CanonicalV13.RETIRED_OBSERVATION_SKILLS) {
            assertFalse(grammar.contains("\\\"$retired\\\""), "the retired skill $retired must not be expressible")
        }
    }

    /** Minimal legal arguments for one vocabulary entry, taken from the frozen JSON (never a second range table). */
    private fun buildArgs(spec: com.google.gson.JsonObject): String {
        val args = spec.getAsJsonObject("args") ?: return "{}"
        val ranges = spec.getAsJsonObject("allowed_ranges")
        val parts = args.entrySet().map { (key, type) ->
            val value = when (type.asString) {
                "int" -> ranges?.getAsJsonArray(key)?.get(0)?.asInt?.toString() ?: "1"
                else -> when (key) {
                    "location" -> "\"客厅\""
                    "direction" -> "\"left\""
                    "object_name" -> "\"cup\""
                    "target_id" -> "\"t1\""
                    "label" -> "\"cat\""
                    "prompt" -> "\"看看\""
                    "text" -> "\"hi\""
                    else -> "\"x\""
                }
            }
            "\"$key\":$value"
        }
        return parts.joinToString(",", "{", "}")
    }

    // ------------------------------------------------------------------ 序列 / STOP / provider 接线

    @Test fun gimbalAndObservationSkillsAreLegalInsideOrderedStepsAndStopStillDominates() {
        val plan = CanonicalSequenceJson.decode(
            """{"mode":"act","steps":[${step("gimbal_look_at", """{"yaw_deg":45}""")},${step("observe_scene")},${step("gimbal_recenter")}]}""",
            CanonicalVocabulary.V13,
        ).plan(mock)
        assertEquals(listOf<Skill>(Skill.GimbalLook(45.0 * PI / 180), Skill.ObserveScene(null), Skill.GimbalRecenter), plan)

        val stopped = CanonicalSequenceJson.decode(
            """{"mode":"act","steps":[${step("gimbal_scan_surroundings")},${step("stop")},${step("gimbal_recenter")}]}""",
            CanonicalVocabulary.V13,
        ).plan(mock)
        assertEquals(listOf<Skill>(Skill.Stop), stopped, "an emergency stop is never queued behind another step")
    }

    @Test fun aV13ProviderDecodesAGimbalAnswerAndPutsGimbalFactsInThePayload() = kotlinx.coroutines.runBlocking {
        val provider = ProductBrainProvider(contract(), { act("gimbal_look_at", """{"yaw_deg":-30}""") })
        val world = WorldState(gimbal = GimbalInfo(connected = true, state = "DONE", healthy = true, yawDeg = 12.5))
        val decision = provider.nextDecision(BrainRequest(userInput = "看看右边", world = world, recentMemory = emptyList()))
        assertEquals(Skill.GimbalLook(-30.0 * PI / 180), decision.nextAction)

        val payload = JsonParser.parseString(provider.requestPayload(
            BrainRequest(userInput = "看看右边", world = world, recentMemory = emptyList())))
            .asJsonObject.getAsJsonArray("messages")[1].asJsonObject.get("content").asString
        val observed = JsonParser.parseString(payload).asJsonObject.getAsJsonObject("observedState").getAsJsonObject("gimbal")
        assertEquals(true, observed.get("connected").asBoolean)
        assertEquals("DONE", observed.get("state").asString)
        assertEquals(true, observed.get("healthy").asBoolean)
        assertEquals(12.5, observed.get("yawDeg").asDouble, 1e-9)
    }

    @Test fun anUnknownGimbalYawIsSentAsNullNeverAsZero() = kotlinx.coroutines.runBlocking {
        val provider = ProductBrainProvider(contract(), { act("gimbal_recenter") })
        val payload = JsonParser.parseString(provider.requestPayload(
            BrainRequest(userInput = "", world = WorldState(), recentMemory = emptyList(), trigger = "IDLE")))
            .asJsonObject.getAsJsonArray("messages")[1].asJsonObject.get("content").asString
        val gimbal = JsonParser.parseString(payload).asJsonObject.getAsJsonObject("observedState").getAsJsonObject("gimbal")
        assertTrue(gimbal.get("yawDeg").isJsonNull, "an unconnected gimbal has an unknown yaw, not 0")
        assertFalse(gimbal.get("connected").asBoolean)
    }

    @Test fun aV13ProviderNeverExecutesARetiredSkill() {
        // v1.3 的载荷里 `look_direction` 是未知技能：解码就失败，provider 因此不产出任何动作。
        // 这一轮走既有的"载荷不可用"失败闭合路径（与任何畸形载荷一致），绝不会被改写成别的技能。
        val provider = ProductBrainProvider(contract(), { act("look_direction", """{"direction":"left"}""") })
        kotlinx.coroutines.runBlocking {
            assertFailsWith<IllegalArgumentException> {
                provider.nextDecision(BrainRequest(userInput = "看看左边", world = mock, recentMemory = emptyList()))
            }
        }
    }
}
