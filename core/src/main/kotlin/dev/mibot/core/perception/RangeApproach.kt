package dev.mibot.core.perception

import dev.mibot.core.behavior.LivingReducer
import dev.mibot.core.state.DetectedObject
import dev.mibot.core.state.Direction
import java.util.Locale

/**
 * Monocular, **unitless** approach facts and the forward-motion gate built on them.
 *
 * There is no depth model, no stereo baseline and no ToF driver in this build, so nothing here may
 * emit a metre value. A box height only tells you how large a *class* looked on one camera at one
 * zoom; converting that to metres needs the object's real height and the lens intrinsics, neither of
 * which exists yet. What the camera can honestly provide is a **ratio against a reference frame**:
 * "this person looks 1.4× taller than in the frame you recorded as the standing point", which means
 * "closer than that standing point" and nothing more precise.
 *
 * Two consequences drive the whole design:
 *
 * - **Empty is not free.** [visualRisk] deliberately never reports `FREE`, and neither does this
 *   gate: absence of a detection proves nothing about the space in front of the robot. A forward
 *   grant therefore requires positive evidence (`VisualRiskState.FREE`), which only a future
 *   depth-capable provider can supply.
 * - **Unknown is refused, not assumed.** With today's provider every forward request is refused
 *   unless the caller explicitly opts into [Policy.allowUnverifiedMotion], and even then the grant
 *   is speed-scaled and labelled `DEGRADED_UNVERIFIED` so it cannot be presented as verified
 *   clearance.
 * - **An unusable score never speeds the gate up.** A NaN or infinite occupancy is refused, a
 *   missing occupancy score forces the slowed scale even on verified-clear space, and unverified
 *   motion additionally requires a usable score: `null` is not a low risk, it is no measurement.
 */
object RangeApproach {

    /**
     * Below this normalised height a box cannot be a reliable yardstick: dividing by it amplifies
     * detector jitter into an arbitrary ratio, so it is reported as degenerate.
     */
    const val MIN_BOX_HEIGHT = .01

    /**
     * The yardstick for relative range: the normalised height a class had in a recorded frame taken
     * at a standing point the operator chose. The standing point itself is *not* a measured
     * distance; [id] is the only thing that names it.
     */
    data class SizeReference(val id: String, val className: String, val normalizedHeight: Double) {
        init {
            require(id.isNotBlank() && id.length <= 64) { "Reference needs a short stable id" }
            require(className.isNotBlank() && className.length <= 80)
            // Below [MIN_BOX_HEIGHT] the divisor amplifies jitter into an arbitrary (and possibly
            // infinite) ratio, so an unusable yardstick is rejected at construction, not at division.
            require(normalizedHeight.isFinite() && normalizedHeight in MIN_BOX_HEIGHT..1.0) {
                "Reference height must be a normalised box height in $MIN_BOX_HEIGHT..1.0"
            }
        }
    }

    enum class Basis { RELATIVE_TO_REFERENCE, UNKNOWN }

    enum class UnknownReason {
        NO_DETECTION,
        LOW_CONFIDENCE,
        NO_REFERENCE,
        AMBIGUOUS_REFERENCE,
        DEGENERATE_BOX,
    }

    /** A range fact that is allowed to exist. There is deliberately no metre-carrying case. */
    sealed interface Fact {
        val basis: Basis

        /**
         * `sizeRatio = observedHeight / reference.normalizedHeight`.
         * `> 1` is closer than the reference frame, `< 1` farther, `1` indistinguishable from it.
         */
        data class Relative(
            val referenceId: String,
            val className: String,
            val sizeRatio: Double,
            val observedHeight: Double,
        ) : Fact {
            init {
                require(sizeRatio.isFinite() && sizeRatio > 0.0)
                require(observedHeight.isFinite() && observedHeight in 0.0..1.0 && observedHeight > 0.0)
            }
            override val basis get() = Basis.RELATIVE_TO_REFERENCE
        }

        data class Unknown(val reason: UnknownReason) : Fact {
            override val basis get() = Basis.UNKNOWN
        }
    }

    /** A fact bound to the frame that produced it; consumers must revalidate at use time. */
    data class Reading(val frameId: Long, val capturedAtMs: Long, val fact: Fact) {
        init {
            require(frameId >= 0 && capturedAtMs >= 0)
        }

        fun isFreshAt(nowMs: Long): Boolean =
            nowMs >= capturedAtMs && nowMs - capturedAtMs <= LivingReducer.FRAME_STALE_MS
    }

    /**
     * Relative range for one detection.
     *
     * Exactly one reference per class is required. With two candidates the choice would silently
     * pick whichever happens to sit near the observed height, which always biases the ratio toward
     * `1.0` and would look like a steady distance no matter what the robot does. Refusing is the
     * only honest option.
     */
    fun factFor(
        target: DetectedObject,
        references: List<SizeReference>,
        minConfidence: Double = .4,
    ): Fact {
        // A threshold that is not a usable probability disables the floor: every comparison against
        // NaN is false, so a NaN (or out-of-range) floor would accept any box. Refuse instead.
        if (!minConfidence.isFinite() || minConfidence !in 0.0..1.0) {
            return Fact.Unknown(UnknownReason.LOW_CONFIDENCE)
        }
        if (!target.confidence.isFinite() || target.confidence < minConfidence) {
            return Fact.Unknown(UnknownReason.LOW_CONFIDENCE)
        }
        val height = target.boundingBox.bottom - target.boundingBox.top
        // Normalised boxes are bounded to (0, 1]; an out-of-range height can only come from a producer
        // that bypassed [BoundingBox]'s constructor, and [Fact.Relative] would reject it by throwing.
        if (!height.isFinite() || height < MIN_BOX_HEIGHT || height > 1.0) {
            return Fact.Unknown(UnknownReason.DEGENERATE_BOX)
        }
        val matching = references.filter { it.className == target.className }
        if (matching.isEmpty()) return Fact.Unknown(UnknownReason.NO_REFERENCE)
        if (matching.size > 1) return Fact.Unknown(UnknownReason.AMBIGUOUS_REFERENCE)
        val reference = matching.single()
        val sizeRatio = height / reference.normalizedHeight
        // The reference's own lower bound already keeps this finite; the check also covers a reference
        // built by a path that skipped its `init`, and keeps the ratio out of the fact constructor.
        if (!sizeRatio.isFinite() || sizeRatio <= 0.0) return Fact.Unknown(UnknownReason.DEGENERATE_BOX)
        return Fact.Relative(reference.id, target.className, sizeRatio, height)
    }

    fun readingFor(
        frameId: Long,
        capturedAtMs: Long,
        target: DetectedObject,
        references: List<SizeReference>,
        minConfidence: Double = .4,
    ): Reading = Reading(frameId, capturedAtMs, factFor(target, references, minConfidence))

    /** One observation of one tracked target, used only to compare sizes over time. */
    data class SizeSample(val targetId: String, val className: String, val height: Double, val atMs: Long) {
        init {
            require(targetId.isNotBlank() && className.isNotBlank())
            require(height.isFinite() && height > 0.0 && atMs >= 0)
        }

        companion object {
            fun of(target: DetectedObject, atMs: Long, targetId: String? = target.id): SizeSample? {
                val id = targetId ?: return null
                val height = target.boundingBox.bottom - target.boundingBox.top
                if (!height.isFinite() || height <= 0.0) return null
                return SizeSample(id, target.className, height, atMs)
            }
        }
    }

    enum class Trend { CLOSING, STEADY, OPENING, UNKNOWN }

    /**
     * Size growth between two samples of the *same* tracked target.
     *
     * A different tracking id, a non-monotonic clock or a gap longer than [windowMs] all yield
     * [Trend.UNKNOWN]: comparing a new target against an old one would report motion that never
     * happened, and a gap can hide anything. [deadband] absorbs detector box jitter.
     */
    fun trend(
        previous: SizeSample?,
        current: SizeSample,
        windowMs: Long = 1500,
        deadband: Double = .06,
    ): Trend {
        if (previous == null) return Trend.UNKNOWN
        if (previous.targetId != current.targetId || previous.className != current.className) return Trend.UNKNOWN
        val elapsed = current.atMs - previous.atMs
        if (elapsed <= 0 || elapsed > windowMs) return Trend.UNKNOWN
        val growth = current.height / previous.height - 1.0
        return when {
            growth >= deadband -> Trend.CLOSING
            growth <= -deadband -> Trend.OPENING
            else -> Trend.STEADY
        }
    }

    enum class Clearance { CLEAR, BLOCKED, UNKNOWN }

    /** One gaze zone, judged. [ageMs] is `null` when the frame never produced a timestamp. */
    data class ZoneAssessment(
        val direction: Direction,
        val clearance: Clearance,
        val risk: VisualZoneRisk,
        val trend: Trend,
        val ageMs: Long?,
    )

    /**
     * @param blockedRisk occupancy at or above which a zone is treated as blocked.
     * @param slowRisk occupancy at or above which a zone is no longer a smooth path.
     * @param allowUnverifiedMotion when false (default) a zone with no positive free-space evidence
     *   refuses motion. Turning this on is a bench decision, not a vision capability.
     * @param unverifiedScale speed multiplier granted when unverified motion is allowed.
     * @param slowedScale multiplier applied to verified-clear space when occupancy is rising or a
     *   tracked target is closing.
     */
    data class Policy(
        val blockedRisk: Double = .5,
        val slowRisk: Double = .2,
        val allowUnverifiedMotion: Boolean = false,
        val unverifiedScale: Double = .4,
        val slowedScale: Double = .5,
    ) {
        init {
            require(blockedRisk in 0.0..1.0 && slowRisk in 0.0..blockedRisk)
            require(unverifiedScale > 0.0 && unverifiedScale <= 1.0)
            require(slowedScale > 0.0 && slowedScale <= 1.0)
        }
    }

    sealed interface Grant {
        /** [scale] multiplies the requested speed; always `<= 1.0`. */
        data class Allow(val scale: Double, val code: String, val reasons: List<String>) : Grant
        data class Refuse(val code: String, val detail: String) : Grant
    }

    fun assess(
        snapshot: PerceptionSnapshot,
        nowMs: Long,
        direction: Direction = Direction.CENTER,
        trend: Trend = Trend.UNKNOWN,
    ): ZoneAssessment {
        val risk = snapshot.visualRisk[direction]
        val fresh = snapshot.camera.isFreshAt(nowMs)
        val age = snapshot.camera.timestampMs?.let { nowMs - it }
        val clearance = when {
            !fresh -> Clearance.UNKNOWN
            risk.state == VisualRiskState.BLOCKED -> Clearance.BLOCKED
            risk.state == VisualRiskState.FREE -> Clearance.CLEAR
            else -> Clearance.UNKNOWN
        }
        return ZoneAssessment(direction, clearance, risk, if (fresh) trend else Trend.UNKNOWN, age)
    }

    /**
     * Decide whether the given gaze zone may be driven into, and at what speed scale.
     *
     * `CLOSING` never stops on its own: growth means "getting closer than before" while the actual
     * range stays unknown, so it can only lower the speed. Stopping needs the zone itself to be
     * blocked or the evidence to be unusable.
     */
    fun grant(
        snapshot: PerceptionSnapshot,
        nowMs: Long,
        policy: Policy = Policy(),
        direction: Direction = Direction.CENTER,
        trend: Trend = Trend.UNKNOWN,
    ): Grant {
        val zone = assess(snapshot, nowMs, direction, trend)
        val age = zone.ageMs
        if (zone.clearance == Clearance.UNKNOWN && !snapshot.camera.isFreshAt(nowMs)) {
            return Grant.Refuse(
                "NO_FRESH_FRAME",
                "Camera evidence is ${age?.let { "${it}ms old" } ?: "absent"} (${snapshot.camera.health}); " +
                    "no motion without fresh visual evidence",
            )
        }
        val score = zone.risk.riskScore
        if (zone.clearance == Clearance.BLOCKED ||
            (score?.isFinite() == true && score >= policy.blockedRisk)
        ) {
            return Grant.Refuse(
                "BLOCKED",
                "${direction.name} zone occupancy ${fmt(score)} from ${confidenceText(zone.risk.confidence)}",
            )
        }
        // A NaN/Infinity occupancy is a broken measurement, not a low one: every comparison against
        // it is false, so an unguarded gate would slide past both the refusal and the slowdown.
        if (score != null && !score.isFinite()) {
            return Grant.Refuse(
                "INVALID_RISK_SCORE",
                "${direction.name} zone occupancy ${fmt(score)} is not a usable score; no motion on a corrupt measurement",
            )
        }
        if (zone.clearance == Clearance.CLEAR) {
            // No score means no occupancy measurement at all, which is slower than "measured empty".
            val slowing = zone.trend == Trend.CLOSING || score == null || score >= policy.slowRisk
            return if (slowing) {
                Grant.Allow(
                    policy.slowedScale,
                    "CLEAR_SLOWED",
                    listOfNotNull(
                        "free-space evidence present",
                        if (zone.trend == Trend.CLOSING) "target closing" else null,
                        if (score == null) "occupancy score missing" else
                            score.takeIf { it >= policy.slowRisk }?.let { "occupancy ${fmt(it)}" },
                    ),
                )
            } else {
                Grant.Allow(1.0, "CLEAR", listOf("free-space evidence present"))
            }
        }
        if (!policy.allowUnverifiedMotion) {
            return Grant.Refuse(
                "UNVERIFIED_CLEARANCE",
                "No positive free-space evidence in ${direction.name} zone (occupancy ${fmt(score)}); " +
                    "empty frames never prove clearance",
            )
        }
        // Unverified motion still needs a usable occupancy reading; a missing score would otherwise
        // be granted at the reduced scale with nothing at all behind it.
        if (score == null) {
            return Grant.Refuse(
                "MISSING_RISK_SCORE",
                "No occupancy measurement in ${direction.name} zone; even unverified motion needs a usable score",
            )
        }
        return Grant.Allow(
            policy.unverifiedScale,
            "DEGRADED_UNVERIFIED",
            listOfNotNull(
                "operator enabled unverified motion",
                "fresh frame, no positive clearance",
                if (zone.trend == Trend.CLOSING) "target closing" else null,
            ),
        )
    }

    private fun fmt(value: Double?): String =
        value?.let { String.format(Locale.ROOT, "%.2f", it) } ?: "unknown"

    private fun confidenceText(confidence: Double): String =
        if (confidence > 0) String.format(Locale.ROOT, "confidence %.2f", confidence) else "unscored"
}
