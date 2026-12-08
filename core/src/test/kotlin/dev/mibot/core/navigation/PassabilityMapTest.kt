package dev.mibot.core.navigation

import dev.mibot.core.perception.CameraFrameState
import dev.mibot.core.perception.ObservationValidity
import dev.mibot.core.perception.PerceptionHealth
import dev.mibot.core.state.BoundingBox
import dev.mibot.core.state.Direction
import dev.mibot.core.vision.DepthEstimate
import dev.mibot.core.vision.DepthAvailability
import dev.mibot.core.vision.DistanceSource
import dev.mibot.core.vision.FactFreshness
import dev.mibot.core.vision.FusedRange
import dev.mibot.core.vision.MetricDistance
import dev.mibot.core.vision.ObjectFact
import dev.mibot.core.vision.RangeState
import dev.mibot.core.vision.RelativeDepth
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
 * Negative-first tests. The assertions that matter are the ones that would fail if someone "helpfully"
 * turned an absent detection into a PASSABLE verdict.
 */
class PassabilityMapTest {

    private fun box(l: Double, t: Double, r: Double, b: Double) = BoundingBox(l, t, r, b)

    private fun camera(at: Long) = CameraFrameState(1L, at, ObservationValidity.VALID,
        PerceptionHealth.RUNNING, true, 0, false)

    private fun facts(
        observedAtMs: Long?,
        validUntilMs: Long?,
        source: VisualFactSource = VisualFactSource.LIVE_CAMERA,
        objects: List<ObjectFact> = emptyList(),
        observed: Boolean = true,
        motion: List<dev.mibot.core.vision.ObjectMotion> = emptyList(),
    ) = VisualSceneFacts(
        observedAtMs = observedAtMs,
        validUntilMs = validUntilMs,
        source = source,
        camera = camera(observedAtMs ?: 0L),
        detectedObjects = objects,
        personFacts = objects.filter { it.className == "person" },
        motion = motion,
        trackerId = null,
        sceneSummary = "测试场景",
        observed = observed,
        unavailableReason = if (observed) null else "未观察",
    )

    private fun metric(meters: Double, uncertainty: Double = 0.05, source: DistanceSource = DistanceSource.TOF_SENSOR,
        at: Long = 1_000, confidence: Double = 0.9) =
        MetricDistance(meters, uncertainty, source, at, confidence)

    // ---- the iron law -------------------------------------------------------------------------

    @Test
    fun `no evidence at all yields UNKNOWN in every direction and never PASSABLE`() {
        val map = PassabilityEstimator.estimate(PassabilityInput(nowMs = 5_000))
        assertTrue(map.allUnknown)
        Direction.entries.forEach {
            assertEquals(Passability.UNKNOWN, map[it].state)
            assertNull(map[it].evidence, "UNKNOWN must not carry evidence")
            assertNull(map[it].source)
        }
        assertFalse(map.directionsWith(Passability.PASSABLE).isNotEmpty())
    }

    @Test
    fun `unknownAll is the honest default and carries a reason for every direction`() {
        val map = PassabilityMap.unknownAll(1_000, "没有任何证据")
        assertTrue(map.allUnknown)
        Direction.entries.forEach { assertTrue(map[it].reason.isNotBlank()) }
    }

    @Test
    fun `a fresh frame with an empty detection list is still not PASSABLE`() {
        val map = PassabilityEstimator.estimate(PassabilityInput(
            nowMs = 1_050,
            visualFacts = facts(1_000, 3_000, objects = emptyList()),
        ))
        assertTrue(map.allUnknown, "an analysed-but-empty frame proves nothing about passability")
        assertEquals(0, map.directionsWith(Passability.PASSABLE).size)
        assertEquals(0, map.directionsWith(Passability.BLOCKED).size)
    }

    @Test
    fun `PASSABLE cannot be constructed from a camera-2D source`() {
        val error = assertFailsWith<IllegalArgumentException> {
            ClearanceEvidence(PassabilitySource.CAMERA_2D, Direction.CENTER, 1_000, 2_000, 0.9,
                minClearanceM = 3.0, uncertaintyM = 0.1)
        }
        assertTrue(error.message!!.contains("CAMERA_2D"), "actual: ${error.message}")
        assertFalse(PassabilitySource.CAMERA_2D in CLEARANCE_CAPABLE_SOURCES)
    }

    @Test
    fun `a camera-2D detection can only ever flag an obstruction, not clearance`() {
        val map = PassabilityEstimator.estimate(PassabilityInput(
            nowMs = 1_050,
            visualFacts = facts(1_000, 3_000,
                objects = listOf(ObjectFact("chair", .9, box(.4, .4, .6, .99)))),
        ))
        assertEquals(Passability.BLOCKED, map[Direction.CENTER].state)
        assertEquals(PassabilitySource.CAMERA_2D, map[Direction.CENTER].source)
        // The other directions were "not seen" — which must not become PASSABLE.
        assertEquals(Passability.UNKNOWN, map[Direction.LEFT].state)
        assertEquals(Passability.UNKNOWN, map[Direction.RIGHT].state)
    }

    // ---- provenance ---------------------------------------------------------------------------

    @Test
    fun `replay and synthetic sources are reported and never confused with live camera`() {
        val replay = PassabilityEstimator.estimate(PassabilityInput(
            nowMs = 1_050,
            visualFacts = facts(1_000, 3_000, source = VisualFactSource.REPLAY_FIXTURE,
                objects = listOf(ObjectFact("chair", .9, box(.4, .4, .6, .99)))),
        ))
        assertEquals(VisualFactSource.REPLAY_FIXTURE, replay.factSource)
        assertEquals(VisualFactSource.REPLAY_FIXTURE, replay[Direction.CENTER].visualSource)
        assertTrue(replay.notes.any { it.contains("REPLAY_FIXTURE") }, "actual: ${replay.notes}")

        val synthetic = PassabilityEstimator.estimate(PassabilityInput(
            nowMs = 1_050,
            visualFacts = facts(1_000, 3_000, source = VisualFactSource.SYNTHETIC, objects = emptyList()),
        ))
        assertEquals(VisualFactSource.SYNTHETIC, synthetic.factSource)
        assertTrue(synthetic.notes.any { it.contains("SYNTHETIC") }, "actual: ${synthetic.notes}")
    }

    // ---- expiry -------------------------------------------------------------------------------

    @Test
    fun `a PASSABLE verdict expires and degrades to UNKNOWN`() {
        val map = PassabilityEstimator.estimate(PassabilityInput(
            nowMs = 1_000,
            tofByDirection = mapOf(Direction.CENTER to metric(1.4, at = 1_000)),
        ))
        assertEquals(Passability.PASSABLE, map[Direction.CENTER].state)

        val later = map.at(3_000)
        assertEquals(Passability.UNKNOWN, later[Direction.CENTER].state)
        assertNull(later[Direction.CENTER].evidence)
        assertTrue(later[Direction.CENTER].reason.contains("过期"), "actual: ${later[Direction.CENTER].reason}")
    }

    @Test
    fun `a BLOCKED verdict also expires rather than lingering as a stale claim`() {
        val map = PassabilityEstimator.estimate(PassabilityInput(
            nowMs = 1_000,
            tofByDirection = mapOf(Direction.CENTER to metric(0.20, at = 1_000)),
        ))
        assertEquals(Passability.BLOCKED, map[Direction.CENTER].state)
        assertEquals(Passability.UNKNOWN, map.at(5_000)[Direction.CENTER].state)
    }

    @Test
    fun `expired visual facts are dropped and cannot block or clear a direction`() {
        val map = PassabilityEstimator.estimate(PassabilityInput(
            nowMs = 10_000,
            visualFacts = facts(1_000, 3_000, objects = listOf(ObjectFact("chair", .9, box(.4, .4, .6, .99)))),
        ))
        assertTrue(map.allUnknown, "a stale frame must contribute nothing")
        assertTrue(map.notes.any { it.contains("过期") }, "actual: ${map.notes}")
    }

    @Test
    fun `never-observed facts contribute nothing and say so`() {
        val neverObserved = VisualSceneFacts.neverObserved("相机未启动")
        assertEquals(FactFreshness.NEVER_OBSERVED, neverObserved.freshness(10_000))
        val map = PassabilityEstimator.estimate(PassabilityInput(nowMs = 10_000, visualFacts = neverObserved))
        assertTrue(map.allUnknown)
        assertTrue(map.notes.any { it.contains("从未观察") }, "actual: ${map.notes}")
    }

    // ---- calibrated ranging -------------------------------------------------------------------

    @Test
    fun `a calibrated ToF with room produces PASSABLE and a short one produces BLOCKED`() {
        val clear = PassabilityEstimator.estimate(PassabilityInput(
            nowMs = 1_000,
            tofByDirection = mapOf(Direction.CENTER to metric(1.20, uncertainty = 0.05)),
        ))
        assertEquals(Passability.PASSABLE, clear[Direction.CENTER].state)
        assertEquals(PassabilitySource.TOF, clear[Direction.CENTER].source)
        val evidence = clear[Direction.CENTER].evidence
        assertTrue(evidence is ClearanceEvidence)
        assertEquals(1.15, (evidence as ClearanceEvidence).minClearanceM, 1e-9)

        val tight = PassabilityEstimator.estimate(PassabilityInput(
            nowMs = 1_000,
            tofByDirection = mapOf(Direction.CENTER to metric(0.30, uncertainty = 0.05)),
        ))
        assertEquals(Passability.BLOCKED, tight[Direction.CENTER].state)
        assertTrue(tight[Direction.CENTER].evidence is ObstructionEvidence)
    }

    @Test
    fun `the pessimistic end of the uncertainty interval decides, not the point estimate`() {
        // Point estimate is above the threshold but the lower bound is not: must be BLOCKED.
        val map = PassabilityEstimator.estimate(PassabilityInput(
            nowMs = 1_000,
            tofByDirection = mapOf(Direction.CENTER to metric(0.60, uncertainty = 0.30)),
        ))
        assertEquals(Passability.BLOCKED, map[Direction.CENTER].state)
    }

    @Test
    fun `a low-confidence or future-dated sample is ignored`() {
        val lowConfidence = PassabilityEstimator.estimate(PassabilityInput(
            nowMs = 1_000,
            tofByDirection = mapOf(Direction.CENTER to metric(2.0, at = 1_000, confidence = 0.10)),
        ))
        assertTrue(lowConfidence.allUnknown)

        val future = PassabilityEstimator.estimate(PassabilityInput(
            nowMs = 1_000,
            tofByDirection = mapOf(Direction.CENTER to metric(2.0, at = 9_000)),
        ))
        assertTrue(future.allUnknown)
    }

    @Test
    fun `relative depth is explicitly not convertible to clearance`() {
        val map = PassabilityEstimator.estimate(PassabilityInput(
            nowMs = 1_000,
            depthByDirection = mapOf(Direction.CENTER to
                DepthEstimate.relativeOnly(1_000, RelativeDepth(0.42), "单目相对深度")),
        ))
        assertTrue(map.allUnknown, "a dimensionless relative depth can never establish meters")
        assertTrue(map.notes.any { it.contains("相对深度") }, "actual: ${map.notes}")
    }

    @Test
    fun `unavailable depth degrades to UNKNOWN with no invented distance`() {
        val map = PassabilityEstimator.estimate(PassabilityInput(
            nowMs = 1_000,
            depthByDirection = mapOf(Direction.CENTER to DepthEstimate.unavailable(1_000, "无标定")),
        ))
        assertTrue(map.allUnknown)
    }

    @Test
    fun `calibrated depth is used and an UNKNOWN fused range is not`() {
        val calibrated = PassabilityEstimator.estimate(PassabilityInput(
            nowMs = 1_000,
            depthByDirection = mapOf(Direction.CENTER to
                DepthEstimate.calibrated(metric(1.50, source = DistanceSource.MONOCULAR_GROUND_CONTACT))),
        ))
        assertEquals(Passability.PASSABLE, calibrated[Direction.CENTER].state)
        assertEquals(PassabilitySource.DEPTH, calibrated[Direction.CENTER].source)

        val unknownRange = PassabilityEstimator.estimate(PassabilityInput(
            nowMs = 1_000,
            fusedRange = FusedRange(RangeState.UNKNOWN, 1_000, null, emptyList(), emptyList(), "无样本"),
        ))
        assertTrue(unknownRange.allUnknown, "an UNKNOWN fused range must not be read as clearance")
    }

    @Test
    fun `a calibrated fused range only feeds the forward direction`() {
        val map = PassabilityEstimator.estimate(PassabilityInput(
            nowMs = 1_000,
            fusedRange = FusedRange(RangeState.CALIBRATED, 1_000, metric(2.0), listOf(), emptyList(), "单源"),
        ))
        assertEquals(Passability.PASSABLE, map[Direction.CENTER].state)
        assertEquals(Passability.UNKNOWN, map[Direction.LEFT].state)
        assertEquals(Passability.UNKNOWN, map[Direction.RIGHT].state)
    }

    // ---- odometry -----------------------------------------------------------------------------

    @Test
    fun `a clean traversal is weak context, and being blocked during it is obstruction`() {
        val traversed = PassabilityEstimator.estimate(PassabilityInput(
            nowMs = 1_500,
            odometryByDirection = mapOf(Direction.CENTER to TraversalRecord(Direction.CENTER, 1_000, 3_000, 0.40, false, 0.8)),
        ))
        // A drive-through is inferred history, not a measured clearance: UNKNOWN until a
        // depth/ToF source actually measures the gap.
        assertEquals(Passability.UNKNOWN, traversed[Direction.CENTER].state)
        assertNull(traversed[Direction.CENTER].source)

        val blocked = PassabilityEstimator.estimate(PassabilityInput(
            nowMs = 1_500,
            odometryByDirection = mapOf(Direction.CENTER to TraversalRecord(Direction.CENTER, 1_000, 3_000, 0.05, true, 0.8)),
        ))
        assertEquals(Passability.BLOCKED, blocked[Direction.CENTER].state)
    }

    @Test
    fun `odometry traversal is weak evidence and cannot alone make an unknown direction passable`() {
        val map = PassabilityEstimator.estimate(PassabilityInput(
            nowMs = 1_500,
            odometryByDirection = mapOf(Direction.CENTER to
                TraversalRecord(Direction.CENTER, 1_000, 3_000, 0.40, false, 0.8)),
        ))
        assertEquals(
            Passability.UNKNOWN,
            map[Direction.CENTER].state,
            "a clean traversal is inferred, not a measured clearance; it must not upgrade UNKNOWN alone",
        )
        assertNull(map[Direction.CENTER].evidence)
        assertNull(map[Direction.CENTER].source)
        assertTrue(
            map[Direction.CENTER].reason.contains("弱"),
            "the reason must say the traversal is only weak evidence: ${map[Direction.CENTER].reason}",
        )
    }

    @Test
    fun `measured clearance still wins when weak traversal evidence is also present`() {
        val map = PassabilityEstimator.estimate(PassabilityInput(
            nowMs = 1_500,
            tofByDirection = mapOf(Direction.CENTER to metric(2.0, at = 1_000)),
            odometryByDirection = mapOf(Direction.CENTER to
                TraversalRecord(Direction.CENTER, 1_000, 3_000, 0.40, false, 0.8)),
        ))
        assertEquals(Passability.PASSABLE, map[Direction.CENTER].state)
        assertEquals(PassabilitySource.TOF, map[Direction.CENTER].source)
        assertTrue(
            map.directionsWith(Passability.PASSABLE) == listOf(Direction.CENTER),
            "odometry must not add a second passable direction: ${map.summary()}",
        )
    }

    @Test
    fun `an inferred clearance is rejected as a PASSABLE verdict`() {
        assertFailsWith<IllegalArgumentException> {
            DirectionPassability.passable(Direction.CENTER, ClearanceEvidence(
                PassabilitySource.ODOMETRY, Direction.CENTER, 1_000, 2_000, 0.8,
                minClearanceM = 0.4, uncertaintyM = 0.0,
                detail = "里程计通过记录",
                grade = EvidenceGrade.INFERRED,
            ))
        }
    }

    @Test
    fun `odometry cannot be constructed as a measured clearance`() {
        assertFailsWith<IllegalArgumentException> {
            ClearanceEvidence(
                PassabilitySource.ODOMETRY, Direction.CENTER, 1_000, 2_000, 0.8,
                minClearanceM = 0.4, uncertaintyM = 0.0,
                detail = "里程计通过记录",
            )
        }
    }

    @Test
    fun `a traversal too short to be meaningful is not treated as clearance`() {
        val map = PassabilityEstimator.estimate(PassabilityInput(
            nowMs = 1_500,
            odometryByDirection = mapOf(Direction.CENTER to TraversalRecord(Direction.CENTER, 1_000, 3_000, 0.02, false, 0.8)),
        ))
        assertTrue(map.allUnknown)
    }

    @Test
    fun `an expired traversal is ignored`() {
        val map = PassabilityEstimator.estimate(PassabilityInput(
            nowMs = 9_000,
            odometryByDirection = mapOf(Direction.CENTER to TraversalRecord(Direction.CENTER, 1_000, 3_000, 0.40, false, 0.8)),
        ))
        assertTrue(map.allUnknown)
    }

    // ---- precedence and structure -------------------------------------------------------------

    @Test
    fun `obstruction outranks clearance when both are present`() {
        val map = PassabilityEstimator.estimate(PassabilityInput(
            nowMs = 1_000,
            tofByDirection = mapOf(Direction.CENTER to metric(2.0, at = 1_000, confidence = 0.5)),
            visualFacts = facts(1_000, 3_000,
                objects = listOf(ObjectFact("person", .95, box(.4, .2, .6, .99)))),
        ))
        assertEquals(Passability.BLOCKED, map[Direction.CENTER].state,
            "conservative precedence: a possible obstruction beats a measured clearance")
    }

    @Test
    fun `every direction always has a verdict and omitting one is rejected`() {
        assertFailsWith<IllegalArgumentException> {
            PassabilityMap(mapOf(Direction.CENTER to DirectionPassability.unknown(Direction.CENTER, "无证据")), 0)
        }
    }

    @Test
    fun `a verdict cannot be PASSABLE without clearance evidence`() {
        // The only public route to PASSABLE takes ClearanceEvidence, which itself refuses CAMERA_2D.
        val error = assertFailsWith<IllegalArgumentException> {
            DirectionPassability.passable(Direction.CENTER, ClearanceEvidence(
                PassabilitySource.CAMERA_2D, Direction.CENTER, 1_000, 2_000, 0.9, 5.0, 0.0))
        }
        assertTrue(error.message!!.contains("PASSABLE requires measured clearance"), "actual: ${error.message}")
    }

    @Test
    fun `copy cannot fabricate a PASSABLE verdict out of an UNKNOWN one`() {
        val unknown = DirectionPassability.unknown(Direction.CENTER, "无证据")
        // copy() delegates to the primary constructor, so the init gate runs again.
        assertFailsWith<IllegalArgumentException> { unknown.copy(state = Passability.PASSABLE) }
        // A genuine clearance is still accepted, and a 2D-sourced one is still refused at the gate.
        assertFailsWith<IllegalArgumentException> {
            unknown.copy(state = Passability.PASSABLE, evidence = ClearanceEvidence(
                PassabilitySource.CAMERA_2D, Direction.CENTER, 1_000, 2_000, 0.9, 5.0, 0.0),
                confidence = 0.9, observedAtMs = 1_000, validUntilMs = 2_000)
        }
        assertEquals(Passability.UNKNOWN, unknown.state)
    }

    @Test
    fun `copy cannot attach evidence to an UNKNOWN verdict`() {
        val unknown = DirectionPassability.unknown(Direction.LEFT, "无证据")
        assertFailsWith<IllegalArgumentException> {
            unknown.copy(evidence = ObstructionEvidence(PassabilitySource.TOF, Direction.LEFT, 1_000, 2_000, 0.9,
                null, "障碍"))
        }
    }

    @Test
    fun `a map copy that drops a direction is rejected`() {
        val map = PassabilityEstimator.estimate(PassabilityInput(nowMs = 1_000))
        assertFailsWith<IllegalArgumentException> { map.copy(zones = map.zones - Direction.CENTER) }
    }

    @Test
    fun `verdicts carry confidence, timestamp, expiry and source`() {
        val map = PassabilityEstimator.estimate(PassabilityInput(
            nowMs = 1_000,
            tofByDirection = mapOf(Direction.LEFT to metric(1.80, at = 1_000, confidence = 0.7)),
        ))
        val left = map[Direction.LEFT]
        assertEquals(Passability.PASSABLE, left.state)
        assertEquals(0.7, left.confidence, 1e-9)
        assertEquals(1_000, left.observedAtMs)
        assertEquals(2_200, left.validUntilMs)
        assertEquals(PassabilitySource.TOF, left.source)
        assertTrue(left.isFreshAt(1_500))
        assertFalse(left.isFreshAt(2_500))
    }

    @Test
    fun `the summary is human readable and the map exposes its estimate time`() {
        val map = PassabilityEstimator.estimate(PassabilityInput(nowMs = 777))
        assertEquals(777, map.estimatedAtMs)
        assertTrue(map.summary().contains("LEFT=UNKNOWN"), "actual: ${map.summary()}")
        assertNotNull(map.notes)
    }
}
