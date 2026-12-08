package dev.mibot.core.brain

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

enum class BrainMode { LOCAL, AUTO, CLOUD }
/**
 * Former verified-model whitelist, kept only as the UI's default suggestion list.
 *
 * Since the generalised cloud settings (VC11) any OpenAI-compatible model ID is accepted; nothing
 * gates on membership here any more. [DEFAULT] is still the pre-filled value on a fresh install.
 */
object CloudModels {
    const val DEFAULT = CloudEndpoint.DEFAULT_MODEL
    val verified = listOf(DEFAULT, "gpt-6-luna", "gpt-5.6-luna", "gpt-5.5")
}
/** Codes only: never propagate provider bodies, credentials or user text into diagnostics. */
class CloudBrainFailure(val code: String) : IllegalStateException(code)
data class AuxiliaryRouteStatus(val state: String = "IDLE", val provider: String = "none", val model: String? = null,
    val turnCloudAttempts: Int = 0, val cloudAttempts: Int = 0, val fallbackReason: String? = null)

/** Installed only at the existing Runtime semantic boundary; deterministic and living paths bypass it. */
class AuxiliaryBrainProvider(private val mode: BrainMode, private val cloud: () -> BrainProvider?,
    private val local: suspend () -> BrainProvider, private val cloudTimeoutMs: Long = 12_000,
    private val localTimeoutMs: Long = 70_000) : BrainProvider {
    val status = MutableStateFlow(AuxiliaryRouteStatus())
    override val name get() = status.value.provider.takeUnless { it == "none" } ?: "auxiliary-${mode.name.lowercase()}"
    override val modelName get() = status.value.model
    private val mutex = Mutex()
    private val consumed = linkedSetOf<Long>()
    override suspend fun infer(request: BrainRequest): BrainResult {
        val d = nextDecision(request)
        return BrainResult(d.intent, listOfNotNull(d.nextAction), confidence = d.confidence,
            clarificationNeeded = d.clarificationNeeded, reasonSummary = d.reasonSummary, feedback = d.feedback)
    }
    override suspend fun nextDecision(request: BrainRequest): BrainDecision = mutex.withLock {
        currentCoroutineContext().ensureActive()
        // One canonical proposal per turn, even when Runtime asks for a completion step.
        if (request.step > 0) return@withLock BrainDecision(complete = true, confidence = 1.0, reasonSummary = "goal_complete")
        CanonicalDecision.explicitlyUnsupported(request.userInput)?.let { skill ->
            return@withLock BrainDecision(complete = true, confidence = 1.0, intent = "capability_rejected",
                feedback = dev.mibot.core.state.BrainFeedback(dev.mibot.core.state.BrainFeedbackMode.UNSUPPORTED,
                    "客户端能力检查：暂不支持 $skill；本次未请求模型，也未执行动作。"))
        }
        request.semanticTurnId?.let { id ->
            check(consumed.add(id)) { "TURN_ALREADY_CONSUMED" }
            if (consumed.size > 32) consumed.remove(consumed.first())
        }
        val total = status.value.cloudAttempts
        status.value = AuxiliaryRouteStatus(cloudAttempts = total)
        try {
            val remote = if (mode == BrainMode.LOCAL) null else cloud()
            if (remote != null) {
                status.value = status.value.copy(state = "CLOUD_REQUEST", provider = remote.name, model = remote.modelName, turnCloudAttempts = 1, cloudAttempts = total + 1)
                try {
                    val result = withTimeout(cloudTimeoutMs) { remote.nextDecision(request) }
                    currentCoroutineContext().ensureActive()
                    status.value = status.value.copy(state = "READY")
                    return@withLock result
                } catch (e: TimeoutCancellationException) {
                    currentCoroutineContext().ensureActive()
                    status.value = status.value.copy(fallbackReason = "CLOUD_TIMEOUT")
                    if (mode == BrainMode.CLOUD) throw CloudBrainFailure("CLOUD_TIMEOUT")
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) {
                    status.value = status.value.copy(fallbackReason = (e as? CloudBrainFailure)?.code ?: "CLOUD_INVALID_OR_UNAVAILABLE")
                    if (mode == BrainMode.CLOUD) throw e
                }
            } else if (mode != BrainMode.LOCAL) {
                status.value = status.value.copy(fallbackReason = "KEY_UNAVAILABLE")
                if (mode == BrainMode.CLOUD) throw CloudBrainFailure("KEY_UNAVAILABLE")
            }
            currentCoroutineContext().ensureActive()
            val result = withTimeout(localTimeoutMs) {
                val provider = local()
                check(provider !is MockBrainProvider && provider !is AdvancedBrainProvider) { "LOCAL_QWEN_UNAVAILABLE" }
                status.value = status.value.copy(state = "LOCAL_REQUEST", provider = provider.name, model = provider.modelName)
                provider.nextDecision(request)
            }
            currentCoroutineContext().ensureActive()
            status.value = status.value.copy(state = "READY")
            result
        } catch (e: CancellationException) { status.value = status.value.copy(state = "CANCELLED"); throw e }
        catch (e: Exception) { status.value = status.value.copy(state = "UNAVAILABLE"); throw e }
    }
}
