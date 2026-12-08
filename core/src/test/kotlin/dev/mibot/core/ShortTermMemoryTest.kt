package dev.mibot.core

import dev.mibot.core.events.EventJournal
import dev.mibot.core.memory.ShortTermMemory
import dev.mibot.core.skills.*
import dev.mibot.core.state.*
import kotlin.test.*

/**
 * BATCH02-C: focused verification and hardening of ShortTermMemory.
 * Complements NextActionMemoryTest (which only exercises a few happy paths) without modifying it.
 */
class ShortTermMemoryTest {
    private val left = BoundingBox(.1, .1, .3, .8)      // centerX .2 -> LEFT
    private val center = BoundingBox(.4, .1, .6, .8)    // centerX .5 -> CENTER
    private val right = BoundingBox(.7, .1, .9, .8)     // centerX .8 -> RIGHT

    private fun obj(className: String = "person", id: String? = "o1", box: BoundingBox = left,
        lastSeenAtMs: Long? = 100, confidence: Double = .9) =
        DetectedObject(className, confidence, box, id, 0, lastSeenAtMs)

    private fun healthy(objects: List<DetectedObject>, now: Long, personVisible: Boolean = false,
        primaryPerson: DetectedObject? = null) = WorldState(perception = PerceptionInfo(
        cameraHealthy = true, personVisible = personVisible, primaryPerson = primaryPerson,
        objects = objects, lastFrameAtMs = now))

    private fun rememberPerson(memory: ShortTermMemory, person: DetectedObject) = memory.remember(
        WorldState(perception = PerceptionInfo(cameraHealthy = true, personVisible = true,
            primaryPerson = person, objects = listOf(person), lastFrameAtMs = person.lastSeenAtMs)))

    private fun speakText(plan: List<Skill>?): String = assertIs<Skill.Speak>(plan!!.single()).text

    // ---------------- 1. replay lifecycle ----------------

    @Test fun successfulCompletedTaskIsReplayedVerbatim() {
        val memory = ShortTermMemory(EventJournal())
        memory.completeTask(listOf(Skill.Move(.1), Skill.Rotate(.1)), success = true)
        assertEquals(listOf(Skill.Move(.1), Skill.Rotate(.1)), memory.resolve("再来一次", WorldState(), 0))
        assertEquals(listOf(Skill.Move(.1), Skill.Rotate(.1)), memory.resolve("继续", WorldState(), 0))
    }

    @Test fun failedTaskCannotBeReplayed() {
        val memory = ShortTermMemory(EventJournal())
        memory.completeTask(listOf(Skill.Move(.3)), success = false)
        assertTrue(speakText(memory.resolve("再来一次", WorldState(), 0)).contains("没有可安全继续"))
    }

    @Test fun cancelledTaskCannotBeReplayed() {
        val memory = ShortTermMemory(EventJournal())
        memory.completeTask(listOf(Skill.Move(.3)), success = true)
        memory.cancelTask()
        for (input in listOf("继续", "再来一次", "继续。", " 再来一次！")) {
            assertTrue(speakText(memory.resolve(input, WorldState(), 0)).contains("没有可安全继续"), "input=$input")
        }
    }

    @Test fun replayExcludesSpeakReportRecentAndStopActions() {
        val memory = ShortTermMemory(EventJournal())
        memory.completeTask(listOf(Skill.Move(.1), Skill.Speak("hi"), Skill.ReportRecent, Skill.Stop, Skill.Wait(100)), success = true)
        assertEquals(listOf(Skill.Move(.1), Skill.Wait(100)), memory.resolve("继续", WorldState(), 0))
    }

    @Test fun replayIsCappedAtEightActions() {
        val memory = ShortTermMemory(EventJournal())
        memory.completeTask(List(12) { Skill.Move(.1) }, success = true)
        assertEquals(8, memory.resolve("继续", WorldState(), 0)!!.size)
    }

    // ---------------- 3. continue / repeat boundaries ----------------

    @Test fun planOfOnlyFilteredActionsCannotBeReplayed() {
        val memory = ShortTermMemory(EventJournal())
        memory.completeTask(listOf(Skill.Speak("a"), Skill.ReportRecent, Skill.Stop), success = true)
        assertTrue(speakText(memory.resolve("再来一次", WorldState(), 0)).contains("没有可安全继续"))
    }

    @Test fun continuingWithNoCompletedTaskIsRefusedSafely() {
        val memory = ShortTermMemory(EventJournal())
        assertTrue(speakText(memory.resolve("继续", WorldState(), 0)).contains("没有可安全继续"))
    }

    @Test fun repeatedContinueIsStableAndNonConsuming() {
        val memory = ShortTermMemory(EventJournal())
        memory.completeTask(listOf(Skill.Move(.1)), success = true)
        val first = memory.resolve("继续", WorldState(), 0)
        assertEquals(first, memory.resolve("再来一次", WorldState(), 0))
        assertEquals(first, memory.resolve("继续", WorldState(), 0))
    }

    @Test fun replayInputNormalizationHandlesWhitespaceAndFullWidthPunctuation() {
        val memory = ShortTermMemory(EventJournal())
        memory.completeTask(listOf(Skill.Move(.1)), success = true)
        val expected = listOf(Skill.Move(.1))
        for (input in listOf("继续", "继续。", "继续！", "继续？", "继续!", "继续?", "继续，",
                " 继续 ", "再来一次", " 再来一次！", "再来一次。")) {
            assertEquals(expected, memory.resolve(input, WorldState(), 0), "input=$input")
        }
    }

    @Test fun halfWidthSentencePunctuationIsNormalizedLikeFullWidth() {
        val memory = ShortTermMemory(EventJournal())
        memory.completeTask(listOf(Skill.Move(.1)), success = true)
        val expected = listOf(Skill.Move(.1))
        for (input in listOf("继续.", "继续,", "继续;", "继续：", "继续、", "再来一次.")) {
            assertEquals(expected, memory.resolve(input, WorldState(), 0), "input=$input")
        }
    }

    @Test fun punctuationInsertedInsideReplayPhraseDoesNotReplayCompletedActions() {
        val memory = ShortTermMemory(EventJournal())
        memory.completeTask(listOf(Skill.Move(.1)), success = true)
        assertNull(memory.resolve("继.续", WorldState(), 0))
        assertNull(memory.resolve("再.来一次", WorldState(), 0))
    }

    @Test fun unrelatedTextIsNotClaimedByMemory() {
        val memory = ShortTermMemory(EventJournal())
        memory.completeTask(listOf(Skill.Move(.1)), success = true)
        assertNull(memory.resolve("前进三十厘米", WorldState(), 0))
        assertNull(memory.resolve("", WorldState(), 0))
    }

    @Test fun lookAgainIsGroundedInspect() {
        assertEquals(listOf(Skill.Inspect), ShortTermMemory(EventJournal()).resolve("再看看", WorldState(), 0))
    }

    // ---------------- 4. target memory (remember) ----------------

    @Test fun healthyCameraRemembersVisiblePrimaryPerson() {
        val memory = ShortTermMemory(EventJournal())
        rememberPerson(memory, obj(lastSeenAtMs = 100))
        val text = speakText(memory.resolve("它去哪了", healthy(emptyList(), now = 200), 200))
        assertTrue(text.contains("左侧")); assertTrue(text.contains("真实位置未知"))
    }

    @Test fun unhealthyCameraDoesNotAdoptVisiblePerson() {
        val memory = ShortTermMemory(EventJournal())
        val person = obj(lastSeenAtMs = 100)
        memory.remember(WorldState(perception = PerceptionInfo(cameraHealthy = false, personVisible = true,
            primaryPerson = person, objects = listOf(person), lastFrameAtMs = 100)))
        assertTrue(speakText(memory.resolve("刚才那个", WorldState(), 200)).contains("过期或未知"))
    }

    @Test fun objectAttentionRemembersTargetedObject() {
        val memory = ShortTermMemory(EventJournal())
        val cup = obj(className = "cup", id = "cup-1", box = right, lastSeenAtMs = 100)
        memory.remember(WorldState(
            perception = PerceptionInfo(cameraHealthy = false, personVisible = false, objects = listOf(cup), lastFrameAtMs = 100),
            living = LivingInfo(attention = AttentionInfo(type = AttentionType.OBJECT, targetId = "cup-1"))))
        assertTrue(speakText(memory.resolve("刚才那个", healthy(emptyList(), now = 200), 200)).contains("右侧"))
    }

    @Test fun objectAttentionWithAmbiguousTargetIdStaysUnknown() {
        val memory = ShortTermMemory(EventJournal())
        val a = obj(className = "cup", id = "dup", box = left, lastSeenAtMs = 100)
        val b = obj(className = "cup", id = "dup", box = right, lastSeenAtMs = 100)
        memory.remember(WorldState(
            perception = PerceptionInfo(cameraHealthy = false, personVisible = false, objects = listOf(a, b), lastFrameAtMs = 100),
            living = LivingInfo(attention = AttentionInfo(type = AttentionType.OBJECT, targetId = "dup"))))
        assertTrue(speakText(memory.resolve("刚才那个", WorldState(), 200)).contains("过期或未知"))
    }

    @Test fun visiblePersonWithoutPrimaryPersonObservationIsIgnored() {
        val memory = ShortTermMemory(EventJournal())
        memory.remember(WorldState(perception = PerceptionInfo(cameraHealthy = true, personVisible = true,
            primaryPerson = null, objects = emptyList(), lastFrameAtMs = 100)))
        assertTrue(speakText(memory.resolve("刚才那个", WorldState(), 200)).contains("过期或未知"))
    }

    // ---------------- 5. reference resolution boundaries ----------------

    @Test fun singleMatchingObjectResolvesToInspect() {
        val memory = ShortTermMemory(EventJournal())
        val person = obj(lastSeenAtMs = 100)
        rememberPerson(memory, person)
        assertEquals(listOf(Skill.Inspect), memory.resolve("刚才那个", healthy(listOf(person), now = 200), 200))
    }

    @Test fun missingCategoryFallsBackToLastScreenDirection() {
        val memory = ShortTermMemory(EventJournal())
        val person = obj(box = center, lastSeenAtMs = 100)
        rememberPerson(memory, person)
        val other = obj(className = "cup", id = "cup-1", box = right, lastSeenAtMs = 200)
        val text = speakText(memory.resolve("它去哪了", healthy(listOf(other), now = 200), 200))
        assertTrue(text.contains("中间")); assertTrue(text.contains("真实位置未知"))
    }

    @Test fun multipleSameCategoryObjectsAreAmbiguous() {
        val memory = ShortTermMemory(EventJournal())
        rememberPerson(memory, obj(lastSeenAtMs = 100))
        val second = obj(id = "o2", box = right, lastSeenAtMs = 200)
        val text = speakText(memory.resolve("刚才那个", healthy(listOf(obj(id = "o1", lastSeenAtMs = 200), second), now = 200), 200))
        assertTrue(text.contains("多个"))
    }

    @Test fun targetExpiresStrictlyAfterTwentySeconds() {
        val memory = ShortTermMemory(EventJournal())
        val person = obj(lastSeenAtMs = 1_000)
        rememberPerson(memory, person)
        assertEquals(listOf(Skill.Inspect), memory.resolve("刚才那个", healthy(listOf(person), now = 21_000), 21_000))
        assertTrue(speakText(memory.resolve("刚才那个", healthy(listOf(person), now = 21_001), 21_001)).contains("过期"))
    }

    @Test fun backwardsClockIsTreatedAsExpired() {
        val memory = ShortTermMemory(EventJournal())
        val person = obj(lastSeenAtMs = 5_000)
        rememberPerson(memory, person)
        assertTrue(speakText(memory.resolve("刚才那个", healthy(listOf(person), now = 4_000), 4_000)).contains("过期"))
    }

    @Test fun missingLastSeenTimestampIsUnknown() {
        val memory = ShortTermMemory(EventJournal())
        val person = obj(lastSeenAtMs = null)
        rememberPerson(memory, person)
        assertTrue(speakText(memory.resolve("刚才那个", WorldState(), 200)).contains("过期或未知"))
    }

    @Test fun unhealthyCameraCannotConfirmCurrentPosition() {
        val memory = ShortTermMemory(EventJournal())
        val person = obj(lastSeenAtMs = 100)
        rememberPerson(memory, person)
        val world = WorldState(perception = PerceptionInfo(cameraHealthy = false, objects = listOf(person), lastFrameAtMs = 200))
        assertTrue(speakText(memory.resolve("刚才那个", world, 200)).contains("相机观察目前不可用"))
    }

    @Test fun unvalidatedFrameCannotClaimSceneAmbiguity() {
        val memory = ShortTermMemory(EventJournal())
        rememberPerson(memory, obj(lastSeenAtMs = 100))
        val twoPeople = listOf(obj(id = "o1", lastSeenAtMs = 5_000), obj(id = "o2", box = right, lastSeenAtMs = 5_000))
        // Camera unhealthy: the scene cannot be freshly observed, so a content claim is not allowed.
        val deadCamera = WorldState(perception = PerceptionInfo(cameraHealthy = false, objects = twoPeople, lastFrameAtMs = 5_000))
        assertTrue(speakText(memory.resolve("刚才那个", deadCamera, 5_100)).contains("相机观察目前不可用"))
        // Healthy flag but stale frame: same rule.
        val staleFrame = WorldState(perception = PerceptionInfo(cameraHealthy = true, objects = twoPeople, lastFrameAtMs = 5_000))
        assertTrue(speakText(memory.resolve("刚才那个", staleFrame, 5_000 + 2_201)).contains("相机观察目前不可用"))
    }

    @Test fun staleFrameCannotConfirmCurrentPosition() {
        val memory = ShortTermMemory(EventJournal())
        val person = obj(lastSeenAtMs = 2_400)
        rememberPerson(memory, person)
        // Frame age exactly 2200ms is still fresh.
        assertEquals(listOf(Skill.Inspect), memory.resolve("刚才那个", healthy(listOf(person), now = 2_400), 2_400 + 2_200))
        // 2201ms is stale.
        assertTrue(speakText(memory.resolve("刚才那个", healthy(listOf(person), now = 2_400), 2_400 + 2_201)).contains("相机观察目前不可用"))
    }

    // ---------------- 6. recent(limit) ----------------

    @Test fun recentLimitIsClampedToZeroToThirty() {
        val journal = EventJournal()
        repeat(40) { journal.record("living", "BehaviorChanged", state = "Idle:$it") }
        val memory = ShortTermMemory(journal)
        assertEquals(0, memory.recent(0).size)
        assertEquals(0, memory.recent(-5).size)
        assertEquals(0, memory.recent(Int.MIN_VALUE).size)
        assertEquals(30, memory.recent(30).size)
        assertEquals(30, memory.recent(100).size)
        assertEquals(30, memory.recent(Int.MAX_VALUE).size)
    }

    @Test fun recentUsesDefaultTwelveWhenUnspecified() {
        val journal = EventJournal()
        repeat(40) { journal.record("living", "BehaviorChanged", state = "Idle:$it") }
        assertEquals(12, ShortTermMemory(journal).recent().size)
    }

    @Test fun emptyJournalYieldsEmptyMemory() {
        val memory = ShortTermMemory(EventJournal())
        assertEquals(emptyList(), memory.recent())
        assertEquals(emptyList(), memory.recent(30))
    }

    @Test fun memoryEntriesAreBounded() {
        val journal = EventJournal()
        journal.record("living", "BehaviorChanged", state = "X".repeat(600))
        val entry = ShortTermMemory(journal).recent().single()
        assertTrue(entry.length <= 250, "length=${entry.length}")
    }

    @Test fun memoryStaysBoundedUnderEventFlood() {
        val journal = EventJournal()
        repeat(500) { journal.record("living", "BehaviorChanged", state = "s$it") }
        val memory = ShortTermMemory(journal)
        assertEquals(30, memory.recent(30).size)
        assertEquals(30, memory.recent(Int.MAX_VALUE).size)
        assertTrue(memory.recent(30).all { it.contains("BehaviorChanged") })
    }

    @Test fun highFrequencyPerceptionFramesAreExcludedButOtherPerceptionEventsKept() {
        val journal = EventJournal()
        repeat(40) { journal.record("perception", "PerceptionFrame", state = "frame=$it") }
        journal.record("perception", "ObjectDetected", state = "cup")
        val memory = ShortTermMemory(journal)
        assertTrue(memory.recent(30).any { it.contains("ObjectDetected") })
        assertFalse(memory.recent(30).any { it.contains("PerceptionFrame") })
    }

    @Test fun relevantEventsFromNonWhitelistedModulesAreKept() {
        val journal = EventJournal()
        journal.record("safety", "BodyDisconnected", state = "usb")
        journal.record("body", "ObstacleDetected", state = "front")
        val memory = ShortTermMemory(journal)
        assertEquals(2, memory.recent(30).size)
    }

    /**
     * Characterization of a documented behavior contract (V0.2_BEHAVIOR.md): only [relevant] event
     * names and the attention/living/perception/navigation modules reach recent(). Terminal and
     * safety/voice diagnostics therefore never surface. This test freezes the current behavior only.
     */
    @Test fun terminalAndSafetyDiagnosticsAreNotSurfaced() {
        val journal = EventJournal()
        journal.record("runtime", "TaskTimeout", result = "TIMEOUT")
        journal.record("runtime", "TaskFailed", error = "boom", result = "FAILED")
        journal.record("safety", "MotionDenied", error = "MOTION_STOP_LATCHED")
        journal.record("voice", "TtsError", error = "engine")
        journal.record("voice", "AsrError", error = "mic")
        journal.record("living", "BehaviorChanged", state = "Idle")
        val memory = ShortTermMemory(journal)
        assertEquals(1, memory.recent(30).size)
        assertTrue(memory.recent(30).single().contains("BehaviorChanged"))
    }
}
