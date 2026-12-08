package dev.mibot.core.vision

import dev.mibot.core.state.DetectedObject
import dev.mibot.core.state.BoundingBox
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Chinese-to-detector-class resolution.
 *
 * The failure this guards against is subtle: before the resolver, a Chinese query always missed, so
 * the system answered "not found" — which reads as a *negative search result* when in fact no search
 * was ever possible. A false claim of absence is worse than an admission of incapability, because the
 * user acts on it.
 *
 * All inputs are synthetic. No camera or model is involved.
 */
class ObjectNameResolverTest {

    // ---- the case the brief names -----------------------------------------------------------

    @Test
    fun `the chair case resolves from Chinese to the English class the detector emits`() {
        val resolved = ObjectNameResolver.resolve("椅子")
        assertTrue(resolved is ObjectQuery.Resolved, "actual: $resolved")
        assertEquals(setOf("chair"), (resolved as ObjectQuery.Resolved).classes)
    }

    @Test
    fun `a Chinese query finds a matching object in the scene`() {
        val facts = factsWith(DetectedObject("chair", .9, BoundingBox(.2, .4, .5, .9)))
        val match = facts.matchObjects("椅子")
        assertEquals(ObjectMatchStatus.FOUND, match.status)
        assertEquals(1, match.objects.size)
        assertEquals("chair", match.objects.single().className)
    }

    @Test
    fun `a raw substring match would have failed here, which is why the resolver exists`() {
        // Documents the original defect: "椅子" and "chair" share no substring in either direction.
        val raw = "chair".contains("椅子") || "椅子".contains("chair")
        assertFalse(raw, "if this ever becomes true the resolver is no longer load-bearing")
    }

    // ---- unsupported versus absent ----------------------------------------------------------

    @Test
    fun `a class the detector cannot report is unsupported, not absent`() {
        val resolved = ObjectNameResolver.resolve("钥匙")
        assertTrue(resolved is ObjectQuery.Unsupported, "actual: $resolved")
        assertTrue((resolved as ObjectQuery.Unsupported).reason.contains("类别表"))
    }

    @Test
    fun `an unsupported class is never reported as a negative search result`() {
        val facts = factsWith(DetectedObject("chair", .9, BoundingBox(.2, .4, .5, .9)))
        val match = facts.matchObjects("钥匙")
        assertEquals(ObjectMatchStatus.UNSUPPORTED_CLASS, match.status)
        assertFalse(match.found)
        // The distinction the whole design rests on.
        assertTrue(match.status != ObjectMatchStatus.NOT_IN_FRAME)
    }

    @Test
    fun `a detectable class that is absent is a genuine negative result`() {
        val facts = factsWith(DetectedObject("chair", .9, BoundingBox(.2, .4, .5, .9)))
        val match = facts.matchObjects("瓶子")
        assertEquals(ObjectMatchStatus.NOT_IN_FRAME, match.status)
        assertEquals(setOf("bottle"), match.resolvedClasses, "瓶子 maps to a class the model can emit")
    }

    @Test
    fun `an unusable query is distinct from both`() {
        val facts = factsWith()
        assertEquals(ObjectMatchStatus.UNUSABLE_QUERY, facts.matchObjects("   ").status)
        assertEquals(ObjectMatchStatus.UNUSABLE_QUERY, facts.matchObjects("").status)
    }

    // ---- coverage of the alias table --------------------------------------------------------

    @Test
    fun `common household terms resolve to detector classes`() {
        val expected = mapOf(
            "椅子" to "chair", "沙发" to "couch", "床" to "bed", "桌子" to "dining table",
            "瓶子" to "bottle", "杯子" to "cup", "书" to "book", "电视" to "tv",
            "人" to "person", "猫" to "cat", "狗" to "dog", "自行车" to "bicycle",
            "手机" to "cell phone", "键盘" to "keyboard", "背包" to "backpack",
        )
        for ((chinese, english) in expected) {
            val resolved = ObjectNameResolver.resolve(chinese)
            assertTrue(resolved is ObjectQuery.Resolved, "「$chinese」must resolve, got $resolved")
            assertEquals(setOf(english), (resolved as ObjectQuery.Resolved).classes, "「$chinese」")
        }
    }

    @Test
    fun `an English query passes straight through`() {
        assertEquals(setOf("chair"), (ObjectNameResolver.resolve("chair") as ObjectQuery.Resolved).classes)
        assertEquals(setOf("person"), (ObjectNameResolver.resolve("person") as ObjectQuery.Resolved).classes)
        // Case is normalised.
        assertEquals(setOf("chair"), (ObjectNameResolver.resolve("Chair") as ObjectQuery.Resolved).classes)
    }

    @Test
    fun `an English synonym maps to the detector's multi-word label`() {
        assertEquals(setOf("dining table"), (ObjectNameResolver.resolve("table") as ObjectQuery.Resolved).classes)
        assertEquals(setOf("couch"), (ObjectNameResolver.resolve("sofa") as ObjectQuery.Resolved).classes)
        assertEquals(setOf("cell phone"), (ObjectNameResolver.resolve("phone") as ObjectQuery.Resolved).classes)
    }

    @Test
    fun `a partial English term still finds the full label`() {
        assertEquals(setOf("cell phone"), (ObjectNameResolver.resolve("cell") as ObjectQuery.Resolved).classes)
    }

    // ---- detection quality: false positives and false negatives ------------------------------

    @Test
    fun `a weak detection is not announced as a find`() {
        // A quantised detector produces weak boxes on textured background. Reporting one as a chair
        // is how a robot confidently announces a chair that is a shadow.
        val facts = factsWith(DetectedObject("chair", .22, BoundingBox(.2, .4, .5, .9)))
        val match = facts.matchObjects("椅子")
        assertEquals(ObjectMatchStatus.NOT_IN_FRAME, match.status, "below the floor is not a find")
        assertEquals(1, match.weakDetections, "but it is reported separately, not silently dropped")
        assertTrue(match.objects.isEmpty())
    }

    @Test
    fun `a weak detection alongside a strong one is counted but not listed`() {
        val facts = factsWith(
            DetectedObject("chair", .88, BoundingBox(.2, .4, .5, .9)),
            DetectedObject("chair", .25, BoundingBox(.6, .4, .8, .9)))
        val match = facts.matchObjects("椅子")
        assertEquals(ObjectMatchStatus.FOUND, match.status)
        assertEquals(1, match.objects.size, "only the confident one is a result")
        assertEquals(1, match.weakDetections)
    }

    @Test
    fun `a confidence exactly at the floor is accepted`() {
        val facts = factsWith(DetectedObject("chair", VisualSceneFacts.MIN_REPORTABLE_CONFIDENCE,
            BoundingBox(.2, .4, .5, .9)))
        assertEquals(ObjectMatchStatus.FOUND, facts.matchObjects("椅子").status)
    }

    @Test
    fun `an empty scene yields a genuine not-in-frame, never an unsupported claim`() {
        val facts = factsWith()
        val match = facts.matchObjects("椅子")
        assertEquals(ObjectMatchStatus.NOT_IN_FRAME, match.status)
        assertEquals(setOf("chair"), match.resolvedClasses, "the class IS detectable; the scene is just empty")
    }

    @Test
    fun `multiple instances of the requested class are all reported`() {
        val facts = factsWith(
            DetectedObject("chair", .8, BoundingBox(.1, .4, .3, .9)),
            DetectedObject("chair", .7, BoundingBox(.6, .4, .8, .9)))
        val match = facts.matchObjects("椅子")
        assertEquals(2, match.objects.size)
        assertEquals(ObjectMatchStatus.FOUND, match.status)
    }

    // ---- vocabulary integrity ---------------------------------------------------------------

    @Test
    fun `every alias target is a class the detector can actually emit`() {
        // An alias pointing at a class the model never produces would silently recreate the
        // false-absence bug for that term.
        for (term in listOf("椅子", "沙发", "桌子", "瓶子", "杯子", "人", "猫", "狗", "手机", "书", "电视")) {
            val resolved = ObjectNameResolver.resolve(term) as ObjectQuery.Resolved
            for (cls in resolved.classes) {
                assertTrue(ObjectNameResolver.isDetectorClass(cls),
                    "「$term」maps to '$cls', which the detector cannot emit")
            }
        }
    }

    @Test
    fun `the detector class set covers the COCO classes the obstacle logic relies on`() {
        // PerceptionSnapshot treats these as obstacles; a class missing here would make the
        // resolver and the obstacle logic disagree about what the model can see.
        for (cls in listOf("person", "chair", "couch", "bed", "dining table", "bicycle", "car")) {
            assertTrue(ObjectNameResolver.isDetectorClass(cls), "'$cls' must be a known detector class")
        }
    }

    @Test
    fun `an unknown term is unsupported rather than silently empty`() {
        val resolved = ObjectNameResolver.resolve("量子纠缠发生器")
        assertTrue(resolved is ObjectQuery.Unsupported, "actual: $resolved")
    }

    // ---- helper -----------------------------------------------------------------------------

    private fun factsWith(vararg detections: DetectedObject): VisualSceneFacts = VisualSceneFacts(
        observedAtMs = 1_000,
        validUntilMs = 3_200,
        source = VisualFactSource.SYNTHETIC,
        camera = dev.mibot.core.perception.CameraFrameState(1, 1_000,
            dev.mibot.core.perception.ObservationValidity.VALID,
            dev.mibot.core.perception.PerceptionHealth.RUNNING, true, 0, false),
        detectedObjects = detections.mapNotNull { ObjectFact.of(it) },
        personFacts = detections.filter { it.className == "person" }.mapNotNull { ObjectFact.of(it) },
        motion = emptyList(),
        trackerId = null,
        sceneSummary = "synthetic",
        observed = true,
        unavailableReason = null,
    )
}
