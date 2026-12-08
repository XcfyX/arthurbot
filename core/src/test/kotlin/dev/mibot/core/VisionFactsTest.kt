package dev.mibot.core

import dev.mibot.core.events.EventJournal
import dev.mibot.core.state.*
import dev.mibot.core.vision.*
import kotlin.test.*

class VisionFactsTest {
    private fun world(running: Boolean = true) = WorldStateStore(WorldState(system = SystemInfo(SystemState.READY),
        perception = PerceptionInfo(cameraRunning = running, cameraAvailable = true)))

    private fun frame(w: WorldStateStore, id: Long, at: Long, objects: List<DetectedObject>,
        brightness: Double = .5) = w.observe(PerceptionObservation(id, at, objects, 12, "test-provider", brightness))

    private fun person(x: Double, confidence: Double = .9) =
        DetectedObject("person", confidence, BoundingBox(x, .2, x + .2, .9))

    @Test fun validFrameYieldsTimestampedFacts() {
        val w = world(); frame(w, 3, 10_000, listOf(person(.1)))
        val facts = w.value.visionFacts(10_400, VisionSource.PHYSICAL)
        assertTrue(facts.known)
        assertEquals(3L, facts.frameId); assertEquals(10_000L, facts.frameTimestampMs)
        val fact = facts.facts!!.single()
        assertEquals("person", fact.label); assertEquals(.9, fact.confidence, 1e-9)
        assertEquals(400L, fact.ageMs); assertTrue(fact.fresh)
        assertEquals(VisionSource.PHYSICAL, fact.source)
        assertEquals(.2, fact.centerX, 1e-9); assertEquals(.55, fact.centerY, 1e-9)
    }

    @Test fun stalenessDropsFactsInsteadOfRepeatingThem() {
        val w = world(); frame(w, 4, 10_000, listOf(person(.1)))
        val stale = w.value.visionFacts(12_201, VisionSource.PHYSICAL)
        assertFalse(stale.known); assertNull(stale.facts)
        assertEquals(VisionUnknownReason.STALE_FRAME, stale.unknownReason)
        // The boundary is the existing 2.2 s window, not a second threshold invented here.
        assertTrue(w.value.visionFacts(12_200, VisionSource.SOFTWARE_SIM).known)
    }

    @Test fun emptyValidFrameIsNotUnknown() {
        val w = world(); frame(w, 5, 10_000, emptyList())
        val facts = w.value.visionFacts(10_100, VisionSource.PHYSICAL)
        assertTrue(facts.known); assertEquals(emptyList(), facts.facts)
        assertNull(facts.unknownReason)
    }

    @Test fun missingDetectionsAreUnknownEvenWhenFrameIsFresh() {
        val w = world(); frame(w, 5, 10_000, emptyList())
        w.update { it.copy(perception = it.perception.copy(objects = null)) }
        val facts = w.value.visionFacts(10_100, VisionSource.PHYSICAL)
        assertNull(facts.facts)
        assertEquals(VisionUnknownReason.DETECTIONS_UNAVAILABLE, facts.unknownReason)
    }

    @Test fun cameraFailuresReportWhyAndNeverFacts() {
        val cases = listOf(
            w@ world().also { frame(it, 1, 10_000, listOf(person(.1))) }
                .apply { update { it.copy(perception = it.perception.copy(cameraRunning = false)) } } to VisionUnknownReason.CAMERA_STOPPED,
            world().also { frame(it, 1, 10_000, listOf(person(.1))) }
                .apply { update { it.copy(perception = it.perception.copy(error = "PermissionDenied")) } } to VisionUnknownReason.PERMISSION_DENIED,
            world().also { frame(it, 1, 10_000, listOf(person(.1))) }
                .apply { update { it.copy(perception = it.perception.copy(error = "CameraInUse")) } } to VisionUnknownReason.CAMERA_BUSY,
            world().also { frame(it, 1, 10_000, listOf(person(.1))) }
                .apply { update { it.copy(perception = it.perception.copy(error = "CameraObscured", sceneBrightness = .0)) } } to VisionUnknownReason.OBSCURED,
            world().also { frame(it, 1, 10_000, listOf(person(.1))) }
                .apply { update { it.copy(perception = it.perception.copy(error = "DetectorDied")) } } to VisionUnknownReason.CAMERA_ERROR)
        for ((store, expected) in cases) {
            val facts = store.value.visionFacts(10_100, VisionSource.PHYSICAL)
            assertFalse(facts.known, "facts must not survive $expected")
            assertEquals(expected, facts.unknownReason)
        }
    }

    @Test fun noFrameAndClockBeforeFrameAreDistinctUnknowns() {
        val stopped = world(running = false).value.visionFacts(1_000, VisionSource.PHYSICAL)
        assertEquals(VisionUnknownReason.CAMERA_STOPPED, stopped.unknownReason)
        assertNull(stopped.facts); assertNull(stopped.frameId)
        val w = world(); frame(w, 1, 5_000, emptyList())
        assertEquals(VisionUnknownReason.CLOCK_BEFORE_FRAME, w.value.visionFacts(4_999, VisionSource.PHYSICAL).unknownReason)
    }

    @Test fun minConfidenceFiltersWithoutInventingFacts() {
        val w = world(); frame(w, 1, 10_000, listOf(person(.1, .2), person(.6, .8)))
        val strict = w.value.visionFacts(10_000, VisionSource.PHYSICAL, minConfidence = .5)
        assertEquals(listOf(.8), strict.facts!!.map { it.confidence })
        assertEquals(2, w.value.visionFacts(10_000, VisionSource.PHYSICAL, minConfidence = .1).facts!!.size)
        assertFailsWith<IllegalArgumentException> { w.value.visionFacts(10_000, VisionSource.PHYSICAL, 1.5) }
    }

    @Test fun jsonKeepsUnknownAsNullAndDeclaresCoordinates() {
        val w = world(); frame(w, 2, 10_000, listOf(person(.1)))
        val known = VisionFactJson.encode(w.value.visionFacts(10_100, VisionSource.HIL))
        assertTrue(known.contains("\"source\":\"HIL\""))
        assertTrue(known.contains("\"coordinateSpace\":\"UPRIGHT_UNMIRRORED_NORMALIZED\""))
        assertTrue(known.contains("\"label\":\"person\""))
        assertTrue(known.contains("\"fresh\":true"))
        val unknown = VisionFactJson.encode(w.value.visionFacts(20_000, VisionSource.PHYSICAL))
        assertTrue(unknown.contains("\"facts\":null"), unknown)
        assertTrue(unknown.contains("\"unknownReason\":\"STALE_FRAME\""), unknown)
        assertFalse(unknown.contains("\"confidence\":0"), "unknown must never be encoded as zero")
    }

    @Test fun replayAndFutureFramesCannotRefreshTruth() {
        val w = world(); frame(w, 2, 10_000, listOf(person(.1)))
        w.observe(PerceptionObservation(1, 9_000, listOf(person(.8)), 1, "replay"))
        assertEquals(10_000L, w.value.visionFacts(10_100, VisionSource.PHYSICAL).frameTimestampMs)
        // A frame stamped ahead of the monotonic clock is accepted by the store (it is newer), so the
        // reader must refuse to answer instead of treating a future frame as fresh evidence.
        w.observe(PerceptionObservation(3, 30_000, emptyList(), 1, "future"))
        val odd = w.value.visionFacts(10_100, VisionSource.PHYSICAL)
        assertFalse(odd.known)
        assertEquals(VisionUnknownReason.CLOCK_BEFORE_FRAME, odd.unknownReason)
    }

    @Test fun feedPublishesTransitionsAndHeartbeatsWithoutFloodingTheRingBuffer() {
        val w = world(); val journal = EventJournal(); val feed = VisionFactFeed(journal, heartbeatMs = 1_000)
        frame(w, 1, 10_000, listOf(person(.1)))
        assertTrue(feed.publish(w.value.visionFacts(10_000, VisionSource.PHYSICAL)))
        // Same composition half a second later: at 4 Hz this must not evict the ring buffer.
        assertFalse(feed.publish(w.value.visionFacts(10_500, VisionSource.PHYSICAL)))
        frame(w, 2, 10_600, listOf(person(.1)))
        assertFalse(feed.publish(w.value.visionFacts(10_700, VisionSource.PHYSICAL)), "same labels are not a transition")
        // Still seeing someone stays visible via a bounded heartbeat rather than per-frame spam.
        assertTrue(feed.publish(w.value.visionFacts(11_600, VisionSource.PHYSICAL)))
        // The stale transition is the part that matters and must reach the journal exactly once.
        assertTrue(feed.publish(w.value.visionFacts(20_000, VisionSource.PHYSICAL)))
        assertFalse(feed.publish(w.value.visionFacts(20_100, VisionSource.PHYSICAL)))
        val events = journal.events.value
        assertEquals(listOf("VisionFacts", "VisionFacts", "VisionUnknown"), events.map { it.event })
        assertTrue(events.first().state!!.contains("labels=[person@0.90]"), events.first().state!!)
        assertTrue(events.last().state!!.contains("reason=STALE_FRAME"), events.last().state!!)
        assertTrue(events.last().state!!.contains("labels=[null]"), "unknown must not carry stale labels")

        w.update { it.copy(perception = it.perception.copy(cameraRunning = false)) }
        assertTrue(feed.publish(w.value.visionFacts(20_101, VisionSource.PHYSICAL)))
        assertEquals("CAMERA_STOPPED", journal.events.value.last().error)

        // A label-set change and a source change are transitions even at an unchanged frame id.
        w.update { it.copy(perception = it.perception.copy(cameraRunning = true)) }
        frame(w, 3, 20_200, listOf(person(.1), DetectedObject("chair", .6, BoundingBox(.5, .5, .7, .9))))
        assertTrue(feed.publish(w.value.visionFacts(20_300, VisionSource.PHYSICAL)))
        assertTrue(feed.publish(w.value.visionFacts(20_300, VisionSource.HIL)))
    }
}
