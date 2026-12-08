package dev.mibot.core.autonomy

import kotlin.math.hypot

/**
 * 确定性规划器（LLM 不可用或输出非法时的降级路径）。
 *
 * 它**不是**新算法：前沿目标来自导航门面 `FrontierExplorer`（FRONTIER-1，已用 A* 做过可达性判定）
 * 写进快照的 `map.frontierTarget`，位姿来自快照 `chassis.pose`/`map.pose`。这里只把它们
 * 组合成一条 `navigate_to_point` 提案，**不吸附不可达目标、不编造坐标**。
 *
 * 规则（顺序固定，纯函数，只读快照与历史，不接触执行器）：
 * 1. `stopLatched=true` → `Finish(STOP_LATCHED)`；
 * 2. 环境被阻塞 / 恢复状态 STUCK → `Act(stop_motion)`（停止是安全方向）；
 * 3. `armed=false` → `Finish(NOT_ARMED)`；`armed=null` 时只做只读动作，本轮直接 `Finish(ARM_UNKNOWN)`；
 * 4. 有可达前沿且未到位 → `navigate_to_point`；同一目标重复超过上限 → `Finish(FRONTIER_LOOP)`；
 *    到达当前前沿本身不结束整轮（快照可能还带着刚到达的目标），继续按 5/6 判断；
 * 5. 未观测完（`observedPct < 上限`）→ `start_exploration`；
 * 6. 已记录起点 → `return_home`；重复超过上限 → `Finish(HOME_LOOP)`；
 * 7. 都不满足 → `Finish(NO_DETERMINISTIC_PLAN)`。
 *
 * 快照里只有 `homeRecorded`，没有起点坐标，所以本规划器无法判定“已到家”；返航是否到达由
 * `NavigationController` 的 ReturnHome 流程负责，这里不猜坐标。
 *
 * 本类只产出 [PlanProposal]，仍须经过 [SafetyGate]；它不写 PWM / H 桥 / 串口。
 */
class DeterministicPlanner(
    private val config: DeterministicPlannerConfig = DeterministicPlannerConfig(),
) : Planner {

    override fun plan(snapshot: VehicleEnvironmentSnapshot, history: LoopHistory): PlanProposal {
        val chassis = snapshot.chassis
        val map = snapshot.map

        if (chassis.stopLatched == true) {
            return PlanProposal.Finish("STOP_LATCHED")
        }
        if (chassis.connected == false) {
            return PlanProposal.Finish("CHASSIS_DISCONNECTED")
        }
        if (map.blocked == true || map.recovery == "STUCK") {
            val repeats = history.repeatsOf(ActionToolRegistry.STOP)
            if (repeats >= config.maxRepeatSameTarget) return PlanProposal.Finish("STOP_REPEATED")
            return PlanProposal.Act(
                ToolCall(ActionToolRegistry.STOP),
                "环境阻塞/恢复 STUCK，先停止",
            )
        }
        when (chassis.armed) {
            false -> return PlanProposal.Finish("NOT_ARMED")
            null -> return PlanProposal.Finish("ARM_UNKNOWN")
            true -> Unit
        }

        val pose = chassis.pose ?: map.pose
        val frontier = map.frontierTarget
        if (frontier != null && pose != null) {
            val distanceM = hypot(frontier.xM - pose.xM, frontier.yM - pose.yM)
            if (distanceM > config.reachEpsilonM) {
                val args = mapOf<String, Any>("x" to frontier.xM, "y" to frontier.yM)
                // 同一个前沿的坐标每帧可能差最后几位，用容差计数而不是 Map 精确相等。
                val repeats = history.repeatsOfPoint(NAVIGATE_TO_POINT, frontier.xM, frontier.yM)
                if (repeats >= config.maxRepeatSameTarget) return PlanProposal.Finish("FRONTIER_LOOP")
                return PlanProposal.Act(
                    ToolCall(NAVIGATE_TO_POINT, args),
                    "前往可达前沿 (${fmt(frontier.xM)}, ${fmt(frontier.yM)})，距离 ${fmt(distanceM)} m",
                )
            }
            // 到达这一个前沿不等于探索结束：快照可能还带着刚到达的目标。这里不返回 Finish，
            // 继续按覆盖率/返航规则决定下一步（下一轮快照会给出下一个前沿）。
        }

        val observed = map.observedPct
        if (observed != null && observed < config.exploredThresholdPct) {
            val repeats = history.repeatsOf(ActionToolRegistry.START_EXPLORATION)
            if (repeats >= config.maxRepeatSameTarget) return PlanProposal.Finish("EXPLORE_LOOP")
            return PlanProposal.Act(
                ToolCall(ActionToolRegistry.START_EXPLORATION),
                "地图仅覆盖 ${fmt(observed)}%，开始前沿探索",
            )
        }
        if (map.homeRecorded == true) {
            val repeats = history.repeatsOf(ActionToolRegistry.RETURN_HOME)
            if (repeats >= config.maxRepeatSameTarget) return PlanProposal.Finish("HOME_LOOP")
            return PlanProposal.Act(ToolCall(ActionToolRegistry.RETURN_HOME), "地图已覆盖，回程")
        }
        return PlanProposal.Finish("NO_DETERMINISTIC_PLAN")
    }

    private fun fmt(value: Double): String = String.format(java.util.Locale.ROOT, "%.2f", value)

    companion object {
        /** 注册表里没有为它导出常量，这里固定字符串与 `ActionToolRegistry.defaultTools()` 一致。 */
        const val NAVIGATE_TO_POINT = "navigate_to_point"
    }
}

data class DeterministicPlannerConfig(
    /** 与前沿目标的距离小于该值即视为已到达，单位米。 */
    val reachEpsilonM: Double = 0.3,
    /** 同一工具/目标重复超过该次数即判定成环并结束。 */
    val maxRepeatSameTarget: Int = 2,
    /** 覆盖率低于该百分比（0..100）就判定地图未观测完、需要继续探索。 */
    val exploredThresholdPct: Double = 99.0,
) {
    init {
        require(reachEpsilonM.isFinite() && reachEpsilonM >= 0.0) { "reachEpsilonM 不能为负" }
        require(maxRepeatSameTarget >= 1) { "maxRepeatSameTarget 必须 ≥ 1" }
        require(exploredThresholdPct.isFinite() && exploredThresholdPct in 0.0..100.0) {
            "exploredThresholdPct 必须在 [0, 100]"
        }
    }
}
