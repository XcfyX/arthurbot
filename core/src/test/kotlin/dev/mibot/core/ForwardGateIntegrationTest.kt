package dev.mibot.core

import dev.mibot.core.body.BodyService
import dev.mibot.core.events.EventJournal
import dev.mibot.core.perception.ClearanceSource
import dev.mibot.core.perception.DepthRange
import dev.mibot.core.perception.ForwardClearance
import dev.mibot.core.perception.ForwardGate
import dev.mibot.core.skills.Skill
import dev.mibot.core.skills.SkillExecutor
import dev.mibot.core.skills.SkillGuard
import dev.mibot.core.skills.SkillGuardContext
import dev.mibot.core.state.*
import dev.mibot.core.voice.SilentSpeechOutput
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The software demo Bridge#111 asked for: the real `SkillExecutor` forward gate, driven by a
 * **SOFTWARE_SIM** clearance, with a body that moves nothing.
 *
 * This proves the wiring end to end without a sensor and without touching hardware:
 *
 *     ForwardClearance(SOFTWARE_SIM) -> PerceptionInfo -> ForwardGate -> SkillExecutor -> BLOCKED/允许
 *
 * The simulated numbers are labelled as simulated in every line the operator sees, and the same
 * simulated clearance is refused the moment the body is USB.
 */
class ForwardGateIntegrationTest {

    private class FakeBody(private val snapshot: () -> BodyInfo) : BodyService {
        private val backing = MutableStateFlow(BodyInfo())
        override val state: StateFlow<BodyInfo> = object : StateFlow<BodyInfo> by backing {
            override val value get() = snapshot()
        }
        override val isSimulated get() = snapshot().bodyType == BodyType.MOCK
        var moves = 0
        var rotations = 0
        override suspend fun connect() {}
        override fun disconnect() {}
        override fun stop() {}
        override fun emergencyStop() {}
        override suspend fun move(distanceM: Double, speedMps: Double): ActionResult { moves++; return ActionResult.SUCCESS }
        override suspend fun rotate(angleRad: Double): ActionResult { rotations++; return ActionResult.SUCCESS }
    }

    private val t0 = 1_000L

    private fun store() = WorldStateStore(WorldState(system = SystemInfo(SystemState.READY),
        body = BodyInfo(bodyConnected = true, bodyType = BodyType.MOCK)))

    private fun executor(w: WorldStateStore, body: BodyService, clock: () -> Long) =
        SkillExecutor(w, body, SilentSpeechOutput(), EventJournal(), clock)

    private fun publish(w: WorldStateStore, clearance: ForwardClearance) = w.observe(clearance)

    /** The caller's guard context: a deadline fixed at that caller's entry instant plus 15 s. */
    private fun guard(entryMs: Long, epoch: Long = 0) = SkillGuard { SkillGuardContext(epoch, epoch, entryMs + 15_000) }

    @Test fun simulatedFarClearanceLetsTheMockBodyWalkThroughTheSameGate() = runTest {
        val w = store()
        publish(w, ForwardClearance.simulated(DepthRange.Band.FAR, t0, demoDistanceM = 2.0))
        val body = FakeBody { w.value.body }
        val result = executor(w, body, { t0 }).execute(Skill.Move(.2, .1), guard(t0))
        assertEquals(ActionResult.SUCCESS, result.result, result.detail)
        assertEquals(1, body.moves)
        // The operator line says simulated, and never claims a measurement.
        val line = ForwardGate.describe(w.value.perception.forwardClearance, t0)
        assertTrue(line.contains("SOFTWARE_SIM") && line.contains("（模拟）"), line)
    }

    @Test fun simulatedNearClearanceBlocksBeforeTheBodyIsTouched() = runTest {
        val w = store()
        publish(w, ForwardClearance.simulated(DepthRange.Band.NEAR, t0, demoDistanceM = .25))
        val body = FakeBody { w.value.body }
        val result = executor(w, body, { t0 }).execute(Skill.Move(.2, .1), guard(t0))
        assertEquals(ActionResult.BLOCKED, result.result)
        assertEquals(0, body.moves, "the gate must refuse before any body call")
        assertTrue(result.detail.contains("前方过近"), result.detail)
    }

    @Test fun staleSimulatedClearanceBlocksAndReversingStaysAllowed() = runTest {
        val w = store()
        publish(w, ForwardClearance.simulated(DepthRange.Band.FAR, t0, demoDistanceM = 2.0))
        val body = FakeBody { w.value.body }
        // 3 s later the clearance has expired; the same command that passed above now refuses.
        val late = executor(w, body, { t0 + 3_000 })
        assertEquals(ActionResult.BLOCKED, late.execute(Skill.Move(.2, .1), guard(t0 + 3_000)).result)
        assertEquals(0, body.moves)

        // Backing away is never gated by forward clearance.
        assertEquals(ActionResult.SUCCESS, late.execute(Skill.Move(-.2, .1), guard(t0 + 3_000)).result)
        assertEquals(1, body.moves)
    }

    @Test fun simulatedClearanceCannotDriveAUsbBody() = runTest {
        val w = store()
        publish(w, ForwardClearance.simulated(DepthRange.Band.FAR, t0, demoDistanceM = 2.0))
        val usb = BodyInfo(bodyConnected = true, bodyType = BodyType.USB, pose = Pose(simulated = false))
        w.update { it.copy(body = usb) }
        val body = FakeBody { usb }
        val result = executor(w, body, { t0 }).execute(Skill.Move(.2, .1), guard(t0))
        assertEquals(ActionResult.BLOCKED, result.result)
        assertEquals(0, body.moves)
        assertTrue(result.detail.contains("SOFTWARE_SIM"), result.detail)
    }

    @Test fun rotationIsNotGatedByForwardClearance() = runTest {
        val w = store()
        publish(w, ForwardClearance.simulated(DepthRange.Band.NEAR, t0, demoDistanceM = .2))
        val body = FakeBody { w.value.body }
        assertEquals(ActionResult.SUCCESS, executor(w, body, { t0 }).execute(Skill.Rotate(.2), guard(t0)).result)
        assertEquals(1, body.rotations)
    }

    @Test fun observingAnOlderClearanceDoesNotOverwriteANewerOne() {
        val w = store()
        publish(w, ForwardClearance.simulated(DepthRange.Band.FAR, t0 + 500, demoDistanceM = 2.0))
        publish(w, ForwardClearance.simulated(DepthRange.Band.NEAR, t0, demoDistanceM = .2))
        assertEquals(DepthRange.Band.FAR, w.value.perception.forwardClearance?.band,
            "a late-arriving stale clearance must not replace a newer one")
    }

    @Test fun monocular2dPublishingLeavesTheRobotWithoutAMetreClaim() = runTest {
        val w = store()
        // A 2D detector may publish "I see something" but no range. The console must say so, and a real
        // body must be refused; the mock body is not blocked because nothing physical moves.
        publish(w, ForwardClearance.monocular2d(t0))
        val line = ForwardGate.describe(w.value.perception.forwardClearance, t0)
        assertTrue(line.contains("未知") && line.contains("单目2D"), line)
        assertTrue(line.contains("单目未标定"), line)
        assertTrue(!line.contains(" m"), "no metre claim from a 2D detector: $line")

        val usb = BodyInfo(bodyConnected = true, bodyType = BodyType.USB, pose = Pose(simulated = false))
        w.update { it.copy(body = usb) }
        val body = FakeBody { usb }
        val result = executor(w, body, { t0 }).execute(Skill.Move(.2, .1), guard(t0))
        assertEquals(ActionResult.BLOCKED, result.result)
        assertEquals(0, body.moves)
        assertTrue(result.detail.contains("单目未标定"), result.detail)
    }

    @Test fun realBodyWithoutAnyClearanceRefusesForwardThroughTheExecutor() = runTest {
        val w = store()
        val usb = BodyInfo(bodyConnected = true, bodyType = BodyType.USB, pose = Pose(simulated = false))
        w.update { it.copy(body = usb) }
        val body = FakeBody { usb }
        val result = executor(w, body, { t0 }).execute(Skill.Move(.2, .1), guard(t0))
        assertEquals(ActionResult.BLOCKED, result.result)
        assertEquals(0, body.moves)
        assertTrue(result.detail.contains("未配置深度来源"), result.detail)
    }
}
