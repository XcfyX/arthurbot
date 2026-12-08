package dev.mibot.core.navigation

import dev.mibot.core.state.Direction
import dev.mibot.core.vision.VisualFactSource

/**
 * Traceable decision records for avoidance.
 *
 * The user-facing requirement this file answers is literally: **"刚才为什么没有执行成功？"**
 * A decision that only returns "STOP" is unarguable; a decision that returns "STOP because rule
 * R_DESIRED_BLOCKED_RETREAT matched, on CENTER evidence from CAMERA_2D at t=1234, whose window
 * expires at t=3434" can be audited, argued with and reproduced.
 *
 * Every record therefore carries: an id, the input summary, the rules that were evaluated (matched
 * and not matched), the outcome, the refusal/stop reason, the evidence references, and the time.
 * Records are append-only and bounded; nothing here is a motion credential.
 */

/** Which pipeline a piece of evidence came from, as reported in a trace. */
enum class TraceEvidenceKind { VISUAL_FACT, PASSABILITY, DEPTH, RANGE, ODOMETRY, MOTION_TREND, REAR_CLEARANCE }

/**
 * A pointer to the evidence a rule relied on. Deliberately a *reference* (kind + direction + source
 * + detail) rather than a copy of the payload, so a trace never launders evidence into a new claim.
 */
data class EvidenceRef(
    val kind: TraceEvidenceKind,
    val direction: Direction?,
    val source: String,
    val detail: String,
    val observedAtMs: Long? = null,
    val validUntilMs: Long? = null,
) {
    init {
        require(source.isNotBlank()) { "evidence reference needs a source" }
        require(detail.isNotBlank()) { "evidence reference needs a detail" }
    }
}

/** Outcome of evaluating one rule. Non-matching rules are recorded too — they explain the decision. */
data class RuleEvaluation(
    val rule: AvoidanceRule,
    val matched: Boolean,
    val explanation: String,
) {
    init { require(explanation.isNotBlank()) { "a rule evaluation needs an explanation" } }
}

/** Compact, replayable summary of what the policy was looking at. */
data class DecisionInputSummary(
    val desiredDirection: Direction,
    val passabilitySummary: String,
    val allDirectionsUnknown: Boolean,
    val visualFactSource: VisualFactSource?,
    val approachTrendCount: Int,
    val mapEstimatedAtMs: Long,
    val mapAgeMs: Long,
) {
    /** True when the underlying data is not a live camera frame. */
    val isReplayOrSynthetic: Boolean
        get() = visualFactSource != null && visualFactSource != VisualFactSource.LIVE_CAMERA

    fun describe(): String = buildString {
        append("期望方向 ${desiredDirection.name}；")
        append("通行图[${passabilitySummary}]；")
        if (allDirectionsUnknown) append("所有方向均为 UNKNOWN；")
        append("数据来源 ${visualFactSource?.name ?: "无视觉事实"}；")
        append("接近趋势 ${approachTrendCount} 项；")
        append("通行图年龄 ${mapAgeMs}ms")
    }
}

/**
 * One complete avoidance decision record.
 *
 * @param decisionId monotonic within a policy instance.
 * @param outcome the recommendation.
 * @param turnDirection present exactly when [outcome] is [AvoidanceOutcome.TURN].
 * @param reason the human-readable refusal/stop/proceed reason.
 */
data class MotionDecisionTrace(
    val decisionId: Long,
    val decidedAtMs: Long,
    val input: DecisionInputSummary,
    val evaluations: List<RuleEvaluation>,
    val outcome: AvoidanceOutcome,
    val turnDirection: Direction?,
    val reason: String,
    val evidence: List<EvidenceRef>,
) {
    init {
        require(decisionId >= 0) { "decisionId must be >= 0" }
        require(decidedAtMs >= 0) { "decidedAtMs must be >= 0" }
        require(reason.isNotBlank()) { "a decision needs a reason" }
        require((outcome == AvoidanceOutcome.TURN) == (turnDirection != null)) {
            "turnDirection must be present exactly when the outcome is TURN"
        }
    }

    val matchedRules: List<AvoidanceRule> get() = evaluations.filter { it.matched }.map { it.rule }

    /** True when the recommendation refuses to move. */
    val refusedMotion: Boolean
        get() = outcome != AvoidanceOutcome.PROCEED

    /** One-line audit string; suitable for logs and for answering "why". */
    fun explain(): String = buildString {
        append("决策 #$decisionId @${decidedAtMs}ms：${outcome.name}")
        if (turnDirection != null) append("(${turnDirection.name})")
        append("；原因：$reason")
        append("；触发规则：${matchedRules.joinToString("、") { it.name }.ifEmpty { "无" }}")
        append("；输入：${input.describe()}")
        if (evidence.isNotEmpty()) {
            append("；证据：")
            append(evidence.joinToString("；") { "${it.kind}/${it.source}" })
        }
    }
}

/**
 * Append-only, bounded trace log. Supports the explicit product question "why did the last action
 * not execute?" without re-deriving anything from world state.
 */
class DecisionTraceLog(private val capacity: Int = 64) {
    init { require(capacity >= 1) { "capacity must be >= 1" } }

    private val records = ArrayDeque<MotionDecisionTrace>()

    val size: Int get() = records.size

    @Synchronized
    fun record(trace: MotionDecisionTrace): MotionDecisionTrace {
        records.addLast(trace)
        while (records.size > capacity) records.removeFirst()
        return trace
    }

    @Synchronized
    fun latest(): MotionDecisionTrace? = records.lastOrNull()

    @Synchronized
    fun byId(decisionId: Long): MotionDecisionTrace? = records.firstOrNull { it.decisionId == decisionId }

    @Synchronized
    fun all(): List<MotionDecisionTrace> = records.toList()

    @Synchronized
    fun latestRefusal(): MotionDecisionTrace? = records.lastOrNull { it.refusedMotion }

    /**
     * The product use case: a plain-language answer to "为什么刚才没有执行成功？".
     * Returns null when nothing has been refused (i.e. nothing needs explaining).
     */
    fun whyNotExecuted(): String? = latestRefusal()?.let { trace ->
        buildString {
            append("上一次运动请求未执行：${trace.reason}")
            append("（决策 #${trace.decisionId}，${trace.outcome.name}")
            if (trace.turnDirection != null) append("→${trace.turnDirection.name}")
            append("；规则 ${trace.matchedRules.joinToString("、") { it.name }}）")
            if (trace.input.isReplayOrSynthetic) {
                append("。注意：本次决策使用的是 ${trace.input.visualFactSource} 数据，不是实时摄像头。")
            }
        }
    }

    /** Structured variant of [whyNotExecuted] for callers that want the record itself. */
    fun explanationFor(decisionId: Long): String? = byId(decisionId)?.explain()

    @Synchronized
    fun clear() = records.clear()
}
