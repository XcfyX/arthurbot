package dev.mibot.core.brain

import dev.mibot.core.skills.Skill
import dev.mibot.core.skills.SkillResult
import dev.mibot.core.state.WorldState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeout
import kotlin.math.PI

data class CompletedSkillResult(val skill: Skill, val outcome: SkillResult)
data class BrainRequest(val userInput: String, val world: WorldState, val recentMemory: List<String>, val availableSkills: List<String> = listOf("stop", "move", "rotate", "speak", "wait", "report_battery", "inspect", "look_direction", "go_to", "approach", "back_away", "rotate_to", "search", "explore", "follow"), val boundaries: String = "Indoor simulated body. Camera observations may be unavailable. Navigation only uses known explicitly simulated locations, never image boxes as metres. No arm, grasping, stairs, SLAM or physical navigation. Never invent observations or completed actions. Distances SI, <=1m; rotations <=pi; no PWM.", val completedSkillResults: List<CompletedSkillResult> = emptyList(), val step: Int = 0, val semanticTurnId: Long? = null, val trigger: String = "USER") {
    companion object {
        /**
         * canonical v1.2: what woke the Brain this turn. USER = a human spoke; the other four are
         * system-injected turns (idle exploration drive, a perception change, a safety event, a skill
         * result coming back). Defaults to USER so every existing call site is unchanged.
         */
        val TRIGGERS = setOf("USER", "IDLE", "PERCEPTION", "SAFETY", "TOOL_RESULT")
    }
}
data class BrainResult(val intent: String, val suggestedSkills: List<Skill> = emptyList(), val speech: String = "", val confidence: Double = 0.0, val clarificationNeeded: Boolean = false, val needsAdvancedBrain: Boolean = false, val reasonSummary: String? = null, val feedback: dev.mibot.core.state.BrainFeedback? = null)
/** Product contract: propose one action using current observations and actual completed results. */
data class BrainDecision(val nextAction: Skill? = null, val complete: Boolean = false,
    val clarificationNeeded: Boolean = false, val confidence: Double = 0.0,
    val reasonSummary: String = "", val intent: String = "next_action", val needsAdvancedBrain: Boolean = false,
    // Preserve whole-plan safety for legacy providers before executing even their first action.
    val validationPlan: List<Skill> = listOfNotNull(nextAction), val feedback: dev.mibot.core.state.BrainFeedback? = null)
interface BrainProvider {
    val name: String
    val modelName: String?
    /**
     * True when this provider's answers are canonical JSON that [CanonicalSequenceJson] decodes (the runtime
     * model, the cloud model and the offline fixtures). The Runtime uses it instead of matching provider
     * *names*: a production provider name that was missing from a hard-coded list used to silently skip the
     * canonical channel while looking perfectly healthy.
     */
    val speaksCanonical: Boolean get() = false
    suspend fun infer(request: BrainRequest): BrainResult
    suspend fun nextDecision(request: BrainRequest): BrainDecision {
        val result = infer(request)
        return BrainDecision(if (result.suggestedSkills.any { it == Skill.Stop }) Skill.Stop else result.suggestedSkills.getOrNull(request.step),
            complete = !result.clarificationNeeded && request.step >= result.suggestedSkills.size,
            clarificationNeeded = result.clarificationNeeded, confidence = result.confidence,
            reasonSummary = result.reasonSummary.orEmpty().take(160), intent = result.intent,
            needsAdvancedBrain = result.needsAdvancedBrain, validationPlan = result.suggestedSkills, feedback = result.feedback)
    }
}
class MockBrainProvider : BrainProvider {
    override val name = "mock"
    override val modelName = "deterministic semantic simulation"
    override suspend fun infer(request: BrainRequest): BrainResult = when {
        request.userInput.contains("转过去") || request.userInput.contains("后面看看") -> BrainResult("look_behind", listOf(Skill.LookDirection(PI), Skill.Inspect), confidence = 1.0)
        request.userInput.contains("看看") || request.userInput.contains("观察") -> BrainResult("inspect", listOf(Skill.Inspect), confidence = 1.0)
        request.userInput.contains("你好") -> BrainResult("greeting", listOf(Skill.Speak("你好，我是 MiBot。我已经醒了，身体目前处于模拟模式。")), confidence = 1.0)
        request.userInput.contains("门口") -> BrainResult("planning_unavailable", needsAdvancedBrain = true, clarificationNeeded = true)
        else -> BrainResult("clarify", clarificationNeeded = true)
    }
}
class AdvancedBrainProvider : BrainProvider {
    override val name = "advanced-mock"
    override val modelName: String? = null
    override suspend fun infer(request: BrainRequest) = BrainResult("unsupported_planning", listOf(Skill.Speak("我目前还没有定位和导航能力，不能可靠地完成这个多步任务。")), confidence = 1.0)
}
data class RoutedBrainResult(val result: BrainResult, val provider: String, val model: String?, val advancedUsed: Boolean, val unavailable: Boolean = false, val failureReason: String? = null)
/**
 * [canonical] is the provider's own [BrainProvider.speaksCanonical] answer: the Runtime decides whether the
 * canonical single-action path applies from the capability, not from a hard-coded name list.
 */
data class RoutedBrainDecision(val decision: BrainDecision, val provider: String, val model: String?, val advancedUsed: Boolean, val unavailable: Boolean = false, val failureReason: String? = null, val canonical: Boolean = false)
class BrainRouter(var local: BrainProvider = MockBrainProvider(), private val advanced: BrainProvider = AdvancedBrainProvider(), private val timeoutMs: Long = 8_000) {
    suspend fun next(request: BrainRequest): RoutedBrainDecision {
        val provider = local
        try {
            var decision = withTimeout(timeoutMs) { provider.nextDecision(request) }
            require(decision.confidence.isFinite() && decision.confidence in 0.0..1.0)
            val selected = if (decision.needsAdvancedBrain && decision.nextAction != Skill.Stop && decision.validationPlan.none { it == Skill.Stop }) advanced else provider
            if (selected === advanced) {
                decision = withTimeout(timeoutMs) { advanced.nextDecision(request) }
                require(decision.confidence.isFinite() && decision.confidence in 0.0..1.0)
            }
            require(decision.reasonSummary.length <= 160 && !(decision.complete && decision.nextAction != null))
            require(!decision.clarificationNeeded || decision.nextAction == null || decision.nextAction == Skill.Stop)
            decision.feedback?.let {
                require(it.text.length <= 1000 && decision.nextAction == null && decision.validationPlan.isEmpty() && decision.complete && !decision.needsAdvancedBrain)
            }
            return RoutedBrainDecision(decision, selected.name, selected.modelName, selected === advanced,
                canonical = selected.speaksCanonical)
        } catch (e: kotlinx.coroutines.TimeoutCancellationException) { return unavailableDecision(provider, "timeout") }
        catch (e: CancellationException) { throw e }
        catch (e: Exception) { return unavailableDecision(provider, "provider_error:${e.javaClass.simpleName}") }
    }
    /**
     * The local, model-free answer when the Brain cannot answer at all.
     *
     * It proposes nothing: no Skill, no plan, no motion. The Runtime then applies its own local no-model
     * policy (hold still, report) — a deterministic grammar is deliberately **not** a second understanding
     * path (D-20261128-07: language understanding is the LLM's job; the safety floor is release-to-stop,
     * watchdog, e-stop and the firmware guard).
     */
    private fun unavailableDecision(provider: BrainProvider, reason: String) = RoutedBrainDecision(
        BrainDecision(complete = true, confidence = 1.0, reasonSummary = "unavailable", intent = "unavailable"),
        provider.name, provider.modelName, false, true, reason)
    suspend fun route(request: BrainRequest): RoutedBrainResult {
        val provider = local
        try {
            val localResult = withTimeout(timeoutMs) { provider.infer(request) }
            if (!localResult.confidence.isFinite() || localResult.confidence !in 0.0..1.0) error("Invalid confidence")
            if (localResult.needsAdvancedBrain) {
                val advancedResult = withTimeout(timeoutMs) { advanced.infer(request) }
                if (!advancedResult.confidence.isFinite() || advancedResult.confidence !in 0.0..1.0) error("Invalid advanced confidence")
                return RoutedBrainResult(advancedResult, advanced.name, advanced.modelName, true)
            }
            return RoutedBrainResult(localResult, provider.name, provider.modelName, false)
        } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
            return unavailable(provider, "timeout")
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { return unavailable(provider, "provider_error:${e.javaClass.simpleName}:${e.cause?.javaClass?.simpleName.orEmpty()}") }
    }
    private fun unavailable(provider: BrainProvider, reason: String) = RoutedBrainResult(BrainResult("unavailable", listOf(Skill.Speak("语义大脑暂时不可用；本轮未执行任何动作。")), confidence = 1.0), provider.name, provider.modelName, false, true, reason)
}
