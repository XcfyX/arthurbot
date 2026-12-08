package dev.mibot.core.perception

import dev.mibot.core.behavior.LivingReducer
import dev.mibot.core.state.BodyType
import dev.mibot.core.state.WorldState
import kotlin.math.abs

/**
 * What the robot knows about the space directly in front of it, in one record the WorldState can
 * carry and the forward-motion gate can refuse on.
 *
 * This is the **seam** between C3's depth logic and the rest of the robot. It deliberately holds no
 * raw depth grid: a frame is large and short-lived, a clearance is one small fact that survives in
 * [dev.mibot.core.state.PerceptionInfo] long enough for a decision to be made about it.
 *
 * Three invariants, all enforced here rather than by convention:
 *
 * - **Metres only from a source that measures them.** [nearestObstacleM] is non-null only for
 *   [ClearanceSource.TOF] and [ClearanceSource.CALIBRATED_MONOCULAR]. A 2D box detector and a
 *   simulated demo both carry `null`, so no consumer can accidentally print a fabricated range.
 * - **A simulated clearance never moves a physical body.** [ClearanceSource.SIMULATED] can authorise
 *   a MOCK body so the software path is demonstrable, and is refused for USB/physical bodies.
 * - **Staleness degrades to UNKNOWN, it does not freeze.** [effectiveAt] turns an expired clearance
 *   into an invalid one instead of returning the last good answer forever.
 */
data class ForwardClearance(
    val band: DepthRange.Band,
    val valid: Boolean,
    val source: ClearanceSource,
    val motionAuthorized: Boolean,
    val nearestObstacleM: Double?,
    val observedAtMs: Long,
    val refusal: DepthRange.Refusal?,
    val detail: String?,
) {
    init {
        require(observedAtMs >= 0) { "clearance needs a monotonic observation time" }
        require(valid == (band != DepthRange.Band.UNKNOWN))
        require(valid == (refusal == null))
        require(!motionAuthorized || valid) { "an invalid clearance cannot authorise motion" }
        // Metres are only representable for a source that measures them. A 2D detector or a missing
        // pipeline cannot attach a number even if a caller passes one.
        require(nearestObstacleM == null || source in MEASURING_SOURCES) {
            "$source cannot carry a distance; only ${MEASURING_SOURCES.joinToString()} measure one"
        }
    }

    val freshUntilMs: Long get() = observedAtMs + LivingReducer.FRAME_STALE_MS

    fun isFreshAt(nowMs: Long): Boolean = nowMs >= observedAtMs && nowMs <= freshUntilMs

    /** Read-time view: an expired clearance is UNKNOWN, never the last good answer. */
    fun effectiveAt(nowMs: Long): ForwardClearance =
        if (isFreshAt(nowMs)) this else copy(
            band = DepthRange.Band.UNKNOWN,
            valid = false,
            motionAuthorized = false,
            nearestObstacleM = null,
            refusal = DepthRange.Refusal.STALE_FRAME,
            detail = "${nowMs - observedAtMs}ms>${LivingReducer.FRAME_STALE_MS}ms",
        )

    /** Whether this clearance may drive the body that is actually attached. */
    fun authorizes(bodyType: BodyType): Boolean = motionAuthorized &&
        (source != ClearanceSource.SIMULATED || bodyType == BodyType.MOCK)

    companion object {
        /** Sources whose metre values mean something. Everything else must report `null`. */
        val MEASURING_SOURCES = setOf(ClearanceSource.TOF, ClearanceSource.CALIBRATED_MONOCULAR,
            ClearanceSource.SIMULATED)

        /**
         * Map a depth estimate onto the record the robot stores.
         *
         * Everything is copied rather than reinterpreted: a refusal stays a refusal, an uncalibrated
         * monocular result stays metre-free, and only a trusted [DepthRange.Source] is promoted to a
         * measuring [ClearanceSource].
         */
        fun of(estimate: DepthRange.Estimate, observedAtMs: Long): ForwardClearance = ForwardClearance(
            band = estimate.band,
            valid = estimate.valid,
            source = when (estimate.source) {
                DepthRange.Source.TOF -> ClearanceSource.TOF
                DepthRange.Source.CALIBRATED_MONOCULAR -> ClearanceSource.CALIBRATED_MONOCULAR
                DepthRange.Source.MONOCULAR_UNCALIBRATED -> ClearanceSource.MONOCULAR_2D
            },
            motionAuthorized = estimate.motionAuthorized,
            nearestObstacleM = estimate.nearestObstacleM,
            observedAtMs = observedAtMs,
            refusal = estimate.refusal,
            detail = estimate.detail,
        )

        /**
         * A **demo** clearance. Carries band and (optionally) a demonstration distance, is labelled
         * [ClearanceSource.SIMULATED] everywhere it surfaces, and can never authorise a real body.
         */
        fun simulated(
            band: DepthRange.Band,
            observedAtMs: Long,
            demoDistanceM: Double? = null,
        ): ForwardClearance = ForwardClearance(
            band = band,
            valid = band != DepthRange.Band.UNKNOWN,
            source = ClearanceSource.SIMULATED,
            // A simulation may exercise the allow path, but [authorizes] keeps it off real hardware.
            motionAuthorized = band == DepthRange.Band.MID || band == DepthRange.Band.FAR,
            nearestObstacleM = demoDistanceM,
            observedAtMs = observedAtMs,
            refusal = if (band == DepthRange.Band.UNKNOWN) DepthRange.Refusal.NO_FRAME else null,
            detail = if (demoDistanceM != null) "SIMULATED; not a measurement" else "SIMULATED",
        )

        /** No depth pipeline at all: the robot has no forward statement to make. */
        fun absent(observedAtMs: Long): ForwardClearance = ForwardClearance(
            band = DepthRange.Band.UNKNOWN,
            valid = false,
            source = ClearanceSource.NONE,
            motionAuthorized = false,
            nearestObstacleM = null,
            observedAtMs = observedAtMs,
            refusal = DepthRange.Refusal.NO_FRAME,
            detail = "no depth pipeline configured",
        )

        /**
         * What the shipping 2D detector can honestly say: **a frame arrived, and it carried no range**.
         *
         * This exists so the real camera can publish a clearance-shaped fact instead of leaving the
         * field `null`. The distinction matters: `null` means "nobody wired a depth source", while this
         * means "the camera is running and still cannot measure distance". Both refuse forward motion
         * on a real body, but only this one can be shown to an operator without lying about why.
         */
        fun monocular2d(observedAtMs: Long): ForwardClearance = ForwardClearance(
            band = DepthRange.Band.UNKNOWN,
            valid = false,
            source = ClearanceSource.MONOCULAR_2D,
            motionAuthorized = false,
            nearestObstacleM = null,
            observedAtMs = observedAtMs,
            refusal = DepthRange.Refusal.UNCALIBRATED_MONOCULAR_NO_METRES,
            detail = null,
        )
    }
}

/**
 * Where a forward clearance came from, in the terms a person needs to judge it.
 *
 * [MONOCULAR_2D] is not a range at all: it exists so the ordinary object detector can say "I see
 * something" without pretending to know how far away it is.
 */
enum class ClearanceSource {
    /** Real time-of-flight or equivalent rangefinder. The only source whose metres are trusted. */
    TOF,

    /** Monocular depth that has been calibrated against measured distances. */
    CALIBRATED_MONOCULAR,

    /** Ordinary 2D detection. **Never carries metres.** */
    MONOCULAR_2D,

    /** Demonstration input for the software path. Labelled, and never authorises a real body. */
    SIMULATED,

    /** Nothing is producing clearances. */
    NONE,
}

/**
 * The single place a forward motion is refused because of what is (or is not) in front.
 *
 * Why a separate object rather than a field check inside `ExecutionValidator`: this needs a clock to
 * judge staleness, and the validator has none. The executor already owns a monotonic clock, so the
 * gate is called from there — once, before any body call, which also covers navigation substeps
 * because they all pass through the same wrapped `BodyService`.
 *
 * Every branch that cannot prove the space is free refuses. That is the whole design: absence of
 * evidence is not evidence of absence, so an empty frame and a missing pipeline both stop the robot.
 */
object ForwardGate {

    /** Only forward travel is gated; reversing away from an obstacle must stay possible. */
    fun gates(distanceM: Double): Boolean = distanceM > 0.0

    /**
     * @return `null` when the motion may proceed, otherwise the operator-facing refusal reason.
     *
     * The mock/physical asymmetry is deliberate and narrow: **"no depth source" and "2D only" do not
     * stop a mock body**, because nothing physical moves and requiring a rangefinder before the
     * existing mock demos run would replace a safety rule with a broken build. Every other refusal —
     * an obstacle, an expired clearance, a source that cannot measure — refuses on both body types,
     * and on a real body "no depth source" refuses as well.
     */
    fun denial(world: WorldState, nowMs: Long, distanceM: Double): String? {
        if (!gates(distanceM)) return null
        val simulatedBody = world.body.bodyType == BodyType.MOCK
        val clearance = world.perception.forwardClearance
        if (clearance == null) {
            return if (simulatedBody) null else "前方距离未知：未配置深度来源，不授权前进"
        }
        val current = clearance.effectiveAt(nowMs)
        if (!current.valid) {
            val unmeasured = current.source == ClearanceSource.NONE ||
                current.source == ClearanceSource.MONOCULAR_2D
            if (simulatedBody && unmeasured) return null
            val why = current.refusal?.let { refusalText(it) } ?: "无效"
            return "前方距离未知（${sourceText(current.source)}／$why），不授权前进"
        }
        if (current.band == DepthRange.Band.NEAR) {
            return "前方过近（${current.nearestObstacleM?.let { "%.2f m".format(java.util.Locale.ROOT, it) } ?: "近距离"}），不授权前进"
        }
        if (!current.authorizes(world.body.bodyType)) {
            return if (current.source == ClearanceSource.SIMULATED) {
                "模拟距离（SOFTWARE_SIM）不授权实体移动"
            } else {
                "前方未获通行许可（${sourceText(current.source)}），不授权前进"
            }
        }
        return null
    }

    /** Speed scale for a granted motion: nearer means slower, never faster than requested. */
    fun speedScale(world: WorldState, nowMs: Long, distanceM: Double): Double {
        if (!gates(distanceM)) return 1.0
        val clearance = world.perception.forwardClearance?.effectiveAt(nowMs) ?: return 1.0
        if (!clearance.valid) return 1.0
        return if (clearance.band == DepthRange.Band.MID) .6 else 1.0
    }

    fun sourceText(source: ClearanceSource): String = when (source) {
        ClearanceSource.TOF -> "ToF 实测"
        ClearanceSource.CALIBRATED_MONOCULAR -> "单目已标定"
        ClearanceSource.MONOCULAR_2D -> "单目2D，无距离"
        ClearanceSource.SIMULATED -> "模拟数据 SOFTWARE_SIM"
        ClearanceSource.NONE -> "无深度来源"
    }

    fun refusalText(refusal: DepthRange.Refusal): String = when (refusal) {
        DepthRange.Refusal.NO_FRAME -> "无深度帧"
        DepthRange.Refusal.FRAME_IN_FUTURE -> "时间戳异常"
        DepthRange.Refusal.STALE_FRAME -> "数据过期"
        DepthRange.Refusal.SOURCE_MISMATCH -> "来源与标定不符"
        DepthRange.Refusal.INSUFFICIENT_COVERAGE -> "有效像素不足"
        DepthRange.Refusal.UNCALIBRATED_MONOCULAR_NO_METRES -> "单目未标定，不给距离"
        DepthRange.Refusal.NO_FORWARD_RETURN -> "前方无回波"
    }

    /**
     * Console line for the developer panel and the telemetry export.
     *
     * Distances appear only when a measuring source supplied one; a simulated value is prefixed and a
     * 2D detection says so instead of inventing a number. [nowMs] is required so the line can never
     * show an expired reading as current.
     */
    fun describe(clearance: ForwardClearance?, nowMs: Long): String {
        if (clearance == null) return "前方距离：未知（未配置深度来源）"
        val current = clearance.effectiveAt(nowMs)
        val source = sourceText(current.source)
        if (!current.valid) {
            val why = current.refusal?.let { refusalText(it) } ?: "无效"
            return "前方距离：未知（$source／$why）｜不授权前进"
        }
        val distance = when (current.source) {
            ClearanceSource.TOF, ClearanceSource.CALIBRATED_MONOCULAR ->
                current.nearestObstacleM?.let { String.format(java.util.Locale.ROOT, "%.2f m", it) } ?: "未知"
            ClearanceSource.SIMULATED ->
                current.nearestObstacleM?.let { String.format(java.util.Locale.ROOT, "%.2f m（模拟）", it) } ?: "模拟"
            else -> "无距离"
        }
        val band = when (current.band) {
            DepthRange.Band.NEAR -> "近"
            DepthRange.Band.MID -> "中"
            DepthRange.Band.FAR -> "远"
            DepthRange.Band.UNKNOWN -> "未知"
        }
        val action = when {
            current.band == DepthRange.Band.NEAR -> "不授权前进"
            !current.motionAuthorized -> "不授权前进"
            current.source == ClearanceSource.SIMULATED -> "仅演示，不授权实体"
            current.band == DepthRange.Band.MID -> "限速前进"
            else -> "允许前进"
        }
        return "前方距离：$band $distance｜来源：$source｜$action"
    }

    /**
     * Speed a caller should actually request for [distanceM], respecting the clearance band.
     *
     * Never faster than requested and never below the skill envelope's own floor
     * ([MIN_SPEED_MPS]): slowing a 0.02 m/s request to 0.012 would fail validation downstream and turn
     * a cautious move into a rejected one, which is not what "go slower" should mean.
     */
    fun permittedSpeedMps(world: WorldState, nowMs: Long, distanceM: Double, requestedMps: Double): Double {
        if (!gates(distanceM)) return requestedMps
        val scaled = abs(requestedMps) * speedScale(world, nowMs, distanceM)
        return scaled.coerceIn(MIN_SPEED_MPS, abs(requestedMps))
    }

    /** Matches the validated `Skill.Move` speed floor; duplicated here to avoid a skills dependency. */
    const val MIN_SPEED_MPS = .02
}
