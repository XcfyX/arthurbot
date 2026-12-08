package dev.mibot.core

import dev.mibot.core.perception.*
import dev.mibot.core.state.BoundingBox
import dev.mibot.core.state.DetectedObject
import dev.mibot.core.state.Direction
import com.google.gson.Gson
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class RangeApproachTest {

    private fun box(height: Double) = BoundingBox(.4, .5 - height / 2, .6, .5 + height / 2)
    private fun person(height: Double, confidence: Double = .9, id: String? = null) =
        DetectedObject("person", confidence, box(height), id)
    private fun reference(height: Double) = RangeApproach.SizeReference("stand-here", "person", height)

    private fun snapshot(
        timestampMs: Long? = 1000,
        risk: VisualRiskState = VisualRiskState.UNKNOWN,
        score: Double? = null,
        health: PerceptionHealth = PerceptionHealth.RUNNING,
    ) = PerceptionSnapshot(
        timestampMs = timestampMs ?: 0,
        camera = CameraFrameState(1, timestampMs, if (timestampMs == null) ObservationValidity.UNKNOWN else ObservationValidity.VALID,
            health, true, 0, false),
        primaryPerson = null,
        attentionTarget = null,
        visualRisk = VisualRiskMap(Direction.entries.map { direction ->
            VisualZoneRisk(direction, score, risk, if (score != null) .8 else 0.0, timestampMs)
        }),
        diagnostics = PerceptionDiagnostics(0.0, 0.0, 0, null, null, null, null, null, null, null),
    )

    @Test fun ratioIsObservedOverReferenceAndNeverMetres() {
        val reading = RangeApproach.readingFor(3, 1000, person(.5), listOf(reference(.25)))
        val fact = assertIs<RangeApproach.Fact.Relative>(reading.fact)
        assertEquals(2.0, fact.sizeRatio, 1e-9)
        assertEquals(RangeApproach.Basis.RELATIVE_TO_REFERENCE, fact.basis)
        // Same size as the reference frame means indistinguishable, not "zero".
        val same = RangeApproach.factFor(person(.25), listOf(reference(.25)))
        assertEquals(1.0, assertIs<RangeApproach.Fact.Relative>(same).sizeRatio, 1e-9)
    }

    @Test fun noReferenceLowConfidenceAndAmbiguityStayUnknown() {
        assertEquals(RangeApproach.Fact.Unknown(RangeApproach.UnknownReason.NO_REFERENCE),
            RangeApproach.factFor(person(.5), listOf(RangeApproach.SizeReference("x", "chair", .3))))
        assertEquals(RangeApproach.Fact.Unknown(RangeApproach.UnknownReason.LOW_CONFIDENCE),
            RangeApproach.factFor(person(.5, confidence = .2), listOf(reference(.3))))
        assertEquals(RangeApproach.Fact.Unknown(RangeApproach.UnknownReason.AMBIGUOUS_REFERENCE),
            RangeApproach.factFor(person(.5), listOf(reference(.3), RangeApproach.SizeReference("other", "person", .31))))
        // A degenerate box cannot be divided by.
        val flat = DetectedObject("person", .9, BoundingBox(.1, .5, .2, .5 + 1e-12))
        assertEquals(RangeApproach.Fact.Unknown(RangeApproach.UnknownReason.DEGENERATE_BOX),
            RangeApproach.factFor(flat, listOf(reference(.3))))
    }

    @Test fun referenceRejectsImpossibleHeight() {
        val failures = listOf(0.0, -1.0, 1.5, Double.NaN, RangeApproach.MIN_BOX_HEIGHT / 2.0, 1e-300)
        for (height in failures) {
            val failed = runCatching { RangeApproach.SizeReference("r", "person", height) }.isFailure
            assertTrue(failed, "reference height $height must be refused")
        }
    }

    @Test fun degenerateReferenceCannotProduceAnInfiniteOrNonFiniteRatio() {
        // A yardstick below MIN_BOX_HEIGHT is refused at construction, so the smallest accepted
        // reference still yields a bounded ratio against the tallest legal box.
        val smallest = RangeApproach.SizeReference("stand-here", "person", RangeApproach.MIN_BOX_HEIGHT)
        val fact = assertIs<RangeApproach.Fact.Relative>(
            RangeApproach.factFor(DetectedObject("person", .9, BoundingBox(.4, .0, .6, 1.0)), listOf(smallest)))
        assertEquals(100.0, fact.sizeRatio, 1e-9)
        assertTrue(fact.sizeRatio.isFinite())

        // Defense in depth: a reference that skipped `init` (deserialised or otherwise) must still
        // degrade to UNKNOWN instead of handing Fact.Relative a non-finite ratio that would throw.
        val bypassed = Gson().fromJson(
            """{"id":"tiny","className":"person","normalizedHeight":1.0E-320}""",
            RangeApproach.SizeReference::class.java,
        )
        assertEquals(RangeApproach.Fact.Unknown(RangeApproach.UnknownReason.DEGENERATE_BOX),
            RangeApproach.factFor(person(.5), listOf(bypassed)))
    }

    @Test fun outOfRangeBoxHeightDegradesToUnknownInsteadOfThrowing() {
        // BoundingBox rejects out-of-range corners at construction, so a height above 1.0 can only
        // come from a producer that bypassed it (a deserialiser or a legacy stream). It must become
        // UNKNOWN here rather than reach Fact.Relative, whose constructor would throw.
        val raw = Gson().fromJson(
            """{"className":"person","confidence":0.9,"boundingBox":{"left":0.4,"top":-0.2,"right":0.6,"bottom":0.9}}""",
            DetectedObject::class.java,
        )
        assertEquals(1.1, raw.boundingBox.bottom - raw.boundingBox.top, 1e-9)
        assertEquals(RangeApproach.Fact.Unknown(RangeApproach.UnknownReason.DEGENERATE_BOX),
            RangeApproach.factFor(raw, listOf(reference(.3))))
    }

    @Test fun unusableConfidenceFloorRefusesInsteadOfAcceptingEverything() {
        // Every comparison against a NaN floor is false, so an unvalidated floor would accept any box.
        val confident = person(.5, confidence = .95)
        for (floor in listOf(Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY, -1.0, 1.5)) {
            assertEquals(RangeApproach.Fact.Unknown(RangeApproach.UnknownReason.LOW_CONFIDENCE),
                RangeApproach.factFor(confident, listOf(reference(.3)), floor), "minConfidence=$floor")
        }
        // A legal floor keeps its existing meaning in both directions.
        assertEquals(RangeApproach.Fact.Unknown(RangeApproach.UnknownReason.LOW_CONFIDENCE),
            RangeApproach.factFor(person(.5, confidence = .2), listOf(reference(.3)), .4))
        assertIs<RangeApproach.Fact.Relative>(
            RangeApproach.factFor(person(.5, confidence = .2), listOf(reference(.3)), 0.0))
    }

    @Test fun unhealthyFrameIsNotFreshForTheGate() {
        for (health in listOf(PerceptionHealth.OBSCURED, PerceptionHealth.ERROR, PerceptionHealth.BUSY)) {
            val snapshot = snapshot(health = health)
            assertFalse(snapshot.camera.isFreshAt(1000), "$health must not count as fresh")
            assertEquals(RangeApproach.Clearance.UNKNOWN,
                RangeApproach.assess(snapshot, 1000, Direction.CENTER).clearance, "$health")
            val grant = RangeApproach.grant(snapshot, 1000, RangeApproach.Policy(allowUnverifiedMotion = true))
            assertEquals("NO_FRESH_FRAME", assertIs<RangeApproach.Grant.Refuse>(grant).code, "$health")
        }
    }

    @Test fun readingGoesStaleWithTheFrame() {
        val reading = RangeApproach.readingFor(3, 1000, person(.5), listOf(reference(.3)))
        assertTrue(reading.isFreshAt(1000))
        assertTrue(reading.isFreshAt(3200))
        assertFalse(reading.isFreshAt(3201))
        assertFalse(reading.isFreshAt(999))
    }

    private fun sample(height: Double, atMs: Long, id: String = "t1") =
        RangeApproach.SizeSample(id, "person", height, atMs)

    @Test fun trendComparesOnlyTheSameTargetInsideTheWindow() {
        val previous = sample(.2, 1000)
        assertEquals(RangeApproach.Trend.CLOSING, RangeApproach.trend(previous, sample(.4, 1500)))
        assertEquals(RangeApproach.Trend.OPENING, RangeApproach.trend(previous, sample(.1, 1500)))
        assertEquals(RangeApproach.Trend.STEADY, RangeApproach.trend(previous, sample(.2, 1500)))
        assertEquals(RangeApproach.Trend.UNKNOWN, RangeApproach.trend(previous, sample(.4, 1500, id = "t2")))
        assertEquals(RangeApproach.Trend.UNKNOWN, RangeApproach.trend(previous, sample(.4, 2600)))
        assertEquals(RangeApproach.Trend.UNKNOWN, RangeApproach.trend(previous, sample(.4, 1000)))
        assertEquals(RangeApproach.Trend.UNKNOWN, RangeApproach.trend(null, sample(.4, 1500)))
    }

    @Test fun sampleSkipsUntrackedOrDegenerateObjects() {
        assertEquals(null, RangeApproach.SizeSample.of(person(.3), 1000))
        assertEquals("t1", RangeApproach.SizeSample.of(person(.3, id = "t1"), 1000)?.targetId)
        assertEquals("t1", RangeApproach.SizeSample.of(person(.3), 1000, "t1")?.targetId)
    }

    @Test fun emptyFrameRefusesForwardMotionByDefault() {
        val grant = RangeApproach.grant(snapshot(), 1000)
        val refuse = assertIs<RangeApproach.Grant.Refuse>(grant)
        assertEquals("UNVERIFIED_CLEARANCE", refuse.code)
        assertTrue(refuse.detail.contains("never prove clearance"))
    }

    @Test fun staleFrameRefusesEvenWithUnverifiedMotionAllowed() {
        val grant = RangeApproach.grant(snapshot(timestampMs = 1000), 5000,
            RangeApproach.Policy(allowUnverifiedMotion = true))
        assertEquals("NO_FRESH_FRAME", assertIs<RangeApproach.Grant.Refuse>(grant).code)
        val missing = RangeApproach.grant(snapshot(timestampMs = null), 1000,
            RangeApproach.Policy(allowUnverifiedMotion = true))
        assertEquals("NO_FRESH_FRAME", assertIs<RangeApproach.Grant.Refuse>(missing).code)
    }

    @Test fun nonFiniteRiskScoreRefusesMotionInsteadOfSlidingPastTheGate() {
        // NaN/Infinity makes every threshold comparison false; without an explicit guard the zone
        // would be granted (full speed when reported FREE, reduced scale when unverified motion is on).
        val scores = listOf(Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY)
        val states = listOf(VisualRiskState.UNKNOWN, VisualRiskState.FREE, VisualRiskState.BLOCKED)
        for (allow in listOf(false, true)) {
            for (state in states) {
                for (score in scores) {
                    val grant = RangeApproach.grant(snapshot(risk = state, score = score), 1000,
                        RangeApproach.Policy(allowUnverifiedMotion = allow))
                    assertIs<RangeApproach.Grant.Refuse>(grant)
                    assertEquals(
                        if (state == VisualRiskState.BLOCKED) "BLOCKED" else "INVALID_RISK_SCORE",
                        (grant as RangeApproach.Grant.Refuse).code,
                        "state=$state score=$score allow=$allow",
                    )
                }
            }
        }
    }

    @Test fun missingRiskScoreNeverGrantsFullSpeedOrUnverifiedMotion() {
        // Verified-clear space but no occupancy measurement: slowed, not full speed.
        val clear = assertIs<RangeApproach.Grant.Allow>(
            RangeApproach.grant(snapshot(risk = VisualRiskState.FREE, score = null), 1000))
        assertEquals("CLEAR_SLOWED", clear.code)
        assertEquals(.5, clear.scale, 1e-9)
        assertTrue(clear.reasons.any { it.contains("missing") })

        // A missing score is rejected outright once passed through as a no-op on the blocking rule.
        val unverified = RangeApproach.grant(snapshot(score = null), 1000,
            RangeApproach.Policy(allowUnverifiedMotion = true))
        assertEquals("MISSING_RISK_SCORE", assertIs<RangeApproach.Grant.Refuse>(unverified).code)

        // A usable score still allows the opt-in degraded grant (unchanged behaviour).
        val scored = assertIs<RangeApproach.Grant.Allow>(RangeApproach.grant(snapshot(score = .1), 1000,
            RangeApproach.Policy(allowUnverifiedMotion = true)))
        assertEquals("DEGRADED_UNVERIFIED", scored.code)
    }

    @Test fun zoneMissingFromTheMapIsRefusedNotCrashed() {
        val withoutZones = snapshot().copy(visualRisk = VisualRiskMap(emptyList()))
        assertEquals("UNVERIFIED_CLEARANCE", assertIs<RangeApproach.Grant.Refuse>(
            RangeApproach.grant(withoutZones, 1000)).code)
        assertEquals("MISSING_RISK_SCORE", assertIs<RangeApproach.Grant.Refuse>(RangeApproach.grant(
            withoutZones, 1000, RangeApproach.Policy(allowUnverifiedMotion = true))).code)
    }

    @Test fun blockedZoneRefusesRegardlessOfPolicy() {
        for (allow in listOf(false, true)) {
            val grant = RangeApproach.grant(snapshot(risk = VisualRiskState.BLOCKED, score = .8), 1000,
                RangeApproach.Policy(allowUnverifiedMotion = allow))
            assertEquals("BLOCKED", assertIs<RangeApproach.Grant.Refuse>(grant).code)
        }
    }

    @Test fun unverifiedMotionIsOptInScaledAndLabelled() {
        val grant = RangeApproach.grant(snapshot(score = .1), 1000,
            RangeApproach.Policy(allowUnverifiedMotion = true, unverifiedScale = .4))
        val allow = assertIs<RangeApproach.Grant.Allow>(grant)
        assertEquals("DEGRADED_UNVERIFIED", allow.code)
        assertEquals(.4, allow.scale, 1e-9)
        assertTrue(allow.scale < 1.0)
    }

    @Test fun closingTrendOnlySlowsVerifiedClearSpace() {
        val clear = snapshot(risk = VisualRiskState.FREE, score = .0)
        val steady = assertIs<RangeApproach.Grant.Allow>(RangeApproach.grant(clear, 1000))
        assertEquals("CLEAR", steady.code)
        assertEquals(1.0, steady.scale, 1e-9)

        val closing = assertIs<RangeApproach.Grant.Allow>(
            RangeApproach.grant(clear, 1000, trend = RangeApproach.Trend.CLOSING))
        assertEquals("CLEAR_SLOWED", closing.code)
        assertEquals(.5, closing.scale, 1e-9)

        val crowded = assertIs<RangeApproach.Grant.Allow>(
            RangeApproach.grant(clear.copy(visualRisk = VisualRiskMap(Direction.entries.map {
                VisualZoneRisk(it, .3, VisualRiskState.FREE, .7, 1000)
            })), 1000))
        assertEquals("CLEAR_SLOWED", crowded.code)
    }

    @Test fun assessmentDowngradesUnknownFrames() {
        val stale = RangeApproach.assess(snapshot(timestampMs = 1000), 4000, Direction.LEFT, RangeApproach.Trend.CLOSING)
        assertEquals(RangeApproach.Clearance.UNKNOWN, stale.clearance)
        assertEquals(RangeApproach.Trend.UNKNOWN, stale.trend)
        assertEquals(3000, stale.ageMs)

        val fresh = RangeApproach.assess(snapshot(risk = VisualRiskState.BLOCKED, score = .6), 1000, Direction.LEFT)
        assertEquals(RangeApproach.Clearance.BLOCKED, fresh.clearance)
        assertEquals(0, fresh.ageMs)
    }

    @Test fun policyRefusesInconsistentThresholds() {
        assertTrue(runCatching { RangeApproach.Policy(blockedRisk = .1, slowRisk = .5) }.isFailure)
        assertTrue(runCatching { RangeApproach.Policy(slowedScale = 0.0) }.isFailure)
        assertTrue(runCatching { RangeApproach.Policy(unverifiedScale = 1.2) }.isFailure)
    }

    /**
     * Offline baseline: a scripted approach, driven by the same production code paths the camera
     * feeds. Frame 1 stands at the recorded reference; the box then grows until the centre zone is
     * occupied. No metre value appears anywhere, and the refusal arrives before anything moves.
     *
     * The earlier version only sampled the inputs: its name claimed UNKNOWN→BLOCKED and a CLOSING
     * trend on every frame while asserting neither. Here each frame's own `assess` result and trend
     * are asserted, and a frame whose trend is not CLOSING fails the test.
     */
    @Test fun scriptedApproachGoesFromUnknownToBlockedWithoutMetres() {
        data class Step(
            val reading: RangeApproach.Reading,
            val trend: RangeApproach.Trend,
            val assessment: RangeApproach.ZoneAssessment,
            val grant: RangeApproach.Grant,
            val risk: VisualRiskMap,
        )

        val references = listOf(reference(.30))
        val frames = listOf(
            1000L to .30,
            1400L to .36,
            1800L to .44,
            2200L to .56,
            2600L to .72,
            3000L to .95,
        )
        var previous: RangeApproach.SizeSample? = null
        val trace = frames.map { (atMs, height) ->
            val detection = person(height, id = "t1")
            val reading = RangeApproach.readingFor(atMs, atMs, detection, references)
            val sample = RangeApproach.SizeSample.of(detection, atMs)!!
            val trend = RangeApproach.trend(previous, sample)
            previous = sample
            val risk = visualRisk(listOf(detection), true, atMs)
            val snap = PerceptionSnapshot(
                timestampMs = atMs,
                camera = CameraFrameState(atMs, atMs, ObservationValidity.VALID, PerceptionHealth.RUNNING, true, 0, false),
                primaryPerson = detection,
                attentionTarget = null,
                visualRisk = risk,
                diagnostics = PerceptionDiagnostics(0.0, 0.0, 0, null, null, null, null, null, null, null),
            )
            Step(reading, trend, RangeApproach.assess(snap, atMs, Direction.CENTER, trend),
                RangeApproach.grant(snap, atMs, trend = trend), risk)
        }

        // First frame equals the reference: indistinguishable from the standing point, not "0 m".
        assertEquals(1.0, assertIs<RangeApproach.Fact.Relative>(trace[0].reading.fact).sizeRatio, 1e-9)
        assertEquals(RangeApproach.Trend.UNKNOWN, trace[0].trend,
            "the first sample has no predecessor, so its trend is UNKNOWN")
        assertEquals(RangeApproach.Clearance.UNKNOWN, trace[0].assessment.clearance,
            "a reference-height box proves no free space")

        // Size only ever grows, so every comparison is CLOSING rather than a fabricated distance.
        for ((index, step) in trace.withIndex()) {
            val ratio = assertIs<RangeApproach.Fact.Relative>(step.reading.fact).sizeRatio
            assertTrue(ratio >= 1.0, "ratio must not shrink in a monotonic approach (frame $index)")
            assertTrue(ratio < 4.0, "ratio stays a bounded, unitless factor (frame $index)")
            if (index == 0) continue
            assertEquals(RangeApproach.Trend.CLOSING, step.trend,
                "frame $index must be CLOSING from its own predecessor")
            assertEquals(RangeApproach.Trend.CLOSING, step.assessment.trend,
                "the assessment must carry the frame's CLOSING trend")
        }

        // The occupancy heuristic crosses its threshold on the last frame: the zone goes UNKNOWN→BLOCKED.
        val last = trace.last()
        assertEquals(RangeApproach.Clearance.BLOCKED, last.assessment.clearance,
            "the growing box must actually block the centre zone")
        assertEquals(VisualRiskState.BLOCKED, last.risk[Direction.CENTER].state)
        assertEquals(trace.lastIndex, trace.indexOfFirst { it.assessment.clearance == RangeApproach.Clearance.BLOCKED },
            "no earlier frame is blocked; the transition happens once the box is close enough")

        // Nothing here grants motion: occupancy never proves free space, so the gate refuses, and no
        // zone is ever reported FREE from a mere detection.
        for (step in trace) {
            val grant = step.grant
            assertTrue(grant is RangeApproach.Grant.Refuse, "expected refusal, got $grant")
            assertTrue(step.risk.zones.none { it.state == VisualRiskState.FREE })
        }
    }
}
