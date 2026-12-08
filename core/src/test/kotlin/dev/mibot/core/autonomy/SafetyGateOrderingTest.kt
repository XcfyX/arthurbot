package dev.mibot.core.autonomy

import dev.mibot.core.events.EventJournal
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 闸门判定顺序：**停止豁免优先于截止时间**。
 *
 * 与 [SafetyGateTest] 分开（那份按拒绝路径逐条测），这里钉死以下不变量：
 * 1. 过期任务里迟到的 STOP / 建图停止 / 任务取消仍然放行；
 * 2. 同一个过期上下文里的运动命令仍然被 `DEADLINE_EXPIRED` 拒绝；
 * 3. STOP 锁存挡不住停止（包括未授权、无快照时），但仍然挡住运动；
 * 4. 停止豁免的审计是旁路：写 `now=` 实际值，且日志故障绝不能拦住停下来的主路。
 */
class SafetyGateOrderingTest {

    /** 纯 JVM 假时钟：闸门的 `nowMs` 由 [GateContext] 传入，这里只负责推进它。 */
    private class FakeClock(private var nowMs: Long) {
        fun now(): Long = nowMs

        fun advanceTo(instant: Long) {
            require(instant >= nowMs) { "FakeClock 只能前进：$nowMs → $instant" }
            nowMs = instant
        }
    }

    private val t0 = 1_000_000L
    private val clock = FakeClock(t0)

    /** 注册表里的停止族正式名；`stop_*` 没有别名，见 [stop_tools_have_no_registry_alias]。 */
    private val stopTools = listOf(
        ActionToolRegistry.STOP,
        ActionToolRegistry.STOP_MAPPING,
        ActionToolRegistry.STOP_EXPLORATION,
    )

    private fun snapshot(atMs: Long = clock.now(), armed: Boolean = true, stopLatched: Boolean = false) =
        VehicleEnvironmentSnapshot(
            capturedAtMs = atMs,
            chassis = ChassisSnapshot(connected = true, armed = armed, stopLatched = stopLatched),
        )

    /** 截止时间已经在过去（deadline = t0 + 1000，时钟已到 t0 + 5000）的上下文。 */
    private fun expiredContext(deadlineMs: Long = t0 + 1_000L) = GateContext(
        nowMs = clock.now(),
        armed = true,
        manualOverride = false,
        stopLatched = false,
        deadlineMs = deadlineMs,
        snapshot = snapshot(),
    )

    @Test
    fun `expired_task_rollback_stop_must_pass_gate`() {
        clock.advanceTo(t0 + 5_000L)
        val gate = SafetyGate()
        val context = expiredContext()

        // STOP、建图停止，以及任务取消（任务书的 GOAL_CANCEL 在本仓库是 stop_exploration）。
        for (call in stopTools.map(::ToolCall)) {
            val decision = gate.evaluate(call, context)
            val intent = assertNotNull(
                (decision as? GateDecision.Allow)?.intent,
                "过期任务的停止类命令必须放行到传输层，实际：$decision",
            )
            assertEquals(call.tool, intent.tool)
            assertTrue(intent.args.isEmpty(), "停止类工具没有参数")
            assertNull(intent.deadlineMs, "停止意图不携带已过期的截止时间")
        }
    }

    @Test
    fun `expired_task_drive_command_must_be_rejected`() {
        clock.advanceTo(t0 + 5_000L)
        val gate = SafetyGate()
        val decision = gate.evaluate(
            ToolCall(ActionToolRegistry.MOVE, mapOf("distance_m" to 0.2)),
            expiredContext(),
        )
        val rejection = assertNotNull(decision as? GateDecision.Reject, "过期任务的运动命令必须被拒绝：$decision")
        assertEquals(GateErrorCode.DEADLINE_EXPIRED, rejection.code)
    }

    @Test
    fun `estop_latched_still_allows_stop_but_blocks_drive`() {
        clock.advanceTo(t0 + 2_000L)
        val gate = SafetyGate()
        // 最不利的停止上下文：已锁存、未授权、没有任何环境快照。
        val latched = GateContext(
            nowMs = clock.now(),
            armed = false,
            manualOverride = false,
            stopLatched = true,
            deadlineMs = null,
            snapshot = null,
        )

        for (tool in stopTools) {
            val stop = assertNotNull(
                (gate.evaluate(ToolCall(tool), latched) as? GateDecision.Allow)?.intent,
                "STOP 锁存不能拦住 $tool",
            )
            assertEquals(tool, stop.tool)
        }

        val drive = assertNotNull(
            gate.evaluate(ToolCall(ActionToolRegistry.MOVE, mapOf("distance_m" to 0.2)), latched)
                as? GateDecision.Reject,
            "STOP 锁存必须拦住运动",
        )
        assertEquals(GateErrorCode.STOP_LATCHED, drive.code)
    }

    /** 停止类是安全方向：调用方多塞的参数既不参与校验，也不能变成拒绝理由。 */
    @Test
    fun `stop_tools_ignore_extra_args_and_still_pass`() {
        clock.advanceTo(t0 + 5_000L)
        val gate = SafetyGate()
        val hostile = GateContext(
            nowMs = clock.now(),
            armed = false,
            manualOverride = false,
            stopLatched = true,
            deadlineMs = t0 + 1_000L,
            snapshot = null,
        )
        val junkArgs = mapOf<String, Any?>("distance_m" to 0.5, "speed_mps" to 0.2, "surprise" to "boo")

        for (tool in stopTools) {
            val decision = gate.evaluate(ToolCall(tool, junkArgs), hostile)
            val intent = assertNotNull(
                (decision as? GateDecision.Allow)?.intent,
                "停止工具 $tool 带多余参数也必须放行，实际：$decision",
            )
            assertEquals(tool, intent.tool)
            assertTrue(intent.args.isEmpty(), "停止类工具的多余参数必须被清空，实际：${intent.args}")
            assertNull(intent.deadlineMs, "停止意图不携带截止时间")
        }
    }

    /**
     * 别名路径在本仓库的停止族上不可测：三个停止工具都没有别名入口。
     * 这里把「停止族没有别名入口」钉成断言，避免以后有人以为别名路径已覆盖。
     */
    @Test
    fun `stop_tools_have_no_registry_alias`() {
        val stopNames = stopTools.toSet()
        val aliasesResolvingToStops = ActionToolRegistry.DEFAULT_ALIASES
            .mapValues { (_, target) -> ActionToolRegistry.default.tool(target)?.name ?: target }
            .filterValues { it in stopNames }
        assertTrue(
            aliasesResolvingToStops.isEmpty(),
            "停止类工具出现了别名，必须补别名路径用例：$aliasesResolvingToStops",
        )
        ActionToolRegistry.DEFAULT_ALIASES.keys.forEach { alias ->
            val resolved = ActionToolRegistry.default.tool(alias)?.name
            assertTrue(resolved !in stopNames, "别名 $alias 解析到了停止工具 $resolved")
        }
        val namesResolvingToStops = ActionToolRegistry.defaultTools()
            .map { it.name }
            .filter { it in stopNames }
        assertEquals(stopTools.toSet(), namesResolvingToStops.toSet(), "停止族只能通过三个正式名进入注册表")
    }

    /** 停止豁免要留痕：每次放行都写 `safety_gate` / `STOP_EXEMPT`，并带当时的实际时间。 */
    @Test
    fun `stop_exemption_is_audit_logged`() {
        clock.advanceTo(t0 + 5_000L)
        val journal = EventJournal()
        val gate = SafetyGate(auditJournal = journal)
        val context = expiredContext()

        gate.evaluate(ToolCall(ActionToolRegistry.STOP), context)
        gate.evaluate(ToolCall(ActionToolRegistry.STOP_EXPLORATION), context)
        gate.evaluate(ToolCall(ActionToolRegistry.MOVE, mapOf("distance_m" to 0.2)), context)

        val exemptions = journal.events.value.filter { it.module == "safety_gate" && it.event == "STOP_EXEMPT" }
        assertEquals(2, exemptions.size, "只有停止类命令写豁免审计：${journal.events.value}")
        assertTrue(exemptions.all { it.state == "allow" }, "审计要记录放行决定")

        // 工具名、截止时间、放行时刻都必须是对应调用的实际值，不能只查条数或关键字。
        val auditedTools = exemptions.map { event ->
            val result = assertNotNull(event.result, "审计必须带 result")
            result.split(' ').firstOrNull { it.startsWith("tool=") }?.removePrefix("tool=")
        }
        assertEquals(listOf(ActionToolRegistry.STOP, ActionToolRegistry.STOP_EXPLORATION), auditedTools)

        exemptions.forEach { event ->
            val result = assertNotNull(event.result)
            assertTrue(result.contains("deadline=${context.deadlineMs}"), "审计要带当时已过的截止时间：$result")
            assertTrue(result.contains("now=${context.nowMs}"), "审计要带放行时刻，才能事后判断停止是否发生在截止之后：$result")
            assertTrue(
                !result.contains("manualOverride"),
                "manualOverride 恒为 false 且无区分度，不应写进审计：$result",
            )
        }
    }

    /**
     * 审计是旁路，停止是主路：`EventJournal.record()`（或其宿主回调）抛任何异常，
     * 都必须仍然返回 `Allow`，让停止命令到达传输层。
     */
    @Test
    fun `audit_journal_failure_must_not_block_stop_allow`() {
        clock.advanceTo(t0 + 5_000L)
        val context = expiredContext()

        // ① 记录本身抛异常（例如取时间戳的时钟故障）。
        val brokenJournal = EventJournal(now = { error("journal 记录失败") })
        val gateWithBrokenJournal = SafetyGate(auditJournal = brokenJournal)
        for (tool in stopTools) {
            val decision = gateWithBrokenJournal.evaluate(ToolCall(tool), context)
            val intent = assertNotNull(
                (decision as? GateDecision.Allow)?.intent,
                "审计记录抛异常也不能拦住 $tool，实际：$decision",
            )
            assertEquals(tool, intent.tool)
        }

        // ② 宿主 onRecord 回调抛异常。
        val brokenSinkJournal = EventJournal(onRecord = { error("宿主日志回调失败") })
        val gateWithBrokenSink = SafetyGate(auditJournal = brokenSinkJournal)
        for (tool in stopTools) {
            val decision = gateWithBrokenSink.evaluate(ToolCall(tool), context)
            val intent = assertNotNull(
                (decision as? GateDecision.Allow)?.intent,
                "宿主日志回调抛异常也不能拦住 $tool，实际：$decision",
            )
            assertEquals(tool, intent.tool)
        }
    }
}
