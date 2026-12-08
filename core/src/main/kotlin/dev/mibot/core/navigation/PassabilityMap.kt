package dev.mibot.core.navigation

import dev.mibot.core.state.Direction
import dev.mibot.core.vision.DepthAvailability
import dev.mibot.core.vision.DepthEstimate
import dev.mibot.core.vision.FactFreshness
import dev.mibot.core.vision.FusedRange
import dev.mibot.core.vision.MetricDistance
import dev.mibot.core.vision.RangeState
import dev.mibot.core.vision.VisualFactSource
import dev.mibot.core.vision.VisualSceneFacts

/**
 * Local passability estimation for Mi 9.
 *
 * ## The one invariant this file exists to protect
 * **Not detecting an object is not evidence that a direction is passable.**
 *
 * That sentence is enforced by the type system here, not by a comment:
 *
 *  - Every direction always has a verdict, and the verdict is three-state
 *    ([Passability.PASSABLE] / [Passability.BLOCKED] / [Passability.UNKNOWN]).
 *  - [Passability.UNKNOWN] is the default, and the ONLY state reachable with no evidence. There is
 *    no code path that turns "no objects detected", "no range sample", or "an empty list" into
 *    PASSABLE.
 *  - [Passability.PASSABLE] cannot be constructed without a [ClearanceEvidence], and a
 *    [ClearanceEvidence] cannot be built from [PassabilitySource.CAMERA_2D]. A 2D detection is a
 *    warning heuristic, never a motion permission; this mirrors
 *    `EvidenceSource.CAMERA_2D` being refused by `SafetyValidator`.
 *  - A relative (uncalibrated) depth is not meters, so it never produces a clearance either.
 *
 * Every verdict carries its provenance ([PassabilityEvidence.source]), confidence, observation
 * timestamp and expiry. Expiry degrades to UNKNOWN — see [DirectionPassability.at] and
 * [PassabilityMap.at].
 *
 * Nothing in this file is a `dev.mibot.core.safety.MotionEvidence` and nothing here grants motion.
 */

/** Three-state passability. UNKNOWN is not a placeholder: it is the honest answer "I have no proof". */
enum class Passability { PASSABLE, BLOCKED, UNKNOWN }

/** Which pipeline produced a passability evidence item. Reported verbatim on every verdict. */
enum class PassabilitySource {
    /** Two-dimensional boxes only. Can flag an obstruction; can NEVER establish clearance. */
    CAMERA_2D,

    /** Calibrated depth in meters (with an uncertainty interval). */
    DEPTH,

    /** Calibrated time-of-flight range. */
    TOF,

    /** Traversal history: we actually drove through and did/did not get stopped. */
    ODOMETRY,
}

/**
 * Sources that are allowed to carry a *measured* clearance. `CAMERA_2D` is deliberately absent:
 * a bounding box has no metric depth, so it can never say "there is room".
 *
 * `ODOMETRY` is present only because a completed traversal can carry a *weak* clearance
 * ([EvidenceGrade.INFERRED]); see [ClearanceEvidence.grade] and [DirectionPassability.passable].
 */
val CLEARANCE_CAPABLE_SOURCES: Set<PassabilitySource> =
    setOf(PassabilitySource.DEPTH, PassabilitySource.TOF, PassabilitySource.ODOMETRY)

/**
 * How strong the evidence behind a clearance is.
 *
 * [MEASURED] is a distance observation (depth/ToF). [INFERRED] is a traversal history: the robot
 * happened to drive through, which is useful context but cannot by itself promote an unobserved
 * direction to PASSABLE.
 */
enum class EvidenceGrade { MEASURED, INFERRED }

/**
 * One piece of passability evidence. Sealed so the two meanings ("something is in the way" vs
 * "there is measured room") cannot be confused, and so the clearance variant can enforce its own
 * source restriction in an `init` block.
 */
sealed interface PassabilityEvidence {
    val source: PassabilitySource
    val direction: Direction
    val observedAtMs: Long
    val validUntilMs: Long
    val confidence: Double

    /** Provenance of any underlying visual facts, so a replay fixture is never read as live. */
    val visualSource: VisualFactSource?

    /** Short, human-readable justification; shown in decision traces. */
    val detail: String
}

/** Something occupies the direction. [PassabilitySource.CAMERA_2D] is allowed here (blocking is safe). */
data class ObstructionEvidence(
    override val source: PassabilitySource,
    override val direction: Direction,
    override val observedAtMs: Long,
    override val validUntilMs: Long,
    override val confidence: Double,
    override val visualSource: VisualFactSource? = null,
    override val detail: String,
) : PassabilityEvidence {
    init {
        require(observedAtMs >= 0) { "observedAtMs must be >= 0" }
        require(validUntilMs >= observedAtMs) { "validUntilMs must not precede observedAtMs" }
        require(confidence.isFinite() && confidence in 0.0..1.0) { "confidence must be in [0,1]" }
        require(detail.isNotBlank()) { "obstruction evidence needs a stated reason" }
    }
}

/**
 * A *measured* clearance. Construction is impossible without a clearance-capable source, which is
 * what makes "no detection -> PASSABLE" unrepresentable rather than merely discouraged.
 *
 * @param minClearanceM conservative lower bound of the free distance (already the pessimistic end of
 *   the measurement interval, i.e. `MetricDistance.minMeters`).
 * @param uncertaintyM the measurement half-width, retained for diagnostics.
 * @param grade [EvidenceGrade.INFERRED] for traversal history; such a clearance may be reported
 *   but never becomes a PASSABLE verdict on its own.
 */
data class ClearanceEvidence(
    override val source: PassabilitySource,
    override val direction: Direction,
    override val observedAtMs: Long,
    override val validUntilMs: Long,
    override val confidence: Double,
    val minClearanceM: Double,
    val uncertaintyM: Double,
    override val visualSource: VisualFactSource? = null,
    override val detail: String = "已测得安全间距",
    val grade: EvidenceGrade = EvidenceGrade.MEASURED,
) : PassabilityEvidence {
    init {
        require(source in CLEARANCE_CAPABLE_SOURCES) {
            "PASSABLE requires measured clearance; source $source cannot establish it " +
                "(CAMERA_2D is a 2D warning heuristic, not a motion permission)"
        }
        require(observedAtMs >= 0) { "observedAtMs must be >= 0" }
        require(validUntilMs >= observedAtMs) { "validUntilMs must not precede observedAtMs" }
        require(confidence.isFinite() && confidence in 0.0..1.0) { "confidence must be in [0,1]" }
        require(minClearanceM.isFinite() && minClearanceM >= 0.0) { "minClearanceM must be finite and >= 0" }
        require(uncertaintyM.isFinite() && uncertaintyM >= 0.0) { "uncertaintyM must be finite and >= 0" }
        require(detail.isNotBlank()) { "clearance evidence needs a stated reason" }
        require(source != PassabilitySource.ODOMETRY || grade == EvidenceGrade.INFERRED) {
            "ODOMETRY is traversal history; it can only be INFERRED evidence, never MEASURED clearance"
        }
    }
}

/**
 * The verdict for one direction.
 *
 * Invariants, enforced in [init]:
 *  - PASSABLE <=> a [ClearanceEvidence] from a clearance-capable source is present
 *  - BLOCKED  <=> an [ObstructionEvidence] is present
 *  - UNKNOWN  <=> no evidence at all
 *
 * There is no public constructor: use [unknown] / [blocked] / [passable]. Note that the generated
 * `copy()` re-runs [init] (it delegates to the primary constructor), so `copy(state = PASSABLE)` on
 * an UNKNOWN verdict fails the `require` below rather than fabricating passability from nothing.
 */
data class DirectionPassability private constructor(
    val direction: Direction,
    val state: Passability,
    val evidence: PassabilityEvidence?,
    val confidence: Double,
    val observedAtMs: Long?,
    val validUntilMs: Long?,
    val reason: String,
) {
    init {
        when (state) {
            Passability.PASSABLE -> {
                val clearance = evidence
                require(clearance is ClearanceEvidence) {
                    "PASSABLE requires explicit clearance evidence; absence of a detection is never passability"
                }
                // Re-checked here rather than only in ClearanceEvidence.init: this is the final gate, so
                // it must not depend on how the evidence object was produced.
                require(clearance.source in CLEARANCE_CAPABLE_SOURCES) {
                    "PASSABLE requires a clearance-capable source; ${clearance.source} cannot establish clearance"
                }
                // A completed traversal is inferred, not measured. It may be reported as weak
                // context, but it must never be the sole reason a direction becomes PASSABLE.
                require(clearance.grade == EvidenceGrade.MEASURED) {
                    "PASSABLE requires measured clearance; ${clearance.grade} evidence is too weak on its own"
                }
            }
            Passability.BLOCKED -> require(evidence is ObstructionEvidence) {
                "BLOCKED requires explicit obstruction evidence"
            }
            Passability.UNKNOWN -> require(evidence == null) { "UNKNOWN must not carry evidence" }
        }
        require(confidence.isFinite() && confidence in 0.0..1.0) { "confidence must be in [0,1]" }
        require(reason.isNotBlank()) { "every verdict needs a stated reason" }
        if (state != Passability.UNKNOWN) {
            require(observedAtMs != null && validUntilMs != null && validUntilMs!! >= observedAtMs!!) {
                "a decided verdict must carry an observation time and a non-earlier expiry"
            }
        }
    }

    val source: PassabilitySource? get() = evidence?.source
    val visualSource: VisualFactSource? get() = evidence?.visualSource

    /** True only while the evidence is inside its validity window and dated in the past. */
    fun isFreshAt(nowMs: Long): Boolean {
        val at = observedAtMs ?: return false
        val until = validUntilMs ?: return false
        return state != Passability.UNKNOWN && nowMs in at..until
    }

    /** Expired (or future-dated) verdicts degrade to UNKNOWN instead of lingering as a stale claim. */
    fun at(nowMs: Long): DirectionPassability {
        require(nowMs >= 0) { "monotonic time required" }
        if (state == Passability.UNKNOWN || isFreshAt(nowMs)) return this
        val age = observedAtMs?.let { nowMs - it }
        return unknown(
            direction,
            "通行结论已过期并降级为 UNKNOWN（依据来源 $source，${
                if (age != null && age >= 0) "${age}ms 前观察" else "时间戳异常"
            }）；过期证据不能继续支撑通行判断。",
        )
    }

    companion object {
        /** No evidence. This is the ONLY default, and the ONLY state reachable without evidence. */
        fun unknown(direction: Direction, reason: String): DirectionPassability =
            DirectionPassability(direction, Passability.UNKNOWN, null, 0.0, null, null, reason)

        /** Explicit obstruction. */
        fun blocked(direction: Direction, evidence: ObstructionEvidence,
            reason: String = evidence.detail): DirectionPassability =
            DirectionPassability(direction, Passability.BLOCKED, evidence, evidence.confidence,
                evidence.observedAtMs, evidence.validUntilMs, reason)

        /** Explicit, sourced clearance. Unreachable without [ClearanceEvidence]. */
        fun passable(direction: Direction, evidence: ClearanceEvidence,
            reason: String = evidence.detail): DirectionPassability =
            DirectionPassability(direction, Passability.PASSABLE, evidence, evidence.confidence,
                evidence.observedAtMs, evidence.validUntilMs, reason)
    }
}

/**
 * A complete, total passability picture: every direction always has a verdict.
 *
 * @param factSource provenance of the visual facts that fed this map, or null when no visual facts
 *   were involved. `REPLAY_FIXTURE` / `SYNTHETIC` must never be read as `LIVE_CAMERA`.
 */
data class PassabilityMap(
    val zones: Map<Direction, DirectionPassability>,
    val estimatedAtMs: Long,
    val factSource: VisualFactSource? = null,
    val notes: List<String> = emptyList(),
) {
    init {
        require(estimatedAtMs >= 0) { "estimatedAtMs must be >= 0" }
        val missing = Direction.entries.filterNot { it in zones }
        require(missing.isEmpty()) { "every direction needs a verdict (missing: $missing); unknown is expressed, not omitted" }
    }

    operator fun get(direction: Direction): DirectionPassability = zones.getValue(direction)

    /**
     * Age-bounded view: expired verdicts become UNKNOWN. [estimatedAtMs] is preserved, because it is
     * when the evidence was gathered — overwriting it with "now" would hide how old the map is.
     */
    fun at(nowMs: Long): PassabilityMap {
        require(nowMs >= 0) { "monotonic time required" }
        return copy(zones = zones.mapValues { it.value.at(nowMs) })
    }

    /** Age of this map at [nowMs]; what a decision trace reports as the input's freshness. */
    fun ageMsAt(nowMs: Long): Long {
        require(nowMs >= 0) { "monotonic time required" }
        return (nowMs - estimatedAtMs).coerceAtLeast(0)
    }

    fun directionsWith(state: Passability): List<Direction> =
        Direction.entries.filter { zones.getValue(it).state == state }

    /** True when nothing is known anywhere — the honest initial state. */
    val allUnknown: Boolean get() = Direction.entries.all { zones.getValue(it).state == Passability.UNKNOWN }

    fun summary(): String = Direction.entries.joinToString("、") { "${it.name}=${zones.getValue(it).state}" }

    companion object {
        /** Everything unknown. No evidence has been produced, so no claim is made. */
        fun unknownAll(nowMs: Long, reason: String, factSource: VisualFactSource? = null): PassabilityMap =
            PassabilityMap(Direction.entries.associateWith { DirectionPassability.unknown(it, reason) },
                nowMs, factSource)
    }
}

/** A single traversal of a direction: the robot actually went through it and observed the outcome. */
data class TraversalRecord(
    val direction: Direction,
    val observedAtMs: Long,
    val validUntilMs: Long,
    val travelledM: Double,
    val blockedDuring: Boolean,
    val confidence: Double,
) {
    init {
        require(observedAtMs >= 0) { "observedAtMs must be >= 0" }
        require(validUntilMs >= observedAtMs) { "validUntilMs must not precede observedAtMs" }
        require(travelledM.isFinite() && travelledM >= 0.0) { "travelledM must be finite and >= 0" }
        require(confidence.isFinite() && confidence in 0.0..1.0) { "confidence must be in [0,1]" }
    }

    fun isValidAt(nowMs: Long): Boolean = nowMs in observedAtMs..validUntilMs
}

/** Estimator policy. Thresholds are explicit so a misconfiguration is visible, not implicit. */
data class PassabilityConfig(
    /** Free distance below which a direction counts as blocked. */
    val minClearanceM: Double = 0.45,
    /** Evidence below this confidence is ignored entirely. */
    val minConfidence: Double = 0.30,
    /** Minimum 2D box confidence before a detection may flag an obstruction (never a clearance). */
    val camera2dObstructionConfidence: Double = 0.40,
    /** Validity window applied to evidence whose source only carries a timestamp. */
    val defaultValidityMs: Long = 1_200,
    /** Minimum travelled distance before a clean odometry traversal counts as weak clearance. */
    val odometryMinTravelledM: Double = 0.15,
) {
    init {
        require(minClearanceM.isFinite() && minClearanceM >= 0.0) { "minClearanceM must be finite and >= 0" }
        require(minConfidence.isFinite() && minConfidence in 0.0..1.0) { "minConfidence must be in [0,1]" }
        require(camera2dObstructionConfidence.isFinite() && camera2dObstructionConfidence in 0.0..1.0) {
            "camera2dObstructionConfidence must be in [0,1]"
        }
        require(defaultValidityMs >= 0) { "defaultValidityMs must be >= 0" }
        require(odometryMinTravelledM.isFinite() && odometryMinTravelledM >= 0.0) {
            "odometryMinTravelledM must be finite and >= 0"
        }
    }
}

/**
 * All evidence available for one estimation pass. Every field defaults to "nothing", so a caller who
 * supplies nothing gets an all-UNKNOWN map — never an all-clear one.
 */
data class PassabilityInput(
    val nowMs: Long,
    val visualFacts: VisualSceneFacts? = null,
    val fusedRange: FusedRange? = null,
    val depthByDirection: Map<Direction, DepthEstimate> = emptyMap(),
    val tofByDirection: Map<Direction, MetricDistance> = emptyMap(),
    val odometryByDirection: Map<Direction, TraversalRecord> = emptyMap(),
    val config: PassabilityConfig = PassabilityConfig(),
) {
    init {
        require(nowMs >= 0) { "nowMs must be >= 0" }
        require(tofByDirection.keys.all { it in Direction.entries }) { "unknown direction key in tofByDirection" }
        require(depthByDirection.keys.all { it in Direction.entries }) { "unknown direction key in depthByDirection" }
        require(odometryByDirection.keys.all { it in Direction.entries }) { "unknown direction key in odometryByDirection" }
    }
}

/**
 * Pure estimator. Given evidence, produce a total passability map. Absence of evidence yields
 * UNKNOWN, and obstruction always outranks clearance (conservative by construction).
 */
object PassabilityEstimator {

    fun estimate(input: PassabilityInput): PassabilityMap {
        val now = input.nowMs
        val config = input.config
        val notes = mutableListOf<String>()

        val facts = input.visualFacts?.at(now)
        if (input.visualFacts != null && facts?.observed != true) {
            notes += when (input.visualFacts.freshness(now)) {
                FactFreshness.NEVER_OBSERVED -> "视觉事实：从未观察，二维检测不参与任何通行结论。"
                else -> "视觉事实已过期，已丢弃其二维检测；过期画面不能支撑通行结论。"
            }
        }
        if (input.visualFacts != null && input.visualFacts.source != VisualFactSource.LIVE_CAMERA) {
            notes += "数据来源为 ${input.visualFacts.source}，不是实时摄像头（LIVE_CAMERA）。"
        }

        val zones = Direction.entries.associateWith { direction ->
            estimateDirection(direction, input, facts, now, config, notes)
        }
        return PassabilityMap(zones, now, input.visualFacts?.source, notes.toList())
    }

    private fun estimateDirection(
        direction: Direction,
        input: PassabilityInput,
        facts: VisualSceneFacts?,
        now: Long,
        config: PassabilityConfig,
        notes: MutableList<String>,
    ): DirectionPassability {
        val obstructions = mutableListOf<ObstructionEvidence>()
        // Measured clearances may establish PASSABLE. Traversal history is kept separately as
        // weak evidence: it is useful context, but it cannot promote an unobserved direction.
        val clearances = mutableListOf<ClearanceEvidence>()
        val weakClearances = mutableListOf<ClearanceEvidence>()

        input.tofByDirection[direction]?.let { range ->
            classify(range, PassabilitySource.TOF, direction, now, config, obstructions, clearances)
        }

        input.depthByDirection[direction]?.let { depth ->
            when (depth.availability) {
                DepthAvailability.CALIBRATED -> depth.metric?.let { range ->
                    classify(range, PassabilitySource.DEPTH, direction, now, config, obstructions, clearances)
                }
                DepthAvailability.RELATIVE_ONLY ->
                    notes += "相对深度不是米制距离，无法换算为安全间距，不参与 ${direction.name} 方向的通行结论。"
                DepthAvailability.UNAVAILABLE -> Unit
            }
        }

        if (direction == Direction.CENTER) {
            input.fusedRange?.takeIf { it.state == RangeState.CALIBRATED }?.distance?.let { range ->
                classify(range, PassabilitySource.DEPTH, direction, now, config, obstructions, clearances)
            }
        }

        input.odometryByDirection[direction]?.takeIf { it.isValidAt(now) && it.confidence >= config.minConfidence }
            ?.let { record ->
                if (record.blockedDuring) {
                    obstructions += ObstructionEvidence(PassabilitySource.ODOMETRY, direction,
                        record.observedAtMs, record.validUntilMs, record.confidence, null,
                        "里程计记录：最近一次向该方向行进时被阻挡")
                } else if (record.travelledM >= config.odometryMinTravelledM) {
                    weakClearances += ClearanceEvidence(PassabilitySource.ODOMETRY, direction,
                        record.observedAtMs, record.validUntilMs, record.confidence,
                        record.travelledM, 0.0, null,
                        "里程计记录：最近 ${record.travelledM}m 已实际通过且未被阻挡（弱证据）",
                        EvidenceGrade.INFERRED)
                }
            }

        if (facts?.observed == true) {
            val observedAt = facts.observedAtMs!!
            val validUntil = facts.validUntilMs ?: observedAt
            facts.detectedObjects
                .filter { it.className.lowercase() in OBSTACLE_CLASSES && it.confidence >= config.camera2dObstructionConfidence }
                .filter { it.direction == direction }
                .maxByOrNull { it.confidence }
                ?.let { object_ ->
                    obstructions += ObstructionEvidence(PassabilitySource.CAMERA_2D, direction,
                        observedAt, validUntil, object_.confidence, facts.source,
                        "二维检测到 ${object_.className}（置信度 ${"%.2f".format(object_.confidence)}）；" +
                            "这是二维启发式提示，不是深度测距，也不能用来证明可通行")
                }
        }

        val obstruction = obstructions.maxWithOrNull(compareBy({ it.confidence }, { -it.source.ordinal }))
        if (obstruction != null) {
            return DirectionPassability.blocked(direction, obstruction,
                "${direction.name} 方向不可通行：${obstruction.detail}（来源 ${obstruction.source}）")
        }
        val clearance = clearances.maxWithOrNull(compareBy({ it.confidence }, { -it.source.ordinal }))
        if (clearance != null) {
            return DirectionPassability.passable(direction, clearance,
                "${direction.name} 方向可通行：${clearance.detail}（来源 ${clearance.source}，" +
                    "测得最小间距 ${"%.2f".format(clearance.minClearanceM)}m）")
        }
        if (weakClearances.isNotEmpty()) {
            val weak = weakClearances.maxWithOrNull(compareBy({ it.confidence }, { -it.source.ordinal }))!!
            notes += "${direction.name} 方向只有里程计弱证据（行驶记录，不是测距），不单独判为可通行。"
            return DirectionPassability.unknown(direction,
                "${direction.name} 方向仅有里程计弱证据（${weak.detail}）；" +
                    "未实测间距，不能单独把未知区域标成可通行，因此结论为 UNKNOWN。")
        }
        return DirectionPassability.unknown(direction,
            "${direction.name} 方向没有任何测距或检测证据：未检测到物体不等于可通行，因此结论为 UNKNOWN。")
    }

    /** Turn a calibrated range into either an obstruction or a clearance — never into silence. */
    private fun classify(
        range: MetricDistance,
        source: PassabilitySource,
        direction: Direction,
        now: Long,
        config: PassabilityConfig,
        obstructions: MutableList<ObstructionEvidence>,
        clearances: MutableList<ClearanceEvidence>,
    ) {
        val validUntil = range.timestampMs + config.defaultValidityMs
        if (now < range.timestampMs || now > validUntil) return
        if (!range.confidence.isFinite() || range.confidence < config.minConfidence) return
        if (range.minMeters >= config.minClearanceM) {
            clearances += ClearanceEvidence(source, direction, range.timestampMs, validUntil, range.confidence,
                range.minMeters, range.uncertaintyMeters, null,
                "测得最近障碍下界 ${"%.2f".format(range.minMeters)}m，不小于安全间距 ${"%.2f".format(config.minClearanceM)}m")
        } else {
            obstructions += ObstructionEvidence(source, direction, range.timestampMs, validUntil, range.confidence,
                null,
                "测距下界 ${"%.2f".format(range.minMeters)}m 小于安全间距 ${"%.2f".format(config.minClearanceM)}m")
        }
    }

    /** Categories treated as physical obstructions for the 2D warning path. */
    private val OBSTACLE_CLASSES = setOf(
        "person", "chair", "couch", "bed", "dining table", "bench", "suitcase", "backpack",
        "handbag", "bicycle", "car", "motorcycle", "truck", "bus", "door", "wall",
    )
}
