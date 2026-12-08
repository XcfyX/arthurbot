package dev.mibot.core.autonomy

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * 可被挂起、可被取消的规划器接口。与同步的 [Planner] 分开，避免把可能耗时数秒的
 * 模型推理放进底盘控制拍线程。
 */
fun interface SuspendPlanner {
    suspend fun propose(snapshot: VehicleEnvironmentSnapshot, history: LoopHistory): PlanProposal
}

/** 一次规划实际走到的链路。 */
enum class PlanRoute { CLOUD, LOCAL, DETERMINISTIC }

data class TieredPlannerConfig(
    val cloudAttempts: Int = 2,
    val localAttempts: Int = 2,
    /** 云端单次尝试超时，默认 12 s；超时立即降级本地，不重试。 */
    val cloudAttemptTimeoutMs: Long = 12_000L,
    /** 端侧（Qwen3-1.7B）单次尝试超时。 */
    val localAttemptTimeoutMs: Long = 8_000L,
    val backoffMs: Long = 200L,
    /**
     * 单次退避等待上限（毫秒）。服务端 `Retry-After` 可能是几分钟甚至几小时，
     * 无上限的 `delay` 会把整个规划挂死、永不降级；超过这个值就直接放弃该链路。
     */
    val maxRetryAfterMs: Long = 5_000L,
    val maxResponseChars: Int = 4_000,
    val maxReasonChars: Int = 160,
    val maxSnapshotBytes: Int = VEHICLE_SNAPSHOT_MAX_BYTES,
    val systemPrompt: String = LlmPlannerConfig.DEFAULT_SYSTEM_PROMPT,
) {
    init {
        require(cloudAttempts in 1..4) { "cloudAttempts 必须在 [1, 4]" }
        require(localAttempts in 1..4) { "localAttempts 必须在 [1, 4]" }
        require(cloudAttemptTimeoutMs in 1..120_000L) { "cloudAttemptTimeoutMs 必须在 [1, 120000]" }
        require(localAttemptTimeoutMs in 1..120_000L) { "localAttemptTimeoutMs 必须在 [1, 120000]" }
        require(backoffMs >= 0L) { "backoffMs 不能为负" }
        require(maxRetryAfterMs >= 0L) { "maxRetryAfterMs 不能为负" }
        require(maxResponseChars in 64..65_536) { "maxResponseChars 必须在 [64, 65536]" }
        require(maxReasonChars in 1..4_000) { "maxReasonChars 必须在 [1, 4000]" }
        require(maxSnapshotBytes >= VehicleEnvironmentSnapshot.MIN_JSON_BYTES) {
            "maxSnapshotBytes 不能小于 ${VehicleEnvironmentSnapshot.MIN_JSON_BYTES}"
        }
    }
}

/**
 * 云 → 端 → 确定性的分层规划器（`LLM-PLAN/1`）。
 *
 * - **云端**（`grok-4.7` 中转）：每次尝试最多 [TieredPlannerConfig.cloudAttemptTimeoutMs]（默认 12 s）；
 *   超时或不可达**立即降级**到端侧，不在云端反复重试。
 * - **端侧**（Qwen3-1.7B loopback）：超时/不可达则放弃模型链路。
 * - **两条链路都给不出合法计划**（解析失败也算）：**不执行任何模型提案**，回退到
 *   [fallback]（默认 [DeterministicPlanner]），并把失败原因留在 [lastFailureReason] 供审计。
 *
 * 传输是 suspend 的：整个 `propose` 可以放在任意协程，配合 [AsyncPlanRunner] 不会阻塞
 * 底盘心跳；`withTimeoutOrNull` 取消在途请求，外部取消会原样向上传播。
 */
class TieredLlmPlanner(
    private val cloud: SuspendLlmTransport?,
    private val local: SuspendLlmTransport?,
    private val fallback: Planner = DeterministicPlanner(),
    private val registry: ActionToolRegistry = ActionToolRegistry.default,
    private val config: TieredPlannerConfig = TieredPlannerConfig(),
) : SuspendPlanner {

    /** 上一次 [propose] 实际走到的链路。 */
    var lastRoute: PlanRoute? = null
        private set

    var lastCloudFailure: String? = null
        private set
    var lastLocalFailure: String? = null
        private set

    /** 上一次降级到确定性规划器时的汇总失败原因；成功采用模型计划时为 null。 */
    var lastFailureReason: String? = null
        private set

    /** 上一次 [propose] 实际发起的传输尝试总次数（云 + 端）。 */
    var lastAttempts: Int = 0
        private set

    private val parserConfig = LlmPlannerConfig(
        maxAttempts = 1,
        maxResponseChars = config.maxResponseChars,
        maxReasonChars = config.maxReasonChars,
        maxSnapshotBytes = config.maxSnapshotBytes,
        systemPrompt = config.systemPrompt,
    )

    override suspend fun propose(
        snapshot: VehicleEnvironmentSnapshot,
        history: LoopHistory,
    ): PlanProposal {
        lastRoute = null
        lastCloudFailure = null
        lastLocalFailure = null
        lastFailureReason = null
        lastAttempts = 0

        val request = PlanPrompts.build(snapshot, history, registry, parserConfig)

        when (val cloudOutcome = runTier(cloud, "CLOUD", config.cloudAttempts, config.cloudAttemptTimeoutMs, request)) {
            is TierOutcome.Planned -> {
                lastRoute = PlanRoute.CLOUD
                return cloudOutcome.proposal
            }
            is TierOutcome.Failed -> lastCloudFailure = cloudOutcome.reason
        }

        when (val localOutcome = runTier(local, "LOCAL", config.localAttempts, config.localAttemptTimeoutMs, request)) {
            is TierOutcome.Planned -> {
                lastRoute = PlanRoute.LOCAL
                return localOutcome.proposal
            }
            is TierOutcome.Failed -> lastLocalFailure = localOutcome.reason
        }

        lastRoute = PlanRoute.DETERMINISTIC
        lastFailureReason = "cloud=${lastCloudFailure ?: "n/a"}; local=${lastLocalFailure ?: "n/a"}"
        return fallback.plan(snapshot, history)
    }

    private sealed interface TierOutcome {
        data class Planned(val proposal: PlanProposal) : TierOutcome
        data class Failed(val reason: String) : TierOutcome
    }

    private suspend fun runTier(
        transport: SuspendLlmTransport?,
        label: String,
        maxAttempts: Int,
        timeoutMs: Long,
        request: LlmPlanRequest,
    ): TierOutcome {
        if (transport == null) return TierOutcome.Failed("$label: NOT_CONFIGURED")
        var lastReason: String? = null
        for (attempt in 1..maxAttempts) {
            lastAttempts++
            val result = try {
                withTimeoutOrNull(timeoutMs) { transport.complete(request) }
                    ?: return TierOutcome.Failed("$label: TIMEOUT(${timeoutMs}ms, attempt=$attempt)")
            } catch (e: CancellationException) {
                // 调用方取消整个 propose：原样向上传播，不能当成「云端失败」吞掉。
                throw e
            } catch (e: LlmTransportException) {
                LlmTransportResult.Failure(e.code, e.message ?: "transport error", e.retryAfterMs)
            } catch (e: Exception) {
                LlmTransportResult.Failure(
                    LlmFailureCode.TRANSPORT_ERROR,
                    e.message ?: e::class.simpleName ?: "transport error",
                )
            }

            when (result) {
                is LlmTransportResult.Text -> {
                    return when (val parsed = PlanParsing.parse(result.text, parserConfig, registry)) {
                        is ParsedPlan.Act -> TierOutcome.Planned(PlanProposal.Act(parsed.call, parsed.rationale))
                        is ParsedPlan.Finish -> TierOutcome.Planned(PlanProposal.Finish(parsed.reason))
                        is ParsedPlan.Refuse -> TierOutcome.Planned(PlanProposal.Refuse(parsed.reason))
                        is ParsedPlan.Invalid ->
                            TierOutcome.Failed("$label: INVALID(${parsed.code.name}): ${parsed.detail}")
                    }
                }
                is LlmTransportResult.Failure -> {
                    lastReason = "${result.code.name}: ${result.detail}"
                    val requested = result.retryAfterMs
                    // 契约：云端超时立即降级、不在云端反复重试。传输层自报的 TIMEOUT 也算同一次
                    // 超时预算已经用完，因此不再重试；`Retry-After` 超过上限同样直接放弃该链路。
                    val retryable = result.code.retryable && result.code != LlmFailureCode.TIMEOUT &&
                        (requested == null || requested <= config.maxRetryAfterMs)
                    if (!retryable || attempt >= maxAttempts) {
                        return TierOutcome.Failed("$label: $lastReason")
                    }
                    val wait = (requested ?: minOf(config.backoffMs * attempt, 2_000L))
                        .coerceIn(0L, config.maxRetryAfterMs)
                    delay(wait)
                }
            }
        }
        return TierOutcome.Failed("$label: ${lastReason ?: "NO_ATTEMPT"}")
    }
}

/**
 * 把一次可挂起的规划放到独立协程里跑，调用方（底盘心跳/控制拍）只做非阻塞提交与轮询。
 *
 * - [submit] 在已有规划未结束时返回 false，**不会排队堆积**；
 * - 结果经 [onResult] 回调，同时缓存到 [lastResult]；
 * - [cancel] 直接取消在途协程（挂起中的传输会立刻收到 CancellationException）。
 *
 * [submit]/[cancel] 可从不同线程调用：检查与占位在同一个锁里完成，否则两个线程可以同时通过
 * “还没在跑”的检查、各自启动一个规划。每次提交带一个代际号，被取消或被新提交取代的规划即使
 * 晚到也不会写回 [lastResult] 或触发 [onResult]——旧计划不能覆盖新计划。
 */
class AsyncPlanRunner(
    private val planner: SuspendPlanner,
    private val scope: CoroutineScope,
) {
    private val lock = Any()
    private var job: Job? = null
    private var generation = 0L

    @Volatile
    var lastResult: PlanProposal? = null
        private set

    val running: Boolean get() = synchronized(lock) { job?.isActive == true }

    fun submit(
        snapshot: VehicleEnvironmentSnapshot,
        history: LoopHistory,
        onResult: (PlanProposal) -> Unit = {},
    ): Boolean = synchronized(lock) {
        if (job?.isActive == true) return false
        lastResult = null
        val mine = ++generation
        job = scope.launch {
            val proposal = planner.propose(snapshot, history)
            synchronized(lock) {
                if (mine != generation) return@launch
                lastResult = proposal
                onResult(proposal)
            }
        }
        true
    }

    /** 取消在途规划；返回是否确实取消了一个还在跑的任务。 */
    fun cancel(): Boolean = synchronized(lock) {
        val current = job ?: return false
        if (!current.isActive) return false
        generation++
        current.cancel()
        true
    }

    fun awaitIdle(): Job? = synchronized(lock) { job }
}
