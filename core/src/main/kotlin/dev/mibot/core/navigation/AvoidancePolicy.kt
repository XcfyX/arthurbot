package dev.mibot.core.navigation

import dev.mibot.core.navigation.AvoidanceRule.R_ALTERNATIVE_PASSABLE
import dev.mibot.core.navigation.AvoidanceRule.R_ALL_DIRECTIONS_UNKNOWN
import dev.mibot.core.navigation.AvoidanceRule.R_APPROACH_TREND
import dev.mibot.core.navigation.AvoidanceRule.R_DESIRED_BLOCKED
import dev.mibot.core.navigation.AvoidanceRule.R_DESIRED_PASSABLE
import dev.mibot.core.navigation.AvoidanceRule.R_DESIRED_UNKNOWN
import dev.mibot.core.navigation.AvoidanceRule.R_NO_ALTERNATIVE
import dev.mibot.core.navigation.AvoidanceRule.R_RETREAT_BLOCKED
import dev.mibot.core.navigation.AvoidanceRule.R_RETREAT_ON_APPROACH
import dev.mibot.core.navigation.AvoidanceRule.R_SOURCE_NOT_LIVE
import dev.mibot.core.state.Direction
import dev.mibot.core.vision.ObjectMotion
import dev.mibot.core.vision.VisualFactSource
import dev.mibot.core.vision.VisualSceneFacts

/**
 * Local avoidance policy: passability map + desired heading in, one traceable recommendation out.
 *
 * ## Design rules
 *  1. **Conservative by construction.** Any key direction that is [Passability.UNKNOWN] refuses
 *     motion. UNKNOWN means "no proof", and no proof is not permission. This is the same iron law as
 *     the rest of the project: *camera saw nothing != clear path*.
 *  2. **Traceable.** Every decision records the rules it evaluated (matched AND unmatched), the
 *     evidence references it used, and a plain-language reason. See [MotionDecisionTrace].
 *  3. **Honest about dynamics.** An [ObjectMotion] with `relativeApproach > 0` participates, but it
 *     is always labelled an *image-space trend*, never a time-to-collision. There is no metric TTC
 *     anywhere in this file, because a monocular box growth rate cannot produce one.
 *  4. **Not a motion credential.** Nothing here is a `MotionEvidence` or a `Permit`; a PROCEED here
 *     still has to pass `SafetyValidator`.
 *  5. **No blind retreat.** Backing up needs its own measured rear clearance ([RearClearanceEvidence])
 *     inside its validity window; the forward camera cannot vouch for what the chassis reverses into.
 *     Unknown, stale or too-tight rear evidence never yields RETREAT — it yields TURN or STOP.
 */

/** What the policy recommends. PROCEED is the only outcome that permits motion. */
enum class AvoidanceOutcome { PROCEED, STOP, RETREAT, TURN, UNKNOWN_REFUSE }

/** Named, individually auditable rules. The name is what shows up in a trace. */
enum class AvoidanceRule(val description: String) {
    R_SOURCE_NOT_LIVE("证据不是实时摄像头画面（回放/合成），不得作为运动依据"),
    R_ALL_DIRECTIONS_UNKNOWN("所有方向都没有证据，无法判断可通行性"),
    R_DESIRED_UNKNOWN("期望方向没有证据：未检测到物体不等于可通行"),
    R_DESIRED_BLOCKED("期望方向被明确阻挡"),
    R_DESIRED_PASSABLE("期望方向有测距支撑的可通行证据"),
    R_APPROACH_TREND("期望方向存在图像空间接近趋势（非 TTC，不能当停止距离）"),
    R_ALTERNATIVE_PASSABLE("存在其他有证据支撑的可通行方向，可转向绕行"),
    R_NO_ALTERNATIVE("没有任何有证据支撑的可通行方向，只能停或退"),
    R_RETREAT_ON_APPROACH("期望方向受阻、存在接近趋势，且后方净空已测得，后退比转向更保守"),
    R_RETREAT_BLOCKED("后方未知、证据过期或净空不足：禁止自主后退，改选转向或停止"),
}

/** An image-space approach trend, resolved to a direction. Never a speed and never a TTC. */
data class ImageSpaceTrend(
    val direction: Direction,
    val className: String,
    val relativeApproach: Double,
    val windowMs: Long,
    val source: VisualFactSource,
    val observedAtMs: Long,
) {
    init {
        require(relativeApproach.isFinite()) { "relativeApproach must be finite" }
        require(windowMs >= 0) { "windowMs must be >= 0" }
        require(observedAtMs >= 0) { "observedAtMs must be >= 0" }
    }

    /** Wording used everywhere this trend is reported. */
    val disclaimer: String get() = "图像空间趋势（${"%.2f".format(relativeApproach)}，窗口 ${windowMs}ms）：不是米制速度，也不是 TTC/停止距离"
}

/**
 * Resolve image-space motion to directions by matching [ObjectMotion.className] against the
 * currently detected objects. Only positive (apparent approach) trends are returned.
 *
 * Matching is by class name only — the same weak matcher `buildVisualFacts` uses — so a match can
 * pair two different objects of the same class. That is precisely why the result is a *trend* and
 * is never promoted to a metric claim.
 */
fun imageSpaceTrends(facts: VisualSceneFacts?, nowMs: Long): List<ImageSpaceTrend> {
    if (facts == null || !facts.isFreshAt(nowMs)) return emptyList()
    val observedAt = facts.observedAtMs ?: return emptyList()
    val byClass = facts.detectedObjects.groupBy { it.className.lowercase() }
    return facts.motion.mapNotNull { motion ->
        val approach = motion.relativeApproach ?: return@mapNotNull null
        if (approach <= APPROACH_EPSILON) return@mapNotNull null
        val target = byClass[motion.className.lowercase()]?.firstOrNull() ?: return@mapNotNull null
        ImageSpaceTrend(target.direction, motion.className, approach, motion.elapsedMs, facts.source, observedAt)
    }
}

/** Below this the apparent-size change is noise, not a trend. */
const val APPROACH_EPSILON: Double = 0.05

/**
 * Measured clearance behind the chassis for one retreat decision.
 *
 * Deliberately separate from [PassabilityMap]: its directions are LEFT/CENTER/
 * RIGHT of the *body*, and none of them describes the space the robot backs
 * into. A retreat therefore needs its own rear measurement; `null` means "no
 * rear evidence", and no rear evidence never authorises backing up.
 *
 * @param minClearanceM pessimistic lower bound of the measured free distance
 *   behind the chassis (the measurement interval's near end, never its centre).
 * @param requiredClearanceM clearance a retreat requires; below it the rear
 *   counts as blocked.
 */
data class RearClearanceEvidence(
    val observedAtMs: Long,
    val validUntilMs: Long,
    val minClearanceM: Double,
    val requiredClearanceM: Double = DEFAULT_RETREAT_CLEARANCE_M,
    val source: PassabilitySource = PassabilitySource.DEPTH,
    val detail: String = "测得后方净空",
) {
    init {
        require(observedAtMs >= 0) { "observedAtMs must be >= 0" }
        require(validUntilMs >= observedAtMs) { "validUntilMs must not precede observedAtMs" }
        require(minClearanceM.isFinite() && minClearanceM >= 0.0) {
            "minClearanceM must be finite and >= 0"
        }
        require(requiredClearanceM.isFinite() && requiredClearanceM >= 0.0) {
            "requiredClearanceM must be finite and >= 0"
        }
        require(source in CLEARANCE_CAPABLE_SOURCES) {
            "rear clearance requires a measuring source; $source cannot establish it"
        }
        require(detail.isNotBlank()) { "rear clearance needs a stated reason" }
    }

    /** True only while the measurement is inside its validity window. */
    fun isFreshAt(nowMs: Long): Boolean = nowMs in observedAtMs..validUntilMs

    /** True when the measured lower bound covers the retreat requirement. */
    val isClear: Boolean get() = minClearanceM >= requiredClearanceM

    companion object {
        /** Policy threshold for backing off, not a measured stopping distance. */
        const val DEFAULT_RETREAT_CLEARANCE_M: Double = 0.35
    }
}

/**
 * Stateful policy wrapper: holds the monotonic decision id and the trace log, so callers get a
 * queryable history of *why* each recommendation was made.
 */
class AvoidancePolicy(private val traceLog: DecisionTraceLog = DecisionTraceLog()) {

    val traces: DecisionTraceLog get() = traceLog

    private var nextId = 0L

    /** Decide and record. */
    fun decide(
        map: PassabilityMap,
        desiredDirection: Direction,
        nowMs: Long,
        visualFacts: VisualSceneFacts? = null,
        rearClearance: RearClearanceEvidence? = null,
    ): MotionDecisionTrace {
        require(nowMs >= 0) { "monotonic time required" }
        val current = map.at(nowMs)
        val trends = imageSpaceTrends(visualFacts, nowMs)
        val trace = evaluate(current, desiredDirection, nowMs, trends, rearClearance)
        traceLog.record(trace)
        return trace
    }

    /** Pure core: same inputs, same decision, no hidden state beyond the supplied id. */
    internal fun evaluate(
        map: PassabilityMap,
        desiredDirection: Direction,
        nowMs: Long,
        trends: List<ImageSpaceTrend>,
        rearClearance: RearClearanceEvidence? = null,
    ): MotionDecisionTrace {
        val evaluations = mutableListOf<RuleEvaluation>()
        val evidence = mutableListOf<EvidenceRef>()
        val source = map.factSource

        fun passabilityRef(direction: Direction): EvidenceRef {
            val zone = map[direction]
            return EvidenceRef(TraceEvidenceKind.PASSABILITY, direction, zone.source?.name ?: "NO_EVIDENCE",
                zone.reason, zone.observedAtMs, zone.validUntilMs)
        }

        fun decide(
            outcome: AvoidanceOutcome,
            reason: String,
            turn: Direction? = null,
            extra: List<EvidenceRef> = emptyList(),
        ): MotionDecisionTrace {
            val summary = DecisionInputSummary(
                desiredDirection = desiredDirection,
                passabilitySummary = map.summary(),
                allDirectionsUnknown = map.allUnknown,
                visualFactSource = source,
                approachTrendCount = trends.size,
                mapEstimatedAtMs = map.estimatedAtMs,
                mapAgeMs = (nowMs - map.estimatedAtMs).coerceAtLeast(0),
            )
            return MotionDecisionTrace(nextId++, nowMs, summary, evaluations.toList(), outcome, turn, reason,
                evidence + extra)
        }

        // --- Rule 1: provenance. Non-live data can never authorize motion. -----------------------
        val notLive = source != null && source != VisualFactSource.LIVE_CAMERA
        evaluations += RuleEvaluation(R_SOURCE_NOT_LIVE, notLive,
            if (notLive) "证据来源为 $source，不是 LIVE_CAMERA；回放/合成数据只能用于测试与回放，不能授权运动"
            else "证据来源为 ${source?.name ?: "无视觉事实"}，可参与判断")
        if (notLive) {
            evidence += EvidenceRef(TraceEvidenceKind.VISUAL_FACT, null, source!!.name,
                "非实时数据源，已拒绝授权运动")
            return decide(AvoidanceOutcome.UNKNOWN_REFUSE,
                "拒绝运动：本次决策基于 $source 数据（回放/合成），不能与实时摄像头混淆，也不能作为运动依据。")
        }

        // --- Rule 2: total ignorance refuses. ----------------------------------------------------
        evaluations += RuleEvaluation(R_ALL_DIRECTIONS_UNKNOWN, map.allUnknown,
            if (map.allUnknown) "三个方向均为 UNKNOWN：没有任何测距或检测证据" else "至少一个方向有证据")
        if (map.allUnknown) {
            Direction.entries.forEach { evidence += passabilityRef(it) }
            return decide(AvoidanceOutcome.UNKNOWN_REFUSE,
                "拒绝运动：所有方向均为 UNKNOWN。没有任何测距证据；'没有检测到物体'不是'前方安全'。")
        }

        val desired = map[desiredDirection]
        val desiredTrend = trends.filter { it.direction == desiredDirection }
        val alternative = Direction.entries
            .filter { it != desiredDirection && map[it].state == Passability.PASSABLE }

        // --- Rule 3: desired direction unknown refuses. ------------------------------------------
        evaluations += RuleEvaluation(R_DESIRED_UNKNOWN, desired.state == Passability.UNKNOWN,
            "期望方向 ${desiredDirection.name} 结论为 ${desired.state}：${desired.reason}")
        if (desired.state == Passability.UNKNOWN) {
            evidence += passabilityRef(desiredDirection)
            return decide(AvoidanceOutcome.UNKNOWN_REFUSE,
                "拒绝运动：期望方向 ${desiredDirection.name} 无证据支撑（UNKNOWN）。缺证据时必须拒绝，而不是假定可通行。")
        }

        // --- Rule 4: blocked desired direction. --------------------------------------------------
        val blocked = desired.state == Passability.BLOCKED
        evaluations += RuleEvaluation(R_DESIRED_BLOCKED, blocked, desired.reason)
        if (blocked) {
            evidence += passabilityRef(desiredDirection)

            val approaching = desiredTrend.isNotEmpty()
            evaluations += RuleEvaluation(R_APPROACH_TREND, approaching,
                if (approaching) desiredTrend.joinToString("；") { it.disclaimer }
                else "期望方向没有图像空间接近趋势")
            desiredTrend.forEach {
                evidence += EvidenceRef(TraceEvidenceKind.MOTION_TREND, it.direction, it.source.name, it.disclaimer,
                    it.observedAtMs, null)
            }

            // Retreat beats turning when something is trending toward us, but only
            // when the space behind the chassis is proven clear *now*: backing up
            // blind is the one direction the forward camera cannot vouch for.
            val rear = rearClearance
            val rearFresh = rear != null && rear.isFreshAt(nowMs)
            val rearClear = rear != null && rearFresh && rear.isClear
            evaluations += RuleEvaluation(R_RETREAT_ON_APPROACH, approaching && rearClear,
                when {
                    !approaching -> "无接近趋势，无需后退"
                    rear == null -> "存在接近趋势，但没有后方净空证据，禁止后退"
                    !rearFresh -> "存在接近趋势，但后方证据已过期（观察 ${rear.observedAtMs}ms，" +
                        "有效至 ${rear.validUntilMs}ms），禁止后退"
                    !rear.isClear -> "存在接近趋势，但后方净空 ${"%.2f".format(rear.minClearanceM)}m " +
                        "小于要求 ${"%.2f".format(rear.requiredClearanceM)}m，禁止后退"
                    else -> "存在接近趋势且后方净空已验证，选择后退而非转向"
                })
            evaluations += RuleEvaluation(R_RETREAT_BLOCKED, approaching && !rearClear,
                when {
                    !approaching -> "没有接近趋势，不涉及后退"
                    rearClear -> "后方净空已验证，允许后退"
                    else -> "后方未知、过期或受阻，禁止静默后退"
                })
            if (approaching && rearClear) {
                evidence += EvidenceRef(
                    TraceEvidenceKind.REAR_CLEARANCE, null, rear!!.source.name,
                    "${rear.detail}（最小净空 ${"%.2f".format(rear.minClearanceM)}m，" +
                        "要求 ${"%.2f".format(rear.requiredClearanceM)}m）",
                    rear.observedAtMs, rear.validUntilMs,
                )
                return decide(AvoidanceOutcome.RETREAT,
                    "后退：${desiredDirection.name} 方向受阻且检测到图像空间接近趋势（非 TTC，仅趋势）。" +
                        "后方净空已验证 ${"%.2f".format(rear.minClearanceM)}m，后退比转向更保守。")
            }
            if (approaching && rear != null) {
                evidence += EvidenceRef(
                    TraceEvidenceKind.REAR_CLEARANCE, null, rear.source.name,
                    "后方净空不足或已过期，未选择后退", rear.observedAtMs, rear.validUntilMs,
                )
            }
            val retreatRefusal = if (approaching) "（未后退：后方没有新鲜、测得的净空证据）" else ""

            val hasAlternative = alternative.isNotEmpty()
            evaluations += RuleEvaluation(R_ALTERNATIVE_PASSABLE, hasAlternative,
                if (hasAlternative) "可通行备选方向：${alternative.joinToString("、") { it.name }}"
                else "没有任何方向具备测距支撑的可通行证据")
            if (hasAlternative) {
                alternative.forEach { evidence += passabilityRef(it) }
                return decide(AvoidanceOutcome.TURN,
                    "转向：${desiredDirection.name} 方向受阻，${alternative.first().name} 方向有测距支撑的可通行证据。" +
                        retreatRefusal,
                    turn = alternative.first())
            }

            evaluations += RuleEvaluation(R_NO_ALTERNATIVE, true, "所有方向都受阻或无证据，停止")
            return decide(AvoidanceOutcome.STOP,
                "停止：${desiredDirection.name} 方向受阻，且没有任何方向有测距支撑的可通行证据。" +
                    retreatRefusal)
        }

        // --- Rule 5: passable but with an approach trend: stop conservatively. -------------------
        val approaching = desiredTrend.isNotEmpty()
        evaluations += RuleEvaluation(R_APPROACH_TREND, approaching,
            if (approaching) desiredTrend.joinToString("；") { it.disclaimer }
            else "期望方向没有图像空间接近趋势")
        if (approaching) {
            evidence += passabilityRef(desiredDirection)
            desiredTrend.forEach {
                evidence += EvidenceRef(TraceEvidenceKind.MOTION_TREND, it.direction, it.source.name, it.disclaimer,
                    it.observedAtMs, null)
            }
            return decide(AvoidanceOutcome.STOP,
                "停止：${desiredDirection.name} 方向虽有测距支撑的可通行证据，但存在图像空间接近趋势。" +
                    "该趋势不是 TTC，无法给出停止距离，因此保守停止。")
        }

        // --- Rule 6: proceed. --------------------------------------------------------------------
        evaluations += RuleEvaluation(R_DESIRED_PASSABLE, true, desired.reason)
        evidence += passabilityRef(desiredDirection)
        return decide(AvoidanceOutcome.PROCEED,
            "继续：${desiredDirection.name} 方向有测距支撑的可通行证据，且无接近趋势。" +
                "注意：本结论仍需通过 SafetyValidator 才能执行。")
    }
}
