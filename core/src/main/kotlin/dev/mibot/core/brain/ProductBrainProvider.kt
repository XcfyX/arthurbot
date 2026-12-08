package dev.mibot.core.brain

import com.google.gson.GsonBuilder
import com.google.gson.JsonObject
import dev.mibot.core.state.*
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.security.MessageDigest

/** Byte-identical certification assets; supplied by Android assets or offline tests. */
class ProductBrainContract(val prompt: String, val vocabulary: String, val grammar: String) {
    companion object {
        // Canonical v1.1 triple: still loaded by the legacy v1 decoder fixtures and the pre-v1.2 tests.
        private const val PROMPT_V11 = "9617cdf1ae1cc8408e55e6d8758d570de53b49c4ccf2bc446eb4f14d2f44b652"
        private const val VOCABULARY_V11 = "77d749112dc9bf39af2d944e8789d8a63dcca2f9937ea78d18796e32c9abddd0"
        private const val GRAMMAR_V11 = "09040fbeebcda77d1f236e736cdbb00944e8be6e45f60042ddf566bd2311eae9"
        // Canonical v1.2 triple: the runtime default since the 2026-11-23 v1.2 switch (8 extension skills +
        // trigger payload). Registered in app/src/main/assets/brain/FROZEN_ASSETS_V12.md.
        private const val PROMPT_V12 = "668f8a1b07bfb8d944350d85fc6b3d60717d9d9853ff8108de0cfd7e1ef0d8c9"
        private const val VOCABULARY_V12 = "bb1e45176d4ac0deca3d11f17f1a03fdfe398d5fbab857c2375fd5ab416c9397"
        private const val GRAMMAR_V12 = "814db6c2dda65719c09ced192f593e3b2eb9010a5a699a653c208c8577fd6f2f"
        // The training set's SYSTEM_PROMPT: the v1.2 file's body after the standalone `---` line, trimmed.
        // 4625 records of /root/mibot/data/batches/*.jsonl carry exactly this text (2026-11-23 audit).
        private const val PROMPT_BODY_V12 = "64d4731d8494b5aaf81667ee410a5522c349f8570ae3c425b8e462d5e7f3501b"
        // Canonical v1.3 triple (G-Brain Step 2, 2026-11-29): gimbal four + observe_scene, the four retired
        // observation skills removed. Registered in app/src/main/assets/brain/FROZEN_ASSETS_V13.md. It is NOT
        // the default: LocalBrainProvider still loads v1.2 until a v1.3-served model carries it.
        private const val PROMPT_V13 = "7556c11af46f5f92282c4d9fc6237c877d6c70609c19fb429f83cbcc00105438"
        private const val VOCABULARY_V13 = "90cda9a795de505f0be5648ee1e057b6f427cd66884c56f09f45ca297ca5f514"
        private const val GRAMMAR_V13 = "77de9a9967d78b290b1ad6eb8906240795688fbaaa4078e02eede0b10ab5ed8b"
        // v1.3's prompt body (no training corpus exists for it yet, so this pins the placeholder body only).
        private const val PROMPT_BODY_V13 = "9d33b9ba6830f9aafe9920b90738cc661d65cab8b31cb0235ad25744d65c77bb"

        private fun shaOf(text: String): String =
            MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }

        /** Body after the first standalone `---` line; the metadata header never reaches the model. */
        fun canonicalPromptBody(text: String): String {
            val lines = text.lines()
            val separator = lines.indexOfFirst { it.trim() == "---" }
            return if (separator >= 0) lines.drop(separator + 1).joinToString("\n").trim() else text.trim()
        }
    }
    private val promptSha = shaOf(prompt)
    private val vocabularySha = shaOf(vocabulary)
    /** What the model receives as the system message: the v1.2/v1.3 body only; legacy triples stay verbatim. */
    val promptBody: String =
        if (promptSha == PROMPT_V12 || promptSha == PROMPT_V13) canonicalPromptBody(prompt) else prompt
    /**
     * The canonical skill vocabulary this triple's vocabulary asset declares. v1.2 stays the default for
     * every caller that has not switched assets; only the certified v1.3 triple selects v1.3.
     */
    val canonicalVocabulary: CanonicalVocabulary =
        if (vocabularySha == VOCABULARY_V13) CanonicalVocabulary.V13 else CanonicalVocabulary.V12
    init {
        val actual = Triple(promptSha, vocabularySha, shaOf(grammar))
        // All three triples are certified and byte-frozen; anything else is an unregistered Brain contract
        // and must not reach the runtime. The default runtime loads the v1.2 triple (LocalBrainProvider).
        require(actual == Triple(PROMPT_V11, VOCABULARY_V11, GRAMMAR_V11) ||
            actual == Triple(PROMPT_V12, VOCABULARY_V12, GRAMMAR_V12) ||
            actual == Triple(PROMPT_V13, VOCABULARY_V13, GRAMMAR_V13)) {
            "Frozen Brain contract hash mismatch (not the v1.1, v1.2 or v1.3 certified triple)"
        }
        // Input-distribution guard: what we send must be byte-identical to what the model was trained on.
        if (promptSha == PROMPT_V12) require(shaOf(promptBody) == PROMPT_BODY_V12) {
            "v1.2 prompt body drift: sent body SHA ${shaOf(promptBody)} != training SYSTEM_PROMPT $PROMPT_BODY_V12"
        }
        // v1.3 has no training corpus yet; the pinned body only catches an accidental edit of the asset.
        if (promptSha == PROMPT_V13) require(shaOf(promptBody) == PROMPT_BODY_V13) {
            "v1.3 prompt body drift: sent body SHA ${shaOf(promptBody)} != registered $PROMPT_BODY_V13"
        }
    }
}

/** Transport returns canonical content. No body/controller access and one proposal per user turn. */
class ProductBrainProvider(private val contract: ProductBrainContract,
    private val transport: suspend (String) -> String,
    override val name: String = "product-fake",
    override val modelName: String? = "offline canonical fixture",
    private val payloadProjection: ((BrainRequest) -> String)? = null,
    /**
     * canonical v1.2 flight-recorder hook: receives the exact request payload and the model's exact raw
     * text once per model round. Observation only — the callback cannot alter either string, and a
     * throwing hook is swallowed so a debug recorder can never break the Brain.
     */
    private val onExchange: ((request: String, raw: String) -> Unit)? = null) : BrainProvider {
    private val gson = GsonBuilder().serializeNulls().create()
    override suspend fun infer(request: BrainRequest): BrainResult {
        val d = nextDecision(request)
        return BrainResult(d.intent, listOfNotNull(d.nextAction), confidence = d.confidence,
            clarificationNeeded = d.clarificationNeeded, reasonSummary = d.reasonSummary, feedback = d.feedback)
    }
    /** This provider decodes canonical JSON: the Runtime may use its canonical single-action path. */
    override val speaksCanonical: Boolean = true
    /** Shared request shape keeps operational prefill identical to normal calls. */
    fun requestPayload(request: BrainRequest): String {
        require(request.userInput.length <= 240)
        // canonical v1.2: the request carries what woke the Brain this turn. Default "USER" keeps
        // every existing call site byte-compatible; system-injected turns carry no userInput.
        require(request.trigger in BrainRequest.TRIGGERS) { "Unknown trigger: ${request.trigger}" }
        require(request.trigger == "USER" || request.userInput.isEmpty()) {
            "System-injected triggers (non-USER) carry no userInput"
        }
        val w = request.world
        val context = JsonObject().apply {
            // Exactly the four keys the 4625-record v1.2 training set renders, in its order: trigger,
            // userInput, observedState, recentMemory. capabilityBoundary/skillVocabulary occurred 0 times
            // in training, so sending them is an out-of-distribution input; capability limits live in the
            // system prompt body (v1.2 prompt lists the closed skill set and the boundary rules).
            addProperty("trigger", request.trigger)
            addProperty("userInput", request.userInput)
            // Model observations exclude engineering performance counters, not safety evidence.
            add("observedState", gson.toJsonTree(mapOf(
                "phone" to mapOf("batteryPercent" to w.phone.batteryPercent,
                    "batteryTemperatureC" to w.phone.batteryTemperatureC, "thermalStatus" to w.phone.thermalStatus),
                "body" to w.body, "system" to w.system, "safety" to w.safety,
                "perception" to mapOf("cameraRunning" to w.perception.cameraRunning,
                    "cameraHealthy" to w.perception.cameraHealthy, "lastFrameAtMs" to w.perception.lastFrameAtMs,
                    "provider" to w.perception.provider, "error" to w.perception.error,
                    "personVisible" to w.perception.personVisible, "primaryPerson" to w.perception.primaryPerson,
                    "visibleObjects" to w.perception.visibleObjects?.take(8),
                    "objects" to w.perception.objects?.take(8)),
                "attention" to w.living.attention, "emotionAndDrive" to w.living.pet,
                "task" to w.task, "navigation" to w.navigation,
                // canonical v1.3: the Brain may only reason about the gimbal if it is told what the gimbal
                // actually is — the yaw estimate (positive = left) and whether the device is online/healthy.
                // An unknown yaw is sent as null, never as 0.
                "gimbal" to mapOf("connected" to w.gimbal.connected, "state" to w.gimbal.state,
                    "healthy" to w.gimbal.healthy, "yawDeg" to w.gimbal.yawDeg))))
            add("recentMemory", gson.toJsonTree(request.recentMemory.takeLast(3).map { it.take(96) }))
        }
        return gson.toJson(mapOf("messages" to listOf(mapOf("role" to "system", "content" to contract.promptBody),
            mapOf("role" to "user", "content" to context.toString())), "temperature" to 0, "seed" to 42,
            "max_tokens" to 256, "stream" to false, "grammar" to contract.grammar,
            "chat_template_kwargs" to mapOf("enable_thinking" to false)))
    }
    override suspend fun nextDecision(request: BrainRequest): BrainDecision {
        currentCoroutineContext().ensureActive()
        // Frozen protocol asks for one decision. Never ask the model to repeat a completed action.
        if (request.step > 0) return BrainDecision(complete = true, confidence = 1.0, reasonSummary = "goal_complete")
        require(request.userInput.length <= 240)
        CanonicalDecision.explicitlyUnsupported(request.userInput)?.let { skill ->
            return BrainDecision(complete = true, confidence = 1.0,
                reasonSummary = "deterministic_unsupported:$skill", intent = "capability_rejected",
                feedback = BrainFeedback(BrainFeedbackMode.UNSUPPORTED,
                    "客户端能力检查：暂不支持 $skill；本次未请求模型，也未执行动作。"))
        }
        val payload = payloadProjection?.invoke(request) ?: requestPayload(request)
        val raw = transport(payload)
        currentCoroutineContext().ensureActive()
        onExchange?.let { hook -> runCatching { hook(payload, raw) } }
        // 2026-11-24: v1.2's grammar permits both `action` and `steps`; the product model does emit the
        // single-step `steps` form for one action. Decoding through the sequence reader (which delegates the
        // action form to the frozen v1 decoder, unchanged) keeps every legal grammar output parseable.
        val decision = CanonicalSequenceJson.decode(raw, contract.canonicalVocabulary)
        if (decision.mode == "act") {
            // Whole-plan capability intersection: an unsupported or out-of-envelope step refuses the turn,
            // never a silently skipped step. STOP dominates inside CanonicalSequenceDecision.plan.
            val plan = try { decision.plan(request.world) } catch (e: Exception) {
                val mode = if (e.message?.startsWith("UNSUPPORTED canonical capability:") == true)
                    BrainFeedbackMode.UNSUPPORTED else BrainFeedbackMode.REJECTED
                // The Runtime capability intersection is the readable reason; keep it for the Brain side
                // instead of discarding it, so a refused proposal is explained rather than only rejected.
                return BrainDecision(complete = true, confidence = 1.0, reasonSummary = "capability_boundary",
                    feedback = BrainFeedback(mode, e.message.orEmpty()))
            }
            if (plan.isEmpty()) return BrainDecision(complete = true, confidence = 1.0,
                reasonSummary = "invalid_canonical_payload", intent = "capability_rejected",
                feedback = BrainFeedback(BrainFeedbackMode.REJECTED, "模型返回的 act 不包含任何动作；本次未执行任何动作。"))
            // A real multi-step answer rides the same claim ProductSequenceProvider uses: every step in
            // validationPlan, `intent = "canonical_sequence"`, first step as nextAction. The Runtime validates
            // the whole plan before dispatching only when it understands that claim; complete stays false.
            if (plan.size > 1) return BrainDecision(nextAction = plan.first(), complete = false, confidence = 1.0,
                validationPlan = plan, reasonSummary = "sequence:${plan.size}", intent = "canonical_sequence")
            return BrainDecision(nextAction = plan.first(), confidence = 1.0, validationPlan = plan,
                reasonSummary = "next_step", intent = "canonical_act")
        }
        // v1.2's grammar has a cancel branch: it closes the task axis and never releases the STOP latch,
        // exactly as ProductSequenceProvider already projects it.
        if (decision.mode == "cancel") return BrainDecision(complete = true, confidence = 1.0,
            reasonSummary = "canonical_feedback", intent = ProductSequenceProvider.CANONICAL_CANCEL,
            feedback = BrainFeedback(BrainFeedbackMode.NOOP,
                listOfNotNull(decision.text?.takeIf { it.isNotBlank() },
                    "已放弃本次任务的剩余部分；STOP 锁定未解除，急停仍须 stop。").joinToString("")))
        val mode = when (decision.mode) {
            "reply" -> BrainFeedbackMode.REPLY
            "clarify" -> BrainFeedbackMode.CLARIFY
            "escalate" -> BrainFeedbackMode.ESCALATE
            else -> BrainFeedbackMode.NOOP
        }
        return BrainDecision(complete = true, confidence = 1.0, reasonSummary = "canonical_feedback",
            intent = "canonical_${decision.mode}", feedback = BrainFeedback(mode, decision.text.orEmpty()))
    }
}
