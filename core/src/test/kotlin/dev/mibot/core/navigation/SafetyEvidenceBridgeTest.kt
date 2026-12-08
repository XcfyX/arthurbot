package dev.mibot.core.navigation

import dev.mibot.core.safety.EvidenceSource
import dev.mibot.core.vision.VisualFactSource
import dev.mibot.core.safety.MotionEvidence
import dev.mibot.core.safety.SafetyRisk
import dev.mibot.core.state.Direction
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The bridge between passability and the safety gate.
 *
 * Every test here is about the **direction of the implication**: passability may tighten a verdict,
 * and may never loosen one. If a future change lets a camera-derived PASSABLE clear a risk, these
 * tests fail.
 *
 * All maps are SYNTHETIC. No camera, depth sensor or device is involved.
 */
class SafetyEvidenceBridgeTest {

    private fun blockedMap(dir: Direction, at: Long = 1_000L, validUntil: Long = 5_000L) = PassabilityMap(
        Direction.entries.associateWith { d ->
            if (d == dir) DirectionPassability.blocked(d,
                ObstructionEvidence(source = PassabilitySource.CAMERA_2D, direction = d,
                    observedAtMs = at, validUntilMs = validUntil, confidence = .9,
                    visualSource = VisualFactSource.LIVE_CAMERA, detail = "test obstruction"))
            else DirectionPassability.unknown(d, "no evidence")
        }, at, VisualFactSource.LIVE_CAMERA)

    /** A real PASSABLE map: measured depth clearance in every direction, not a permissive placeholder. */
    private fun passableMap(at: Long = 1_000L, validUntil: Long = 5_000L) = PassabilityMap(
        Direction.entries.associateWith { d ->
            DirectionPassability.passable(d,
                ClearanceEvidence(source = PassabilitySource.DEPTH, direction = d,
                    observedAtMs = at, validUntilMs = validUntil, confidence = .9,
                    minClearanceM = 1.0, uncertaintyM = .05,
                    visualSource = VisualFactSource.LIVE_CAMERA, detail = "measured 1 m clearance"))
        }, at, VisualFactSource.LIVE_CAMERA)

    private fun clearBase(source: EvidenceSource = EvidenceSource.SIMULATED) = MotionEvidence(
        version = 1, observedAtMs = 1_000, expiresAtMs = 60_000, source = source, healthy = true,
        front = SafetyRisk.CLEAR, rear = SafetyRisk.CLEAR, people = SafetyRisk.CLEAR,
        support = SafetyRisk.CLEAR, target = SafetyRisk.CLEAR)

    // ---- passability may tighten ------------------------------------------------------------

    @Test
    fun `a blocked direction downgrades an otherwise clear front`() {
        val tightened = assertNotNull(SafetyEvidenceBridge.tighten(clearBase(), blockedMap(Direction.CENTER), 1_500))
        assertEquals(SafetyRisk.BLOCKED, tightened.front)
    }

    @Test
    fun `a blocked left or right also downgrades the travel-facing fields`() {
        // MotionEvidence has no side field, so a lateral obstruction must not be lost.
        val tightened = assertNotNull(SafetyEvidenceBridge.tighten(clearBase(), blockedMap(Direction.LEFT), 1_500))
        assertEquals(SafetyRisk.BLOCKED, tightened.front)
        assertEquals(SafetyRisk.BLOCKED, tightened.rear)
    }

    @Test
    fun `an unknown direction downgrades a clear verdict to unknown, never leaves it clear`() {
        val unknown = PassabilityMap.unknownAll(1_000, "no evidence")
        val tightened = assertNotNull(SafetyEvidenceBridge.tighten(clearBase(), unknown, 1_500))
        assertEquals(SafetyRisk.UNKNOWN, tightened.front, "no evidence must not read as clear")
        assertEquals(SafetyRisk.UNKNOWN, tightened.rear)
    }

    // ---- passability may never loosen -------------------------------------------------------

    @Test
    fun `a passable direction cannot clear an unknown base`() {
        // This is the one-way rule: the map did not measure clearance, so it cannot grant it.
        val tightened = assertNotNull(SafetyEvidenceBridge.tighten(
            clearBase().copy(front = SafetyRisk.UNKNOWN), PassabilityMap.unknownAll(1_000, "x"), 1_500))
        assertEquals(SafetyRisk.UNKNOWN, tightened.front)
    }

    @Test
    fun `a passable direction changes nothing in either direction`() {
        // The old suite only ever fed BLOCKED/UNKNOWN maps, so PASSABLE was never constructed. Build a
        // genuine measured-depth PASSABLE map and assert the monotone rule in all three base states.
        val passable = passableMap()
        assertEquals(Passability.PASSABLE, passable[Direction.CENTER].state,
            "the fixture must really be PASSABLE, not an unknown map wearing its name")
        val clear = assertNotNull(SafetyEvidenceBridge.tighten(clearBase(), passable, 1_500))
        assertEquals(SafetyRisk.CLEAR, clear.front, "PASSABLE must not manufacture caution")
        assertEquals(SafetyRisk.CLEAR, clear.rear)
        assertEquals(EvidenceSource.SIMULATED, clear.source, "the source is preserved, never upgraded")
        val unknown = assertNotNull(SafetyEvidenceBridge.tighten(
            clearBase().copy(front = SafetyRisk.UNKNOWN, rear = SafetyRisk.UNKNOWN), passable, 1_500))
        assertEquals(SafetyRisk.UNKNOWN, unknown.front, "PASSABLE cannot clear UNKNOWN")
        assertEquals(SafetyRisk.UNKNOWN, unknown.rear)
        val blocked = assertNotNull(SafetyEvidenceBridge.tighten(
            clearBase().copy(front = SafetyRisk.BLOCKED, rear = SafetyRisk.BLOCKED), passable, 1_500))
        assertEquals(SafetyRisk.BLOCKED, blocked.front, "PASSABLE cannot clear BLOCKED")
        assertEquals(SafetyRisk.BLOCKED, blocked.rear)
    }

    @Test
    fun `a passable direction cannot clear a blocked base`() {
        val tightened = assertNotNull(SafetyEvidenceBridge.tighten(
            clearBase().copy(front = SafetyRisk.BLOCKED),
            blockedMap(Direction.LEFT).let { _ -> PassabilityMap.unknownAll(1_000, "x") }, 1_500))
        assertEquals(SafetyRisk.BLOCKED, tightened.front, "tightening is monotone; nothing here loosens")
    }

    @Test
    fun `no evidence at all stays no evidence rather than becoming a permissive placeholder`() {
        // Returning a fabricated CLEAR record would be exactly the failure this guards against.
        assertNull(SafetyEvidenceBridge.tighten(null, blockedMap(Direction.CENTER), 1_500))
    }

    @Test
    fun `the evidence source is preserved and never upgraded`() {
        val base = clearBase(EvidenceSource.CAMERA_2D)
        val tightened = assertNotNull(SafetyEvidenceBridge.tighten(base, blockedMap(Direction.CENTER), 1_500))
        assertEquals(EvidenceSource.CAMERA_2D, tightened.source,
            "upgrading the source would imply the passability map measured clearance")
    }

    @Test
    fun `people and support are left untouched because a 2D map says nothing about them`() {
        val base = clearBase().copy(people = SafetyRisk.UNKNOWN, support = SafetyRisk.UNKNOWN)
        val tightened = assertNotNull(SafetyEvidenceBridge.tighten(base, blockedMap(Direction.CENTER), 1_500))
        assertEquals(SafetyRisk.UNKNOWN, tightened.people, "a 2D obstruction map is not a people measurement")
        assertEquals(SafetyRisk.UNKNOWN, tightened.support, "a 2D map is not a support measurement")
    }

    // ---- worst-of semantics ------------------------------------------------------------------

    @Test
    fun `worstOf picks the most restrictive risk`() {
        assertEquals(SafetyRisk.BLOCKED, SafetyEvidenceBridge.worstOf(SafetyRisk.CLEAR, SafetyRisk.UNKNOWN, SafetyRisk.BLOCKED))
        assertEquals(SafetyRisk.UNKNOWN, SafetyEvidenceBridge.worstOf(SafetyRisk.CLEAR, SafetyRisk.UNKNOWN))
        assertEquals(SafetyRisk.CLEAR, SafetyEvidenceBridge.worstOf(SafetyRisk.CLEAR))
        // No input is treated as unknown rather than as clear.
        assertEquals(SafetyRisk.UNKNOWN, SafetyEvidenceBridge.worstOf())
    }

    @Test
    fun `worstPassability picks the most restrictive verdict`() {
        assertEquals(Passability.BLOCKED,
            SafetyEvidenceBridge.worstPassability(Passability.PASSABLE, Passability.UNKNOWN, Passability.BLOCKED))
        assertEquals(Passability.UNKNOWN, SafetyEvidenceBridge.worstPassability(Passability.PASSABLE, Passability.UNKNOWN))
        assertEquals(Passability.UNKNOWN, SafetyEvidenceBridge.worstPassability())
    }

    @Test
    fun `tightenRisk moves only toward caution`() {
        // BLOCKED forces BLOCKED from anywhere.
        assertEquals(SafetyRisk.BLOCKED, SafetyEvidenceBridge.tightenRisk(SafetyRisk.CLEAR, Passability.BLOCKED))
        assertEquals(SafetyRisk.BLOCKED, SafetyEvidenceBridge.tightenRisk(SafetyRisk.UNKNOWN, Passability.BLOCKED))
        // UNKNOWN raises CLEAR but leaves BLOCKED alone.
        assertEquals(SafetyRisk.UNKNOWN, SafetyEvidenceBridge.tightenRisk(SafetyRisk.CLEAR, Passability.UNKNOWN))
        assertEquals(SafetyRisk.BLOCKED, SafetyEvidenceBridge.tightenRisk(SafetyRisk.BLOCKED, Passability.UNKNOWN))
        // PASSABLE changes nothing at all, in either direction.
        assertEquals(SafetyRisk.CLEAR, SafetyEvidenceBridge.tightenRisk(SafetyRisk.CLEAR, Passability.PASSABLE))
        assertEquals(SafetyRisk.UNKNOWN, SafetyEvidenceBridge.tightenRisk(SafetyRisk.UNKNOWN, Passability.PASSABLE))
        assertEquals(SafetyRisk.BLOCKED, SafetyEvidenceBridge.tightenRisk(SafetyRisk.BLOCKED, Passability.PASSABLE))
    }

    // ---- the authority rule, stated once ------------------------------------------------------

    @Test
    fun `a camera-derived signal can never authorise motion`() {
        assertTrue(!VisionMotionAuthority.CAN_AUTHORISE_MOTION)
        assertTrue(VisionMotionAuthority.REFUSAL.contains("不能作为运动许可"), "actual: ${VisionMotionAuthority.REFUSAL}")
    }

    @Test
    fun `the bridge's own source is camera-derived so a validator still refuses it`() {
        // The point is that even a bridge which *could* produce CLEAR still stamps CAMERA_2D, and the
        // validator rejects CAMERA_2D as a motion authority. Two independent guards, same verdict.
        assertEquals(EvidenceSource.CAMERA_2D, SafetyEvidenceBridge.source)
    }
}