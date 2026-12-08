package dev.mibot.core.autonomy

/**
 * 本轮 Phase 3 骨架的 Mock 规划器 / 回放数据源。
 *
 * 它们**不接真 LLM、不接设备**：规划器按脚本吐动作，环境源按固定快照序列回放。
 * 单测用它跑通 Sense→Plan→Act→Observe；替换成真模型时只需实现 [Planner]，循环本身不改。
 */
class ScriptedPlanner(
    private val proposals: List<PlanProposal>,
    /** 脚本耗尽后是否重复最后一个动作（用于构造步数上限/停滞场景）。 */
    private val repeatLast: Boolean = false,
) : Planner {
    private var index = 0
    private val issued = mutableListOf<PlanProposal>()

    /** 规划器实际给出的提案序列，测试用于断言调用次数。 */
    val calls: List<PlanProposal> get() = issued.toList()

    override fun plan(snapshot: VehicleEnvironmentSnapshot, history: LoopHistory): PlanProposal {
        val proposal = when {
            index < proposals.size -> proposals[index++]
            repeatLast -> proposals.lastOrNull() ?: PlanProposal.Finish("EMPTY_SCRIPT")
            else -> PlanProposal.Finish("SCRIPT_EXHAUSTED")
        }
        issued += proposal
        return proposal
    }
}

/**
 * 固定快照序列的回放源；每次 sense 把快照的 `capturedAtMs` 改成当前时刻，
 * 以便模拟「这一步刚观测到」。耗尽后重复最后一帧。**仅用于测试与彩排**。
 */
class ReplayEnvironmentSource(
    private val snapshots: List<VehicleEnvironmentSnapshot>,
) : EnvironmentSource {
    init {
        require(snapshots.isNotEmpty()) { "回放序列不能为空" }
    }

    private var index = 0

    /** 已经被回放的总帧数。 */
    val senseCount: Int get() = index

    override fun sense(atMs: Long): VehicleEnvironmentSnapshot {
        val base = snapshots[minOf(index, snapshots.size - 1)]
        index++
        return base.copy(capturedAtMs = atMs)
    }
}

/** 直接按一步走完的简单规划器，便于示例与冒烟测试。 */
class SingleActionPlanner(
    private val call: ToolCall,
    private val rationale: String = "single action",
) : Planner {
    private var done = false

    override fun plan(snapshot: VehicleEnvironmentSnapshot, history: LoopHistory): PlanProposal {
        if (done) return PlanProposal.Finish("SINGLE_ACTION_DONE")
        done = true
        return PlanProposal.Act(call, rationale)
    }
}
