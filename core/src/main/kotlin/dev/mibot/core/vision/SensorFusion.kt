package dev.mibot.core.vision

/**
 * Pluggable multi-source range fusion for Mi 9.
 *
 * Inputs are timestamped, confidence-tagged samples from heterogeneous sources: monocular vision
 * (via [MonocularRanging]), IMU attitude (gravity / pitch, which does not itself carry a distance),
 * motion odometry, and a low-cost ToF. Fusion is deliberately conservative:
 *
 *  - Samples older than [FusionConfig.maxSampleAgeMs] (or dated in the future) are rejected.
 *  - Samples below [FusionConfig.minConfidence] are rejected.
 *  - When independent distance sources DISAGREE beyond [FusionConfig.agreementRatio], the fused state
 *    degrades to [RangeState.UNKNOWN]. We never average a disagreement into a confident number.
 *  - The result keeps provenance ([FusedRange.contributors]) so a consumer always knows which
 *    sensor produced the value.
 *
 * [RangeState] has no CLEAR/FREE member on purpose: absence of a range reading is never evidence of
 * free space, and no fused value here is a motion-safety credential.
 */

/** A distance-carrying or attitude-carrying input sample. */
sealed interface RangeInput {
    val timestampMs: Long
    val confidence: Double

    /** Provenance tag used in the fused result and in rejection records. */
    val source: RangeSource
}

/** Which sensor/pipeline produced a sample. */
enum class RangeSource { VISION_MONOCULAR, IMU_ATTITUDE, ODOMETRY, TOF }

/** A calibrated distance reading in meters from one source. */
data class DistanceInput(
    override val source: RangeSource,
    val distanceM: Double,
    val uncertaintyM: Double,
    override val timestampMs: Long,
    override val confidence: Double,
    val method: RangingMethod? = null,
) : RangeInput

/**
 * IMU attitude sample. Carries no distance; it is used to decide whether ground-contact monocular
 * geometry can be trusted (a bad gravity estimate invalidates the pitch/height assumptions).
 */
data class AttitudeInput(
    val pitchDownRad: Double,
    val gravityValid: Boolean,
    override val timestampMs: Long,
    override val confidence: Double,
) : RangeInput {
    override val source: RangeSource get() = RangeSource.IMU_ATTITUDE
}

/** Fusion policy. [nowMs] is a monotonic clock supplied by the caller. */
data class FusionConfig(
    val nowMs: Long,
    val maxSampleAgeMs: Long = 400,
    val minConfidence: Double = 0.25,
    val agreementRatio: Double = 0.35,
) {
    init {
        require(nowMs >= 0) { "nowMs must be >= 0" }
        require(maxSampleAgeMs >= 0) { "maxSampleAgeMs must be >= 0" }
        require(minConfidence.isFinite() && minConfidence in 0.0..1.0) { "minConfidence must be in [0,1]" }
        require(agreementRatio.isFinite() && agreementRatio >= 0.0) { "agreementRatio must be >= 0" }
    }
}

/** Why a sample was dropped from fusion. */
data class RejectedSample(val source: RangeSource, val reason: String)

/** Fused state. Intentionally has no FREE/CLEAR: no reading is not proof of safety. */
enum class RangeState { CALIBRATED, UNKNOWN }

/**
 * Fused range result with provenance. When [state] is UNKNOWN, [distance] is null and [contributors]
 * is empty; [reason] explains the degradation. When CALIBRATED, [contributors] lists every source
 * that fed the value.
 */
data class FusedRange(
    val state: RangeState,
    val timestampMs: Long,
    val distance: MetricDistance?,
    val contributors: List<RangeSource>,
    val rejected: List<RejectedSample>,
    val reason: String,
)

object SensorFusion {

    /**
     * Fuse the given samples. Returns UNKNOWN (never a fabricated average) on staleness, low
     * confidence, missing distance, or inter-source disagreement.
     */
    fun fuse(inputs: List<RangeInput>, config: FusionConfig): FusedRange {
        val rejected = mutableListOf<RejectedSample>()
        val distances = mutableListOf<DistanceInput>()
        var attitudeSeen = false
        var attitudeValid = false
        var bestAttitude: AttitudeInput? = null

        for (input in inputs) {
            val age = config.nowMs - input.timestampMs
            when {
                age < 0 -> rejected += RejectedSample(input.source, "future timestamp (age=${age}ms)")
                age > config.maxSampleAgeMs -> rejected += RejectedSample(input.source, "stale (age=${age}ms)")
                !input.confidence.isFinite() || input.confidence < config.minConfidence ->
                    rejected += RejectedSample(input.source, "low confidence (${input.confidence})")
                input is AttitudeInput -> {
                    attitudeSeen = true
                    if (!input.gravityValid) {
                        rejected += RejectedSample(input.source, "gravity invalid")
                    } else if (bestAttitude == null || input.confidence > bestAttitude!!.confidence) {
                        bestAttitude = input
                        attitudeValid = true
                    }
                }
                input is DistanceInput -> {
                    when {
                        !input.distanceM.isFinite() || input.distanceM <= 0.0 ->
                            rejected += RejectedSample(input.source, "invalid distance (${input.distanceM})")
                        !input.uncertaintyM.isFinite() || input.uncertaintyM < 0.0 ->
                            rejected += RejectedSample(input.source, "invalid uncertainty (${input.uncertaintyM})")
                        else -> distances += input
                    }
                }
            }
        }

        // Ground-contact vision depends on a trustworthy attitude; if the IMU is present but invalid,
        // drop that geometry instead of trusting a possibly wrong pitch.
        val usable = distances.filter { sample ->
            if (attitudeSeen && !attitudeValid &&
                sample.source == RangeSource.VISION_MONOCULAR && sample.method == RangingMethod.GROUND_CONTACT) {
                rejected += RejectedSample(sample.source, "attitude invalid: ground-contact geometry untrusted")
                false
            } else true
        }

        if (usable.isEmpty()) {
            return FusedRange(RangeState.UNKNOWN, config.nowMs, null, emptyList(), rejected,
                "no fresh, confident distance sample")
        }

        if (usable.size == 1) {
            val s = usable[0]
            return FusedRange(RangeState.CALIBRATED, config.nowMs,
                MetricDistance(s.distanceM, s.uncertaintyM, sourceToDistance(s), config.nowMs, s.confidence),
                listOf(s.source), rejected, "single source: ${s.source}")
        }

        val weights = usable.map { it.confidence / (it.uncertaintyM * it.uncertaintyM + 1e-6) }
        val totalWeight = weights.sum()
        val allEqualWeights = weights.all { it == weights[0] }
        val mean = if (allEqualWeights && totalWeight > 0.0) {
            usable.sumOf { it.distanceM } / usable.size
        } else {
            usable.indices.sumOf { weights[it] * usable[it].distanceM } / totalWeight
        }
        val lo = usable.minOf { it.distanceM }
        val hi = usable.maxOf { it.distanceM }
        val spread = if (mean > 0.0) (hi - lo) / mean else Double.POSITIVE_INFINITY
        if (spread > config.agreementRatio) {
            return FusedRange(RangeState.UNKNOWN, config.nowMs, null, emptyList(), rejected,
                "source conflict: relative spread ${"%.3f".format(spread)} > ${config.agreementRatio}")
        }

        // Combined uncertainty folds in each source's own variance plus the residual disagreement.
        val variance = usable.indices.sumOf { weights[it] *
            (usable[it].uncertaintyM * usable[it].uncertaintyM + (usable[it].distanceM - mean) * (usable[it].distanceM - mean)) } / totalWeight
        val confidence = usable.map { it.confidence }.average()
        val fused = MetricDistance(mean, kotlin.math.sqrt(variance), DistanceSource.FUSED, config.nowMs, confidence)
        return FusedRange(RangeState.CALIBRATED, config.nowMs, fused,
            usable.map { it.source }.distinct(), rejected, "fused ${usable.size} sources")
    }

    private fun sourceToDistance(sample: DistanceInput): DistanceSource = when (sample.source) {
        RangeSource.VISION_MONOCULAR -> when (sample.method) {
            RangingMethod.KNOWN_HEIGHT -> DistanceSource.MONOCULAR_KNOWN_HEIGHT
            else -> DistanceSource.MONOCULAR_GROUND_CONTACT
        }
        RangeSource.TOF -> DistanceSource.TOF_SENSOR
        RangeSource.ODOMETRY -> DistanceSource.ODOMETRY
        RangeSource.IMU_ATTITUDE -> DistanceSource.FUSED
    }
}
