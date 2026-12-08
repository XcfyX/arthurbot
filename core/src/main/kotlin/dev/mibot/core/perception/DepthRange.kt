package dev.mibot.core.perception

import dev.mibot.core.behavior.LivingReducer
import java.util.Locale

/**
 * C3 minimum capability: **depth frame in, banded forward recommendation out**.
 *
 * The chain is deliberate and every step can refuse:
 *
 *     frame -> freshness -> coverage -> nearest forward sample -> band -> recommendation
 *
 * Three rules are the whole value of this file:
 *
 * 1. **No metres without calibration.** A monocular depth estimate is a shape, not a range. Unless
 *    the caller supplies an explicit calibrated source, [Estimate.nearestObstacleM] is `null` and
 *    the band is [Band.UNKNOWN]. There is no 0, no -1 and no 999 sentinel: an invalid estimate has
 *    no numeric answer at all, because every sentinel eventually gets compared as if it were real.
 * 2. **No motion authority without calibration.** [Estimate.motionAuthorized] is false whenever the
 *    source is uncalibrated, *even if the numbers look entirely reasonable*. A plausible number is
 *    exactly the failure mode this guards against.
 * 3. **A hole is not free space.** Missing, stale, blurred or obscured depth yields [Band.UNKNOWN]
 *    and a refusal; it never yields [Band.FAR].
 *
 * ToF is a future input, not an assumption: [Source] names it and [Calibration] carries the
 * explicit flag, but nothing in this build opens a sensor or claims one is fitted.
 */
object DepthRange {

    /** Where the metres came from. Only [Source.TOF] and [Source.CALIBRATED_MONOCULAR] may be trusted. */
    enum class Source { MONOCULAR_UNCALIBRATED, CALIBRATED_MONOCULAR, TOF }

    /**
     * Declared by whoever owns the pipeline; **not inferred from data**.
     *
     * [source] has **no default**, so `Calibration()` does not compile and a caller must say what its
     * metres mean. Defaulting it to the monocular case would have been the friendlier choice and the
     * wrong one: "I never thought about my input" would silently become "monocular", which reads as
     * a measurement rather than a refusal. The thresholds keep safe defaults because a missing
     * threshold cannot be mistaken for data.
     */
    data class Calibration(
        val source: Source,
        val nearM: Double = .35,
        val midM: Double = 1.20,
        val minCoverage: Double = .25,
    ) {
        init {
            require(nearM > 0.0 && nearM < midM) { "nearM must be positive and below midM" }
            require(minCoverage in 0.0..1.0)
        }

        /** Only a source that reports real distance may drive a band or authorise motion. */
        val trusted: Boolean get() = source != Source.MONOCULAR_UNCALIBRATED
    }

    /**
     * One row-major field of forward samples.
     *
     * `depths[i]` is metres for cell `i`, or `null` where the producer had nothing to say (no
     * return, occluded, too dark, blurred). `null` is not zero and is never treated as empty space.
     *
     * @param droppedSamples non-finite/negative cells removed by [fuse]. A producer frame normally
     *   reports 0; a fused frame reports how many input cells were discarded so the rejection stays
     *   observable instead of silently disappearing.
     */
    class Frame(
        val frameId: Long,
        val capturedAtMs: Long,
        val columns: Int,
        val depths: List<Double?>,
        val source: Source,
        val droppedSamples: Int = 0,
    ) {
        init {
            require(frameId >= 0 && capturedAtMs >= 0) { "frame identity and time must be non-negative" }
            require(columns > 0 && depths.isNotEmpty()) { "a depth frame needs cells" }
            require(depths.size % columns == 0) { "row-major cells must fill whole rows" }
            require(droppedSamples >= 0) { "droppedSamples must be >= 0" }
        }

        val rows: Int get() = depths.size / columns
        val knownSamples: Int get() = depths.count { it != null }
        val coverage: Double get() = knownSamples.toDouble() / depths.size
    }

    enum class Band { NEAR, MID, FAR, UNKNOWN }

    /** What the caller may do. [Refuse] covers both "obstacle" and "cannot tell". */
    enum class Recommendation { PROCEED, SLOW, REFUSE }

    /**
     * Why an estimate was refused.
     *
     * Enumerated, not free text: a UI can map each case to a stable message, a test can assert one
     * case without matching prose, and a new refusal cannot appear without someone naming it here.
     * The numbers behind a case (an age, a coverage ratio) live in [Estimate.detail], which is
     * display text and never parsed for decisions.
     */
    enum class Refusal {
        NO_FRAME,
        FRAME_IN_FUTURE,
        STALE_FRAME,
        SOURCE_MISMATCH,
        INSUFFICIENT_COVERAGE,
        UNCALIBRATED_MONOCULAR_NO_METRES,
        NO_FORWARD_RETURN,
    }

    /**
     * The answer. When [valid] is false, [nearestObstacleM] is always `null`, [band] is
     * [Band.UNKNOWN] and [refusal] says why; no consumer can read a number that does not exist.
     *
     * @param detail human-readable numbers for the refusal (age, coverage). Not a decision input.
     */
    data class Estimate(
        val nearestObstacleM: Double?,
        val band: Band,
        val valid: Boolean,
        val refusal: Refusal?,
        val detail: String?,
        val calibrated: Boolean,
        val motionAuthorized: Boolean,
        val recommendation: Recommendation,
        val source: Source,
        val coverage: Double,
        val frameId: Long?,
        val capturedAtMs: Long?,
        val ageMs: Long?,
    ) {
        init {
            require(valid == (nearestObstacleM != null)) { "a valid estimate carries a distance; an invalid one carries none" }
            require(valid == (band != Band.UNKNOWN)) { "an invalid estimate has no band" }
            require(valid == (refusal == null)) { "a refusal names its reason; a valid estimate has none" }
            require(!motionAuthorized || valid) { "motion cannot be authorised on an invalid estimate" }
            require(coverage.isFinite() && coverage in 0.0..1.0)
        }
    }

    private fun unknown(
        refusal: Refusal,
        detail: String?,
        calibration: Calibration,
        coverage: Double,
        frame: Frame?,
        nowMs: Long?,
    ) =
        Estimate(
            nearestObstacleM = null,
            band = Band.UNKNOWN,
            valid = false,
            refusal = refusal,
            detail = detail,
            calibrated = calibration.trusted,
            motionAuthorized = false,
            recommendation = Recommendation.REFUSE,
            source = calibration.source,
            coverage = coverage,
            frameId = frame?.frameId,
            capturedAtMs = frame?.capturedAtMs,
            ageMs = if (frame == null || nowMs == null) null else nowMs - frame.capturedAtMs,
        )

    /** Staleness horizon shared with the rest of perception. A value, not a default argument. */
    const val STALE_HORIZON_MS = LivingReducer.FRAME_STALE_MS

    /**
     * Evaluate one frame at [nowMs] (monotonic).
     *
     * **Nothing here has a default.** No default [Calibration], no convenience overload, not even a
     * default horizon: a caller cannot reach a band without stating what its metres mean, so
     * "the consumer forgot to declare a source" fails to compile instead of quietly falling back to
     * the uncalibrated path. `DepthRangeContractTest` fails if a defaulted overload is ever added.
     *
     * Order matters: a stale frame is refused before its numbers are looked at, and an uncalibrated
     * source is refused before a band is computed. Both refusals therefore stay true no matter how
     * good the data looks.
     *
     * The staleness limit is the shared [STALE_HORIZON_MS] constant rather than a parameter, so a
     * caller cannot buy extra time by passing a larger number.
     */
    fun evaluate(
        frame: Frame?,
        nowMs: Long,
        calibration: Calibration,
    ): Estimate {
        if (frame == null) return unknown(Refusal.NO_FRAME, null, calibration, 0.0, null, nowMs)
        val age = nowMs - frame.capturedAtMs
        if (age < 0) return unknown(Refusal.FRAME_IN_FUTURE, "${age}ms", calibration, frame.coverage, frame, nowMs)
        if (age > STALE_HORIZON_MS) {
            return unknown(Refusal.STALE_FRAME, "${age}ms>${STALE_HORIZON_MS}ms",
                calibration, frame.coverage, frame, nowMs)
        }
        if (frame.source != calibration.source) {
            return unknown(Refusal.SOURCE_MISMATCH, "${frame.source}!=${calibration.source}",
                calibration, frame.coverage, frame, nowMs)
        }
        if (frame.coverage < calibration.minCoverage) {
            return unknown(Refusal.INSUFFICIENT_COVERAGE,
                "${fmt(frame.coverage)}<${fmt(calibration.minCoverage)}", calibration, frame.coverage, frame, nowMs)
        }
        if (!calibration.trusted) {
            // Deliberately late: the data may be perfect and it still cannot name a distance.
            return unknown(Refusal.UNCALIBRATED_MONOCULAR_NO_METRES, null, calibration, frame.coverage, frame, nowMs)
        }
        val nearest = nearestForward(frame)
            ?: return unknown(Refusal.NO_FORWARD_RETURN, null, calibration, frame.coverage, frame, nowMs)
        val band = when {
            nearest < calibration.nearM -> Band.NEAR
            nearest < calibration.midM -> Band.MID
            else -> Band.FAR
        }
        return Estimate(
            nearestObstacleM = nearest,
            band = band,
            valid = true,
            refusal = null,
            detail = null,
            calibrated = true,
            motionAuthorized = band != Band.NEAR,
            recommendation = when (band) {
                Band.NEAR -> Recommendation.REFUSE
                Band.MID -> Recommendation.SLOW
                else -> Recommendation.PROCEED
            },
            source = calibration.source,
            coverage = frame.coverage,
            frameId = frame.frameId,
            capturedAtMs = frame.capturedAtMs,
            ageMs = age,
        )
    }

    /**
     * Nearest sample in the forward corridor, defined as the middle third of the columns.
     *
     * The side thirds are ignored on purpose: a wall beside the robot is not a reason to refuse a
     * forward step, and including it would make every doorway look blocked.
     */
    private fun nearestForward(frame: Frame): Double? {
        val from = frame.columns / 3
        val until = frame.columns - from
        var best: Double? = null
        for (row in 0 until frame.rows) {
            val base = row * frame.columns
            for (column in from until until) {
                val value = frame.depths[base + column] ?: continue
                if (!value.isFinite() || value <= 0.0) continue
                if (best == null || value < best) best = value
            }
        }
        return best
    }

    /**
     * ToF fusion seam, reserved and **unused by default**.
     *
     * Fusing takes the per-cell minimum of two aligned frames, which is the conservative choice: the
     * nearest of two measurements can only make the robot more careful. It refuses outright when
     * either side is uncalibrated, when the grids do not match, when the sources are identical, or
     * when either frame is future-dated/stale — a fusion that silently degrades to one input is
     * worse than no fusion, because callers start believing two sensors were consulted.
     *
     * Non-finite or non-positive cells are dropped instead of merged: `minOf(NaN, x)` propagates
     * NaN, and a NaN cell would otherwise count as "known" coverage and poison the nearest-sample
     * search. The number dropped is carried on [Frame.droppedSamples].
     */
    fun fuse(primary: Frame, secondary: Frame, calibration: Calibration, nowMs: Long): Frame {
        require(nowMs >= 0) { "monotonic time required" }
        require(calibration.trusted) { "fusing uncalibrated sources would invent confidence" }
        require(primary.columns == secondary.columns && primary.depths.size == secondary.depths.size) {
            "fused depth grids must align cell-for-cell"
        }
        require(primary.source != secondary.source) { "fusing a source with itself adds nothing" }
        require(primary.source != Source.MONOCULAR_UNCALIBRATED &&
            secondary.source != Source.MONOCULAR_UNCALIBRATED) {
            "fusing a frame whose source is unknown/uncalibrated would invent metres"
        }
        require(primary.capturedAtMs == secondary.capturedAtMs) { "fused frames must share a capture time" }
        val age = nowMs - primary.capturedAtMs
        require(age in 0..STALE_HORIZON_MS) {
            "refusing to fuse a non-fresh frame (age=${age}ms, horizon=${STALE_HORIZON_MS}ms)"
        }
        var dropped = primary.droppedSamples + secondary.droppedSamples
        fun usable(value: Double?): Double? {
            if (value == null) return null
            if (!value.isFinite() || value <= 0.0) {
                dropped++
                return null
            }
            return value
        }
        val merged = primary.depths.indices.map { index ->
            val left = usable(primary.depths[index])
            val right = usable(secondary.depths[index])
            when {
                left == null -> right
                right == null -> left
                else -> minOf(left, right)
            }
        }
        val fusedSource = if (primary.source == Source.TOF || secondary.source == Source.TOF) {
            Source.TOF
        } else {
            Source.CALIBRATED_MONOCULAR
        }
        return Frame(primary.frameId, primary.capturedAtMs, primary.columns, merged, fusedSource, dropped)
    }

    private fun fmt(value: Double): String = String.format(Locale.ROOT, "%.2f", value)
}
