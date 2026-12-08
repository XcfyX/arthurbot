package dev.mibot.core.vision

import dev.mibot.core.state.Direction
import dev.mibot.core.state.DetectedObject
import dev.mibot.core.perception.CameraFrameState
import dev.mibot.core.perception.ObservationValidity
import dev.mibot.core.perception.PerceptionDiagnostics
import dev.mibot.core.perception.PerceptionHealth
import dev.mibot.core.perception.PerceptionSnapshot
import dev.mibot.core.perception.VisualRiskMap
import dev.mibot.core.state.BoundingBox
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Covers the model-facing context and the deterministic answerer: the two places a hallucination could hide. */
class VisualContextTest {

    private val staleMs = 2200L

    private fun camera(at: Long?) = CameraFrameState(
        frameId = 1, timestampMs = at,
        validity = if (at != null) ObservationValidity.VALID else ObservationValidity.UNKNOWN,
        health = if (at != null) PerceptionHealth.RUNNING else PerceptionHealth.UNAVAILABLE,
        frontCamera = true, rotationDegrees = 0, mirrored = false)

    private fun snapshot(at: Long?) = PerceptionSnapshot(at ?: 0, camera(at), null, null,
        VisualRiskMap(emptyList()),
        PerceptionDiagnostics(0.0, 0.0, 0, null, null, null, null, null, null, null))

    private fun obj(name: String, l: Double, t: Double, r: Double, b: Double, conf: Double = .9) =
        DetectedObject(name, conf, BoundingBox(l, t, r, b))

    private fun facts(at: Long?, objects: List<DetectedObject>, nowMs: Long, previous: VisualSceneFacts? = null) =
        buildVisualFacts(snapshot(at), nowMs, VisualFactSource.LIVE_CAMERA, previous, objects)

    /**
     * Mirrors `ObservationService`'s directional filter, which rebuilds `personFacts` from the
     * unfiltered `detectedObjects` and can therefore reintroduce sub-threshold people after the
     * builder's own floor.
     */
    private fun withUnfilteredPeople(at: Long?, objects: List<DetectedObject>, nowMs: Long): VisualSceneFacts {
        val f = facts(at, objects, nowMs)
        return f.copy(personFacts = f.detectedObjects.filter { it.className.equals("person", ignoreCase = true) })
    }

    // ---- model-facing context ------------------------------------------------------------------

    @Test
    fun `context reports the observation age so the model can judge trust`() {
        val f = facts(1_000, listOf(obj("chair", .2, .4, .5, .9)), nowMs = 1_000)
        val context = visualContextFor(f, 1_400)
        assertEquals(400, context.ageMs)
        assertTrue(context.observed)
        assertEquals(FactFreshness.FRESH, context.freshness)
        assertEquals(1, context.objects.size)
        assertTrue(context.people.isEmpty())
    }

    @Test
    fun `a never-observed context tells the model it has not looked`() {
        val context = visualContextFor(VisualSceneFacts.neverObserved("camera off"), 5_000)
        assertFalse(context.observed)
        assertEquals(FactFreshness.NEVER_OBSERVED, context.freshness)
        assertNull(context.ageMs)
        assertTrue(context.sceneSummary.contains("未知就是未知"), "actual: ${context.sceneSummary}")
        assertTrue(context.objects.isEmpty() && context.people.isEmpty())
    }

    @Test
    fun `a stale context is refused rather than described as current`() {
        val f = facts(1_000, listOf(obj("chair", .2, .4, .5, .9)), nowMs = 1_000)
        val context = visualContextFor(f, 1_000 + staleMs + 1)
        assertEquals(FactFreshness.STALE, context.freshness)
        assertFalse(context.observed)
        assertTrue(context.objects.isEmpty(), "a stale box must not be offered as a current object")
        assertTrue(context.sceneSummary.contains("过期"), "actual: ${context.sceneSummary}")
    }

    @Test
    fun `no-visual-context helper is honest about missing perception`() {
        val context = noVisualContext("感知未接入")
        assertFalse(context.observed)
        assertTrue(context.sceneSummary.contains("不能推断前方安全"), "actual: ${context.sceneSummary}")
    }

    @Test
    fun `trend is labelled as image-space and explicitly not metric`() {
        val far = facts(1_000, listOf(obj("person", .4, .3, .6, .7)), nowMs = 1_000)
        val near = facts(1_200, listOf(obj("person", .35, .2, .65, .9)), nowMs = 1_200, previous = far)
        val context = visualContextFor(near, 1_200)
        val person = context.people.single()
        assertEquals(Direction.CENTER, person.direction)
        assertTrue(person.approachTrend!! > 0)
        val json = context.toJson().getAsJsonArray("people").get(0).asJsonObject
        assertEquals("appears_larger", json.get("imageSpaceTrend").asString)
        assertFalse(json.get("trendIsMetric").asBoolean)
    }

    @Test
    fun `context json caps entries so a busy frame cannot blow the prompt budget`() {
        val many = (1..20).map { obj("thing$it", .01 * it, .4, .01 * it + .05, .9) }
        val f = facts(1_000, many, nowMs = 1_000)
        val json = visualContextFor(f, 1_000).toJson()
        assertTrue(json.getAsJsonArray("objects").size() <= VisualContext.MAX_ENTRIES)
    }

    @Test
    fun `ground-plane contact is exposed so the model can reason about support`() {
        val f = facts(1_000, listOf(obj("chair", .2, .4, .5, .99)), nowMs = 1_000)
        val entry = visualContextFor(f, 1_000).objects.single()
        assertTrue(entry.touchesGroundPlane)
    }

    // ---- question classification ----------------------------------------------------------------

    @Test
    fun `questions classify into the expected shapes`() {
        assertEquals(EnvironmentQuestion.IsItSafeToMove, EnvironmentAnswerer.classify("前面安全吗"))
        assertEquals(EnvironmentQuestion.HowMany("person"), EnvironmentAnswerer.classify("有几个人"))
        assertEquals(EnvironmentQuestion.IsAnyoneThere, EnvironmentAnswerer.classify("找到我"))
        assertEquals(EnvironmentQuestion.WhatIsInFront, EnvironmentAnswerer.classify("前面有什么"))
        assertEquals(EnvironmentQuestion.WhatIsInFront, EnvironmentAnswerer.classify("你看到什么了"))
        val where = EnvironmentAnswerer.classify("椅子在哪里")
        assertTrue(where is EnvironmentQuestion.WhereIs)
    }

    // ---- grounded answers ----------------------------------------------------------------------

    @Test
    fun `an empty detection answers with a disclaimer, never with safety`() {
        val f = facts(1_000, emptyList(), nowMs = 1_000)
        val answer = EnvironmentAnswerer.answer(EnvironmentQuestion.WhatIsInFront, f, 1_000)
        assertTrue(answer.grounded)
        assertTrue(answer.text.contains("没有识别到"), "actual: ${answer.text}")
        assertTrue(answer.text.contains("不表示前方是空的或安全的"), "actual: ${answer.text}")
    }

    @Test
    fun `a detected object is reported with direction and a detection disclaimer`() {
        val f = facts(1_000, listOf(obj("chair", .4, .4, .6, .9, .82)), nowMs = 1_000)
        val answer = EnvironmentAnswerer.answer(EnvironmentQuestion.WhatIsInFront, f, 1_000)
        assertTrue(answer.text.contains("chair"), "actual: ${answer.text}")
        assertTrue(answer.text.contains("82"), "actual: ${answer.text}")
        assertTrue(answer.text.contains("可能有误"), "actual: ${answer.text}")
        assertTrue(answer.text.contains("没有可靠的距离信息"), "actual: ${answer.text}")
    }

    @Test
    fun `a safety question is always refused as out of scope`() {
        val f = facts(1_000, listOf(obj("person", .4, .2, .6, .9)), nowMs = 1_000)
        val answer = EnvironmentAnswerer.answer(EnvironmentQuestion.IsItSafeToMove, f, 1_000)
        assertFalse(answer.grounded)
        assertEquals("NOT_A_SAFETY_AUTHORITY", answer.refusalReason)
        assertTrue(answer.text.contains("不能"), "actual: ${answer.text}")
    }

    @Test
    fun `stale facts refuse to answer about the present`() {
        val f = facts(1_000, listOf(obj("chair", .4, .4, .6, .9)), nowMs = 1_000)
        val answer = EnvironmentAnswerer.answer(EnvironmentQuestion.WhatIsInFront, f, 1_000 + staleMs + 1)
        assertFalse(answer.grounded)
        assertEquals("STALE", answer.refusalReason)
        assertTrue(answer.text.contains("过期"), "actual: ${answer.text}")
    }

    @Test
    fun `no perception at all is reported as such`() {
        val answer = EnvironmentAnswerer.answer(EnvironmentQuestion.WhatIsInFront, null, 1_000)
        assertFalse(answer.grounded)
        assertEquals("NO_PERCEPTION", answer.refusalReason)
    }

    @Test
    fun `a person question counts people without claiming identity`() {
        val f = facts(1_000, listOf(obj("person", .2, .2, .35, .9), obj("person", .6, .2, .75, .9)), nowMs = 1_000)
        val answer = EnvironmentAnswerer.answer(EnvironmentQuestion.IsAnyoneThere, f, 1_000)
        assertTrue(answer.text.contains("2 个人"), "actual: ${answer.text}")
        assertTrue(answer.text.contains("left") || answer.text.contains("right"), "actual: ${answer.text}")
    }

    @Test
    fun `a sub-threshold object in front is reported as unrecognised, not as a find`() {
        val f = facts(1_000, listOf(obj("chair", .4, .4, .6, .9, 0.25)), nowMs = 1_000)
        val answer = EnvironmentAnswerer.answer(EnvironmentQuestion.WhatIsInFront, f, 1_000)

        assertTrue(answer.grounded)
        assertFalse(answer.text.contains("chair"), "a weak box must not be reported as a find: ${answer.text}")
        assertTrue(answer.text.contains("没有识别到"), "actual: ${answer.text}")
        assertTrue(answer.text.contains("置信度"), "actual: ${answer.text}")
        assertTrue(answer.text.contains("不表示前方是空的或安全的"), "actual: ${answer.text}")
        assertEquals(0.4, answer.confidence, 1e-9)
    }

    @Test
    fun `a sub-threshold person is not reported as someone being there`() {
        val f = withUnfilteredPeople(1_000, listOf(obj("person", .4, .3, .6, .9, 0.22)), nowMs = 1_000)
        val answer = EnvironmentAnswerer.answer(EnvironmentQuestion.IsAnyoneThere, f, 1_000)

        assertTrue(answer.grounded)
        assertFalse(answer.text.contains("画面中有"), "a weak person must not be announced: ${answer.text}")
        assertTrue(answer.text.contains("没有识别到"), "actual: ${answer.text}")
        assertTrue(answer.text.contains("这不代表没有人"), "actual: ${answer.text}")
        assertEquals(0.4, answer.confidence, 1e-9)
    }

    @Test
    fun `a sub-threshold person is not counted`() {
        val f = withUnfilteredPeople(1_000, listOf(obj("person", .4, .3, .6, .9, 0.22)), nowMs = 1_000)
        val answer = EnvironmentAnswerer.answer(EnvironmentQuestion.HowMany("person"), f, 1_000)

        assertTrue(answer.grounded)
        assertFalse(answer.text.contains("识别到 1 个"), "a weak person must not be counted: ${answer.text}")
        assertTrue(answer.text.contains("没有识别到达到置信度的人物"), "actual: ${answer.text}")
        assertTrue(answer.text.contains("疑似人物置信度过低"), "actual: ${answer.text}")
        assertEquals(0.3, answer.confidence, 1e-9)
    }

    @Test
    fun `confident people are still counted`() {
        val f = facts(1_000, listOf(
            obj("person", .2, .2, .35, .9, 0.81),
            obj("person", .6, .2, .75, .9, 0.77)), nowMs = 1_000)
        val answer = EnvironmentAnswerer.answer(EnvironmentQuestion.HowMany("person"), f, 1_000)

        assertTrue(answer.text.contains("2 个「person」"), "actual: ${answer.text}")
        assertEquals(0.6, answer.confidence, 1e-9)
    }

    @Test
    fun `a where-is question with no match declines to claim non-existence`() {
        val f = facts(1_000, listOf(obj("chair", .4, .4, .6, .9)), nowMs = 1_000)
        val answer = EnvironmentAnswerer.answer(EnvironmentQuestion.WhereIs("bicycle"), f, 1_000)
        assertTrue(answer.text.contains("不表示它不存在"), "actual: ${answer.text}")
    }

    @Test
    fun `a where-is question before any look reports unknown not absence`() {
        val never = VisualSceneFacts.neverObserved("camera off")
        val answer = EnvironmentAnswerer.answer(EnvironmentQuestion.WhereIs("bicycle"), never, 5_000)

        assertFalse(answer.grounded, "a never-observed answer is not a finding")
        assertEquals("NEVER_OBSERVED", answer.refusalReason)
        assertTrue(answer.text.contains("未知"), "actual: ${answer.text}")
        assertFalse(answer.text.contains("没有找到"),
            "never having looked must not be reported as 'looked and it was not there': ${answer.text}")
        assertFalse(answer.text.contains("这一类物体是可以识别的"),
            "never having looked must not borrow the fresh-frame 'not in frame' wording: ${answer.text}")
    }

    @Test
    fun `a where-is question on expired facts reports unknown not absence`() {
        val expired = facts(1_000, listOf(obj("chair", .4, .4, .6, .9)), nowMs = 1_000)
            .at(1_000 + staleMs + 1)
        val answer = EnvironmentAnswerer.answer(EnvironmentQuestion.WhereIs("bicycle"), expired, 1_000 + staleMs + 1)

        assertFalse(answer.grounded, "an expired observation is not a current finding")
        assertEquals("STALE", answer.refusalReason)
        assertTrue(answer.text.contains("过期") || answer.text.contains("未知"), "actual: ${answer.text}")
        assertFalse(answer.text.contains("没有找到"),
            "an expired frame must not be reported as 'looked and it was not there': ${answer.text}")
        assertFalse(answer.text.contains("最近一帧没有找到"),
            "the fresh-frame absence wording must not be used for expired facts: ${answer.text}")
    }

    @Test
    fun `a where-is question with a blank target asks for clarification`() {
        val f = facts(1_000, emptyList(), nowMs = 1_000)
        val answer = EnvironmentAnswerer.answer(EnvironmentQuestion.WhereIs("  "), f, 1_000)
        assertFalse(answer.grounded)
        assertEquals("NO_TARGET", answer.refusalReason)
    }

    @Test
    fun `answer confidence tracks the underlying detection confidence`() {
        val f = facts(1_000, listOf(obj("chair", .4, .4, .6, .9, .55)), nowMs = 1_000)
        val answer = EnvironmentAnswerer.answer(EnvironmentQuestion.WhatIsInFront, f, 1_000)
        assertEquals(0.55, answer.confidence, 1e-9)
    }

    @Test
    fun `the answerer re-checks freshness itself instead of trusting the caller`() {
        val f = facts(1_000, listOf(obj("chair", .4, .4, .6, .9)), nowMs = 1_000)
        // Caller passes a "current" fact set but the clock says it is stale.
        val answer = EnvironmentAnswerer.answer(EnvironmentQuestion.WhatIsInFront, f, 10_000)
        assertFalse(answer.grounded)
        assertEquals("STALE", answer.refusalReason)
    }
}
