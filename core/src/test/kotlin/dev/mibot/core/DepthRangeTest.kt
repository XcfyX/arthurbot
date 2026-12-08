package dev.mibot.core

import dev.mibot.core.perception.DepthRange
import dev.mibot.core.perception.DepthRange.Band
import dev.mibot.core.perception.DepthRange.Recommendation
import dev.mibot.core.perception.DepthRange.Refusal
import dev.mibot.core.perception.DepthRange.Source
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DepthRangeTest {

    private val calibrated = DepthRange.Calibration(Source.TOF)

    /** 3 columns => 1 forward (middle) column; row count follows the list length / 3. */
    private fun frame(
        depths: List<Double?>,
        atMs: Long = 1000,
        source: Source = Source.TOF,
        columns: Int = 3,
        id: Long = 1,
    ) = DepthRange.Frame(id, atMs, columns, depths, source)

    private fun unknown(estimate: DepthRange.Estimate, refusal: DepthRange.Refusal) {
        assertFalse(estimate.valid, "expected invalid, got $estimate")
        assertNull(estimate.nearestObstacleM, "invalid estimate must carry no distance at all")
        assertEquals(Band.UNKNOWN, estimate.band)
        assertEquals(Recommendation.REFUSE, estimate.recommendation)
        assertFalse(estimate.motionAuthorized)
        assertEquals(refusal, estimate.refusal)
    }

    @Test fun uncalibratedMonocularNeverProducesMetresEvenWithPerfectCoverage() {
        // Perfect data, every cell filled, sensor obviously "seeing" something at 0.6 m.
        val estimate = DepthRange.evaluate(frame(listOf(.6, .6, .6, .6, .6, .6), source = Source.MONOCULAR_UNCALIBRATED),
            1000, DepthRange.Calibration(Source.MONOCULAR_UNCALIBRATED))
        unknown(estimate, Refusal.UNCALIBRATED_MONOCULAR_NO_METRES)
        assertFalse(estimate.calibrated)
        assertNull(estimate.nearestObstacleM)
    }

    @Test fun plausibleNumberStillCannotAuthoriseMotionWhenUncalibrated() {
        // The failure mode this whole file exists for: 0.9 m looks like a safe gap.
        val estimate = DepthRange.evaluate(frame(List(9) { .9 }, source = Source.MONOCULAR_UNCALIBRATED), 1000,
            DepthRange.Calibration(Source.MONOCULAR_UNCALIBRATED))
        assertFalse(estimate.motionAuthorized)
        assertEquals(Recommendation.REFUSE, estimate.recommendation)
        assertNull(estimate.nearestObstacleM)
        assertFalse(estimate.calibrated)
    }

    @Test fun calibratedFramesBandAndRecommend() {
        val near = DepthRange.evaluate(frame(List(6) { .2 }, source = Source.TOF), 1000, calibrated)
        assertTrue(near.valid)
        assertEquals(.2, near.nearestObstacleM!!, 1e-9)
        assertEquals(Band.NEAR, near.band)
        assertEquals(Recommendation.REFUSE, near.recommendation)
        assertFalse(near.motionAuthorized, "near obstacle must not authorise forward motion")
        assertTrue(near.calibrated)

        val mid = DepthRange.evaluate(frame(List(6) { .8 }, source = Source.TOF), 1000, calibrated)
        assertEquals(Band.MID, mid.band)
        assertEquals(Recommendation.SLOW, mid.recommendation)
        assertTrue(mid.motionAuthorized)

        val far = DepthRange.evaluate(frame(List(6) { 2.4 }, source = Source.TOF), 1000, calibrated)
        assertEquals(Band.FAR, far.band)
        assertEquals(Recommendation.PROCEED, far.recommendation)
        assertTrue(far.motionAuthorized)
        assertNull(far.refusal)
        assertNull(far.detail)
    }

    @Test fun bandBoundariesAreInclusiveOnTheSaferSide() {
        val atNear = DepthRange.evaluate(frame(List(6) { .35 }, source = Source.TOF), 1000, calibrated)
        assertEquals(Band.MID, atNear.band, "exactly nearM is already mid, not near")
        val atMid = DepthRange.evaluate(frame(List(6) { 1.20 }, source = Source.TOF), 1000, calibrated)
        assertEquals(Band.FAR, atMid.band, "exactly midM is far")
    }

    @Test fun onlyTheForwardCorridorCounts() {
        // Side columns are a wall at 0.1 m; the corridor is empty.
        val estimate = DepthRange.evaluate(
            frame(listOf(.1, 2.0, .1, .1, 2.0, .1), source = Source.TOF), 1000, calibrated)
        assertTrue(estimate.valid)
        assertEquals(2.0, estimate.nearestObstacleM!!, 1e-9)
        assertEquals(Band.FAR, estimate.band)

        // The nearest forward cell wins over farther ones in the same column.
        val mixed = DepthRange.evaluate(
            frame(listOf(9.0, 3.0, 9.0, 9.0, .5, 9.0), source = Source.TOF), 1000, calibrated)
        assertEquals(.5, mixed.nearestObstacleM!!, 1e-9)
        assertEquals(Band.MID, mixed.band)
    }

    @Test fun holesAreNotFreeSpace() {
        val allNull = DepthRange.evaluate(frame(List(6) { null }, source = Source.TOF), 1000, calibrated)
        unknown(allNull, Refusal.INSUFFICIENT_COVERAGE)
        assertEquals(0.0, allNull.coverage, 1e-9)

        // Forward column empty, sides filled: coverage passes but there is no forward return.
        val noForward = DepthRange.evaluate(
            frame(listOf(1.0, null, 1.0, 1.0, null, 1.0), source = Source.TOF), 1000, calibrated)
        unknown(noForward, Refusal.NO_FORWARD_RETURN)
    }

    @Test fun staleFutureAndMissingFramesRefuse() {
        val f = frame(List(6) { 2.0 }, atMs = 1000, source = Source.TOF)
        val fresh = DepthRange.evaluate(f, 3200, calibrated)
        assertTrue(fresh.valid, "2200 ms is still inside the staleness horizon")

        val stale = DepthRange.evaluate(f, 3600, calibrated)
        unknown(stale, Refusal.STALE_FRAME)
        assertEquals(2600, stale.ageMs)
        assertEquals(1L, stale.frameId)

        unknown(DepthRange.evaluate(f, 999, calibrated), Refusal.FRAME_IN_FUTURE)
        unknown(DepthRange.evaluate(null, 1000, calibrated), Refusal.NO_FRAME)
    }

    @Test fun obscureBlurAndBadSamplesRefuse() {
        // Obscured/too-dark producers report nulls; blurred producers report non-finite or zero.
        unknown(DepthRange.evaluate(
            frame(listOf(null, null, null, null, null, null), source = Source.TOF), 1000, calibrated),
            Refusal.INSUFFICIENT_COVERAGE)

        unknown(DepthRange.evaluate(
            frame(listOf(1.0, 0.0, 1.0, 1.0, Double.NaN, 1.0), source = Source.TOF), 1000, calibrated),
            Refusal.NO_FORWARD_RETURN)

        unknown(DepthRange.evaluate(
            frame(listOf(1.0, -2.0, 1.0, 1.0, 0.0, 1.0), source = Source.TOF), 1000, calibrated),
            Refusal.NO_FORWARD_RETURN)

        // A single garbage cell is skipped rather than poisoning the corridor.
        val partlyBad = DepthRange.evaluate(
            frame(listOf(1.0, -2.0, 1.0, 1.0, .5, 1.0), source = Source.TOF), 1000, calibrated)
        assertEquals(.5, partlyBad.nearestObstacleM!!, 1e-9)
        assertEquals(Band.MID, partlyBad.band)
    }

    @Test fun lowCoverageRefuses() {
        // 1 of 6 cells known = 17%, below the 25% floor.
        val sparse = DepthRange.evaluate(
            frame(listOf(null, 3.0, null, null, null, null), source = Source.TOF), 1000, calibrated)
        unknown(sparse, Refusal.INSUFFICIENT_COVERAGE)
    }

    @Test fun sourceMustMatchTheDeclaredCalibration() {
        // A TOF frame read through an uncalibrated declaration is not silently trusted.
        unknown(DepthRange.evaluate(frame(List(6) { 3.0 }, source = Source.TOF), 1000,
            DepthRange.Calibration(Source.MONOCULAR_UNCALIBRATED)), Refusal.SOURCE_MISMATCH)
        // And the reverse: claiming TOF over monocular data invents metres.
        unknown(DepthRange.evaluate(frame(List(6) { 3.0 }, source = Source.MONOCULAR_UNCALIBRATED), 1000,
            calibrated), Refusal.SOURCE_MISMATCH)
    }

    @Test fun coverageAndRowsAreDerivedFromTheGrid() {
        val f = frame(listOf(1.0, 2.0, 3.0, null, null, 6.0), source = Source.TOF)
        assertEquals(2, f.rows)
        assertEquals(4, f.knownSamples)
        assertEquals(4.0 / 6.0, f.coverage, 1e-9)
    }

    @Test fun invalidEstimatesCannotBeConstructedWithNumbers() {
        // The invariant is enforced in the type, not by convention.
        val failed = runCatching {
            DepthRange.Estimate(nearestObstacleM = .5, band = Band.MID, valid = false, refusal = Refusal.NO_FRAME, detail = "x",
                calibrated = true, motionAuthorized = false, recommendation = Recommendation.REFUSE,
                source = Source.TOF, coverage = 1.0, frameId = 1, capturedAtMs = 1, ageMs = 0)
        }.isFailure
        assertTrue(failed, "valid=false with a distance must be unrepresentable")

        val authorisedInvalid = runCatching {
            DepthRange.Estimate(nearestObstacleM = null, band = Band.UNKNOWN, valid = false, refusal = Refusal.NO_FRAME, detail = "x",
                calibrated = false, motionAuthorized = true, recommendation = Recommendation.REFUSE,
                source = Source.MONOCULAR_UNCALIBRATED, coverage = 1.0, frameId = 1, capturedAtMs = 1, ageMs = 0)
        }.isFailure
        assertTrue(authorisedInvalid, "motion cannot be authorised on an invalid estimate")
    }

    @Test fun calibrationDoesNotSkipTheStalenessCheck() {
        // The same calibrated frame: PROCEED while fresh, REFUSE once it is old. Calibration and
        // freshness are two independent gates, and a trusted source must not buy an exception.
        val f = frame(List(6) { 3.0 }, atMs = 1000, source = Source.TOF)
        val fresh = DepthRange.evaluate(f, 1000, calibrated)
        assertTrue(fresh.valid && fresh.calibrated)
        assertEquals(Recommendation.PROCEED, fresh.recommendation)

        val old = DepthRange.evaluate(f, 1000 + 2201, calibrated)
        unknown(old, Refusal.STALE_FRAME)
        assertTrue(old.calibrated, "the source is still calibrated; freshness is what failed")
        assertEquals(2201, old.ageMs)
    }

    @Test fun refusalCasesAreDistinctAndExhaustive() {
        // Every refusal the evaluator can produce is a named case, so UI text and test assertions
        // never depend on parsing a message.
        assertEquals(7, Refusal.entries.size)
        assertEquals(listOf("NO_FRAME", "FRAME_IN_FUTURE", "STALE_FRAME", "SOURCE_MISMATCH",
            "INSUFFICIENT_COVERAGE", "UNCALIBRATED_MONOCULAR_NO_METRES", "NO_FORWARD_RETURN"),
            Refusal.entries.map { it.name })
        // Detail carries the numbers for the case that has them.
        val stale = DepthRange.evaluate(frame(List(6) { 3.0 }, atMs = 1000), 3600, calibrated)
        assertEquals("2600ms>2200ms", stale.detail)
        val uncovered = DepthRange.evaluate(frame(List(6) { null }), 1000, calibrated)
        assertEquals("0.00<0.25", uncovered.detail)
    }

    @Test fun fusionTakesTheConservativeMinimumAndRefusesBadInputs() {
        val primary = frame(listOf(1.0, 1.0, 1.0, 1.0, 1.0, 1.0), source = Source.TOF)
        val secondary = frame(listOf(2.0, .5, 2.0, 2.0, 2.0, 2.0), source = Source.CALIBRATED_MONOCULAR)
        val fused = DepthRange.fuse(primary, secondary, calibrated, nowMs = 1_000)
        assertEquals(listOf(1.0, .5, 1.0, 1.0, 1.0, 1.0), fused.depths)
        assertEquals(Source.TOF, fused.source)
        assertEquals(0, fused.droppedSamples)

        // A cell missing on one side falls back to the other, rather than becoming a hole.
        val partial = frame(listOf(null, 4.0, 4.0, 4.0, 4.0, 4.0), source = Source.TOF)
        assertEquals(2.0, DepthRange.fuse(partial, secondary, calibrated, nowMs = 1_000).depths[0])

        assertTrue(runCatching { DepthRange.fuse(primary, primary, calibrated, nowMs = 1_000) }.isFailure)
        assertTrue(runCatching {
            DepthRange.fuse(primary, secondary,
                DepthRange.Calibration(Source.MONOCULAR_UNCALIBRATED), nowMs = 1_000)
        }.isFailure)
        assertTrue(runCatching {
            DepthRange.fuse(primary, frame(List(6) { 1.0 }, atMs = 2000, source = Source.CALIBRATED_MONOCULAR),
                calibrated, nowMs = 1_000)
        }.isFailure)
    }

    @Test fun fusionRefusesStaleOrFutureFrames() {
        val primary = frame(listOf(1.0, 1.0, 1.0, 1.0, 1.0, 1.0), atMs = 1_000, source = Source.TOF)
        val secondary = frame(listOf(2.0, 2.0, 2.0, 2.0, 2.0, 2.0), atMs = 1_000,
            source = Source.CALIBRATED_MONOCULAR)
        assertTrue(
            DepthRange.fuse(primary, secondary, calibrated, nowMs = 1_000 + DepthRange.STALE_HORIZON_MS)
                .depths.isNotEmpty(),
            "a frame exactly at the horizon is still fresh",
        )
        assertTrue(
            runCatching {
                DepthRange.fuse(primary, secondary, calibrated, nowMs = 1_000 + DepthRange.STALE_HORIZON_MS + 1)
            }.isFailure,
            "stale input must not be fused",
        )
        assertTrue(
            runCatching {
                DepthRange.fuse(primary, secondary, calibrated, nowMs = 999)
            }.isFailure,
            "future-dated input must not be fused",
        )
    }

    @Test fun fusionRefusesAnUntrustedFrameSource() {
        val primary = frame(listOf(1.0, 1.0, 1.0, 1.0, 1.0, 1.0), source = Source.TOF)
        val uncalibrated = frame(listOf(1.0, 1.0, 1.0, 1.0, 1.0, 1.0),
            source = Source.MONOCULAR_UNCALIBRATED)
        assertTrue(
            runCatching { DepthRange.fuse(primary, uncalibrated, calibrated, nowMs = 1_000) }.isFailure,
            "fusing an uncalibrated frame would invent metres out of a shape",
        )
    }

    @Test fun fusionDropsNonFiniteCellsInsteadOfLettingNanPoisonTheFrame() {
        val primary = frame(
            listOf(1.0, Double.NaN, 1.0, 1.0, Double.POSITIVE_INFINITY, 1.0),
            source = Source.TOF,
        )
        val secondary = frame(List(6) { 2.0 }, source = Source.CALIBRATED_MONOCULAR)
        val fused = DepthRange.fuse(primary, secondary, calibrated, nowMs = 1_000)
        assertTrue(
            fused.depths.all { it == null || it.isFinite() },
            "a NaN/Inf input must be dropped, not merged into the result: ${fused.depths}",
        )
        // Dropping one side does not create a hole: the other frame's valid sample is used.
        assertEquals(2.0, fused.depths[1]!!, 1e-9)
        assertEquals(2.0, fused.depths[4]!!, 1e-9)
        assertEquals(
            6, fused.knownSamples,
            "the fused frame is still fully covered by the surviving measurements; fused=${fused.depths}",
        )
        assertEquals(2, fused.droppedSamples, "the dropped cells must stay observable")
    }

    /**
     * Scripted approach, run end to end on this machine. Numbers below are the real outputs of
     * `evaluate`, quoted in the commit report; nothing is hand-computed.
     */
    @Test fun scriptedApproachIsRefusedThenSlowedThenAllowed() {
        val frames = listOf(
            1000L to 2.60,
            1600L to 1.05,
            2200L to .60,
            2800L to .30,
        )
        val trace = frames.map { (atMs, metres) ->
            // The producer only fills the middle column; the sides are outside the corridor.
            DepthRange.evaluate(frame(listOf(null, metres, null, null, metres, null), atMs = atMs, source = Source.TOF),
                atMs, calibrated)
        }
        assertEquals(listOf(Band.FAR, Band.MID, Band.MID, Band.NEAR), trace.map { it.band })
        assertEquals(listOf(Recommendation.PROCEED, Recommendation.SLOW, Recommendation.SLOW, Recommendation.REFUSE),
            trace.map { it.recommendation })
        assertEquals(listOf(true, true, true, false), trace.map { it.motionAuthorized })
        assertEquals(listOf(2.60, 1.05, .60, .30), trace.map { it.nearestObstacleM })
        assertTrue(trace.all { it.valid && it.calibrated && it.source == Source.TOF })
    }
}
