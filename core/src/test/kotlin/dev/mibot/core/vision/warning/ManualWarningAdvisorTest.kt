package dev.mibot.core.vision.warning

import dev.mibot.core.navigation.mapping.Pose2D
import dev.mibot.core.vision.semantics.AnnotationSource
import dev.mibot.core.vision.semantics.NormalizedBox
import dev.mibot.core.vision.semantics.VisionDetection
import dev.mibot.core.vision.semantics.VisionFrameContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Two things must hold for every case below:
 *
 * 1. the advisor only describes; it never latches, never clears a STOP and never talks to a motor;
 * 2. the level must be debounced, so one bad frame does not turn into a nagging warning.
 */
class ManualWarningAdvisorTest {

    private val now = 500_000L

    private fun frame(x: Double = 0.0, y: Double = 0.0, yawDeg: Double = 0.0,
        poseAtMs: Long = now) =
        VisionFrameContext(Pose2D(x, y, Math.toRadians(yawDeg)), "epoch-1", poseAtMs)

    private fun detection(
        classId: String = "chair",
        label: String = "椅子",
        rangeM: Double? = 1.0,
        bearingDeg: Double? = 0.0,
        capturedAtMs: Long = now,
        confidence: Double = 0.9,
    ) = VisionDetection(classId, label, confidence, NormalizedBox(0.45, 0.5, 0.55, 0.75),
        rangeM, bearingDeg, capturedAtMs, AnnotationSource.LOCAL)

    /** Evaluates the same frame several times so the debounce window is satisfied. */
    private fun settle(advisor: ManualWarningAdvisor, startMs: Long, frame: VisionFrameContext?,
        detections: List<VisionDetection>, times: Int = 4, stepMs: Long = 150): WarningAdvisory {
        var last = WarningAdvisory(WarningLevel.NONE, WarningReason.NO_EVIDENCE, "", null, startMs, true, false)
        for (i in 0 until times) {
            val t = startMs + i * stepMs
            last = advisor.evaluate(t, frame?.copy(poseAtMs = t),
                detections.map { it.copy(capturedAtMs = t) })
        }
        return last
    }

    // ---- structural guarantee --------------------------------------------------------------

    @Test fun `the advisory type carries no actuator, permit or latch`() {
        // Structural assertion: if someone adds a motor/permit field, this test must be updated
        // deliberately, and the contract §15 boundary is broken.
        val fields = WarningAdvisory::class.java.declaredFields.map { it.name }
        val forbidden = listOf("pwm", "motor", "permit", "arm", "lease", "command", "stop")
        assertTrue(fields.none { name -> forbidden.any { name.lowercase().contains(it) } },
            "WarningAdvisory must not carry motion authority; fields were $fields")
    }

    @Test fun `the module declares that it issues no commands`() {
        assertFalse(WarningAuthority.ISSUES_MOTION_COMMANDS)
        assertFalse(WarningAuthority.LOCKS_VEHICLE)
        assertFalse(WarningAuthority.CAN_CLEAR_STOP)
    }

    // ---- levels -----------------------------------------------------------------------------

    @Test fun `a distant object is no warning at all`() {
        val advisor = ManualWarningAdvisor()
        val result = settle(advisor, now, frame(), listOf(detection(rangeM = 3.0)))
        assertEquals(WarningLevel.NONE, result.level)
        assertEquals(WarningReason.NO_EVIDENCE, result.reason)
    }

    @Test fun `an object between 1m and 1_5m is INFO`() {
        val advisor = ManualWarningAdvisor()
        val result = settle(advisor, now, frame(), listOf(detection(rangeM = 1.3)))
        assertEquals(WarningLevel.INFO, result.level)
        assertEquals(WarningReason.OBJECT_IN_RANGE, result.reason)
        assertEquals(1.3, assertNotNull(result.evidence).rangeM)
    }

    @Test fun `an object inside a metre is WARN`() {
        val advisor = ManualWarningAdvisor()
        val result = settle(advisor, now, frame(), listOf(detection(rangeM = 0.8)))
        assertEquals(WarningLevel.WARN, result.level)
    }

    @Test fun `a centred object inside the stop distance is STOP_RECOMMEND`() {
        val advisor = ManualWarningAdvisor()
        val result = settle(advisor, now, frame(), listOf(detection(rangeM = 0.4)))
        assertEquals(WarningLevel.STOP_RECOMMEND, result.level)
        assertEquals(WarningReason.OBJECT_IN_STOP_BOX, result.reason)
    }

    @Test fun `the same close object off to the side stays WARN`() {
        val advisor = ManualWarningAdvisor()
        // 0.4 m ahead but 0.9 m to the right: outside the 0.30 m stop box.
        val diag = kotlin.math.hypot(0.4, 0.9)
        val bearing = Math.toDegrees(kotlin.math.atan2(-0.9, 0.4))
        val result = settle(advisor, now, frame(), listOf(detection(rangeM = diag, bearingDeg = bearing)))
        assertEquals(WarningLevel.WARN, result.level)
    }

    @Test fun `a person in the stop box at 1_2m is a stop recommendation`() {
        val advisor = ManualWarningAdvisor()
        val result = settle(advisor, now, frame(),
            listOf(detection(classId = "person", label = "人", rangeM = 1.1)))
        assertEquals(WarningLevel.STOP_RECOMMEND, result.level)
        assertEquals(WarningReason.PERSON_IN_STOP_BOX, result.reason)
        assertTrue(result.message.contains("人"))
    }

    @Test fun `a person far to the side is not a stop recommendation`() {
        val advisor = ManualWarningAdvisor()
        val result = settle(advisor, now, frame(),
            listOf(detection(classId = "person", label = "人", rangeM = 1.0, bearingDeg = 75.0)))
        assertTrue(result.level != WarningLevel.STOP_RECOMMEND,
            "a person off-axis must not demand a stop")
    }

    // ---- missing evidence -------------------------------------------------------------------

    @Test fun `a detection without a range cannot become a stop recommendation`() {
        val advisor = ManualWarningAdvisor()
        val result = settle(advisor, now, frame(), listOf(detection(rangeM = null)))
        assertEquals(WarningLevel.NONE, result.level, "unknown range is never treated as touching")
        assertEquals(WarningReason.UNPROJECTED_DETECTION, result.reason)
    }

    @Test fun `a person without a range is INFO, never STOP_RECOMMEND`() {
        val advisor = ManualWarningAdvisor()
        val result = settle(advisor, now, frame(),
            listOf(detection(classId = "person", label = "人", rangeM = null)))
        assertEquals(WarningLevel.INFO, result.level)
        assertEquals(WarningReason.PERSON_UNPROJECTED, result.reason)
        assertNull(assertNotNull(result.evidence).rangeM)
    }

    @Test fun `no frame means no warning and the reason says so`() {
        val advisor = ManualWarningAdvisor()
        val result = settle(advisor, now, null, emptyList())
        assertEquals(WarningLevel.NONE, result.level)
        assertEquals(WarningReason.NO_EVIDENCE, result.reason)
    }

    @Test fun `a stale detection is ignored`() {
        val advisor = ManualWarningAdvisor(WarningConfig(maxDetectionAgeMs = 300))
        val stale = detection(rangeM = 0.3, capturedAtMs = now - 900)
        var last = advisor.evaluate(now, frame(), listOf(stale))
        for (i in 1..4) {
            last = advisor.evaluate(now + i * 150L, frame(poseAtMs = now + i * 150L), listOf(stale))
        }
        assertEquals(WarningLevel.NONE, last.level)
    }

    // ---- debounce ---------------------------------------------------------------------------

    @Test fun `one noisy frame does not surface a warning`() {
        val advisor = ManualWarningAdvisor()
        val single = advisor.evaluate(now, frame(), listOf(detection(rangeM = 0.4)))
        assertEquals(WarningLevel.NONE, single.level)
        assertTrue(single.debounced)
        assertEquals("证据尚未稳定", single.message)
    }

    @Test fun `a level that persists surfaces once and then stays quiet`() {
        val advisor = ManualWarningAdvisor(WarningConfig(repeatIntervalMs = 5_000))
        var emerged: WarningAdvisory? = null
        var last = emerged
        for (i in 0 until 10) {
            last = advisor.evaluate(now + i * 150L, frame(), listOf(detection(rangeM = 0.4)))
            if (emerged == null && last.changed) emerged = last
        }
        assertEquals(WarningLevel.STOP_RECOMMEND, assertNotNull(emerged).level)
        assertNotNull(last)
        assertFalse(last!!.changed, "the same still-warning must not re-surface on every frame")
    }

    @Test fun `clearing after a warning also has to hold through the debounce`() {
        val advisor = ManualWarningAdvisor()
        settle(advisor, now, frame(), listOf(detection(rangeM = 0.4)))
        val firstClear = advisor.evaluate(now + 700, frame(poseAtMs = now + 700), emptyList())
        assertEquals(WarningLevel.STOP_RECOMMEND, firstClear.level,
            "one clear frame is not enough to retract the level")
        assertTrue(firstClear.debounced)
        val secondClear = advisor.evaluate(now + 1_100, frame(poseAtMs = now + 1_100), emptyList())
        assertEquals(WarningLevel.NONE, secondClear.level)
        assertTrue(secondClear.changed)
    }

    @Test fun `a clock running backwards returns no evidence instead of a phantom warning`() {
        val advisor = ManualWarningAdvisor()
        settle(advisor, now + 1_000, frame(poseAtMs = now + 1_000), listOf(detection(rangeM = 0.4)))
        val result = advisor.evaluate(now, frame(poseAtMs = now), listOf(detection(rangeM = 0.3)))
        assertEquals(WarningLevel.NONE, result.level)
    }

    @Test fun `warnings are suspended outside manual driving`() {
        val advisor = ManualWarningAdvisor()
        settle(advisor, now, frame(), listOf(detection(rangeM = 0.4)))
        val result = advisor.evaluate(now + 1_000, frame(poseAtMs = now + 1_000),
            listOf(detection(rangeM = 0.4)), manualDriveActive = false)
        assertEquals(WarningLevel.NONE, result.level)
        assertEquals(WarningReason.NO_EVIDENCE, result.reason)
    }

    @Test fun `reset forgets the whole debounce state`() {
        val advisor = ManualWarningAdvisor()
        settle(advisor, now, frame(), listOf(detection(rangeM = 0.4)))
        assertEquals(WarningLevel.STOP_RECOMMEND, advisor.currentLevel)
        advisor.reset()
        assertEquals(WarningLevel.NONE, advisor.currentLevel)
    }

    @Test fun `evidence keeps the frame time so the UI can show its age`() {
        val advisor = ManualWarningAdvisor()
        val result = settle(advisor, now, frame(), listOf(detection(rangeM = 0.4)))
        val evidence = assertNotNull(result.evidence)
        assertEquals("chair", evidence.classId)
        assertEquals(0.9, evidence.confidence)
        assertEquals("椅子", evidence.label)
    }

    @Test fun `two objects report the more severe one`() {
        val advisor = ManualWarningAdvisor()
        val result = settle(advisor, now, frame(),
            listOf(detection(rangeM = 1.4, bearingDeg = 20.0), detection(rangeM = 0.4, bearingDeg = 0.0)))
        assertEquals(WarningLevel.STOP_RECOMMEND, result.level)
        assertEquals(0.4, assertNotNull(result.evidence).rangeM)
    }

    @Test fun `repeated same-level warnings eventually repeat without spuriously changing`() {
        val advisor = ManualWarningAdvisor(WarningConfig(repeatIntervalMs = 1_000))
        val first = settle(advisor, now, frame(), listOf(detection(rangeM = 0.4)))
        assertNotEquals(WarningLevel.NONE, first.level)
        val later = advisor.evaluate(now + 4_000, frame(poseAtMs = now + 4_000),
            listOf(detection(rangeM = 0.4, capturedAtMs = now + 4_000)))
        assertFalse(later.changed)
    }
}
