package dev.mibot.core.autonomy

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * LlmPlanner 的七类异常输入必须**全部降级**、一条都不执行：
 * 越权工具、超长响应、NaN、空计划、超时、限流、重试上限耗尽。
 * 另外覆盖：合法计划、finish/refuse、参数非法、JSON 破损、Retry-After 超限、提示词内容。
 * 全程 fake transport，不接真模型、不接网络。
 */
class LlmPlannerTest {

    private class RecordingDelay : LlmDelay {
        val waits = ArrayList<Long>()
        override fun waitMs(ms: Long) { waits += ms }
    }

    /** 记录被调用的降级规划器。 */
    private class RecordingPlanner(private val proposal: PlanProposal) : Planner {
        var calls = 0
        override fun plan(snapshot: VehicleEnvironmentSnapshot, history: LoopHistory): PlanProposal {
            calls++
            return proposal
        }
    }

    /** 按脚本回复；脚本耗尽后重复最后一帧。 */
    private class ScriptedTransport(private val results: List<() -> LlmTransportResult>) : LlmTransport {
        var calls = 0
        val requests = ArrayList<LlmPlanRequest>()
        override fun complete(request: LlmPlanRequest): LlmTransportResult {
            requests += request
            val producer = results[minOf(calls, results.lastIndex)]
            calls++
            return producer()
        }
    }

    private val fallbackFinish = PlanProposal.Finish("FALLBACK")

    private fun transportOfText(vararg texts: String): ScriptedTransport {
        val results = texts.map { value -> { LlmTransportResult.Text(value) } }
        return ScriptedTransport(results)
    }

    private fun transportOf(vararg results: LlmTransportResult): ScriptedTransport =
        ScriptedTransport(results.map { value -> { value } })

    private fun lp(
        transport: LlmTransport,
        fallback: Planner = RecordingPlanner(fallbackFinish),
        config: LlmPlannerConfig = LlmPlannerConfig(),
        delay: LlmDelay = RecordingDelay(),
    ): LlmPlanner = LlmPlanner(transport, fallback, ActionToolRegistry.default, config, delay)

    private fun snapshot() = VehicleEnvironmentSnapshot(
        capturedAtMs = 0L,
        chassis = ChassisSnapshot(
            connected = true, motionState = "IDLE", armed = true, stopLatched = false,
            pose = PoseSnapshot(0.0, 0.0, 0.0, "test"),
        ),
        map = MapSnapshot(status = "MAPPING", observedPct = 12.0, pathWaypoints = 0, homeRecorded = false),
    )

    // ---- 1. 越权工具 ---------------------------------------------------------------------

    @Test
    fun `禁止自主调用的工具降级`() {
        val fallback = RecordingPlanner(fallbackFinish)
        val p = lp(transportOfText("""{"tool":"flash_firmware","args":{}}"""), fallback)
        assertEquals(fallbackFinish, p.plan(snapshot(), LoopHistory()))
        assertEquals(1, fallback.calls)
        assertEquals("INVALID(FORBIDDEN_TOOL): 禁止自主调用的工具：flash_firmware", p.lastFailureReason)
    }

    @Test
    fun `未注册工具降级且不重试`() {
        val p = lp(transportOfText("""{"tool":"launch_missile","args":{}}"""))
        assertEquals(fallbackFinish, p.plan(snapshot(), LoopHistory()))
        assertEquals("INVALID(UNKNOWN_TOOL): 未注册的工具：launch_missile", p.lastFailureReason)
        assertEquals(1, p.lastAttempts, "非法结构化输出不重试")
    }

    @Test
    fun `arm_motion 禁止自主调用`() {
        val p = lp(transportOfText("""{"tool":"arm_motion","args":{"enable":true}}"""))
        assertEquals(fallbackFinish, p.plan(snapshot(), LoopHistory()))
        assertEquals("INVALID(FORBIDDEN_TOOL): 禁止自主调用的工具：arm_motion", p.lastFailureReason)
    }

    // ---- 2. 超长 ---------------------------------------------------------------------------

    @Test
    fun `超长响应降级且只发一次请求`() {
        val p = lp(
            transportOfText("A".repeat(5_000)),
            config = LlmPlannerConfig(maxResponseChars = 500),
        )
        assertEquals(fallbackFinish, p.plan(snapshot(), LoopHistory()))
        assertEquals("INVALID(TOO_LONG): 响应 5000 字符超过上限 500", p.lastFailureReason)
        assertEquals(1, p.lastAttempts)
    }

    @Test
    fun `rationale 超长会被截断到上限而不是拒绝`() {
        val rationale = "很".repeat(400)
        val p = lp(
            transportOfText("""{"tool":"stop_motion","args":{},"rationale":"$rationale"}"""),
            config = LlmPlannerConfig(maxReasonChars = 160),
        )
        val proposal = p.plan(snapshot(), LoopHistory())
        assertTrue(proposal is PlanProposal.Act)
        assertEquals(160, (proposal as PlanProposal.Act).rationale.length)
    }

    // ---- 3. NaN ---------------------------------------------------------------------------

    @Test
    fun `字符串 NaN 被判类型错误并降级`() {
        val p = lp(transportOfText("""{"tool":"move_relative","args":{"distance_m":"NaN"}}"""))
        assertEquals(fallbackFinish, p.plan(snapshot(), LoopHistory()))
        assertEquals("INVALID(PARAM): PARAM_TYPE: 参数 distance_m 必须是数字，收到 String", p.lastFailureReason)
    }

    @Test
    fun `显式 1e400 溢出为非有限并降级`() {
        val p = lp(transportOfText("""{"tool":"move_relative","args":{"distance_m":1e400}}"""))
        assertEquals(fallbackFinish, p.plan(snapshot(), LoopHistory()))
        assertEquals("INVALID(NON_FINITE): 参数 distance_m 不是有限数值", p.lastFailureReason)
    }

    // ---- 4. 空计划 ------------------------------------------------------------------------

    @Test
    fun `空对象降级`() {
        val p = lp(transportOfText("{}"))
        assertEquals(fallbackFinish, p.plan(snapshot(), LoopHistory()))
        assertEquals("INVALID(EMPTY_PLAN): 计划缺少字符串 tool 字段", p.lastFailureReason)
    }

    @Test
    fun `空 tool 降级`() {
        val p = lp(transportOfText("""{"tool":"  "}"""))
        assertEquals(fallbackFinish, p.plan(snapshot(), LoopHistory()))
        assertEquals("INVALID(EMPTY_PLAN): tool 为空", p.lastFailureReason)
    }

    @Test
    fun `空响应降级`() {
        val p = lp(transportOfText("   "))
        assertEquals(fallbackFinish, p.plan(snapshot(), LoopHistory()))
        assertEquals("INVALID(BLANK): 空响应", p.lastFailureReason)
    }

    @Test
    fun `破损 JSON 降级`() {
        val p = lp(transportOfText("""{"tool":"stop_motion""""))
        assertEquals(fallbackFinish, p.plan(snapshot(), LoopHistory()))
        assertTrue(p.lastFailureReason!!.startsWith("INVALID(BAD_JSON)"), p.lastFailureReason!!)
    }

    @Test
    fun `根节点不是对象降级`() {
        val p = lp(transportOfText("""[{"tool":"stop_motion"}]"""))
        assertEquals(fallbackFinish, p.plan(snapshot(), LoopHistory()))
        assertEquals("INVALID(NOT_OBJECT): 根节点不是对象", p.lastFailureReason)
    }

    // ---- 5. 超时 ---------------------------------------------------------------------------

    @Test
    fun `超时可重试且耗尽后降级`() {
        val delay = RecordingDelay()
        val p = lp(
            transportOf(LlmTransportResult.Failure(LlmFailureCode.TIMEOUT, "timeout")),
            delay = delay,
            config = LlmPlannerConfig(maxAttempts = 3, baseBackoffMs = 100, maxBackoffMs = 1_000),
        )
        assertEquals(fallbackFinish, p.plan(snapshot(), LoopHistory()))
        assertEquals(3, p.lastAttempts)
        assertEquals(listOf(100L, 200L), delay.waits)
        assertTrue(p.lastFailureReason!!.startsWith("RETRY_EXHAUSTED(TIMEOUT"), p.lastFailureReason!!)
    }

    @Test
    fun `超时后第二次成功就采用模型计划`() {
        val p = lp(transportOf(
            LlmTransportResult.Failure(LlmFailureCode.TIMEOUT, "timeout"),
            LlmTransportResult.Text("""{"tool":"stop_motion","args":{}}"""),
        ))
        val proposal = p.plan(snapshot(), LoopHistory())
        assertTrue(proposal is PlanProposal.Act)
        assertEquals(ActionToolRegistry.STOP, (proposal as PlanProposal.Act).call.tool)
        assertEquals(2, p.lastAttempts)
        assertNull(p.lastFailureReason)
    }

    // ---- 6. 限流 ---------------------------------------------------------------------------

    @Test
    fun `429 限流按 Retry-After 等待后重试`() {
        val delay = RecordingDelay()
        val p = lp(
            transportOf(
                LlmTransportResult.Failure(LlmFailureCode.RATE_LIMITED, "429", retryAfterMs = 400),
                LlmTransportResult.Text("""{"tool":"stop_motion","args":{}}"""),
            ),
            delay = delay,
            config = LlmPlannerConfig(maxAttempts = 3, maxRetryAfterMs = 1_000),
        )
        val proposal = p.plan(snapshot(), LoopHistory())
        assertTrue(proposal is PlanProposal.Act)
        assertEquals(listOf(400L), delay.waits, "优先按 Retry-After 等待")
    }

    @Test
    fun `Retry-After 超过上限不再等待也不重试`() {
        val delay = RecordingDelay()
        val p = lp(
            transportOf(LlmTransportResult.Failure(LlmFailureCode.RATE_LIMITED, "429", retryAfterMs = 9_000)),
            delay = delay,
            config = LlmPlannerConfig(maxAttempts = 3, maxRetryAfterMs = 5_000),
        )
        assertEquals(fallbackFinish, p.plan(snapshot(), LoopHistory()))
        assertEquals(1, p.lastAttempts)
        assertTrue(delay.waits.isEmpty())
        assertTrue(p.lastFailureReason!!.contains("RATE_LIMITED"), p.lastFailureReason!!)
    }

    // ---- 7. 重试上限耗尽 -------------------------------------------------------------------

    @Test
    fun `服务器错误持续时按上限耗尽后降级`() {
        val delay = RecordingDelay()
        val p = lp(
            transportOf(LlmTransportResult.Failure(LlmFailureCode.SERVER_ERROR, "500")),
            delay = delay,
            config = LlmPlannerConfig(maxAttempts = 2, baseBackoffMs = 50, maxBackoffMs = 50),
        )
        assertEquals(fallbackFinish, p.plan(snapshot(), LoopHistory()))
        assertEquals(2, p.lastAttempts)
        assertEquals(listOf(50L), delay.waits)
        assertTrue(p.lastFailureReason!!.startsWith("RETRY_EXHAUSTED(SERVER_ERROR"), p.lastFailureReason!!)
    }

    @Test
    fun `不可重试的失败一次就降级`() {
        val delay = RecordingDelay()
        val p = lp(
            transportOf(LlmTransportResult.Failure(LlmFailureCode.NOT_CONFIGURED, "not configured")),
            delay = delay,
            config = LlmPlannerConfig(maxAttempts = 3),
        )
        assertEquals(fallbackFinish, p.plan(snapshot(), LoopHistory()))
        assertEquals(1, p.lastAttempts)
        assertTrue(delay.waits.isEmpty())
        assertEquals("NOT_CONFIGURED: not configured", p.lastFailureReason)
    }

    @Test
    fun `传输层抛异常按类型失败处理`() {
        val throwing = object : LlmTransport {
            override fun complete(request: LlmPlanRequest): LlmTransportResult {
                throw LlmTransportException(LlmFailureCode.OFFLINE, "离线")
            }
        }
        val p = lp(throwing, config = LlmPlannerConfig(maxAttempts = 2))
        assertEquals(fallbackFinish, p.plan(snapshot(), LoopHistory()))
        assertEquals(1, p.lastAttempts, "OFFLINE 不可重试")
    }

    // ---- 合法路径 -------------------------------------------------------------------------

    @Test
    fun `合法动作计划被采用且参数已规范化`() {
        val p = lp(transportOfText(
            """{"tool":"move_relative","args":{"distance_m":1,"angle_deg":30},"rationale":"向前找前景"}""",
        ))
        val proposal = p.plan(snapshot(), LoopHistory())
        assertTrue(proposal is PlanProposal.Act)
        val act = proposal as PlanProposal.Act
        assertEquals("move_relative", act.call.tool)
        assertEquals(1.0, act.call.args["distance_m"], "整数被规范成 Double")
        assertEquals(30.0, act.call.args["angle_deg"])
        assertEquals("向前找前景", act.rationale)
        assertNull(p.lastFailureReason)
    }

    @Test
    fun `finish 与 refuse 原样传递`() {
        val finish = lp(transportOfText("""{"finish":true,"reason":"已到达"}"""))
        assertEquals(PlanProposal.Finish("已到达"), finish.plan(snapshot(), LoopHistory()))

        val refuse = lp(transportOfText("""{"refuse":true,"reason":"地图未加载"}"""))
        assertEquals(PlanProposal.Refuse("地图未加载"), refuse.plan(snapshot(), LoopHistory()))
    }

    @Test
    fun `参数越界与多余参数都降级`() {
        val outOfRange = lp(transportOfText("""{"tool":"move_relative","args":{"distance_m":9.0}}"""))
        assertEquals(fallbackFinish, outOfRange.plan(snapshot(), LoopHistory()))
        assertEquals(
            "INVALID(PARAM): PARAM_OUT_OF_RANGE: 参数 distance_m=9.0 超出 [-2.0, 2.0]",
            outOfRange.lastFailureReason,
        )

        val extra = lp(transportOfText("""{"tool":"stop_motion","args":{"pwm":255}}"""))
        assertEquals(fallbackFinish, extra.plan(snapshot(), LoopHistory()))
        assertTrue(extra.lastFailureReason!!.contains("UNKNOWN_PARAM"), extra.lastFailureReason!!)
    }

    @Test
    fun `缺失必选参数降级`() {
        val p = lp(transportOfText("""{"tool":"move_relative","args":{}}"""))
        assertEquals(fallbackFinish, p.plan(snapshot(), LoopHistory()))
        assertEquals("INVALID(PARAM): MISSING_PARAM: 缺少参数 distance_m", p.lastFailureReason)
    }

    // ---- 提示词与结构化输出契约 -------------------------------------------------------------

    @Test
    fun `请求携带快照 工具白名单与结构化输出约束`() {
        val transport = transportOfText("""{"finish":true,"reason":"ok"}""")
        val p = lp(transport)
        p.plan(snapshot(), LoopHistory())
        val request = transport.requests.single()
        assertTrue(request.userPrompt.contains("\"v\":\"BRAIN-CTX/1\""), "快照以 BRAIN-CTX/1 注入")
        assertTrue(request.userPrompt.contains("\"truncated\""))
        assertTrue(request.systemPrompt.contains("move_relative"))
        assertTrue(request.grammar.contains("root"), "GBNF 随请求下发")
        assertTrue(request.jsonSchema.contains("MiBotPlanProposal"))
        assertTrue("flash_firmware" !in request.toolNames, "禁止自主调用的工具不在白名单")
        assertTrue("arm_motion" !in request.toolNames)
        assertEquals(LlmPlanContract.PLAN_GBNF, request.grammar)
        assertTrue(request.correlationId.startsWith("plan-"))
    }

    @Test
    fun `历史动作与拒绝码进入提示词`() {
        val transport = transportOfText("""{"finish":true,"reason":"ok"}""")
        val p = lp(transport)
        p.plan(
            snapshot(),
            LoopHistory(
                actions = listOf(PlanStep(0, "move_relative", mapOf("distance_m" to 0.5), "", 0L)),
                rejections = listOf(GateErrorCode.NOT_ARMED),
            ),
        )
        val request = transport.requests.single()
        assertTrue(request.userPrompt.contains("move_relative"))
        assertTrue(request.userPrompt.contains("distance_m=0.5"))
        assertTrue(request.userPrompt.contains("NOT_ARMED"))
    }

    @Test
    fun `降级规划器默认为确定性规划器`() {
        val p = LlmPlanner(transportOf(LlmTransportResult.Failure(LlmFailureCode.NOT_CONFIGURED, "x")))
        val proposal = p.plan(snapshot(), LoopHistory())
        assertTrue(proposal is PlanProposal.Act, "armed=true 且未观测完时开始探索")
        assertEquals(ActionToolRegistry.START_EXPLORATION, (proposal as PlanProposal.Act).call.tool)
    }

    @Test
    fun `解析器可被单测直接驱动`() {
        val p = lp(transportOfText("{}"))
        assertTrue(p.parseAndValidate("""{"tool":"set_expression","args":{"expression":"HAPPY"}}""") is ParsedPlan.Act)
        assertTrue(p.parseAndValidate("""{"tool":"set_expression","args":{"expression":"ANGRY"}}""") is ParsedPlan.Invalid)
    }

    @Test
    fun `args 为 null 等同无参数`() {
        val p = lp(transportOfText("""{"tool":"stop_motion","args":null}"""))
        val proposal = p.plan(snapshot(), LoopHistory())
        assertTrue(proposal is PlanProposal.Act)
        assertEquals(ActionToolRegistry.STOP, (proposal as PlanProposal.Act).call.tool)
    }

    @Test
    fun `数组参数降级`() {
        val p = lp(transportOfText("""{"tool":"stop_motion","args":[1,2]}"""))
        assertEquals(fallbackFinish, p.plan(snapshot(), LoopHistory()))
        assertEquals("INVALID(BAD_ARGS): args 必须是 JSON 对象", p.lastFailureReason)
    }

    @Test
    fun `嵌套对象参数被拒绝`() {
        val p = lp(transportOfText("""{"tool":"move_relative","args":{"distance_m":{"v":1}}}"""))
        assertEquals(fallbackFinish, p.plan(snapshot(), LoopHistory()))
        assertTrue(p.lastFailureReason!!.contains("不是标量"), p.lastFailureReason!!)
    }

    @Test
    fun `配置参数非法时构造抛错`() {
        val factories = listOf<() -> LlmPlanner>(
            { LlmPlanner(transportOfText("{}"), config = LlmPlannerConfig(maxAttempts = 0)) },
            { LlmPlanner(transportOfText("{}"), config = LlmPlannerConfig(baseBackoffMs = -1)) },
            { LlmPlanner(transportOfText("{}"), config = LlmPlannerConfig(maxResponseChars = 10)) },
            { LlmPlanner(transportOfText("{}"), config = LlmPlannerConfig(maxSnapshotBytes = 100)) },
        )
        for (make in factories) {
            var threw = false
            try {
                make()
            } catch (e: IllegalArgumentException) {
                threw = true
            }
            assertTrue(threw, "非法配置应抛 IllegalArgumentException")
        }
    }
}
