package dev.mibot.core.vision

/**
 * Monocular / sensor depth contract for Mi 9.
 *
 * The single most important rule in this file: a **relative (inverse) depth** number and a
 * **calibrated metric distance** are different types on purpose. A relative depth is a
 * dimensionless model output whose scale is unknown; it must never be read as meters and it must
 * never be fed to anything that reasons about physical clearance. Only [MetricDistance] carries
 * meters, and it always carries an explicit uncertainty half-width.
 *
 * These types are perception facts, NOT motion-safety credentials. [MetricDistance] is deliberately
 * unrelated to `dev.mibot.core.safety.MotionEvidence` / `SafetyRisk`, and there is no conversion
 * from either [RelativeDepth] or [MetricDistance] into a CLEAR/FREE verdict. "No detection" or
 * "far away" never proves the front is safe; see the iron law in the project guide.
 */

/** Whether a depth result can be used as meters at all. Consumers MUST branch on this. */
enum class DepthAvailability {
    /** A model produced a dimensionless relative depth; NO metric scale is known. */
    RELATIVE_ONLY,

    /** A calibrated geometry/sensor produced meters with an uncertainty bound. */
    CALIBRATED,

    /** Nothing usable; never substitute a guessed number of meters for this. */
    UNAVAILABLE,
}

/**
 * Dimensionless relative/inverse depth as produced by a monocular depth network (e.g. MiDaS,
 * Depth Anything). The value is model-specific and uncalibrated; only the ORDER of values is
 * meaningful (relative ranking / "closer than" within one frame).
 *
 * Why a distinct type instead of a `Double`: assigning this to a meter variable is a compile error
 * (`val m: Double = RelativeDepth(.5)` does not type-check), and there is intentionally no
 * `toMeters()` / `asMeters()` / `toDouble()` member. Do not add one. If you need meters, produce a
 * [MetricDistance] through a calibrated path in [MonocularRanging] or a calibrated sensor.
 *
 * @param disparity relative inverse-depth scalar, finite and strictly positive. Larger means
 *   "closer" only under the producing model's convention; never interpret it as meters.
 */
@JvmInline
value class RelativeDepth(val disparity: Double) {
    init {
        require(disparity.isFinite() && disparity > 0.0) {
            "RelativeDepth must be finite and > 0 (got $disparity); NaN/negative/zero are rejected"
        }
    }

    /** Relative comparison only; NOT a metric comparison. */
    fun closerThan(other: RelativeDepth): Boolean = disparity > other.disparity
}

/** Which pipeline produced a [MetricDistance]; kept on the value so provenance survives fusion. */
enum class DistanceSource { MONOCULAR_GROUND_CONTACT, MONOCULAR_KNOWN_HEIGHT, MONOCULAR_FLOOR_OCCLUSION, TOF_SENSOR, FUSED, ODOMETRY }

/**
 * A calibrated distance in meters WITH a mandatory uncertainty half-width.
 *
 * `meters` is a point estimate; `uncertaintyMeters` is the +/- half-width (1-sigma style) so the
 * true range lies in `[minMeters, maxMeters]`. Callers that care about physical safety must use
 * the interval, not the point estimate.
 *
 * NOT a safety credential: this is not a [dev.mibot.core.safety.MotionEvidence], has no CLEAR/FREE
 * state and must never be converted into one by itself. Metric depth alone does not authorize motion.
 */
data class MetricDistance(
    val meters: Double,
    val uncertaintyMeters: Double,
    val source: DistanceSource,
    val timestampMs: Long,
    val confidence: Double,
) {
    init {
        require(meters.isFinite() && meters >= 0.0) { "meters must be finite and >= 0 (got $meters)" }
        require(uncertaintyMeters.isFinite() && uncertaintyMeters >= 0.0) {
            "uncertaintyMeters must be finite and >= 0 (got $uncertaintyMeters)"
        }
        require(confidence.isFinite() && confidence in 0.0..1.0) { "confidence must be in [0,1] (got $confidence)" }
        require(timestampMs >= 0) { "timestampMs must be >= 0 (got $timestampMs)" }
    }

    val minMeters get() = (meters - uncertaintyMeters).coerceAtLeast(0.0)
    val maxMeters get() = meters + uncertaintyMeters

    /** Uncertainty as a fraction of the estimate; grows without bound as the estimate shrinks. */
    val relativeUncertainty get() = if (meters <= 0.0) Double.POSITIVE_INFINITY else uncertaintyMeters / meters
}

/**
 * Unified depth result consumed by the rest of the runtime. The invariants below make the
 * availability flag and the payload impossible to contradict each other:
 *  - CALIBRATED  => [metric] present (relative is optional)
 *  - RELATIVE_ONLY => [relative] present and [metric] absent (no metric scale is known)
 *  - UNAVAILABLE => no [metric]; never a guessed number of meters
 */
data class DepthEstimate(
    val availability: DepthAvailability,
    val timestampMs: Long,
    val relative: RelativeDepth? = null,
    val metric: MetricDistance? = null,
    val reason: String? = null,
) {
    init {
        require(timestampMs >= 0) { "timestampMs must be >= 0 (got $timestampMs)" }
        when (availability) {
            DepthAvailability.CALIBRATED -> require(metric != null) { "CALIBRATED requires a MetricDistance" }
            DepthAvailability.RELATIVE_ONLY -> {
                require(relative != null) { "RELATIVE_ONLY requires a RelativeDepth" }
                require(metric == null) { "RELATIVE_ONLY must not carry a MetricDistance" }
            }
            DepthAvailability.UNAVAILABLE -> require(metric == null) { "UNAVAILABLE must not carry a MetricDistance" }
        }
    }

    companion object {
        fun calibrated(metric: MetricDistance, relative: RelativeDepth? = null) =
            DepthEstimate(DepthAvailability.CALIBRATED, metric.timestampMs, relative, metric)

        fun relativeOnly(timestampMs: Long, relative: RelativeDepth, reason: String? = null) =
            DepthEstimate(DepthAvailability.RELATIVE_ONLY, timestampMs, relative, null, reason)

        fun unavailable(timestampMs: Long, reason: String) =
            DepthEstimate(DepthAvailability.UNAVAILABLE, timestampMs, null, null, reason)
    }
}
