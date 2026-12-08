package dev.mibot.core.autonomy

import kotlin.math.min

/**
 * 真 LLM 规划器（`LLM-PLAN/1`）：在已有 [AutonomousLoop] 上把「脚本规划器」换成真模型，
 * 但**不改变循环本身**。
 *
 * 数据流：
 * `VehicleEnvironmentSnapshot` + `LoopHistory` → 结构化提示词 → 注入的 [LlmTransport]
 * → 解析 / 校验 → [PlanProposal]（合法时）或 [fallback]（任何非法/失败时）。
 *
 * 关键约束（安全相关，不可省）：
 * - **结构化输出**：要求模型只输出一个 JSON 对象（见 [LlmPlanContract] 的 JSON schema 与 GBNF）。
 * - **解析失败绝不执行**：越权工具、超长、NaN/Infinity、空计划、JSON 破损、参数不合法，
 *   一条都不会变成 [PlanProposal.Act]；此时降级到注入的确定性规划器（默认 [DeterministicPlanner]，
 *   其前沿目标来自导航门面已验证可达的 FRONTIER-1 结果）。
 * - **工具白名单**：模型给的工具必须在 [registry] 里注册，且权限不是
 *   [ToolPermission.FORBIDDEN_AUTONOMOUS]；否则视为越权、直接降级。
 * - **有界重试**：只对可重试的传输失败（超时 / 429 限流 / 服务器错误 / 传输错误）重试，
 *   最多 [LlmPlannerConfig.maxAttempts] 次；`Retry-After` 超过 [LlmPlannerConfig.maxRetryAfterMs] 时不再等。
 *   重试耗尽同样降级。
 * - 本类**只产出提案**，不执行、不写 PWM/H 桥、不打开串口；提案仍须经过 [SafetyGate]。
 *
 * 接线边界：`LlmTransport` 是唯一的外部边界。真机上的实现由 app 运行时把
 * 现有模型客户端抽象（端侧 Qwen3-1.7B loopback / 云端 chat-completions）适配成一次同步
 * `complete(request)`；本文件不直接依赖 Android、BLE、HTTP 或 `BrainProvider`。
 *
 * **同步计划器不要放在底盘控制拍线程上直接调用**：模型推理可能耗时数秒。需要非阻塞时用
 * [TieredLlmPlanner]（suspend + 云/端分层降级）配合 [AsyncPlanRunner]，控制拍只做非阻塞提交。
 */
class LlmPlanner(
    private val transport: LlmTransport,
    private val fallback: Planner = DeterministicPlanner(),
    private val registry: ActionToolRegistry = ActionToolRegistry.default,
    private val config: LlmPlannerConfig = LlmPlannerConfig(),
    private val delay: LlmDelay = LlmDelays.blocking,
) : Planner {

    /** 上一次 [plan] 实际发起的传输尝试次数；测试与审计用。 */
    var lastAttempts: Int = 0
        private set

    /** 上一次 [plan] 降级前记录的失败原因（成功执行模型计划时为 null）。 */
    var lastFailureReason: String? = null
        private set

    override fun plan(snapshot: VehicleEnvironmentSnapshot, history: LoopHistory): PlanProposal {
        lastAttempts = 0
        lastFailureReason = null
        val request = buildRequest(snapshot, history)
        var attempt = 0
        var lastCode: LlmFailureCode? = null
        var lastDetail: String = "no attempt made"

        while (attempt < config.maxAttempts) {
            attempt++
            lastAttempts = attempt
            val result = try {
                transport.complete(request)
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
                    when (val parsed = parseAndValidate(result.text)) {
                        is ParsedPlan.Act -> {
                            lastFailureReason = null
                            return PlanProposal.Act(parsed.call, parsed.rationale)
                        }
                        is ParsedPlan.Finish -> {
                            lastFailureReason = null
                            return PlanProposal.Finish(parsed.reason)
                        }
                        is ParsedPlan.Refuse -> {
                            lastFailureReason = null
                            return PlanProposal.Refuse(parsed.reason)
                        }
                        // 结构化输出不合法：确定性失败，不重试，直接降级。
                        is ParsedPlan.Invalid -> {
                            lastFailureReason = "INVALID(${parsed.code.name}): ${parsed.detail}"
                            return fallback.plan(snapshot, history)
                        }
                    }
                }
                is LlmTransportResult.Failure -> {
                    lastCode = result.code
                    lastDetail = result.detail
                    if (!result.code.retryable || attempt >= config.maxAttempts) break
                    val retryAfter = result.retryAfterMs
                    if (retryAfter != null && retryAfter > config.maxRetryAfterMs) break
                    delay.waitMs(retryAfter ?: backoffMs(attempt))
                }
            }
        }

        lastFailureReason = when {
            lastCode == null -> lastFailureReason ?: "NO_ATTEMPT"
            lastCode!!.retryable -> "RETRY_EXHAUSTED(${lastCode.name}, attempts=$lastAttempts): $lastDetail"
            else -> "${lastCode!!.name}: $lastDetail"
        }
        return fallback.plan(snapshot, history)
    }

    /** 只对模型文本 parse+校验；`internal` 供单测直接驱动，不经过 transport。 */
    internal fun parseAndValidate(text: String): ParsedPlan = PlanParsing.parse(text, config, registry)

    private fun buildRequest(snapshot: VehicleEnvironmentSnapshot, history: LoopHistory): LlmPlanRequest =
        PlanPrompts.build(snapshot, history, registry, config)

    private fun backoffMs(attempt: Int): Long {
        val raw = config.baseBackoffMs * (1L shl (attempt - 1).coerceIn(0, 20))
        return min(raw, config.maxBackoffMs)
    }
}

/** 真模型传输边界：一次同步请求 → 原始文本或带类型的失败。真机实现由 app 运行时注入。 */
fun interface LlmTransport {
    fun complete(request: LlmPlanRequest): LlmTransportResult
}

/** 可中断的传输边界（suspend）：云端与端侧模型都走它，超时由调用方 `withTimeout` 控制。 */
fun interface SuspendLlmTransport {
    suspend fun complete(request: LlmPlanRequest): LlmTransportResult
}

data class LlmPlanRequest(
    val systemPrompt: String,
    val userPrompt: String,
    /** 交给 llama.cpp 的结构化输出语法（GBNF），与 `LlmPlanContract.PLAN_GBNF` 一致。 */
    val grammar: String,
    /** 对应的 JSON schema，供云端或端侧支持 schema 的引擎使用。 */
    val jsonSchema: String,
    val toolNames: List<String>,
    val maxResponseChars: Int,
    val correlationId: String,
)

sealed interface LlmTransportResult {
    data class Text(val text: String) : LlmTransportResult
    data class Failure(
        val code: LlmFailureCode,
        val detail: String,
        val retryAfterMs: Long? = null,
    ) : LlmTransportResult
}

enum class LlmFailureCode {
    TIMEOUT,
    RATE_LIMITED,
    TRANSPORT_ERROR,
    SERVER_ERROR,
    OFFLINE,
    NOT_CONFIGURED;

    val retryable: Boolean
        get() = this == TIMEOUT || this == RATE_LIMITED || this == TRANSPORT_ERROR || this == SERVER_ERROR
}

/** 传输层可抛的带类型异常；语义与 [LlmTransportResult.Failure] 等价。 */
class LlmTransportException(
    val code: LlmFailureCode,
    message: String,
    val retryAfterMs: Long? = null,
) : Exception(message)

/** 重试退避等待；注入以便测试确定性地断言等待时长。默认阻塞线程。 */
fun interface LlmDelay {
    fun waitMs(ms: Long)
}

object LlmDelays {
    val blocking: LlmDelay = LlmDelay { ms -> if (ms > 0L) Thread.sleep(ms) }
}

/** 解析 + 校验结果。任何 [Invalid] 都不会变成执行提案。 */
sealed interface ParsedPlan {
    data class Act(val call: ToolCall, val rationale: String) : ParsedPlan
    data class Finish(val reason: String) : ParsedPlan
    data class Refuse(val reason: String) : ParsedPlan
    data class Invalid(val code: PlanInvalidCode, val detail: String) : ParsedPlan
}

enum class PlanInvalidCode {
    BLANK,
    TOO_LONG,
    BAD_JSON,
    NOT_OBJECT,
    EMPTY_PLAN,
    UNKNOWN_TOOL,
    FORBIDDEN_TOOL,
    BAD_ARGS,
    NON_FINITE,
    PARAM,
}

data class LlmPlannerConfig(
    val maxAttempts: Int = 3,
    val baseBackoffMs: Long = 200L,
    val maxBackoffMs: Long = 2_000L,
    val maxRetryAfterMs: Long = 5_000L,
    /** 允许的模型响应字符上限；超过即判超长并降级。 */
    val maxResponseChars: Int = 4_000,
    /** rationale / reason 截断长度。 */
    val maxReasonChars: Int = 160,
    /** 注入快照时允许的 UTF-8 上限；低于 [VehicleEnvironmentSnapshot.MIN_JSON_BYTES] 时回退默认。 */
    val maxSnapshotBytes: Int = VEHICLE_SNAPSHOT_MAX_BYTES,
    val systemPrompt: String = DEFAULT_SYSTEM_PROMPT,
) {
    init {
        require(maxAttempts in 1..8) { "maxAttempts 必须在 [1, 8]" }
        require(baseBackoffMs >= 0L && maxBackoffMs >= baseBackoffMs) { "退避参数非法" }
        require(maxRetryAfterMs >= 0L) { "maxRetryAfterMs 不能为负" }
        require(maxResponseChars in 64..65_536) { "maxResponseChars 必须在 [64, 65536]" }
        require(maxReasonChars in 1..4_000) { "maxReasonChars 必须在 [1, 4000]" }
        require(maxSnapshotBytes >= VehicleEnvironmentSnapshot.MIN_JSON_BYTES) {
            "maxSnapshotBytes 不能小于 ${VehicleEnvironmentSnapshot.MIN_JSON_BYTES}"
        }
    }

    companion object {
        const val DEFAULT_SYSTEM_PROMPT =
            "你是 MiBot 9 的端侧规划器。你只能从给定工具列表里选择**一个**动作，或结束/拒绝。" +
                "不要编造观测，不要输出工具列表之外的任何工具。输出严格遵循给定 JSON schema/GBNF：" +
                "动作 {\"tool\":<工具名>,\"args\":{...},\"rationale\":\"<≤160字>\"}；" +
                "结束 {\"finish\":true,\"reason\":\"...\"}；拒绝 {\"refuse\":true,\"reason\":\"...\"}。"
    }
}

/** 结构化输出契约：GBNF 语法与 JSON schema，两个都给，供端侧/云端引擎任选其一。 */
object LlmPlanContract {
    const val PLAN_JSON_SCHEMA: String = """{
  "title": "MiBotPlanProposal",
  "type": "object",
  "additionalProperties": false,
  "properties": {
    "tool":     { "type": "string" },
    "args":     { "type": "object" },
    "rationale":{ "type": "string", "maxLength": 160 },
    "finish":   { "type": "boolean" },
    "refuse":   { "type": "boolean" },
    "reason":   { "type": "string", "maxLength": 160 }
  },
  "oneOf": [
    { "required": ["tool"] },
    { "required": ["finish"], "properties": { "finish": { "const": true } } },
    { "required": ["refuse"], "properties": { "refuse": { "const": true } } }
  ]
}"""

    /**
     * GBNF：约束顶层为一个原子动作、结束或拒绝；数值/布尔/字符串为 JSON 标量。
     * 校验在代码里做，语法只负责把模型输出逼成合法 JSON，不做语义白名单。
     */
    const val PLAN_GBNF: String = """root    ::= obj
obj     ::= "{" ws ( act | finish | refuse ) ws "}"
act     ::= "\"tool\"" ws ":" ws str ws "," ws "\"args\"" ws ":" ws args ws ( "," ws "\"rationale\"" ws ":" ws str )?
args    ::= "{" ws ( member ( ws "," ws member )* )? ws "}"
member  ::= str ws ":" ws value
value   ::= num | str | "true" | "false"
finish  ::= "\"finish\"" ws ":" ws "true" ws ( "," ws "\"reason\"" ws ":" ws str )?
refuse  ::= "\"refuse\"" ws ":" ws "true" ws ( "," ws "\"reason\"" ws ":" ws str )?
num     ::= "-"? ( "0" | [1-9] digit* ) ( "." digit* )? ( [eE] [+\-]? digit+ )?
digit   ::= [0-9]
str     ::= "\"" ( [^"\\] | "\\" any )* "\""
any     ::= .
ws      ::= [ \t\n\r]*"""
}
