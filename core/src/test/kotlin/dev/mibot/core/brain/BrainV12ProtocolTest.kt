package dev.mibot.core.brain

import com.google.gson.JsonParser
import dev.mibot.core.skills.Skill
import dev.mibot.core.state.WorldState
import java.io.File
import kotlin.math.PI
import kotlin.test.*

/** canonical v1.2 (feat/brain-v2-protocol): 8 extension skills + trigger payload + escalate passthrough. */
class BrainV12ProtocolTest {
    private val mock = WorldState()

    private fun act(skill: String, args: String = "{}") = """{"mode":"act","action":{"skill":"$skill","args":$args}}"""
    private fun step(skill: String, args: String = "{}") = """{"skill":"$skill","args":$args}"""
    private fun asset(name: String) = File("../app/src/main/assets/brain/$name").readText(Charsets.UTF_8)

    // ---- 1. 八个扩展技能：解码 + 路由到既有 Skill ----
    @Test fun eightExtensionSkillsDecodeAndRoute() {
        val cases = listOf(
            act("explore") to Skill.Explore,
            act("inspect") to Skill.Inspect,
            act("speak", """{"text":"来了"}""") to Skill.Speak("来了"),
            act("back_away", """{"distance_cm":30}""") to Skill.BackAway(.3),
            act("rotate_to", """{"heading_deg":90}""") to Skill.RotateTo(PI / 2),
            act("approach", """{"target_id":"cat_01"}""") to Skill.Approach("cat_01"),
            act("follow", """{"target_id":"person_1"}""") to Skill.Follow("person_1"),
            act("search", """{"target_id":"cup"}""") to Skill.Search("cup"))
        for ((json, expected) in cases) {
            assertEquals(expected, CanonicalSequenceJson.decode(json).plan(mock).single(), json)
        }
    }

    @Test fun extensionSkillsWorkInsideStepsSequences() {
        val plan = CanonicalSequenceJson.decode(
            """{"mode":"act","steps":[${step("speak", """{"text":"来了"}""")},${step("move_forward", """{"distance_cm":30}""")},${step("explore")}]}"""
        ).plan(mock)
        assertEquals(listOf<Skill>(Skill.Speak("来了"), Skill.Move(.3, .15), Skill.Explore), plan)
        assertFalse(CanonicalSequenceJson.decode(act("explore")).usesSteps, "单动作形式不使用 steps")
    }

    // ---- 2. 参数边界（与 ExecutionValidator / 真实 Skills.kt 对齐）----
    @Test fun backAwayHasTheTightThirtyCmEnvelope() {
        CanonicalSequenceJson.decode(act("back_away", """{"distance_cm":30}"""))
        assertFailsWith<IllegalArgumentException> { CanonicalSequenceJson.decode(act("back_away", """{"distance_cm":31}""")) }
        assertFailsWith<IllegalArgumentException> { CanonicalSequenceJson.decode(act("back_away", """{"distance_cm":0}""")) }
    }

    @Test fun rotateToAndSpeakAndTargetIdRespectTheirContractRanges() {
        CanonicalSequenceJson.decode(act("rotate_to", """{"heading_deg":180}"""))
        CanonicalSequenceJson.decode(act("rotate_to", """{"heading_deg":-180}"""))
        assertFailsWith<IllegalArgumentException> { CanonicalSequenceJson.decode(act("rotate_to", """{"heading_deg":181}""")) }
        val long500 = "a".repeat(500)
        CanonicalSequenceJson.decode(act("speak", """{"text":"$long500"}"""))
        assertFailsWith<IllegalArgumentException> { CanonicalSequenceJson.decode(act("speak", """{"text":"${"a".repeat(501)}"}""")) }
        val id100 = "t".repeat(100)
        CanonicalSequenceJson.decode(act("approach", """{"target_id":"$id100"}"""))
        assertFailsWith<IllegalArgumentException> { CanonicalSequenceJson.decode(act("approach", """{"target_id":"${"t".repeat(101)}"}""")) }
    }

    @Test fun noArgsSkillsRejectExtraFieldsAndUnknownSkillsStayRefused() {
        assertFailsWith<IllegalArgumentException> { CanonicalSequenceJson.decode(act("explore", """{"speed":1}""")) }
        assertFailsWith<IllegalArgumentException> { CanonicalSequenceJson.decode(act("hover")) }
        // 观察类技能保持 v1 的 UNSUPPORTED 语义：解码放行、能力检查拒绝，reason 不被泛化。
        assertEquals("UNSUPPORTED canonical capability: look",
            runCatching { CanonicalDecisionJson.decode(act("look")).action(mock) }.exceptionOrNull()?.message)
    }

    // ---- 3. trigger 序列化（ProductBrainProvider payload 构造层）----
    /** requestPayload 返回的是外层 LLM 请求体；user 轮 content 才是 trigger payload。 */
    private fun userPayload(provider: ProductBrainProvider, request: BrainRequest) =
        JsonParser.parseString(provider.requestPayload(request)).asJsonObject
            .getAsJsonArray("messages").get(1).asJsonObject.get("content").asString
            .let { JsonParser.parseString(it).asJsonObject }

    @Test fun payloadCarriesTriggerAndKeepsUserFlowBackwardCompatible() {
        val contract = ProductBrainContract(asset("MIBOT_PRODUCT_SYSTEM_PROMPT_V12.md"), asset("SKILL_SET_FROZEN_V12.json"),
            asset("mibot_canonical_v12.gbnf"))
        val provider = ProductBrainProvider(contract, transport = { "" })
        val payload = userPayload(provider,
            BrainRequest(userInput = "你好", world = WorldState(), recentMemory = emptyList()))
        assertEquals("USER", payload.get("trigger").asString, "默认 trigger=USER，既有调用零改动")
        assertEquals("你好", payload.get("userInput").asString)
        // 训练分布对齐（2026-11-23 审计 4625 条）：user payload 只有这四个键，且顺序一致。
        assertEquals(listOf("trigger", "userInput", "observedState", "recentMemory"),
            payload.entrySet().map { it.key })
        assertFalse(payload.has("capabilityBoundary"), "capabilityBoundary 在训练集中出现 0 次，不得随请求发送")
        assertFalse(payload.has("skillVocabulary"), "skillVocabulary 在训练集中出现 0 次，技能闭集在 system 正文里")

        val idle = userPayload(provider,
            BrainRequest(userInput = "", world = WorldState(), recentMemory = emptyList(), trigger = "IDLE"))
        assertEquals("IDLE", idle.get("trigger").asString)
        assertEquals("", idle.get("userInput").asString)
        assertNotNull(idle.get("observedState").asJsonObject, "observedState 仍然随 payload 提供")
    }

    @Test fun systemInjectedTriggersRefuseHumanTextAndUnknownTriggersRefused() {
        val contract = ProductBrainContract(asset("MIBOT_PRODUCT_SYSTEM_PROMPT_V12.md"), asset("SKILL_SET_FROZEN_V12.json"),
            asset("mibot_canonical_v12.gbnf"))
        val provider = ProductBrainProvider(contract, transport = { "" })
        assertFailsWith<IllegalArgumentException> {
            provider.requestPayload(BrainRequest(userInput = "有人说话", world = WorldState(), recentMemory = emptyList(), trigger = "IDLE"))
        }
        assertFailsWith<IllegalArgumentException> {
            provider.requestPayload(BrainRequest(userInput = "", world = WorldState(), recentMemory = emptyList(), trigger = "MAGIC"))
        }
    }

    // ---- 4. escalate 透传：reason 原样保留（RobotRuntime 会把它当 BrainFeedback.text 透传）----
    @Test fun escalateReasonIsPassedThroughByteForByte() {
        val reason = "叫车超出我的硬件能力，没有网络叫车权限，请手动打车，我原地待命"
        val d = CanonicalSequenceJson.decode("""{"mode":"escalate","reason":"$reason"}""")
        assertEquals("escalate", d.mode)
        assertEquals(reason, d.text)
        assertFalse(d.cancelRequested)
    }

    // ---- 5. v1.2 GBNF 语法文件结构自检 ----
    @Test fun v12GrammarDefinesEveryReferencedRuleExactlyOnce() {
        val text = asset("mibot_canonical_v12.gbnf")
        val defined = Regex("^([a-z0-9-]+) ::=", setOf(RegexOption.MULTILINE)).findAll(text)
            .map { it.groupValues[1] }.toList()
        assertTrue(defined.toSet().size == defined.size, "规则不得重复定义: " +
            defined.groupBy { it }.filter { it.value.size > 1 }.keys)
        for (rule in listOf("step-explore", "step-inspect", "step-speak", "step-back-away",
                "step-rotate-to", "step-approach", "step-follow", "step-search",
                "act-explore", "act-speak", "act-back-away", "act-rotate-to",
                "int-1-30", "int-neg-180-180", "int-1-200", "int-1-120")) {
            assertTrue(defined.contains(rule), "缺少规则定义: $rule")
        }
        // step 产生式必须引用全部 19 个技能分支（11 冻结 + 8 扩展）
        val stepLine = text.lines().first { it.startsWith("step ::=") }
        for (r in listOf("step-stop", "step-move-fwd", "step-move-bwd", "step-rotate", "step-look",
                "step-look-dir", "step-det-person", "step-det-object", "step-go-to", "step-wait",
                "step-report-bat", "step-explore", "step-inspect", "step-speak", "step-back-away",
                "step-rotate-to", "step-approach", "step-follow", "step-search")) {
            assertTrue(stepLine.contains(r), "step ::= 缺少分支 $r")
        }
        // 根产生式与 v1.1 完全一致（mode 结构纯加法，不加新模式）
        val rootLine = text.lines().first { it.startsWith("root ::=") }
        assertEquals("root ::= act-branch | act-steps-1 | act-steps-2 | act-steps-3 | act-steps-4 | act-steps-5 | act-steps-6 | reply-branch | clarify-branch | escalate-branch | noop-branch | cancel-branch", rootLine)
        // 2026-11-23 缺陷修复回归：steps 分支必须收外层 `}`，否则整段 act JSON 无法闭合、无法解析。
        for (n in 1..6) {
            val line = text.lines().first { it.startsWith("act-steps-$n ::=") }
            assertTrue(line.trimEnd().endsWith("ws \"}\""), "act-steps-$n 缺外层右花括号: $line")
        }
        // v12 词表 JSON：19 个技能，扩展技能范围与解码器一致
        val set12 = JsonParser.parseString(asset("SKILL_SET_FROZEN_V12.json")).asJsonObject
        assertEquals("mibot_skill_set_v12", set12.get("set").asString)
        assertEquals(19, set12.getAsJsonObject("skills").entrySet().size)
        assertEquals(listOf(1, 30), set12.getAsJsonObject("skills").getAsJsonObject("back_away")
            .getAsJsonObject("allowed_ranges").get("distance_cm").let { listOf(it.asJsonArray[0].asInt, it.asJsonArray[1].asInt) })
    }

    // ---- 6. 冻结 v1/v1.1 行为回归：扩展技能的加入不改动任何 v1 判定 ----
    @Test fun frozenV1RangesAndRefusalsAreUntouched() {
        assertFailsWith<IllegalArgumentException> { CanonicalSequenceJson.decode(act("move_forward", """{"distance_cm":201}""")) }
        CanonicalSequenceJson.decode(act("move_forward", """{"distance_cm":200}"""))
        assertFailsWith<IllegalArgumentException> { CanonicalSequenceJson.decode(act("wait", """{"seconds":121}""")) }
        assertEquals(Skill.Rotate(-PI / 2), CanonicalSequenceJson.decode(act("rotate", """{"angle_deg":90}""")).plan(mock).single())
        // rotate 0 在解码层合法（±180 闭区间），拒绝发生在能力检查层（Zero rotation unsupported）。
        assertEquals("Zero rotation unsupported",
            runCatching { CanonicalDecisionJson.decode(act("rotate", """{"angle_deg":0}""")).action(mock) }
                .exceptionOrNull()?.message)
    }

    // ---- 7. 运行时契约三元组：v1.2 三件资产通过冻结校验，混搭三元组一律拒绝 ----
    @Test fun v12TriplePassesTheFrozenGuardAndMixedTriplesAreRefused() {
        val v12 = ProductBrainContract(asset("MIBOT_PRODUCT_SYSTEM_PROMPT_V12.md"),
            asset("SKILL_SET_FROZEN_V12.json"), asset("mibot_canonical_v12.gbnf"))
        assertEquals("mibot_skill_set_v12", JsonParser.parseString(v12.vocabulary).asJsonObject.get("set").asString)
        assertFailsWith<IllegalArgumentException> {
            ProductBrainContract(asset("MIBOT_PRODUCT_SYSTEM_PROMPT_V12.md"),
                asset("SKILL_SET_FROZEN.json"), asset("mibot_canonical_v12.gbnf"))
        }
    }

    // ---- 7.5 产品 provider 必须接受 v1.2 语法允许的 steps 形式（2026-11-24 真机缺陷）----
    @Test fun productProviderDecodesStepsFormFromTheV12Grammar() = kotlinx.coroutines.runBlocking {
        val contract = ProductBrainContract(asset("MIBOT_PRODUCT_SYSTEM_PROMPT_V12.md"),
            asset("SKILL_SET_FROZEN_V12.json"), asset("mibot_canonical_v12.gbnf"))
        val request = BrainRequest(userInput = "向前走30厘米", world = mock, recentMemory = emptyList())
        // 真机 v2 模型对单动作实际输出 `steps:[…]`（语法 act-steps-1 分支）；必须解码成同一个动作。
        val one = ProductBrainProvider(contract,
            transport = { """{"mode":"act","steps":[{"skill":"move_forward","args":{"distance_cm":30}}]}""" })
            .nextDecision(request)
        assertEquals(Skill.Move(.3, .15), one.nextAction, "单步 steps 必须投影为动作")
        assertEquals("canonical_act", one.intent)
        assertEquals(listOf<Skill>(Skill.Move(.3, .15)), one.validationPlan)
        // 多步 answers 走既有 canonical_sequence 声明：整份计划进 validationPlan，complete=false。
        val multi = ProductBrainProvider(contract,
            transport = { """{"mode":"act","steps":[${step("move_forward", """{"distance_cm":10}""")},${step("rotate", """{"angle_deg":90}""")}]}""" })
            .nextDecision(request)
        assertEquals(Skill.Move(.1, .15), multi.nextAction)
        assertEquals(listOf<Skill>(Skill.Move(.1, .15), Skill.Rotate(-PI / 2)), multi.validationPlan)
        assertEquals("canonical_sequence", multi.intent)
        assertFalse(multi.complete, "多步计划不能提前把 complete 置真，否则 Runtime 不会执行")
        // 计划里出现 stop：STOP 独大，后续步骤不得排队。
        val stopFirst = ProductBrainProvider(contract,
            transport = { """{"mode":"act","steps":[${step("stop")},${step("move_forward", """{"distance_cm":20}""")}]}""" })
            .nextDecision(request)
        assertEquals(listOf<Skill>(Skill.Stop), stopFirst.validationPlan)
        // cancel 分支：关闭任务轴，但不解除 STOP 锁定。
        val cancel = ProductBrainProvider(contract,
            transport = { """{"mode":"cancel","reason":"算了"}""" }).nextDecision(request)
        assertEquals(ProductSequenceProvider.CANONICAL_CANCEL, cancel.intent)
        assertTrue(cancel.feedback!!.text.contains("STOP 锁定未解除"))
    }

    // ---- 8. system 正文与训练数据逐字节一致（2026-11-23：4625 条 batch 的 SYSTEM_PROMPT）----
    @Test fun v12SystemMessageIsTheFrozenTrainingBody() {
        val promptFile = asset("MIBOT_PRODUCT_SYSTEM_PROMPT_V12.md")
        assertTrue(promptFile.lines().any { it.trim() == "---" }, "prompt 文件必须在独立 `---` 行后才是正文")
        val contract = ProductBrainContract(promptFile, asset("SKILL_SET_FROZEN_V12.json"),
            asset("mibot_canonical_v12.gbnf"))
        // 正文 = `---` 之后 trim；SHA 必须等于训练侧 SYSTEM_PROMPT。
        assertEquals("64d4731d8494b5aaf81667ee410a5522c349f8570ae3c425b8e462d5e7f3501b",
            java.security.MessageDigest.getInstance("SHA-256")
                .digest(contract.promptBody.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) })
        assertEquals(1076, contract.promptBody.length)
        assertFalse(contract.promptBody.startsWith("#"), "system 正文不得含元数据头")
        val provider = ProductBrainProvider(contract, transport = { "" })
        val system = JsonParser.parseString(provider.requestPayload(
            BrainRequest(userInput = "你好", world = WorldState(), recentMemory = emptyList())))
            .asJsonObject.getAsJsonArray("messages").get(0).asJsonObject.get("content").asString
        assertEquals(contract.promptBody, system)
    }
}
