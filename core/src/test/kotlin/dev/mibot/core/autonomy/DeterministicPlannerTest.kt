package dev.mibot.core.autonomy

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 确定性规划器（LLM 降级路径）：只从快照组合提案，不吸附不可达目标、不编造坐标、
 * 停止是安全方向、成环检测会结束。仍须经过 SafetyGate（这里顺带断言闸门会放行/拒绝）。
 */
class DeterministicPlannerTest {

    private fun snapshot(
        armed: Boolean? = true,
        stopLatched: Boolean? = false,
        frontier: Pair<Double, Double>? = null,
        pose: Pair<Double, Double>? = (0.0 to 0.0),
        observedPct: Double? = 12.0,
        homeRecorded: Boolean? = false,
        blocked: Boolean? = false,
        recovery: String? = "CLEAR",
        connected: Boolean? = true,
    ) = VehicleEnvironmentSnapshot(
        capturedAtMs = 0L,
        chassis = ChassisSnapshot(
            connected = connected, motionState = "IDLE", armed = armed, stopLatched = stopLatched,
            pose = pose?.let { PoseSnapshot(it.first, it.second, 0.0, "test") },
        ),
        map = MapSnapshot(
            status = "MAPPING",
            observedPct = observedPct,
            pathWaypoints = 0,
            homeRecorded = homeRecorded,
            frontierTarget = frontier?.let { PointSnapshot(it.first, it.second) },
            blocked = blocked,
            recovery = recovery,
        ),
    )

    @Test
    fun `STOP 锁存时直接结束`() {
        assertEquals(
            PlanProposal.Finish("STOP_LATCHED"),
            DeterministicPlanner().plan(snapshot(stopLatched = true), LoopHistory()),
        )
    }

    @Test
    fun `环境阻塞时先停止`() {
        val proposal = DeterministicPlanner().plan(snapshot(blocked = true), LoopHistory())
        assertTrue(proposal is PlanProposal.Act)
        assertEquals(ActionToolRegistry.STOP, (proposal as PlanProposal.Act).call.tool)
    }

    @Test
    fun `恢复状态 STUCK 时先停止`() {
        val proposal = DeterministicPlanner().plan(snapshot(recovery = "STUCK"), LoopHistory())
        assertEquals(ActionToolRegistry.STOP, (proposal as PlanProposal.Act).call.tool)
    }

    @Test
    fun `禁止自主调用的 stop_motion 仍可被闸门放行作为安全方向`() {
        val proposal = DeterministicPlanner().plan(snapshot(blocked = true), LoopHistory()) as PlanProposal.Act
        val gate = SafetyGate()
        val decision = gate.evaluate(
            proposal.call,
            GateContext(nowMs = 0L, armed = null, stopLatched = true, snapshot = snapshot(stopLatched = true)),
        )
        assertTrue(decision is GateDecision.Allow, "STOP 是安全方向，闸门永不因 armed/STOP 拒绝")
    }

    @Test
    fun `未授权时不产生运动提案`() {
        assertEquals(
            PlanProposal.Finish("NOT_ARMED"),
            DeterministicPlanner().plan(snapshot(armed = false), LoopHistory()),
        )
        assertEquals(
            PlanProposal.Finish("ARM_UNKNOWN"),
            DeterministicPlanner().plan(snapshot(armed = null), LoopHistory()),
        )
    }

    @Test
    fun `断开连接时不产生任何运动提案`() {
        // The planner already refuses latched and unarmed snapshots. A disconnected chassis is the
        // third safety state: it must not answer with a navigation/exploration/home motion proposal.
        val proposal = DeterministicPlanner().plan(
            snapshot(connected = false, frontier = 3.0 to 4.0, pose = 0.0 to 0.0, observedPct = 40.0),
            LoopHistory(),
        )
        assertTrue(proposal !is PlanProposal.Act,
            "断连时规划器不得提议运动，实际：$proposal")
    }

    @Test
    fun `有前沿且未到位时导航到该坐标原值`() {
        val proposal = DeterministicPlanner().plan(
            snapshot(frontier = 3.0 to 4.0, pose = 0.0 to 0.0), LoopHistory(),
        )
        assertTrue(proposal is PlanProposal.Act)
        val act = proposal as PlanProposal.Act
        assertEquals(DeterministicPlanner.NAVIGATE_TO_POINT, act.call.tool)
        assertEquals(3.0, act.call.args["x"])
        assertEquals(4.0, act.call.args["y"])
    }

    @Test
    fun `到达当前前沿不终止整轮 继续下一步探索规则`() {
        // B2-18：旧行为是到达快照里那一个前沿就 Finish(FRONTIER_REACHED)，整轮探索到此为止。
        // 到达一个前沿只说明这个目标走完了；覆盖率还低时应继续探索，而不是结束整个流程。
        val proposal = DeterministicPlanner().plan(
            snapshot(frontier = 0.1 to 0.0, pose = 0.0 to 0.0, observedPct = 40.0), LoopHistory(),
        )
        assertTrue(proposal is PlanProposal.Act)
        assertEquals(ActionToolRegistry.START_EXPLORATION, (proposal as PlanProposal.Act).call.tool)
        // 覆盖率已满且记过起点时，到达前沿后应进入返航，而不是悄悄结束。
        val home = DeterministicPlanner().plan(
            snapshot(frontier = 0.1 to 0.0, pose = 0.0 to 0.0, observedPct = 100.0, homeRecorded = true),
            LoopHistory(),
        )
        assertEquals(ActionToolRegistry.RETURN_HOME, (home as PlanProposal.Act).call.tool)
    }

    @Test
    fun `同一前沿重复超过上限时判成环结束`() {
        val action = PlanStep(0, DeterministicPlanner.NAVIGATE_TO_POINT, mapOf("x" to 3.0, "y" to 4.0), "", 0L)
        val history = LoopHistory(actions = listOf(action, action))
        assertEquals(
            PlanProposal.Finish("FRONTIER_LOOP"),
            DeterministicPlanner(DeterministicPlannerConfig(maxRepeatSameTarget = 2))
                .plan(snapshot(frontier = 3.0 to 4.0), history),
        )
    }

    @Test
    fun `成环检测容忍浮点抖动`() {
        // 同一个前沿在相邻快照里可能只差最后几位；精确 Map 相等会让它永远数不到重复。
        val action = PlanStep(0, DeterministicPlanner.NAVIGATE_TO_POINT, mapOf("x" to 2.998_8, "y" to 4.000_2), "", 0L)
        val history = LoopHistory(actions = listOf(action, action))
        assertEquals(
            PlanProposal.Finish("FRONTIER_LOOP"),
            DeterministicPlanner(DeterministicPlannerConfig(maxRepeatSameTarget = 2))
                .plan(snapshot(frontier = 2.999_1 to 3.999_9), history),
        )
    }

    @Test
    fun `未观测完时开始探索`() {
        val proposal = DeterministicPlanner().plan(snapshot(observedPct = 40.0), LoopHistory())
        assertTrue(proposal is PlanProposal.Act)
        assertEquals(ActionToolRegistry.START_EXPLORATION, (proposal as PlanProposal.Act).call.tool)
    }

    @Test
    fun `已观测完且记录起点时回程`() {
        val proposal = DeterministicPlanner().plan(
            snapshot(observedPct = 100.0, homeRecorded = true), LoopHistory(),
        )
        assertTrue(proposal is PlanProposal.Act)
        assertEquals(ActionToolRegistry.RETURN_HOME, (proposal as PlanProposal.Act).call.tool)
    }

    @Test
    fun `什么都不满足时结束`() {
        assertEquals(
            PlanProposal.Finish("NO_DETERMINISTIC_PLAN"),
            DeterministicPlanner().plan(snapshot(observedPct = null, homeRecorded = false), LoopHistory()),
        )
    }

    @Test
    fun `没有位姿时不编造前沿坐标`() {
        assertEquals(
            PlanProposal.Finish("NO_DETERMINISTIC_PLAN"),
            DeterministicPlanner().plan(
                snapshot(frontier = 3.0 to 4.0, pose = null, observedPct = null, homeRecorded = false),
                LoopHistory(),
            ),
        )
    }
}
