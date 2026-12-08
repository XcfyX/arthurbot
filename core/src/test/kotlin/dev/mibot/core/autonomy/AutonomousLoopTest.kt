package dev.mibot.core.autonomy

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 自主循环单测：Mock 规划器 + 回放快照跑通 Sense→Plan→Act→Observe，
 * 以及步数上限、停滞、人工接管、闸门拒绝、执行失败回滚。
 * 全程不接设备、不接 LLM。
 */
class AutonomousLoopTest {

    private class RecordingExecutor(private val failOnCall: Int? = null) : ActionExecutor {
        val calls = mutableListOf<ExecutionIntent>()

        override fun execute(intent: ExecutionIntent): ExecutionReceipt {
            calls += intent
            val failed = calls.size == failOnCall
            return if (failed) ExecutionReceipt(false, "executor boom", 0L) else ExecutionReceipt(true, "ok", 0L)
        }
    }

    private class CountingControl(private val state: (Int) -> LoopControlState) : LoopControl {
        var reads = 0
        override fun control(atMs: Long): LoopControlState = state(++reads)
    }

    private fun snapshot(
        poseX: Double,
        status: String = "MAPPING",
        coverage: Double = 10.0,
        connected: Boolean = true,
    ) = VehicleEnvironmentSnapshot(
        capturedAtMs = 0L,
        chassis = ChassisSnapshot(
            connected = connected, motionState = "MOVING", armed = true, stopLatched = false,
            pose = PoseSnapshot(poseX, 0.0, 0.0, "test"),
        ),
        map = MapSnapshot(
            status = status, observedPct = coverage, pathWaypoints = 0,
            homeRecorded = true, recovery = "CLEAR", blocked = false,
        ),
    )

    private val armed = LoopControlState(armed = true)

    private fun loop(
        environment: EnvironmentSource,
        planner: Planner,
        executor: ActionExecutor,
        control: LoopControl,
        config: AutonomousLoopConfig = AutonomousLoopConfig(),
        clock: LoopClock = LoopClock { 0L },
    ) = AutonomousLoop(environment, planner, SafetyGate(), executor, control, clock, config)

    private fun move(metres: Double) =
        PlanProposal.Act(ToolCall(ActionToolRegistry.MOVE, mapOf("distance_m" to metres)), "前进 $metres m")

    private fun turn(deg: Double) =
        PlanProposal.Act(ToolCall(ActionToolRegistry.TURN, mapOf("angle_deg" to deg)), "转向 $deg°")

    @Test
    fun `Mock 规划器跑通 Sense Plan Act Observe 且每步都过闸门`() {
        val environment = ReplayEnvironmentSource(listOf(snapshot(0.0), snapshot(0.4), snapshot(0.8)))
        val planner = ScriptedPlanner(listOf(move(0.5), turn(45.0), PlanProposal.Finish("ARRIVED")))
        val executor = RecordingExecutor()
        val report = loop(environment, planner, executor, CountingControl { armed }).run()

        assertEquals(LoopOutcome.COMPLETED, report.outcome)
        assertEquals(2, report.steps.size)
        assertEquals(3, report.observations, "每一步的 sense 是上一步 act 之后的 observe")
        assertEquals(3, environment.senseCount)
        assertEquals(listOf(ActionToolRegistry.MOVE, ActionToolRegistry.TURN), executor.calls.map { it.tool })
        assertTrue(report.steps.all { it.gate.startsWith("ALLOW") && it.receipt?.ok == true })
        assertTrue(report.steps.all { it.intent != null })
        assertNull(report.rollback)
    }

    @Test
    fun `闸门拒绝时一次执行都不发生`() {
        val environment = ReplayEnvironmentSource(listOf(snapshot(0.0)))
        val executor = RecordingExecutor()
        val report = loop(
            environment,
            ScriptedPlanner(listOf(move(0.5))),
            executor,
            CountingControl { LoopControlState(armed = false) },
        ).run()

        assertEquals(LoopOutcome.GATE_REJECTED, report.outcome)
        assertTrue(report.reason.contains("NOT_ARMED"), report.reason)
        assertEquals(1, report.steps.size)
        assertEquals(GateErrorCode.NOT_ARMED, report.steps.single().gateCode)
        assertTrue(executor.calls.isEmpty(), "被拒绝时绝不能下发任何运动指令")
        assertNull(report.rollback, "没有任何动作成功执行，不需要回滚")
    }

    @Test
    fun `执行中途失去授权会中止并回滚 STOP`() {
        val environment = ReplayEnvironmentSource(listOf(snapshot(0.0), snapshot(0.4), snapshot(0.8)))
        val executor = RecordingExecutor()
        val report = loop(
            environment,
            ScriptedPlanner(listOf(move(0.3), move(0.3), PlanProposal.Finish("DONE"))),
            executor,
            CountingControl { reads ->
                if (reads <= 2) armed else armed.copy(armed = false)
            },
        ).run()

        assertEquals(LoopOutcome.GATE_REJECTED, report.outcome)
        assertEquals(GateErrorCode.NOT_ARMED, report.steps.last().gateCode)
        assertEquals(listOf(ActionToolRegistry.MOVE, ActionToolRegistry.STOP), executor.calls.map { it.tool })
        val rollback = assertNotNull(report.rollback)
        assertTrue(rollback.ok)
        assertNull(report.rollbackNote)
    }

    @Test
    fun `人工接管立即打断且 AI 不再下发任何指令`() {
        val environment = ReplayEnvironmentSource(listOf(snapshot(0.0), snapshot(0.4), snapshot(0.8)))
        val executor = RecordingExecutor()
        val report = loop(
            environment,
            ScriptedPlanner(listOf(move(0.3), move(0.3), PlanProposal.Finish("DONE"))),
            executor,
            CountingControl { reads ->
                if (reads <= 2) armed else armed.copy(manualOverride = true)
            },
        ).run()

        assertEquals(LoopOutcome.MANUAL_TAKEOVER, report.outcome)
        assertEquals(listOf(ActionToolRegistry.MOVE), executor.calls.map { it.tool }, "人工接管后不得再有动作或回滚")
        assertNull(report.rollback)
        assertNull(report.rollbackNote)
    }

    @Test
    fun `环境连续不变触发停滞检测并回滚`() {
        val environment = ReplayEnvironmentSource(listOf(snapshot(0.0)))
        val executor = RecordingExecutor()
        val report = loop(
            environment,
            ScriptedPlanner(listOf(move(0.1)), repeatLast = true),
            executor,
            CountingControl { armed },
            config = AutonomousLoopConfig(stallSteps = 2),
        ).run()

        assertEquals(LoopOutcome.STALLED, report.outcome)
        assertEquals(2, report.steps.size, "第 3 步在规划前就判定停滞")
        assertEquals(listOf(ActionToolRegistry.MOVE, ActionToolRegistry.MOVE, ActionToolRegistry.STOP),
            executor.calls.map { it.tool })
        assertTrue(assertNotNull(report.rollback).ok)
    }

    @Test
    fun `步数上限中止并回滚`() {
        val environment = ReplayEnvironmentSource(listOf(snapshot(0.0), snapshot(0.5), snapshot(1.0)))
        val executor = RecordingExecutor()
        val report = loop(
            environment,
            ScriptedPlanner(listOf(move(0.2)), repeatLast = true),
            executor,
            CountingControl { armed },
            config = AutonomousLoopConfig(maxSteps = 2),
        ).run()

        assertEquals(LoopOutcome.STEP_LIMIT, report.outcome)
        assertEquals(2, report.observations)
        assertEquals(listOf(ActionToolRegistry.MOVE, ActionToolRegistry.MOVE, ActionToolRegistry.STOP),
            executor.calls.map { it.tool })
        assertTrue(assertNotNull(report.rollback).ok)
    }

    @Test
    fun `执行器失败触发回滚`() {
        val environment = ReplayEnvironmentSource(listOf(snapshot(0.0), snapshot(0.5)))
        val executor = RecordingExecutor(failOnCall = 1)
        val report = loop(
            environment,
            ScriptedPlanner(listOf(move(0.3), PlanProposal.Finish("DONE"))),
            executor,
            CountingControl { armed },
        ).run()

        assertEquals(LoopOutcome.EXECUTOR_FAILED, report.outcome)
        assertEquals(listOf(ActionToolRegistry.MOVE, ActionToolRegistry.STOP), executor.calls.map { it.tool })
        assertTrue(assertNotNull(report.rollback).ok)
        assertEquals(false, report.steps.single().receipt?.ok)
    }

    @Test
    fun `规划器异常中止循环`() {
        val environment = ReplayEnvironmentSource(listOf(snapshot(0.0)))
        val executor = RecordingExecutor()
        val planner = Planner { _, _ -> throw IllegalStateException("planner boom") }
        val report = loop(environment, planner, executor, CountingControl { armed }).run()

        assertEquals(LoopOutcome.PLANNER_ERROR, report.outcome)
        assertTrue(report.reason.contains("planner boom"))
        assertTrue(executor.calls.isEmpty())
        assertNull(report.rollback, "还没有执行过任何动作，不回滚")
    }

    @Test
    fun `过期快照在规划前就被拒绝`() {
        val environment = EnvironmentSource { VehicleEnvironmentSnapshot(capturedAtMs = 0L) }
        val executor = RecordingExecutor()
        val report = loop(
            environment,
            ScriptedPlanner(listOf(move(0.3))),
            executor,
            CountingControl { armed },
            clock = LoopClock { 10_000L },
        ).run()

        assertEquals(LoopOutcome.SENSE_STALE, report.outcome)
        assertTrue(executor.calls.isEmpty())
        assertEquals(0, report.observations, "过期快照不计入有效观测")
    }

    @Test
    fun `STOP 锁存中止循环且不回滚`() {
        val environment = ReplayEnvironmentSource(listOf(snapshot(0.0), snapshot(0.4)))
        val executor = RecordingExecutor()
        val report = loop(
            environment,
            ScriptedPlanner(listOf(move(0.3), move(0.3))),
            executor,
            CountingControl { reads -> if (reads <= 2) armed else armed.copy(stopLatched = true) },
        ).run()

        assertEquals(LoopOutcome.STOP_LATCHED, report.outcome)
        assertEquals(listOf(ActionToolRegistry.MOVE), executor.calls.map { it.tool })
        assertNull(report.rollback)
    }

    @Test
    fun `锁存 未ARM 断连三态都不放行运动提案`() {
        fun run(control: LoopControlState, connected: Boolean): Pair<LoopReport, RecordingExecutor> {
            val executor = RecordingExecutor()
            val report = loop(
                ReplayEnvironmentSource(listOf(snapshot(0.0, connected = connected))),
                ScriptedPlanner(listOf(move(0.5))),
                executor,
                CountingControl { control },
            ).run()
            return report to executor
        }

        val (latched, latchedExecutor) = run(armed.copy(stopLatched = true), connected = true)
        assertEquals(LoopOutcome.STOP_LATCHED, latched.outcome)
        assertTrue(latchedExecutor.calls.isEmpty(), "STOP 锁存时不得下发运动")

        val (unarmed, unarmedExecutor) = run(LoopControlState(armed = false), connected = true)
        assertEquals(LoopOutcome.GATE_REJECTED, unarmed.outcome)
        assertEquals(GateErrorCode.NOT_ARMED, unarmed.steps.single().gateCode)
        assertTrue(unarmedExecutor.calls.isEmpty(), "未 ARM 时不得下发运动")

        val (disconnected, disconnectedExecutor) = run(armed, connected = false)
        assertTrue(disconnectedExecutor.calls.isEmpty(),
            "断连时闸门必须拦截运动提案；实际 outcome=${disconnected.outcome}, " +
                "calls=${disconnectedExecutor.calls.map { it.tool }}")
    }

    @Test
    fun `截止时间到期时闸门拒绝并中止`() {
        val environment = ReplayEnvironmentSource(listOf(snapshot(0.0)))
        val executor = RecordingExecutor()
        val report = loop(
            environment,
            ScriptedPlanner(listOf(move(0.3))),
            executor,
            CountingControl { LoopControlState(armed = true, deadlineMs = 0L) },
        ).run()

        assertEquals(LoopOutcome.GATE_REJECTED, report.outcome)
        assertEquals(GateErrorCode.DEADLINE_EXPIRED, report.steps.single().gateCode)
        assertTrue(executor.calls.isEmpty())
        assertNull(report.rollback)
    }

    @Test
    fun `规划器主动拒绝时不再执行动作`() {
        val environment = ReplayEnvironmentSource(listOf(snapshot(0.0)))
        val executor = RecordingExecutor()
        val report = loop(
            environment,
            ScriptedPlanner(listOf(PlanProposal.Refuse("NO_ROUTE"))),
            executor,
            CountingControl { armed },
        ).run()

        assertEquals(LoopOutcome.PLANNER_REFUSED, report.outcome)
        assertTrue(executor.calls.isEmpty())
    }

    @Test
    fun `步迹记录每一步的签名与闸门结果`() {
        val environment = ReplayEnvironmentSource(listOf(snapshot(0.0), snapshot(0.4)))
        val executor = RecordingExecutor()
        val report = loop(
            environment,
            ScriptedPlanner(listOf(move(0.2), PlanProposal.Finish("DONE"))),
            executor,
            CountingControl { armed },
        ).run()

        assertEquals(1, report.steps.size)
        val trace = report.steps.single()
        assertEquals("ALLOW:${ActionToolRegistry.MOVE}", trace.gate)
        assertEquals(0, trace.stallCount)
        assertTrue(trace.signature.contains("MOVING"))
        assertTrue(trace.atMs >= report.startedAtMs && trace.atMs <= report.endedAtMs)
    }

    @Test
    fun `能补救的闸门拒绝作为反馈写进历史并继续下一步`() {
        val seen = mutableListOf<List<GateErrorCode>>()
        val planner = Planner { _, history ->
            seen += history.rejections
            when {
                history.actions.isNotEmpty() -> PlanProposal.Finish("DONE")
                history.rejections.isEmpty() -> PlanProposal.Act(ToolCall(ActionToolRegistry.MOVE, mapOf("distance_m" to 5.0)), "参数越界")
                else -> PlanProposal.Act(ToolCall(ActionToolRegistry.MOVE, mapOf("distance_m" to 0.2)), "改小距离")
            }
        }
        val executor = RecordingExecutor()
        val report = loop(
            ReplayEnvironmentSource(listOf(snapshot(0.0), snapshot(0.4))),
            planner,
            executor,
            CountingControl { armed },
        ).run()

        assertEquals(LoopOutcome.COMPLETED, report.outcome)
        assertEquals(listOf(ActionToolRegistry.MOVE), executor.calls.map { it.tool })
        assertEquals(GateErrorCode.PARAM_OUT_OF_RANGE, report.steps.first().gateCode)
        assertEquals("ALLOW:${ActionToolRegistry.MOVE}", report.steps.last().gate)
        assertEquals(emptyList(), seen.first())
        assertEquals(listOf(GateErrorCode.PARAM_OUT_OF_RANGE), seen[1], "规划器必须看到上一次拒绝")
    }

    @Test
    fun `可补救的拒绝连续超过上限仍会结束`() {
        val executor = RecordingExecutor()
        val report = loop(
            ReplayEnvironmentSource(listOf(snapshot(0.0))),
            ScriptedPlanner(
                listOf(PlanProposal.Act(ToolCall(ActionToolRegistry.MOVE, mapOf("distance_m" to 5.0)))),
                repeatLast = true,
            ),
            executor,
            CountingControl { armed },
            config = AutonomousLoopConfig(stallSteps = 10, maxRejections = 2),
        ).run()

        assertEquals(LoopOutcome.GATE_REJECTED, report.outcome)
        assertEquals(2, report.steps.size)
        assertTrue(executor.calls.isEmpty())
        assertNull(report.rollback)
    }

    @Test
    fun `终态拒绝立即结束而不再规划`() {
        val planner = ScriptedPlanner(listOf(move(0.3), move(0.3)), repeatLast = true)
        val executor = RecordingExecutor()
        val report = loop(
            ReplayEnvironmentSource(listOf(snapshot(0.0))),
            planner,
            executor,
            CountingControl { LoopControlState(armed = false) },
        ).run()

        assertEquals(LoopOutcome.GATE_REJECTED, report.outcome)
        assertEquals(1, planner.calls.size, "NOT_ARMED 是终态：不再给规划器第二次机会")
        assertEquals(1, report.steps.size)
    }

    @Test
    fun `规划耗时超过快照有效期时执行前重新 Sense 而不是 ENVIRONMENT_STALE`() {
        var now = 0L
        val planner = Planner { _, history ->
            if (history.actions.isEmpty() && history.rejections.isEmpty()) {
                now += 5_000L // 云端规划耗时
                move(0.3)
            } else PlanProposal.Finish("DONE")
        }
        val executor = RecordingExecutor()
        val environment = ReplayEnvironmentSource(listOf(snapshot(0.0)))
        val report = loop(
            environment, planner, executor, CountingControl { armed },
            clock = LoopClock { now },
        ).run()

        assertEquals(LoopOutcome.COMPLETED, report.outcome)
        assertEquals(listOf(ActionToolRegistry.MOVE), executor.calls.map { it.tool })
        assertTrue(environment.senseCount >= 2, "执行前必须重新取一次快照")
    }

    @Test
    fun `进度签名忽略时间戳但区分子厘米级位姿变化`() {
        val a = snapshot(0.00)
        val b = snapshot(0.00)
        val c = snapshot(0.06)
        assertEquals(progressSignature(a), progressSignature(b), "同一状态必须同签名（时间戳不参与）")
        assertTrue(progressSignature(a) != progressSignature(c), "位移超过 5 cm 必须被识别为进度")
    }

    @Test
    fun `默认配置固定为 20 步 3 步停滞 STOP 回滚`() {
        // A spec pin, not a behaviour test: the constructor's `require` already rejects a value below 1, so
        // asserting ">= 1" here would only restate the guard. What is worth pinning is the shipped default.
        val config = AutonomousLoopConfig()
        assertEquals(20, config.maxSteps)
        assertEquals(3, config.stallSteps)
        assertEquals(2_000L, config.maxSenseAgeMs)
        assertEquals(ActionToolRegistry.STOP, config.rollbackTool)
    }
}
