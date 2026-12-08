package dev.mibot.core.vision

import dev.mibot.core.perception.CameraFrameState
import dev.mibot.core.perception.ObservationValidity
import dev.mibot.core.perception.PerceptionDiagnostics
import dev.mibot.core.perception.PerceptionHealth
import dev.mibot.core.perception.PerceptionSnapshot
import dev.mibot.core.perception.VisualAttentionTarget
import dev.mibot.core.perception.VisualRiskMap
import dev.mibot.core.perception.VisualRiskState
import dev.mibot.core.perception.VisualZoneRisk
import dev.mibot.core.state.AttentionType
import dev.mibot.core.state.BoundingBox
import dev.mibot.core.state.DetectedObject
import dev.mibot.core.state.Direction
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The tests that matter here are the negative ones: a stale frame must not produce spatial claims,
 * an empty detection must not read as "safe", and "never observed" must stay distinguishable from
 * "observed and saw nothing". Those three distinctions are the whole point of the type.
 */
class VisualFactsTest {

    private val frameStaleMs = 2200L

    private fun camera(frameId: Long, at: Long?, fresh: Boolean = true) = CameraFrameState(
        frameId = frameId, timestampMs = at,
        validity = if (fresh && at != null) ObservationValidity.VALID else ObservationValidity.STALE,
        health = if (fresh && at != null) PerceptionHealth.RUNNING else PerceptionHealth.STALE,
        frontCamera = true, rotationDegrees = 0, mirrored = false)

    private fun snapshot(frameId: Long, at: Long?, objects: List<DetectedObject> = emptyList(),
        target: VisualAttentionTarget? = null, risk: VisualRiskMap = VisualRiskMap(emptyList()),
        fresh: Boolean = true) = PerceptionSnapshot(
        timestampMs = at ?: 0, camera = camera(frameId, at, fresh), primaryPerson = objects.firstOrNull { it.className == "person" },
        attentionTarget = target, visualRisk = risk,
        diagnostics = PerceptionDiagnostics(0.0, 0.0, 0, null, null, null, null, null, null, null))

    /** Facts built with the frame's real detection list, which the snapshot itself does not carry. */
    private fun factsOf(frameId: Long, at: Long?, objects: List<DetectedObject>, nowMs: Long,
        previous: VisualSceneFacts? = null, target: VisualAttentionTarget? = null,
        risk: VisualRiskMap = VisualRiskMap(emptyList()), fresh: Boolean = true) =
        buildVisualFacts(snapshot(frameId, at, objects, target, risk, fresh), nowMs,
            VisualFactSource.LIVE_CAMERA, previous, objects)

    private fun box(l: Double, t: Double, r: Double, b: Double) = BoundingBox(l, t, r, b)

    // ---- freshness and staleness -------------------------------------------------------------

    @Test
    fun `a fresh frame yields observed facts with a bounded validity window`() {
        val facts = factsOf(1, 1_000, listOf(DetectedObject("chair", .9, box(.2, .4, .5, .9))), nowMs = 1_050)
        assertTrue(facts.observed)
        assertEquals(1_000, facts.observedAtMs)
        assertEquals(1_000 + frameStaleMs, facts.validUntilMs)
        assertTrue(facts.isFreshAt(1_050))
        assertEquals(FactFreshness.FRESH, facts.freshness(1_050))
    }

    @Test
    fun `facts past their validity window drop every spatial claim`() {
        val facts = factsOf(1, 1_000, listOf(DetectedObject("chair", .9, box(.2, .4, .5, .9))), nowMs = 1_050)
        val aged = facts.at(1_000 + frameStaleMs + 1)
        assertEquals(FactFreshness.STALE, aged.freshness(1_000 + frameStaleMs + 1))
        assertFalse(aged.observed)
        assertTrue(aged.detectedObjects.isEmpty(), "a remembered box is not a current observation")
        assertTrue(aged.personFacts.isEmpty())
        assertTrue(aged.motion.isEmpty())
        assertNull(aged.trackerId)
        assertNotNull(aged.unavailableReason)
    }

    @Test
    fun `a stale frame never produces facts in the first place`() {
        val facts = factsOf(1, 1_000, listOf(DetectedObject("chair", .9, box(.2, .4, .5, .9))), nowMs = 5_000, fresh = false)
        assertFalse(facts.observed)
        assertTrue(facts.detectedObjects.isEmpty())
        assertEquals(FactFreshness.NEVER_OBSERVED, facts.freshness(5_000))
    }

    @Test
    fun `never observed is distinguishable from observed and saw nothing`() {
        val never = VisualSceneFacts.neverObserved("camera not started")
        val sawNothing = VisualSceneFacts.observedEmpty(2_000, 2_000 + frameStaleMs, VisualFactSource.LIVE_CAMERA, camera(1, 2_000))
        assertEquals(FactFreshness.NEVER_OBSERVED, never.freshness(2_100))
        assertEquals(FactFreshness.FRESH, sawNothing.freshness(2_100))
        assertTrue(never.observed.not())
        assertTrue(sawNothing.observed, "an analysed empty frame IS an observation")
        assertTrue(sawNothing.sceneSummary.contains("不表示场景为空"), "empty must never read as safe")
    }

    // ---- object facts ------------------------------------------------------------------------

    @Test
    fun `degenerate and unusable detections are dropped instead of normalised into fake facts`() {
        // BoundingBox/DetectedObject already reject inverted, zero-area, out-of-range and blank-class
        // shapes at construction, so the only shapes that can reach ObjectFact are valid-but-useless
        // ones. Those must still be dropped rather than turned into a spatial claim.
        assertNull(ObjectFact.of(DetectedObject("chair", .9, box(.2, .4, .2001, .4001))), "sub-pixel sliver")
        assertNull(ObjectFact.of(DetectedObject("chair", .9, box(.2, .4, .5, .4001))), "sub-pixel sliver")
        assertNotNull(ObjectFact.of(DetectedObject("chair", .9, box(.2, .4, .5, .9))))
        // A box exactly at the minimum usable extent is still usable.
        assertNotNull(ObjectFact.of(DetectedObject("chair", .9,
            box(.2, .4, .2 + ObjectFact.MIN_EXTENT, .4 + ObjectFact.MIN_EXTENT))))
    }

    @Test
    fun `invalid geometry is rejected at the boundary and never becomes a fact`() {
        assertFailsWith<IllegalArgumentException> { BoundingBox(.5, .5, .5, .9) }
        assertFailsWith<IllegalArgumentException> { BoundingBox(.2, .9, .5, .9) }
        assertFailsWith<IllegalArgumentException> { BoundingBox(.5, .4, .2, .9) }
        assertFailsWith<IllegalArgumentException> { BoundingBox(-.1, .4, .5, .9) }
        assertFailsWith<IllegalArgumentException> { DetectedObject("chair", 1.5, box(.2, .4, .5, .9)) }
        assertFailsWith<IllegalArgumentException> { DetectedObject("", .9, box(.2, .4, .5, .9)) }
        assertFailsWith<IllegalArgumentException> { DetectedObject("x".repeat(81), .9, box(.2, .4, .5, .9)) }
    }

    @Test
    fun `a tracked target without a detection is not re-materialised as a fake person`() {
        val target = VisualAttentionTarget(
            type = AttentionType.PERSON, normalizedX = 0.5, normalizedY = 0.5, confidence = 0.9,
            trackingId = "track-7", firstSeenAtMs = 1_000, lastSeenAtMs = 1_000, ageMs = 0,
            visible = true, lost = false)
        val facts = factsOf(1, 1_000, emptyList(), nowMs = 1_000, target = target)
        assertTrue(facts.observed)
        assertTrue(facts.detectedObjects.isEmpty(), "a tracker centre is not a detection")
        assertTrue(facts.personFacts.isEmpty())
        assertEquals("track-7", facts.trackerId, "the real tracker id is still exported")
        assertTrue(facts.motion.isEmpty(), "no placeholder box may produce a fake approach trend")
        assertTrue(facts.sceneSummary.contains("未识别到支持类别的物体"))
    }

    @Test
    fun `low confidence detections are not reported as finds or people`() {
        val facts = factsOf(1, 1_000, listOf(
            DetectedObject("chair", .39, box(.2, .4, .5, .9)),
            DetectedObject("person", .35, box(.4, .2, .6, .9))), nowMs = 1_000)
        assertTrue(facts.objectsMatching("chair").isEmpty())
        assertTrue(facts.objectsMatching("person").isEmpty())
        assertTrue(facts.personFacts.isEmpty(), "a weak box is not a reported person")
        val match = facts.matchObjects("chair")
        assertEquals(ObjectMatchStatus.NOT_IN_FRAME, match.status)
        assertEquals(1, match.weakDetections, "weak boxes stay countable instead of silently vanishing")
        assertTrue(facts.sceneSummary.contains("低置信度"), "actual: ${facts.sceneSummary}")
        assertFalse(facts.sceneSummary.contains("chair×"), "actual: ${facts.sceneSummary}")
    }

    @Test
    fun `direction buckets use image space thirds`() {
        assertEquals(Direction.LEFT, ObjectFact("chair", .9, box(.0, .2, .2, .9)).direction)
        assertEquals(Direction.CENTER, ObjectFact("chair", .9, box(.4, .2, .6, .9)).direction)
        assertEquals(Direction.RIGHT, ObjectFact("chair", .9, box(.8, .2, 1.0, .9)).direction)
    }

    @Test
    fun `ground plane contact is detected only when the box reaches the bottom edge`() {
        assertTrue(ObjectFact("chair", .9, box(.2, .4, .5, .99)).touchesGroundPlane)
        assertFalse(ObjectFact("chair", .9, box(.2, .4, .5, .90)).touchesGroundPlane)
    }

    // ---- motion ------------------------------------------------------------------------------

    @Test
    fun `an approaching person is reported as an image-space trend, not a metric speed`() {
        val far = factsOf(1, 1_000, listOf(DetectedObject("person", .9, box(.4, .3, .6, .7))), nowMs = 1_000)
        val near = factsOf(2, 1_200, listOf(DetectedObject("person", .9, box(.35, .2, .65, .9))), nowMs = 1_200, previous = far)
        val motion = near.motion.single { it.className == "person" }
        assertEquals(200, motion.elapsedMs)
        assertTrue(motion.relativeApproach!! > 0.0, "box grew, so the trend is 'getting closer'")
        assertTrue(near.sceneSummary.contains("不是米制距离"), "summary must disclaim metric meaning")
    }

    @Test
    fun `motion needs a forward-moving window and is empty without a previous observation`() {
        val base = factsOf(1, 1_000, listOf(DetectedObject("chair", .9, box(.2, .4, .5, .9))), nowMs = 1_000)
        val sameTime = factsOf(2, 1_000, listOf(DetectedObject("chair", .9, box(.2, .4, .5, .9))), nowMs = 1_000, previous = base)
        assertTrue(sameTime.motion.isEmpty(), "zero elapsed time cannot produce motion")
        val noPrevious = factsOf(2, 1_200, listOf(DetectedObject("chair", .9, box(.2, .4, .5, .9))), nowMs = 1_200)
        assertTrue(noPrevious.motion.isEmpty())
    }

    @Test
    fun `a stale previous observation is not used as a motion baseline`() {
        val stalePrevious = factsOf(1, 1_000, listOf(DetectedObject("chair", .9, box(.2, .4, .5, .9))), nowMs = 1_000)
            .at(9_999)
        val now = factsOf(2, 10_000, listOf(DetectedObject("chair", .9, box(.2, .4, .5, .9))), nowMs = 10_000, previous = stalePrevious)
        assertTrue(now.motion.isEmpty(), "a degraded baseline must not be diffed against")
    }

    // ---- summary honesty ---------------------------------------------------------------------

    @Test
    fun `an empty detection set never yields a safety claim`() {
        val facts = factsOf(1, 1_000, emptyList(), nowMs = 1_000)
        assertTrue(facts.observed)
        assertTrue(facts.detectedObjects.isEmpty())
        assertTrue(facts.sceneSummary.contains("不表示场景为空"), "actual: ${facts.sceneSummary}")
        assertTrue(facts.sceneSummary.contains("前方安全"), "actual: ${facts.sceneSummary}")
    }

    @Test
    fun `blocked zones are surfaced as a heuristic warning and explicitly not as ranging`() {
        val risk = VisualRiskMap(Direction.entries.map {
            VisualZoneRisk(it, if (it == Direction.CENTER) .8 else .0,
                if (it == Direction.CENTER) VisualRiskState.BLOCKED else VisualRiskState.UNKNOWN, .9, 1_000)
        })
        val facts = factsOf(1, 1_000, listOf(DetectedObject("chair", .9, box(.4, .5, .6, .99))), nowMs = 1_000, risk = risk)
        assertTrue(facts.sceneSummary.contains("CENTER"), "actual: ${facts.sceneSummary}")
        assertTrue(facts.sceneSummary.contains("非深度测距"), "actual: ${facts.sceneSummary}")
    }

    @Test
    fun `objectsMatching is a loose bidirectional name match`() {
        val facts = factsOf(1, 1_000, listOf(
            DetectedObject("person", .9, box(.4, .2, .6, .9)),
            DetectedObject("dining table", .8, box(.1, .6, .9, .99))), nowMs = 1_000)
        assertEquals(1, facts.objectsMatching("person").size)
        assertEquals(1, facts.objectsMatching("table").size, "query is a substring of the class")
        assertTrue(facts.objectsMatching("").isEmpty())
        assertTrue(facts.objectsMatching("bicycle").isEmpty())
    }

    // ---- observation service -----------------------------------------------------------------

    @Test
    fun `observation requires a frame strictly newer than the last one`() = runTest {
        var now = 10_000L
        val objects = listOf(DetectedObject("person", .9, box(.4, .2, .6, .9)))
        val source = LiveSource({ now }, objects)
        val service = ObservationService(source, { now })
        val first = service.observe(ObservationTarget.Current, now + 5_000)
        assertEquals(ObservationOutcome.OBSERVED, first.outcome)
        now += 1_000
        val second = service.observe(ObservationTarget.Current, now + 5_000)
        assertEquals(ObservationOutcome.OBSERVED, second.outcome)
        assertEquals(2, source.served)
        assertTrue(second.requestId > first.requestId, "request ids must be monotonic")
        assertTrue(second.frameId!! > first.frameId!!, "each observation must consume a newer frame")
        assertEquals(first.frameId, source.lastRequestedMin, "the second request must demand more than the first frame")
    }

    @Test
    fun `a source that returns the same frame again is rejected as not new`() = runTest {
        var now = 10_000L
        val objects = listOf(DetectedObject("chair", .9, box(.2, .4, .5, .9)))
        // A frozen camera that keeps re-publishing frame 7. The FIRST request legitimately accepts
        // it (there is no earlier frame), but the second must not be told it saw something new.
        val service = ObservationService(FrameSource { PerceivedFrame(snapshot(7, now, objects), objects) },
            { now }, minIntervalMs = 0)
        val first = service.observe(ObservationTarget.Current, now + 5_000)
        assertEquals(ObservationOutcome.OBSERVED, first.outcome)
        assertEquals(7, first.frameId)
        now += 1_000
        val second = service.observe(ObservationTarget.Current, now + 5_000)
        assertEquals(ObservationOutcome.TIMED_OUT, second.outcome)
        assertEquals(ObservationBlocker.NO_NEW_FRAME, second.blocker)
        assertFalse(second.observed)
        assertFalse(second.facts.observed, "a non-observation must not carry facts")
        assertNull(second.frameId)
    }

    @Test
    fun `a frame id that goes backwards is reported as a pipeline reset, never as new`() = runTest {
        var now = 10_000L
        val objects = listOf(DetectedObject("chair", .9, box(.2, .4, .5, .9)))
        var id = 100L
        val source = FrameSource {
            // First call advances to 101; the pipeline then restarts and numbering begins at 3.
            if (id == 100L) { id = 101L; PerceivedFrame(snapshot(101, now, objects), objects) }
            else { now += 10; PerceivedFrame(snapshot(3, now, objects), objects) }
        }
        val service = ObservationService(source, { now }, minIntervalMs = 0)
        assertEquals(ObservationOutcome.OBSERVED, service.observe(ObservationTarget.Current, now + 5_000).outcome)
        val afterReset = service.observe(ObservationTarget.Current, now + 5_000)
        assertEquals(ObservationOutcome.UNAVAILABLE, afterReset.outcome)
        assertEquals(ObservationBlocker.CAMERA_RESET, afterReset.blocker)
        assertTrue(afterReset.detail.contains("重启"), "actual: ${afterReset.detail}")
    }

    @Test
    fun `a null frame is reported as unavailable rather than as an empty scene`() = runTest {
        val service = ObservationService(FrameSource { null }, { 1_000 })
        val result = service.observe(ObservationTarget.Current, 5_000)
        assertEquals(ObservationOutcome.UNAVAILABLE, result.outcome)
        assertEquals(ObservationBlocker.NO_NEW_FRAME, result.blocker)
        assertFalse(result.observed)
        assertFalse(result.facts.observed)
        assertTrue(result.detail.isNotBlank())
    }

    @Test
    fun `a frame captured after the deadline is a timeout even though it eventually arrived`() = runTest {
        // The deadline must still be in the future when the request starts, otherwise the
        // DEADLINE_ALREADY_PASSED precheck would be the only thing exercised. The wait then makes
        // the frame arrive with a capture stamp after the deadline but before `completedAt`, which
        // is the only combination the post-frame deadline check can decide.
        var now = 1_000L
        var served = 0
        val objects = listOf(DetectedObject("chair", .9, box(.2, .4, .5, .9)))
        val source = FrameSource {
            served++
            now = 3_000L
            PerceivedFrame(snapshot(1, 2_500, objects), objects)
        }
        val service = ObservationService(source, { now })
        val result = service.observe(ObservationTarget.Current, deadlineMs = 2_000)
        assertEquals(1, served, "the deadline precheck must not be what produced this timeout")
        assertEquals(ObservationOutcome.TIMED_OUT, result.outcome)
        assertEquals(ObservationBlocker.NO_NEW_FRAME, result.blocker)
        assertTrue(result.detail.contains("截止时间之后"), "actual: ${result.detail}")
        assertFalse(result.observed, "a frame captured after the deadline is not a current observation")
    }

    @Test
    fun `an already-expired deadline is rejected before touching the camera`() = runTest {
        var called = false
        val service = ObservationService(FrameSource { called = true; null }, { 5_000 })
        val result = service.observe(ObservationTarget.Current, deadlineMs = 4_000)
        assertEquals(ObservationOutcome.TIMED_OUT, result.outcome)
        assertEquals(ObservationBlocker.DEADLINE_ALREADY_PASSED, result.blocker)
        assertFalse(called, "no frame should be requested once the deadline has passed")
    }

    @Test
    fun `minimum interval between observations is enforced`() = runTest {
        var now = 10_000L
        val objects = listOf(DetectedObject("chair", .9, box(.2, .4, .5, .9)))
        val service = ObservationService(LiveSource({ now }, objects), { now }, minIntervalMs = 250)
        assertEquals(ObservationOutcome.OBSERVED, service.observe(ObservationTarget.Current, now + 5_000).outcome)
        now += 100
        val tooSoon = service.observe(ObservationTarget.Current, now + 5_000)
        assertEquals(ObservationOutcome.REJECTED, tooSoon.outcome)
        assertEquals(ObservationBlocker.THROTTLED, tooSoon.blocker)
        now += 200
        assertEquals(ObservationOutcome.OBSERVED, service.observe(ObservationTarget.Current, now + 5_000).outcome)
    }

    @Test
    fun `the rate window caps a chatty model loop`() = runTest {
        var now = 10_000L
        val objects = listOf(DetectedObject("chair", .9, box(.2, .4, .5, .9)))
        val service = ObservationService(LiveSource({ now }, objects), { now },
            minIntervalMs = 0, maxRequestsPerWindow = 3, windowMs = 10_000)
        repeat(3) {
            assertEquals(ObservationOutcome.OBSERVED, service.observe(ObservationTarget.Current, now + 5_000).outcome)
            now += 10
        }
        val throttled = service.observe(ObservationTarget.Current, now + 5_000)
        assertEquals(ObservationOutcome.REJECTED, throttled.outcome)
        assertEquals(ObservationBlocker.THROTTLED, throttled.blocker)
        assertTrue(throttled.detail.contains("限流"))
    }

    // ---- failure modes: none of these may produce a fake success -------------------------------

    @Test
    fun `concurrent requests cannot both claim the same frame`() = runBlocking {
        var now = 10_000L
        val objects = listOf(DetectedObject("chair", .9, box(.2, .4, .5, .9)))
        val firstEntered = CountDownLatch(1)
        val releaseFirst = CountDownLatch(1)
        val sourceCalls = AtomicInteger()
        val source = FrameSource {
            val call = sourceCalls.incrementAndGet()
            if (call == 1) {
                firstEntered.countDown()
                assertTrue(releaseFirst.await(5, TimeUnit.SECONDS), "the test never released the first observation")
                PerceivedFrame(snapshot(1, now, objects), objects)
            } else {
                // A second caller reaching the source is a failure of the mutex, but return a frame
                // instead of blocking so the assertion can report it without deadlocking the test.
                PerceivedFrame(snapshot(call.toLong(), now, objects), objects)
            }
        }
        val service = ObservationService(source, { now }, minIntervalMs = 0)

        val first = async(Dispatchers.Default) { service.observe(ObservationTarget.Current, now + 5_000) }
        assertTrue(firstEntered.await(5, TimeUnit.SECONDS), "the first observation did not reach the source")
        val second = async(Dispatchers.Default) { service.observe(ObservationTarget.Current, now + 5_000) }
        val secondResult = try {
            withTimeout(5_000) { second.await() }
        } finally {
            releaseFirst.countDown()
        }

        assertEquals(ObservationOutcome.REJECTED, secondResult.outcome)
        assertEquals(ObservationBlocker.BUSY_OBSERVING, secondResult.blocker)
        assertFalse(secondResult.observed)

        val firstResult = withTimeout(5_000) { first.await() }
        assertEquals(ObservationOutcome.OBSERVED, firstResult.outcome)
        assertEquals(1L, firstResult.frameId)
        assertEquals(1, sourceCalls.get(), "only the lock holder may touch the frame source")
    }

    @Test
    fun `a stopped camera yields CAMERA_STOPPED and no facts`() = runTest {
        val service = ObservationService(FrameSource { frameWithHealth(1, 10_000, PerceptionHealth.STOPPED) }, { 10_000 })
        val result = service.observe(ObservationTarget.Current, 15_000)
        assertEquals(ObservationOutcome.UNAVAILABLE, result.outcome)
        assertEquals(ObservationBlocker.CAMERA_STOPPED, result.blocker)
        assertFalse(result.facts.observed)
    }

    @Test
    fun `permission denial, busy camera and obscured lens each report their own blocker`() = runTest {
        suspend fun blockerFor(health: PerceptionHealth, error: String? = null): ObservationBlocker? {
            val service = ObservationService(FrameSource { frameWithHealth(1, 10_000, health, error) }, { 10_000 })
            return service.observe(ObservationTarget.Current, 15_000).blocker
        }
        assertEquals(ObservationBlocker.PERMISSION_DENIED, blockerFor(PerceptionHealth.PERMISSION_DENIED))
        assertEquals(ObservationBlocker.CAMERA_BUSY, blockerFor(PerceptionHealth.BUSY))
        assertEquals(ObservationBlocker.CAMERA_OBSCURED, blockerFor(PerceptionHealth.OBSCURED))
        assertEquals(ObservationBlocker.CAMERA_ERROR, blockerFor(PerceptionHealth.ERROR, "PerceptionFailed"))
        assertEquals(ObservationBlocker.CAMERA_NOT_READY, blockerFor(PerceptionHealth.STARTING))
        assertEquals(ObservationBlocker.CAMERA_UNAVAILABLE, blockerFor(PerceptionHealth.UNAVAILABLE))
    }

    @Test
    fun `a backgrounded app cannot observe`() = runTest {
        var called = false
        val service = ObservationService(FrameSource { called = true; null }, { 10_000 }, foreground = { false })
        val result = service.observe(ObservationTarget.Current, 15_000)
        assertEquals(ObservationOutcome.UNAVAILABLE, result.outcome)
        assertEquals(ObservationBlocker.BACKGROUND, result.blocker)
        assertFalse(called, "a backgrounded app must not touch the camera at all")
    }

    @Test
    fun `a frame source exception becomes FRAME_SOURCE_ERROR rather than a fabricated scene`() = runTest {
        val service = ObservationService(FrameSource { throw IllegalStateException("pipeline died") }, { 10_000 })
        val result = service.observe(ObservationTarget.Current, 15_000)
        assertEquals(ObservationOutcome.UNAVAILABLE, result.outcome)
        assertEquals(ObservationBlocker.FRAME_SOURCE_ERROR, result.blocker)
        assertFalse(result.facts.observed)
    }

    @Test
    fun `a frame with no capture timestamp is not an observation`() = runTest {
        val service = ObservationService(FrameSource { frameWithHealth(1, null, PerceptionHealth.RUNNING) }, { 10_000 })
        val result = service.observe(ObservationTarget.Current, 15_000)
        assertEquals(ObservationOutcome.UNAVAILABLE, result.outcome)
        assertFalse(result.observed)
    }

    @Test
    fun `a frame from the future is rejected rather than trusted`() = runTest {
        var now = 10_000L
        val objects = listOf(DetectedObject("chair", .9, box(.2, .4, .5, .9)))
        // Capture timestamp 99_999 is ahead of the clock at 10_000.
        val service = ObservationService(FrameSource { PerceivedFrame(snapshot(1, 99_999, objects), objects) }, { now })
        val result = service.observe(ObservationTarget.Current, now + 5_000)
        assertEquals(ObservationOutcome.UNAVAILABLE, result.outcome)
        assertFalse(result.observed, "a frame stamped in the future cannot be a current observation")
    }

    @Test
    fun `cross-frame splicing of detections onto a newer frame is impossible to construct`() {
        val objects = listOf(DetectedObject("chair", .9, box(.2, .4, .5, .9)))
        val snapshot = snapshot(5, 10_000, objects)
        assertFailsWith<IllegalArgumentException> {
            PerceivedFrame(snapshot, objects, detectionsFrameId = 4)
        }
        // Matching ids are fine.
        PerceivedFrame(snapshot, objects, detectionsFrameId = 5)
    }

    // ---- target filtering --------------------------------------------------------------------

    @Test
    fun `directional filtering narrows facts without inventing any`() = runTest {
        var now = 10_000L
        val objects = listOf(
            DetectedObject("chair", .9, box(.0, .4, .2, .9)),
            DetectedObject("bottle", .9, box(.4, .4, .6, .9)))
        val source = LiveSource({ now }, objects)
        val service = ObservationService(source, { now }, minIntervalMs = 0)
        val left = service.observe(ObservationTarget.Directional(Direction.LEFT), now + 5_000)
        assertEquals(ObservationOutcome.OBSERVED, left.outcome)
        assertEquals(1, left.facts.detectedObjects.size)
        assertEquals("chair", left.facts.detectedObjects.single().className)
        now += 1_000
        val empty = service.observe(ObservationTarget.Directional(Direction.RIGHT), now + 5_000)
        assertEquals(ObservationOutcome.OBSERVED, empty.outcome)
        assertTrue(empty.facts.detectedObjects.isEmpty())
        assertTrue(empty.facts.sceneSummary.contains("不表示该方向安全"), "actual: ${empty.facts.sceneSummary}")
    }

    @Test
    fun `directional answers are phrased in screen space, never as robot bearings`() = runTest {
        var now = 10_000L
        val objects = listOf(DetectedObject("chair", .9, box(.0, .4, .2, .9)))
        val service = ObservationService(LiveSource({ now }, objects), { now }, minIntervalMs = 0)
        val result = service.observe(ObservationTarget.Directional(Direction.LEFT), now + 5_000)
        assertTrue(result.facts.sceneSummary.contains("画面左侧"), "actual: ${result.facts.sceneSummary}")
        assertFalse(result.facts.sceneSummary.contains("机身左侧"),
            "a mirrored front camera means screen-left is not chassis-left: ${result.facts.sceneSummary}")
    }

    @Test
    fun `named search reports absence without claiming the object does not exist`() = runTest {
        var now = 10_000L
        val objects = listOf(DetectedObject("chair", .9, box(.2, .4, .5, .9)))
        val service = ObservationService(LiveSource({ now }, objects), { now })
        val missing = service.observe(ObservationTarget.Named("bicycle"), now + 5_000)
        assertEquals(ObservationOutcome.OBSERVED, missing.outcome, "a successful look with no match is still an observation")
        assertTrue(missing.facts.sceneSummary.contains("不表示它不存在"), "actual: ${missing.facts.sceneSummary}")
    }

    @Test
    fun `a named search before any observation reports unknown not absent`() = runTest {
        val service = ObservationService(FrameSource { null }, { 10_000 })
        val result = service.observe(ObservationTarget.Named("bicycle"), 15_000)

        assertFalse(result.observed, "a failed look is not a successful 'not found'")
        assertEquals(ObservationOutcome.UNAVAILABLE, result.outcome)
        assertEquals(ObservationBlocker.NO_NEW_FRAME, result.blocker)
        assertFalse(result.facts.observed)
        assertEquals(FactFreshness.NEVER_OBSERVED, result.facts.freshness(10_000))
        assertTrue(result.facts.sceneSummary.contains("尚未"), "actual: ${result.facts.sceneSummary}")
        assertFalse(result.facts.sceneSummary.contains("未找到"),
            "never observed must not be phrased as 'looked and it was not there': ${result.facts.sceneSummary}")
        assertFalse(result.facts.sceneSummary.contains("没有达到置信度"),
            "never observed must not be phrased as a confidence miss: ${result.facts.sceneSummary}")
    }

    @Test
    fun `a named search on an expired frame reports unknown not absent`() = runTest {
        val objects = listOf(DetectedObject("chair", .9, box(.2, .4, .5, .9)))
        val service = ObservationService(
            FrameSource { PerceivedFrame(snapshot(1, 1_000, objects), objects) }, { 5_000 },
        )
        val result = service.observe(ObservationTarget.Named("bicycle"), 6_000)

        assertFalse(result.observed, "an expired frame is not a current observation")
        assertFalse(result.facts.observed)
        assertTrue(result.facts.sceneSummary.contains("尚未"), "actual: ${result.facts.sceneSummary}")
        assertFalse(result.facts.sceneSummary.contains("未找到"),
            "an expired frame must not become 'I looked and it was not there': ${result.facts.sceneSummary}")
        assertEquals(FactFreshness.NEVER_OBSERVED, result.facts.freshness(5_000))
    }

    @Test
    fun `tracked target observation degrades honestly when nothing is tracked`() = runTest {
        var now = 10_000L
        val objects = listOf(DetectedObject("person", .9, box(.4, .2, .6, .9)))
        val service = ObservationService(LiveSource({ now }, objects), { now })
        val result = service.observe(ObservationTarget.TrackedTarget, now + 5_000)
        assertEquals(ObservationOutcome.OBSERVED, result.outcome)
        assertNull(result.facts.trackerId)
        assertTrue(result.detail.contains("没有正在跟踪的目标"), "actual: ${result.detail}")
    }

    @Test
    fun `latestFacts only ever exposes the most recent successful observation`() = runTest {
        var now = 10_000L
        val objects = listOf(DetectedObject("chair", .9, box(.2, .4, .5, .9)))
        val service = ObservationService(LiveSource({ now }, objects), { now }, minIntervalMs = 0)
        assertNull(service.latestFacts())
        service.observe(ObservationTarget.Current, now + 5_000)
        assertNotNull(service.latestFacts())
        now += 10
        service.observe(ObservationTarget.Named("bicycle"), now + 5_000)
        assertTrue(service.latestFacts()!!.detectedObjects.isEmpty(), "latest reflects the newest filtered view")
    }

    @Test
    fun `a failed observation never replaces the last good facts`() = runTest {
        var now = 10_000L
        val objects = listOf(DetectedObject("chair", .9, box(.2, .4, .5, .9)))
        val healthy = LiveSource({ now }, objects)
        var fail = false
        val source = FrameSource { min ->
            if (fail) null else healthy.awaitFreshSnapshot(min)
        }
        val service = ObservationService(source, { now }, minIntervalMs = 0)
        service.observe(ObservationTarget.Current, now + 5_000)
        val good = service.latestFacts()
        assertNotNull(good)
        now += 10
        fail = true
        val failed = service.observe(ObservationTarget.Current, now + 5_000)
        assertFalse(failed.observed)
        // The cached facts stay as they were; a failure must not overwrite them with an empty scene.
        assertEquals(good, service.latestFacts())
    }
}

private fun buildFrame(id: Long, at: Long?, objects: List<DetectedObject>, healthy: Boolean = true): PerceivedFrame {
    val camera = CameraFrameState(
        frameId = id, timestampMs = at,
        validity = if (at != null && healthy) ObservationValidity.VALID else ObservationValidity.UNKNOWN,
        health = if (at != null && healthy) PerceptionHealth.RUNNING else PerceptionHealth.UNAVAILABLE,
        frontCamera = true, rotationDegrees = 0, mirrored = false)
    val snapshot = PerceptionSnapshot(at ?: 0, camera, objects.firstOrNull { it.className == "person" },
        null, VisualRiskMap(emptyList()),
        PerceptionDiagnostics(0.0, 0.0, 0, null, null, null, null, null, null, null))
    return PerceivedFrame(snapshot, objects)
}

private fun frameWithHealth(id: Long, at: Long?, health: PerceptionHealth, error: String? = null): PerceivedFrame {
    val camera = CameraFrameState(id, at, ObservationValidity.UNKNOWN, health, true, 0, false)
    val snapshot = PerceptionSnapshot(at ?: 0, camera, null, null, VisualRiskMap(emptyList()),
        PerceptionDiagnostics(0.0, 0.0, 0, null, null, null, null, null, null, error))
    return PerceivedFrame(snapshot, emptyList())
}

/**
 * A frame source that behaves like a healthy pipeline: every call returns a frame whose id is
 * strictly greater than the requested minimum, captured at the current clock. This is the
 * baseline against which the failure-mode tests below are contrasted.
 */
private class LiveSource(private val clock: () -> Long, private val objects: List<DetectedObject>,
    private val healthy: Boolean = true, startId: Long = 0) : FrameSource {
    var served = 0
        private set
    private var nextId = startId
    var lastRequestedMin: Long = -99
        private set

    override suspend fun awaitFreshSnapshot(minFrameId: Long): PerceivedFrame? {
        served++
        lastRequestedMin = minFrameId
        nextId = maxOf(nextId + 1, minFrameId + 1)
        return buildFrame(nextId, clock(), objects, healthy)
    }
}
