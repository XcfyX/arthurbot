package dev.mibot.core.brain

import dev.mibot.core.skills.Skill
import dev.mibot.core.state.BrainFeedback
import dev.mibot.core.state.BrainFeedbackMode
import dev.mibot.core.state.WorldState
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/**
 * Canonical **v1.1** provider: the same frozen prompt and payload as [ProductBrainProvider], read through
 * [CanonicalSequenceContract] so one answer may carry an ordered multi-step plan.
 *
 * ## Two channels, and who may use which
 *
 * - [nextPlan] is the protocol view: the whole ordered `List<Skill>`, one terminal answer, or one refusal.
 *   A caller that wants "what does this answer mean" and nothing else uses this.
 * - [nextDecision] is the [BrainProvider] view. A multi-step answer is handed over here as an explicit
 *   **claim**: `validationPlan` = every step, `intent = "canonical_sequence"`, `nextAction` = the first step.
 *   The claim is what selects the Runtime's sequence path ([dev.mibot.core.behavior.RobotRuntime.orderedPlan]
 *   requires `intent == "canonical_sequence"` and more than one step); a Runtime that does not understand the
 *   claim sees a legal single action, never a silently truncated plan. A one-step answer makes no claim and
 *   keeps v1's `intent = "canonical_act"`, so v1 turns are untouched.
 *
 * Neither channel executes anything: no body, controller, STOP latch or epoch is reachable, and every step is
 * still validated by the Runtime's own SafetyValidator and gates when it is actually dispatched.
 *
 * ## v1.1 is off unless the caller turns it on
 *
 * [sequences] defaults to [CanonicalSequenceContract.DEFAULT], the v1-only reader. **Enabling v1.1 is the
 * composition root's explicit decision**: it must pass [CanonicalSequenceContract.V11], and only after it has
 * confirmed that the model on the other side was actually served the v1.1 prompt and grammar. A `steps`
 * payload arriving while the default is in force is refused (`V11_DISABLED`), which is the correct answer for
 * a model that was told to speak v1 — not a bug to work around by changing a default.
 */
class ProductSequenceProvider(
    private val contract: ProductBrainContract,
    private val transport: suspend (String) -> String,
    override val name: String = "product-sequence-fake",
    override val modelName: String? = "offline canonical v1.1 fixture",
    /** v1.1 stays off unless the composition root served the v1.1 prompt and grammar. */
    private val sequences: CanonicalSequenceContract = CanonicalSequenceContract.DEFAULT,
    /** Flight-recorder hook: exact request + exact raw answer, observation only. */
    private val onExchange: ((request: String, raw: String) -> Unit)? = null,
) : BrainProvider {
    // Reuse the frozen v1 payload builder verbatim: the prompt, vocabulary and grammar stay one contract.
    private val payload = ProductBrainProvider(contract, transport)
    /**
     * Deliberately **not** [BrainProvider.speaksCanonical]: this class is the offline sequence fixture used by
     * the canonical tests, whose single-step answers are asserted through the typed action path. Production
     * canonical providers are [ProductBrainProvider], `LocalBrainProvider` and `CloudBrainProvider`.
     */

    /** One v1.1 decision, before any projection. Callers that can order steps use [CanonicalSequenceDecision.plan]. */
    suspend fun nextSequence(request: BrainRequest): CanonicalSequenceDecision {
        currentCoroutineContext().ensureActive()
        require(request.userInput.length <= 240)
        val payloadText = payload.requestPayload(request)
        val raw = transport(payloadText)
        currentCoroutineContext().ensureActive()
        onExchange?.let { hook -> runCatching { hook(payloadText, raw) } }
        // The certified triple decides the vocabulary: v1.2 stays the default for every existing fixture.
        return CanonicalSequenceJson.decode(raw, contract.canonicalVocabulary)
    }

    /**
     * The full resolution of one answer: an ordered plan, a terminal answer, or a refusal. Never throws on a
     * malformed payload — that is [CanonicalSequenceContract.Resolution.Refused].
     */
    suspend fun nextPlan(request: BrainRequest): CanonicalSequenceContract.Resolution {
        currentCoroutineContext().ensureActive()
        val payloadText = try {
            require(request.userInput.length <= 240)
            payload.requestPayload(request)
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException && e !is kotlinx.coroutines.TimeoutCancellationException) throw e
            return CanonicalSequenceContract.Resolution.Refused("provider_error:${e.javaClass.simpleName}")
        }
        val raw = try {
            transport(payloadText).also { text -> onExchange?.let { hook -> runCatching { hook(payloadText, text) } } }
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException && e !is kotlinx.coroutines.TimeoutCancellationException) throw e
            return CanonicalSequenceContract.Resolution.Refused("provider_error:${e.javaClass.simpleName}")
        }
        currentCoroutineContext().ensureActive()
        return sequences.resolve(raw, request.world)
    }

    override suspend fun infer(request: BrainRequest): BrainResult {
        val decision = nextDecision(request)
        return BrainResult(decision.intent, decision.validationPlan, confidence = decision.confidence,
            clarificationNeeded = decision.clarificationNeeded, reasonSummary = decision.reasonSummary, feedback = decision.feedback)
    }

    override suspend fun nextDecision(request: BrainRequest): BrainDecision {
        // v1 answers one decision per turn: never ask the model to repeat an action it already proposed.
        if (request.step > 0) return BrainDecision(complete = true, confidence = 1.0, reasonSummary = "goal_complete")
        return when (val resolution = nextPlan(request)) {
            is CanonicalSequenceContract.Resolution.Plan -> {
                val plan = resolution.steps
                if (plan.isEmpty()) return rejected("empty_plan")
                // The whole ordered plan goes over the single-action surface as an explicit claim:
                // `validationPlan` carries every step and `intent = "canonical_sequence"` tells the Runtime
                // to run them in this order (RobotRuntime.orderedPlan). `nextAction` is the first step only
                // so a consumer that predates that claim still sees a legal single action.
                //
                // `complete` MUST stay false: the Runtime's `if (decision.complete)` return sits *before*
                // `orderedPlan(...)`, so `complete = true` would be read as "the model is done talking" and
                // none of the steps would run at all (measured, not inferred).
                if (plan.size > 1) return BrainDecision(nextAction = plan.first(), complete = false, confidence = 1.0,
                    validationPlan = plan, reasonSummary = "sequence:${plan.size}", intent = "canonical_sequence")
                BrainDecision(nextAction = plan.first(), confidence = 1.0, validationPlan = plan,
                    reasonSummary = "next_step", intent = "canonical_act")
            }
            is CanonicalSequenceContract.Resolution.Answer -> answer(resolution)
            is CanonicalSequenceContract.Resolution.Refused ->
                if (resolution.unsupported) BrainDecision(complete = true, confidence = 1.0,
                    reasonSummary = "capability_boundary", intent = "capability_rejected",
                    feedback = BrainFeedback(BrainFeedbackMode.UNSUPPORTED, resolution.reason))
                else rejected(resolution.reason)
        }
    }

    private fun answer(answer: CanonicalSequenceContract.Resolution.Answer): BrainDecision {
        val mode = when (answer.mode) {
            "reply" -> BrainFeedbackMode.REPLY
            "clarify" -> BrainFeedbackMode.CLARIFY
            "escalate" -> BrainFeedbackMode.ESCALATE
            "cancel" -> BrainFeedbackMode.NOOP
            else -> BrainFeedbackMode.NOOP
        }
        // The STOP-latch sentence is safety semantics, so it is appended to whatever the model said instead
        // of being replaced by it: no model wording may suggest that a cancel released the latch.
        val text = if (answer.mode == "cancel")
            listOfNotNull(answer.text.takeIf { it.isNotBlank() }, "已放弃本次任务的剩余部分；STOP 锁定未解除，急停仍须 stop。")
                .joinToString("")
        else answer.text
        return BrainDecision(complete = true, confidence = 1.0, reasonSummary = "canonical_feedback",
            // `cancel` has its own declared intent because the Runtime closes the task axis on it
            // (RobotRuntime.cancelQueuedTask) while leaving the STOP latch, permit and epoch untouched. A
            // generic `canonical_cancel`-shaped string built by interpolation would be a second contract; this
            // is the one both sides name explicitly.
            intent = if (answer.mode == "cancel") CANONICAL_CANCEL else "canonical_${answer.mode}",
            feedback = BrainFeedback(mode, text))
    }

    /** The intent string the Runtime reads to close the task axis for a cancel answer. */
    companion object { const val CANONICAL_CANCEL = "canonical_cancel" }

    /** A model answer that decoded to nothing usable: readable refusal, no action, no motion. */
    private fun rejected(reason: String) = BrainDecision(complete = true, confidence = 1.0,
        reasonSummary = "invalid_canonical_payload", intent = "capability_rejected",
        feedback = BrainFeedback(BrainFeedbackMode.REJECTED,
            "模型没有返回合法的 canonical v1.1 输出（${reason.take(160)}）；本次未执行任何动作。"))
}

/** Convenience for callers that already hold a raw answer and a world. */
fun CanonicalSequenceContract.planOrNull(raw: String, world: WorldState): List<Skill>? =
    (resolve(raw, world) as? CanonicalSequenceContract.Resolution.Plan)?.steps
