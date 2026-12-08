package dev.mibot.core

import dev.mibot.core.brain.BrainDecision
import dev.mibot.core.brain.BrainProvider
import dev.mibot.core.brain.BrainRequest
import dev.mibot.core.brain.BrainResult
import dev.mibot.core.rules.RuleEngine
import dev.mibot.core.skills.Skill

/**
 * **测试专用**的有界动作文法"假模型"。
 *
 * 背景：canonical 单一管线（D-20261128-07）删掉了 `RobotRuntime.submit()` 里的规则召回与停词硬线，
 * 用户的话只交给 Brain 理解。本文件里那些以"任务轴 / STOP / 计时 / 失败分支"为被测对象的测试，
 * 仍然希望用"前进 20 厘米"这样自然的输入驱动同一个动作序列，于是显式装一个 fixture provider。
 *
 * 它**不是**第二条生产理解路径：
 * - 生产 provider（local-llama / inai-cloud / product-fixture）自己解码 canonical JSON，不经过这里；
 * - 这里做的只是把 [RuleEngine] 的判定包装成一次 [BrainProvider] 决策，Runtime 侧照旧走
 *   validatePlan → 队列 → executeCurrent，没有任何特权。
 *
 * 多步结果用既有 `intent = "canonical_sequence"` 声明（Runtime 只认这一种整份计划的声明），
 * 单步保持 `next_step`，于是两条路径与改动前的规则通道行为一致。
 */
class TextPlanBrain(private val rules: RuleEngine = RuleEngine()) : BrainProvider {
    override val name = "text-plan-fixture"
    override val modelName: String? = null

    override suspend fun infer(request: BrainRequest): BrainResult {
        val decision = nextDecision(request)
        return BrainResult(decision.intent, decision.validationPlan, confidence = decision.confidence,
            clarificationNeeded = decision.clarificationNeeded, reasonSummary = decision.reasonSummary)
    }

    override suspend fun nextDecision(request: BrainRequest): BrainDecision {
        // canonical 的"一次决策一轮"：已经执行过一步就不要重复提案。
        if (request.step > 0) return BrainDecision(complete = true, confidence = 1.0, reasonSummary = "goal_complete")
        val match = rules.match(request.userInput, request.world)
            ?: return BrainDecision(complete = true, confidence = 1.0, reasonSummary = "fixture_no_match",
                intent = "fixture_no_match")
        val plan = match.skills
        if (plan.any { it == Skill.Stop }) return BrainDecision(nextAction = Skill.Stop, confidence = 1.0,
            validationPlan = plan, reasonSummary = "fixture_stop", intent = "stop")
        // 与旧的规则通道一致：命中的动作按"整份计划"交付（单步也是 1 步计划），于是任务轴上
        // 有 stepId/stepTotal，STOP 说得出取消的是哪一步。
        return BrainDecision(nextAction = plan.first(), confidence = 1.0, validationPlan = plan,
            reasonSummary = "sequence:${plan.size}", intent = "canonical_sequence")
    }
}
