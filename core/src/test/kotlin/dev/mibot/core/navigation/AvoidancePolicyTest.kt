package dev.mibot.core.navigation

import dev.mibot.core.navigation.AvoidanceRule.R_ALTERNATIVE_PASSABLE
import dev.mibot.core.navigation.AvoidanceRule.R_ALL_DIRECTIONS_UNKNOWN
import dev.mibot.core.navigation.AvoidanceRule.R_APPROACH_TREND
import dev.mibot.core.navigation.AvoidanceRule.R_DESIRED_BLOCKED
import dev.mibot.core.navigation.AvoidanceRule.R_DESIRED_UNKNOWN
import dev.mibot.core.navigation.AvoidanceRule.R_NO_ALTERNATIVE
import dev.mibot.core.navigation.AvoidanceRule.R_RETREAT_BLOCKED
import dev.mibot.core.navigation.AvoidanceRule.R_RETREAT_ON_APPROACH
import dev.mibot.core.navigation.AvoidanceRule.R_SOURCE_NOT_LIVE
import dev.mibot.core.perception.CameraFrameState
import dev.mibot.core.perception.ObservationValidity
import dev.mibot.core.perception.PerceptionHealth
import dev.mibot.core.state.BoundingBox
import dev.mibot.core.state.Direction
import dev.mibot.core.vision.DistanceSource
import dev.mibot.core.vision.MetricDistance
import dev.mibot.core.vision.ObjectFact
import dev.mibot.core.vision.ObjectMotion
import dev.mibot.core.vision.VisualFactSource
import dev.mibot.core.vision.VisualSceneFacts
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The behaviour that matters: when in doubt, refuse. Every test here is a variant of "the evidence
 * does not support moving, so the policy must not recommend moving".
 */
class AvoidancePolicyTest {

    private val frameStaleMs = 2_200L

    private fun box(l: Double, t: Double, r: Double, b: Double) = BoundingBox(l, t, r, b)

    private fun metric(meters: Double, uncertainty: Double = 0.05, at: Long = 1_000, confidence: Double = 0.9) =
        MetricDistance(meters, uncertainty, DistanceSource.TOF_SENSOR, at, confidence)

    private fun passableMap(nowMs: Long, vararg directions: Direction): PassabilityMap =
        PassabilityMap(Direction.entries.associateWith { direction ->
            if (direction in directions) {
                DirectionPassability.passable(direction, ClearanceEvidence(
                    PassabilitySource.TOF, direction, nowMs, nowMs + 1_200, 0.9, 1.2, 0.05,
                    null, "测得安全间距"))
            } else {
                DirectionPassability.unknown(direction, "无证据")
            }
        }, nowMs)

    private fun blockedMap(nowMs: Long, direction: Direction): PassabilityMap =
        PassabilityMap(Direction.entries.associateWith { d ->
            if (d == direction) {
                DirectionPassability.blocked(d, ObstructionEvidence(
                    PassabilitySource.TOF, d, nowMs, nowMs + 1_200, 0.9, null, "测得障碍物过近"))
            } else {
                DirectionPassability.unknown(d, "无证据")
            }
        }, nowMs)

    private fun camera(at: Long) = CameraFrameState(1L, at, ObservationValidity.VALID,
        PerceptionHealth.RUNNING, true, 0, false)

    private fun factsWithMotion(
        at: Long,
        source: VisualFactSource = VisualFactSource.LIVE_CAMERA,
        objects: List<ObjectFact>,
        motion: List<ObjectMotion>,
    ) = VisualSceneFacts(at, at + frameStaleMs, source, camera(at), objects,
        objects.filter { it.className == "person" }, motion, null, "测试场景", true, null)

    // ---- refusal paths ------------------------------------------------------------------------

    @Test
    fun `all directions unknown refuses rather than proceeding`() {
        val policy = AvoidancePolicy()
        val trace = policy.decide(PassabilityMap.unknownAll(1_000, "无证据"), Direction.CENTER, 1_000)
        assertEquals(AvoidanceOutcome.UNKNOWN_REFUSE, trace.outcome)
        assertTrue(trace.refusedMotion)
        assertTrue(trace.matchedRules.contains(AvoidanceRule.R_ALL_DIRECTIONS_UNKNOWN))
        assertTrue(trace.reason.contains("不是"), "actual: ${trace.reason}")
    }

    @Test
    fun `a key direction that is unknown refuses even when others are passable`() {
        val policy = AvoidancePolicy()
        val map = passableMap(1_000, Direction.LEFT, Direction.RIGHT)
        val trace = policy.decide(map, Direction.CENTER, 1_000)
        assertEquals(AvoidanceOutcome.UNKNOWN_REFUSE, trace.outcome)
        assertTrue(trace.matchedRules.contains(AvoidanceRule.R_DESIRED_UNKNOWN))
        assertTrue(trace.evidence.any { it.direction == Direction.CENTER }, "the missing direction is cited")
    }

    @Test
    fun `no evidence ever yields PROCEED`() {
        val policy = AvoidancePolicy()
        val outcomes = Direction.entries.map { direction ->
            policy.decide(PassabilityMap.unknownAll(1_000, "无证据"), direction, 1_000).outcome
        }
        assertTrue(outcomes.none { it == AvoidanceOutcome.PROCEED }, "actual: $outcomes")
    }

    // ---- blocking -----------------------------------------------------------------------------

    @Test
    fun `a blocked desired direction never proceeds`() {
        val policy = AvoidancePolicy()
        val trace = policy.decide(blockedMap(1_000, Direction.CENTER), Direction.CENTER, 1_000)
        assertFalse(trace.outcome == AvoidanceOutcome.PROCEED)
        assertTrue(trace.outcome == AvoidanceOutcome.STOP || trace.outcome == AvoidanceOutcome.RETREAT)
        assertTrue(trace.matchedRules.contains(AvoidanceRule.R_DESIRED_BLOCKED))
    }

    @Test
    fun `blocked with no alternative stops and says there is no route`() {
        val policy = AvoidancePolicy()
        val trace = policy.decide(blockedMap(1_000, Direction.CENTER), Direction.CENTER, 1_000)
        assertEquals(AvoidanceOutcome.STOP, trace.outcome)
        assertTrue(trace.matchedRules.contains(AvoidanceRule.R_NO_ALTERNATIVE))
        assertTrue(trace.reason.contains("停止"), "actual: ${trace.reason}")
    }

    @Test
    fun `blocked with a measured alternative turns toward it`() {
        val policy = AvoidancePolicy()
        val map = PassabilityMap(Direction.entries.associateWith { direction ->
            when (direction) {
                Direction.CENTER -> DirectionPassability.blocked(direction, ObstructionEvidence(
                    PassabilitySource.TOF, direction, 1_000, 2_200, 0.9, null, "障碍过近"))
                Direction.RIGHT -> DirectionPassability.passable(direction, ClearanceEvidence(
                    PassabilitySource.TOF, direction, 1_000, 2_200, 0.9, 1.5, 0.05, null, "测得安全间距"))
                else -> DirectionPassability.unknown(direction, "无证据")
            }
        }, 1_000)
        val trace = policy.decide(map, Direction.CENTER, 1_000)
        assertEquals(AvoidanceOutcome.TURN, trace.outcome)
        assertEquals(Direction.RIGHT, trace.turnDirection)
        assertTrue(trace.matchedRules.contains(AvoidanceRule.R_ALTERNATIVE_PASSABLE))
    }

    // ---- dynamics: approach trends ------------------------------------------------------------

    @Test
    fun `an approaching object in the desired direction stops and is labelled non-TTC`() {
        val policy = AvoidancePolicy()
        val objects = listOf(ObjectFact("person", .9, box(.35, .2, .65, .9)))
        val motion = listOf(ObjectMotion("person", 1_000, 1_200, 0.0, 0.1, 1.3, 0.3))
        val facts = factsWithMotion(1_200, objects = objects, motion = motion)

        val map = passableMap(1_200, Direction.CENTER)
        val trace = policy.decide(map, Direction.CENTER, 1_200, facts)

        assertEquals(AvoidanceOutcome.STOP, trace.outcome)
        assertTrue(trace.matchedRules.contains(AvoidanceRule.R_APPROACH_TREND))
        val trendRefs = trace.evidence.filter { it.kind == TraceEvidenceKind.MOTION_TREND }
        assertTrue(trendRefs.isNotEmpty(), "the trend must be cited as evidence")
        assertTrue(trendRefs.all { it.detail.contains("不是米制速度") && it.detail.contains("TTC") },
            "the trend must be explicitly labelled non-metric and non-TTC: ${trendRefs.map { it.detail }}")
        assertTrue(trace.reason.contains("趋势"), "actual: ${trace.reason}")
    }

    @Test
    fun `a blocked direction with an approach trend retreats when the rear is measured clear`() {
        val policy = AvoidancePolicy()
        val objects = listOf(ObjectFact("person", .9, box(.35, .2, .65, .9)))
        val motion = listOf(ObjectMotion("person", 1_000, 1_200, 0.0, 0.1, 1.4, 0.4))
        val facts = factsWithMotion(1_200, objects = objects, motion = motion)

        val trace = policy.decide(
            approachingBlockedMap(1_200), Direction.CENTER, 1_200, facts,
            RearClearanceEvidence(
                observedAtMs = 1_200, validUntilMs = 2_400, minClearanceM = 0.9,
                source = PassabilitySource.TOF,
            ),
        )
        assertEquals(AvoidanceOutcome.RETREAT, trace.outcome)
        assertTrue(trace.matchedRules.contains(R_RETREAT_ON_APPROACH))
        assertTrue(trace.evidence.any { it.kind == TraceEvidenceKind.REAR_CLEARANCE })
        assertNull(trace.turnDirection)
    }

    @Test
    fun `an approach trend without rear evidence refuses to retreat and turns`() {
        val policy = AvoidancePolicy()
        val objects = listOf(ObjectFact("person", .9, box(.35, .2, .65, .9)))
        val motion = listOf(ObjectMotion("person", 1_000, 1_200, 0.0, 0.1, 1.4, 0.4))
        val facts = factsWithMotion(1_200, objects = objects, motion = motion)

        val trace = policy.decide(approachingBlockedMap(1_200), Direction.CENTER, 1_200, facts)

        assertEquals(AvoidanceOutcome.TURN, trace.outcome)
        assertEquals(Direction.RIGHT, trace.turnDirection)
        assertFalse(
            trace.matchedRules.contains(R_RETREAT_ON_APPROACH),
            "no rear measurement must never authorise backing up",
        )
        assertTrue(trace.matchedRules.contains(R_RETREAT_BLOCKED))
        assertTrue(trace.reason.contains("未后退"), "actual: ${trace.reason}")
    }

    @Test
    fun `a blocked rear refuses retreat`() {
        val policy = AvoidancePolicy()
        val objects = listOf(ObjectFact("person", .9, box(.35, .2, .65, .9)))
        val motion = listOf(ObjectMotion("person", 1_000, 1_200, 0.0, 0.1, 1.4, 0.4))
        val facts = factsWithMotion(1_200, objects = objects, motion = motion)

        val trace = policy.decide(
            approachingBlockedMap(1_200), Direction.CENTER, 1_200, facts,
            RearClearanceEvidence(
                observedAtMs = 1_200, validUntilMs = 2_400, minClearanceM = 0.10,
                source = PassabilitySource.TOF,
            ),
        )
        assertEquals(AvoidanceOutcome.TURN, trace.outcome)
        assertTrue(trace.matchedRules.contains(R_RETREAT_BLOCKED))
        assertTrue(trace.reason.contains("未后退"), "actual: ${trace.reason}")
    }

    @Test
    fun `stale rear evidence refuses retreat`() {
        val policy = AvoidancePolicy()
        val objects = listOf(ObjectFact("person", .9, box(.35, .2, .65, .9)))
        val motion = listOf(ObjectMotion("person", 1_000, 1_200, 0.0, 0.1, 1.4, 0.4))
        val facts = factsWithMotion(1_200, objects = objects, motion = motion)

        val trace = policy.decide(
            approachingBlockedMap(1_200), Direction.CENTER, 1_200, facts,
            // Measured clear, but the window closed 100 ms ago.
            RearClearanceEvidence(
                observedAtMs = 900, validUntilMs = 1_100, minClearanceM = 0.9,
                source = PassabilitySource.TOF,
            ),
        )
        assertEquals(AvoidanceOutcome.TURN, trace.outcome)
        assertTrue(trace.matchedRules.contains(R_RETREAT_BLOCKED))
        assertTrue(
            trace.reason.contains("未后退"),
            "the refusal must explain why retreat was skipped, actual: ${trace.reason}",
        )
    }

    @Test
    fun `a 2D detection cannot claim measured rear clearance`() {
        assertFailsWith<IllegalArgumentException> {
            RearClearanceEvidence(
                observedAtMs = 1_000, validUntilMs = 2_000, minClearanceM = 1.0,
                source = PassabilitySource.CAMERA_2D,
            )
        }
    }

    private fun approachingBlockedMap(nowMs: Long): PassabilityMap =
        PassabilityMap(Direction.entries.associateWith { direction ->
            when (direction) {
                Direction.CENTER -> DirectionPassability.blocked(direction, ObstructionEvidence(
                    PassabilitySource.TOF, direction, nowMs, nowMs + 1_200, 0.9, null, "障碍过近"))
                Direction.RIGHT -> DirectionPassability.passable(direction, ClearanceEvidence(
                    PassabilitySource.TOF, direction, nowMs, nowMs + 1_200, 0.9, 1.5, 0.05, null, "测得安全间距"))
                else -> DirectionPassability.unknown(direction, "无证据")
            }
        }, nowMs)

    @Test
    fun `a receding object does not trigger a stop`() {
        val policy = AvoidancePolicy()
        val objects = listOf(ObjectFact("chair", .9, box(.4, .4, .6, .9)))
        val motion = listOf(ObjectMotion("chair", 1_000, 1_200, 0.0, -0.1, 0.7, -0.3))
        val facts = factsWithMotion(1_200, objects = objects, motion = motion)
        val trace = policy.decide(passableMap(1_200, Direction.CENTER), Direction.CENTER, 1_200, facts)
        assertEquals(AvoidanceOutcome.PROCEED, trace.outcome)
    }

    @Test
    fun `an approach trend in another direction does not stop motion in this one`() {
        val policy = AvoidancePolicy()
        val objects = listOf(ObjectFact("person", .9, box(.05, .2, .2, .9)))
        val motion = listOf(ObjectMotion("person", 1_000, 1_200, 0.0, 0.1, 1.4, 0.4))
        val facts = factsWithMotion(1_200, objects = objects, motion = motion)
        val trace = policy.decide(passableMap(1_200, Direction.CENTER), Direction.CENTER, 1_200, facts)
        assertEquals(AvoidanceOutcome.PROCEED, trace.outcome)
        assertFalse(trace.matchedRules.contains(AvoidanceRule.R_APPROACH_TREND))
    }

    @Test
    fun `a stale observation contributes no approach trend`() {
        val policy = AvoidancePolicy()
        val objects = listOf(ObjectFact("person", .9, box(.35, .2, .65, .9)))
        val motion = listOf(ObjectMotion("person", 1_000, 1_200, 0.0, 0.1, 1.4, 0.4))
        val facts = factsWithMotion(1_200, objects = objects, motion = motion)
        // 10s later the facts are long stale: the trend must not be used.
        val trace = policy.decide(passableMap(10_000, Direction.CENTER), Direction.CENTER, 10_000, facts)
        assertEquals(AvoidanceOutcome.PROCEED, trace.outcome)
        assertTrue(imageSpaceTrends(facts, 10_000).isEmpty())
    }

    // ---- provenance ---------------------------------------------------------------------------

    @Test
    fun `replay data refuses motion and is named in the trace`() {
        val policy = AvoidancePolicy()
        val map = passableMap(1_000, Direction.CENTER).copy(factSource = VisualFactSource.REPLAY_FIXTURE)
        val trace = policy.decide(map, Direction.CENTER, 1_000)
        assertEquals(AvoidanceOutcome.UNKNOWN_REFUSE, trace.outcome)
        assertTrue(trace.matchedRules.contains(AvoidanceRule.R_SOURCE_NOT_LIVE))
        assertTrue(trace.reason.contains("REPLAY_FIXTURE"), "actual: ${trace.reason}")
        assertTrue(trace.input.isReplayOrSynthetic)
    }

    @Test
    fun `synthetic data refuses motion`() {
        val policy = AvoidancePolicy()
        val map = passableMap(1_000, Direction.CENTER).copy(factSource = VisualFactSource.SYNTHETIC)
        val trace = policy.decide(map, Direction.CENTER, 1_000)
        assertEquals(AvoidanceOutcome.UNKNOWN_REFUSE, trace.outcome)
        assertTrue(trace.reason.contains("SYNTHETIC"), "actual: ${trace.reason}")
    }

    @Test
    fun `live camera data is allowed to reach a normal decision`() {
        val policy = AvoidancePolicy()
        val map = passableMap(1_000, Direction.CENTER).copy(factSource = VisualFactSource.LIVE_CAMERA)
        val trace = policy.decide(map, Direction.CENTER, 1_000)
        assertEquals(AvoidanceOutcome.PROCEED, trace.outcome)
        assertFalse(trace.input.isReplayOrSynthetic)
    }

    // ---- expiry integration -------------------------------------------------------------------

    @Test
    fun `a passability map that has aged out refuses motion`() {
        val policy = AvoidancePolicy()
        val map = passableMap(1_000, Direction.CENTER)
        assertEquals(AvoidanceOutcome.PROCEED, policy.decide(map, Direction.CENTER, 1_000).outcome)
        val later = policy.decide(map, Direction.CENTER, 5_000)
        assertEquals(AvoidanceOutcome.UNKNOWN_REFUSE, later.outcome,
            "expired clearance must degrade to UNKNOWN and therefore refuse")
    }

    // ---- traceability -------------------------------------------------------------------------

    @Test
    fun `the trace log answers why the last action did not execute`() {
        val policy = AvoidancePolicy()
        assertNull(policy.traces.whyNotExecuted(), "nothing refused yet, nothing to explain")

        policy.decide(PassabilityMap.unknownAll(1_000, "无证据"), Direction.CENTER, 1_000)
        val explanation = policy.traces.whyNotExecuted()
        assertNotNull(explanation)
        assertTrue(explanation.contains("未执行"), "actual: $explanation")
        assertTrue(explanation.contains("R_ALL_DIRECTIONS_UNKNOWN"), "actual: $explanation")
    }

    @Test
    fun `a successful proceed does not overwrite the last refusal explanation`() {
        val policy = AvoidancePolicy()
        policy.decide(PassabilityMap.unknownAll(1_000, "无证据"), Direction.CENTER, 1_000)
        policy.decide(passableMap(1_500, Direction.CENTER), Direction.CENTER, 1_500)
        assertNotNull(policy.traces.whyNotExecuted(), "the last refusal is still the thing to explain")
        assertEquals(AvoidanceOutcome.PROCEED, policy.traces.latest()!!.outcome)
    }

    @Test
    fun `traces are addressable by id and carry unmatched rules too`() {
        val policy = AvoidancePolicy()
        val trace = policy.decide(passableMap(1_000, Direction.CENTER), Direction.CENTER, 1_000)
        val fetched = policy.traces.byId(trace.decisionId)
        assertEquals(trace, fetched)
        assertTrue(trace.evaluations.any { !it.matched }, "non-matching rules explain the decision too")
        assertTrue(trace.explain().contains("触发规则"))
    }

    @Test
    fun `decision ids are monotonic`() {
        val policy = AvoidancePolicy()
        val first = policy.decide(PassabilityMap.unknownAll(1_000, "无证据"), Direction.CENTER, 1_000)
        val second = policy.decide(PassabilityMap.unknownAll(1_100, "无证据"), Direction.CENTER, 1_100)
        assertTrue(second.decisionId > first.decisionId)
    }

    @Test
    fun `the trace log is bounded and keeps the newest records`() {
        val log = DecisionTraceLog(capacity = 3)
        val policy = AvoidancePolicy(log)
        repeat(5) { index -> policy.decide(PassabilityMap.unknownAll(1_000L + index, "无证据"), Direction.CENTER, 1_000L + index) }
        assertEquals(3, log.size)
        assertEquals(4, log.latest()!!.decisionId, "the newest decision must survive eviction")
        assertNull(log.byId(0), "the oldest decision must be evicted")
    }

    @Test
    fun `a turn outcome always carries a direction and a stop never does`() {
        val policy = AvoidancePolicy()
        val stop = policy.decide(blockedMap(1_000, Direction.CENTER), Direction.CENTER, 1_000)
        assertNull(stop.turnDirection)
        val map = PassabilityMap(Direction.entries.associateWith { direction ->
            when (direction) {
                Direction.CENTER -> DirectionPassability.blocked(direction, ObstructionEvidence(
                    PassabilitySource.TOF, direction, 1_000, 2_200, 0.9, null, "障碍过近"))
                Direction.LEFT -> DirectionPassability.passable(direction, ClearanceEvidence(
                    PassabilitySource.TOF, direction, 1_000, 2_200, 0.9, 1.4, 0.05, null, "测得安全间距"))
                else -> DirectionPassability.unknown(direction, "无证据")
            }
        }, 1_000)
        val turn = policy.decide(map, Direction.CENTER, 1_000)
        assertEquals(AvoidanceOutcome.TURN, turn.outcome)
        assertEquals(Direction.LEFT, turn.turnDirection)
    }

    @Test
    fun `every trace records its input summary including map age`() {
        val policy = AvoidancePolicy()
        val trace = policy.decide(passableMap(1_000, Direction.CENTER), Direction.CENTER, 1_400)
        assertEquals(400, trace.input.mapAgeMs)
        assertEquals(Direction.CENTER, trace.input.desiredDirection)
        assertTrue(trace.input.passabilitySummary.contains("CENTER=PASSABLE"), "actual: ${trace.input.passabilitySummary}")
    }

    @Test
    fun `PROCEED is not a motion credential and says so`() {
        val policy = AvoidancePolicy()
        val trace = policy.decide(passableMap(1_000, Direction.CENTER), Direction.CENTER, 1_000)
        assertEquals(AvoidanceOutcome.PROCEED, trace.outcome)
        assertTrue(trace.reason.contains("SafetyValidator"), "actual: ${trace.reason}")
    }
}
