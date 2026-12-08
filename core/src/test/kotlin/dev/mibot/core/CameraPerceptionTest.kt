package dev.mibot.core

import dev.mibot.core.behavior.LivingReducer
import dev.mibot.core.navigation.DirectionPassability
import dev.mibot.core.navigation.ObstructionEvidence
import dev.mibot.core.navigation.Passability
import dev.mibot.core.navigation.PassabilitySource
import dev.mibot.core.perception.*
import dev.mibot.core.state.*
import dev.mibot.core.vision.VisualFactSource
import dev.mibot.core.vision.VisualSceneFacts
import kotlin.test.*

class CameraPerceptionTest {
    private fun person(x: Double) = DetectedObject("person", .9, BoundingBox(x, .1, x + .2, .9))
    private fun world() = WorldStateStore(WorldState(system = SystemInfo(SystemState.READY),
        perception = PerceptionInfo(cameraRunning = true)))
    private fun frame(w: WorldStateStore, id: Long, time: Long, detections: List<DetectedObject>) {
        w.observe(PerceptionObservation(id, time, detections, 10, "test", .5))
        w.update { LivingReducer.tick(it, time) }
    }
    @Test fun emptyFrameIsValidButNeverFree() {
        val w = world(); frame(w, 1, 1000, emptyList())
        val s = w.value.perceptionSnapshot(1000)
        assertEquals(ObservationValidity.VALID, s.camera.validity)
        assertNull(s.primaryPerson); assertNull(s.attentionTarget)
        assertTrue(s.visualRisk.zones.all { it.state == VisualRiskState.UNKNOWN })
    }
    @Test fun zoneOverlapAndMirrorHaveExplicitCoordinates() {
        val chair = DetectedObject("chair", .9, BoundingBox(.01, .01, .3, .99))
        val risk = visualRisk(listOf(chair), true, 1000)
        assertEquals(VisualRiskState.BLOCKED, risk[Direction.LEFT].state)
        assertEquals(VisualRiskState.UNKNOWN, risk[Direction.RIGHT].state)
        assertEquals(risk[Direction.LEFT].riskScore!!, visualRisk(listOf(chair), true, 1000, true)[Direction.RIGHT].riskScore!!, .000001)
        val center = DetectedObject("couch", .95, BoundingBox(.1, .05, .9, .95))
        val all = visualRisk(listOf(center, chair), true, 1000)
        assertTrue(all[Direction.CENTER].riskScore!! >= .8)
        assertTrue(all.zones.all { it.riskScore!! in 0.0..1.0 })
        assertFalse(all.headPoseKnown)
    }
    @Test fun staleFutureStopErrorAndDarknessInvalidateFacts() {
        val w = world(); frame(w, 1, 1000, listOf(person(.1)))
        assertEquals(ObservationValidity.VALID, w.value.perceptionSnapshot(3200).camera.validity)
        for (now in listOf(999L, 3201L)) {
            val s = w.value.perceptionSnapshot(now)
            assertNull(s.primaryPerson)
            assertTrue(s.visualRisk.zones.all { it.riskScore == null && it.state == VisualRiskState.UNKNOWN })
        }
        for (p in listOf(w.value.perception.copy(cameraRunning = false),
            w.value.perception.copy(error = "PermissionDenied"), w.value.perception.copy(sceneBrightness = .0))) {
            val s = w.value.copy(perception = p).perceptionSnapshot(1000)
            assertNull(s.primaryPerson); assertNull(s.attentionTarget)
            assertTrue(s.visualRisk.zones.all { it.riskScore == null })
        }
        assertEquals(PerceptionHealth.PERMISSION_DENIED, w.value.copy(perception = w.value.perception.copy(error = "PermissionDenied")).perceptionSnapshot(1000).camera.health)
    }
    @Test fun stableTrackingLeftToRightLossAndReacquisition() {
        val w = world(); frame(w, 1, 1000, listOf(person(.1)))
        assertNull(w.value.perceptionSnapshot(1000).attentionTarget)
        frame(w, 2, 1500, listOf(person(.12)))
        val a = w.value.perceptionSnapshot(1500).attentionTarget!!
        assertTrue(a.normalizedX < .5); assertTrue(a.visible)
        frame(w, 3, 1800, listOf(person(.35)))
        frame(w, 4, 2100, listOf(person(.6)))
        val b = w.value.perceptionSnapshot(2100).attentionTarget!!
        assertEquals(a.trackingId, b.trackingId); assertTrue(b.normalizedX > .5)
        frame(w, 5, 2500, emptyList())
        assertTrue(w.value.perceptionSnapshot(2500).attentionTarget!!.lost)
        frame(w, 6, 6500, emptyList())
        assertNull(w.value.perceptionSnapshot(6500).attentionTarget)
        frame(w, 7, 7000, listOf(person(.1)))
        assertNull(w.value.perceptionSnapshot(7000).attentionTarget)
        frame(w, 8, 7500, listOf(person(.1)))
        assertNotEquals(a.trackingId, w.value.perceptionSnapshot(7500).attentionTarget!!.trackingId)
    }
    @Test fun invalidCoordinatesFramesAndReplaysAreRejected() {
        assertFailsWith<IllegalArgumentException> { BoundingBox(Double.NaN, 0.0, .5, 1.0) }
        assertFailsWith<IllegalArgumentException> { BoundingBox(.5, 0.0, .4, 1.0) }
        assertFailsWith<IllegalArgumentException> { PerceptionObservation(-1, 0, emptyList(), 0, "test") }
        val w = world(); frame(w, 2, 1500, listOf(person(.1)))
        w.observe(PerceptionObservation(1, 1000, emptyList(), 10, "replayed"))
        w.update { LivingReducer.tick(it, 1500) } // Replay does not rewind the real monotonic clock.
        assertEquals(2L, w.value.perception.frameId)
        assertEquals(.2, w.value.perceptionSnapshot(1500).primaryPerson!!.boundingBox.centerX, .000001)
    }
    @Test fun normalizationClipsPartialBoxesAndRejectsInvalidFrames() {
        assertEquals(BoundingBox(.1, .2, .3, .8), normalizedVisualBox(64.0, 96.0, 192.0, 384.0, 640, 480))
        assertEquals(BoundingBox(0.0, 0.0, 1.0, 1.0), normalizedVisualBox(-10.0, -10.0, 700.0, 500.0, 640, 480))
        assertNull(normalizedVisualBox(0.0, 0.0, 1.0, 1.0, 0, 480))
        assertNull(normalizedVisualBox(Double.NaN, 0.0, 1.0, 1.0, 640, 480))
        assertNull(normalizedVisualBox(700.0, 0.0, 800.0, 20.0, 640, 480))
    }
    @Test fun cachedSnapshotHasExplicitExpiryAndCannotRetainCurrentFacts() {
        val w = world(); frame(w, 1, 1000, listOf(person(.1)))
        frame(w, 2, 1500, listOf(person(.1)))
        val cached = w.value.perceptionSnapshot(1500)
        assertEquals(3700L, cached.camera.validUntilMs)
        assertTrue(cached.camera.isFreshAt(3700))
        val expired = cached.at(3701)
        assertEquals(ObservationValidity.STALE, expired.camera.validity)
        assertNull(expired.primaryPerson); assertNull(expired.attentionTarget)
        assertTrue(expired.visualRisk.zones.all { it.riskScore == null && it.state == VisualRiskState.UNKNOWN })
        // Clock skew is handled by degradation, not an exception; see the dedicated tests below.
        assertFailsWith<IllegalArgumentException> { cached.at(-1) }
    }
    @Test fun cachedSnapshotConsumedBeforeItsStampDegradesInsteadOfThrowing() {
        val w = world(); frame(w, 1, 1000, listOf(person(.1)))
        frame(w, 2, 1500, listOf(person(.1)))
        val cached = w.value.perceptionSnapshot(1500)
        // The consumer sampled its monotonic clock a millisecond before the frame stamp landed. That is
        // a normal race, not a caller bug, so it degrades exactly like an expired snapshot.
        val early = cached.at(1499)
        assertEquals(ObservationValidity.STALE, early.camera.validity)
        assertEquals(PerceptionHealth.STALE, early.camera.health)
        assertNull(early.primaryPerson); assertNull(early.attentionTarget)
        assertTrue(early.visualRisk.zones.all { it.riskScore == null && it.state == VisualRiskState.UNKNOWN })
        assertEquals(1499L, early.timestampMs)
    }
    @Test fun riskMapMissingAndDuplicateZonesNeverThrowOrHideBlockage() {
        // A direction with no record is UNKNOWN, not a NoSuchElementException that aborts the stack.
        val empty = VisualRiskMap(emptyList())
        val missing = empty[Direction.LEFT]
        assertEquals(Direction.LEFT, missing.direction)
        assertEquals(VisualRiskState.UNKNOWN, missing.state)
        assertNull(missing.riskScore)

        val partial = VisualRiskMap(listOf(VisualZoneRisk(Direction.LEFT, .9, VisualRiskState.BLOCKED, .9, 1000)))
        assertEquals(VisualRiskState.BLOCKED, partial[Direction.LEFT].state)
        assertEquals(VisualRiskState.UNKNOWN, partial[Direction.CENTER].state)

        // Duplicates resolve to the most severe record whichever order it arrived in: BLOCKED is never
        // swallowed by an earlier or later optimistic sample.
        val unknown = VisualZoneRisk(Direction.CENTER, .1, VisualRiskState.UNKNOWN, .5, 1000)
        val blocked = VisualZoneRisk(Direction.CENTER, .95, VisualRiskState.BLOCKED, .9, 1001)
        assertEquals(VisualRiskState.BLOCKED, VisualRiskMap(listOf(unknown, blocked))[Direction.CENTER].state)
        assertEquals(VisualRiskState.BLOCKED, VisualRiskMap(listOf(blocked, unknown))[Direction.CENTER].state)
        assertEquals(.95, VisualRiskMap(listOf(blocked, unknown))[Direction.CENTER].riskScore!!, 1e-9)

        // Same severity: the later record (the current one) wins.
        val first = VisualZoneRisk(Direction.CENTER, .2, VisualRiskState.UNKNOWN, .5, 1000)
        val later = VisualZoneRisk(Direction.CENTER, .6, VisualRiskState.UNKNOWN, .6, 1200)
        assertEquals(.6, VisualRiskMap(listOf(first, later))[Direction.CENTER].riskScore!!, 1e-9)

        // A later FREE claim cannot downgrade an earlier UNKNOWN (fail-closed ordering).
        assertEquals(VisualRiskState.UNKNOWN, VisualRiskMap(listOf(
            VisualZoneRisk(Direction.CENTER, .0, VisualRiskState.FREE, .5, 1000),
            VisualZoneRisk(Direction.CENTER, .0, VisualRiskState.UNKNOWN, .5, 1100),
        ))[Direction.CENTER].state)

        // The gate consumes a map with no zone at all without throwing, and refuses.
        val bare = PerceptionSnapshot(1000, CameraFrameState(1, 1000, ObservationValidity.VALID,
            PerceptionHealth.RUNNING, true, 0, false), null, null, VisualRiskMap(emptyList()),
            PerceptionDiagnostics(0.0, 0.0, 0, null, null, null, null, null, null, null))
        assertEquals("UNVERIFIED_CLEARANCE", assertIs<RangeApproach.Grant.Refuse>(
            RangeApproach.grant(bare, 1000)).code)
    }
    @Test fun unhealthyFrameIsNeverFreshEvenWhenValiditySaysValid() {
        val now = 1500L
        val diagnostics = PerceptionDiagnostics(0.0, 0.0, 0, null, null, null, null, null, null, null)
        fun snapshotWith(health: PerceptionHealth) = PerceptionSnapshot(
            now,
            CameraFrameState(9, now, ObservationValidity.VALID, health, true, 0, false),
            person(.1),
            VisualAttentionTarget(AttentionType.PERSON, .2, .5, .9, "t1", 1000, now, 500, true, false),
            VisualRiskMap(Direction.entries.map { VisualZoneRisk(it, .9, VisualRiskState.BLOCKED, .9, now) }),
            diagnostics,
        )
        // A producer that downgrades neither validity nor risk for an unhealthy pipeline must still
        // fail closed: freshness, facts and clearance all come from the same answer.
        for (health in listOf(PerceptionHealth.OBSCURED, PerceptionHealth.ERROR,
            PerceptionHealth.STALE, PerceptionHealth.BUSY)) {
            val snapshot = snapshotWith(health)
            assertFalse(snapshot.camera.isFreshAt(now), "$health must not be fresh")
            val degraded = snapshot.at(now)
            assertEquals(ObservationValidity.STALE, degraded.camera.validity, "$health")
            assertNull(degraded.primaryPerson, "$health")
            assertNull(degraded.attentionTarget, "$health")
            assertTrue(degraded.visualRisk.zones.all { it.riskScore == null && it.state == VisualRiskState.UNKNOWN }, "$health")
        }
        // The healthy path is unchanged: the same frame with RUNNING stays fresh and keeps its facts.
        val healthy = snapshotWith(PerceptionHealth.RUNNING)
        assertTrue(healthy.camera.isFreshAt(now))
        assertEquals(VisualRiskState.BLOCKED, healthy.at(now).visualRisk[Direction.CENTER].state)
        assertNotNull(healthy.at(now).primaryPerson)
    }

    @Test fun ageBoundedViewsShareOneDegradePolicy() {
        val w = world(); frame(w, 1, 1000, listOf(person(.1)))
        frame(w, 2, 1500, listOf(person(.1)))
        val cached = w.value.perceptionSnapshot(1500)
        val until = 1500 + LivingReducer.FRAME_STALE_MS

        // 1) perception snapshot, 2) visual facts, 3) passability verdict: a non-negative clock reads
        // data stamped later as "not observed now" instead of throwing.
        assertEquals(ObservationValidity.STALE, cached.at(1499).camera.validity)
        val facts = VisualSceneFacts.observedEmpty(1500, until, VisualFactSource.LIVE_CAMERA, cached.camera)
        assertTrue(facts.at(1500).observed)
        val earlyFacts = facts.at(1499)
        assertFalse(earlyFacts.observed)
        assertTrue(earlyFacts.detectedObjects.isEmpty())
        val blocked = DirectionPassability.blocked(Direction.CENTER,
            ObstructionEvidence(PassabilitySource.CAMERA_2D, Direction.CENTER, 1500, until, .9, null, "test obstruction"))
        assertEquals(Passability.BLOCKED, blocked.at(1500).state)
        assertEquals(Passability.UNKNOWN, blocked.at(1499).state)

        // And all three reject only a clock that is not a monotonic clock at all.
        val negativeClockCalls = listOf<() -> Any>(
            { cached.at(-1) },
            { facts.at(-1) },
            { blocked.at(-1) },
        )
        for (call in negativeClockCalls) assertFailsWith<IllegalArgumentException> { call() }
    }
    @Test fun cameraFaultsInvalidateAttentionAndFaceThroughTheExistingLoop() {
        val w = world(); frame(w, 1, 1000, listOf(person(.1)))
        frame(w, 2, 1500, listOf(person(.1)))
        assertEquals(AttentionType.PERSON, w.value.living.attention.type)
        val cases = mapOf("CameraInUse" to PerceptionHealth.BUSY, "FrameStale" to PerceptionHealth.STALE,
            "CameraObscured" to PerceptionHealth.OBSCURED, "DetectorFailed" to PerceptionHealth.ERROR)
        for ((reason, health) in cases) {
            val failed = w.value.copy(perception = w.value.perception.copy(cameraHealthy = false,
                objects = null, primaryPerson = null, personVisible = null, error = reason))
            val reduced = LivingReducer.tick(failed, 1600)
            val snapshot = reduced.perceptionSnapshot(1600)
            assertEquals(health, snapshot.camera.health)
            assertNull(snapshot.primaryPerson); assertNull(snapshot.attentionTarget)
            assertNull(reduced.living.trackedPerson)
            assertNotEquals(AttentionType.PERSON, reduced.living.attention.type)
            assertTrue(snapshot.visualRisk.zones.all { it.state == VisualRiskState.UNKNOWN })
            assertTrue(reduced.living.face.gazeX.isFinite())
        }
    }
}
