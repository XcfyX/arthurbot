package dev.mibot.core

import dev.mibot.core.behavior.RobotRuntime
import dev.mibot.core.body.BodyService
import dev.mibot.core.body.MockBodyService
import dev.mibot.core.state.*
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * A real chassis body: `stop()` works locally, but a confirmed standstill must come from the
 * transport's ACK, not from this class. It deliberately reports `BodyType.USB`, i.e. not MOCK.
 */
private class AckDependentBody : BodyService {
    override val state = MutableStateFlow(BodyInfo(bodyType = BodyType.USB, bodyConnected = true))
    override val isSimulated: Boolean = false
    var stopCalls = 0; private set
    var emergencyCalls = 0; private set
    override suspend fun connect() {}
    override fun disconnect() { stop() }
    override fun stop() { stopCalls++; state.update { it.copy(motionState = BodyState.STOPPED) } }
    override fun emergencyStop() { emergencyCalls++; stop() }
    override suspend fun move(distanceM: Double, speedMps: Double) = ActionResult.BLOCKED
    override suspend fun rotate(angleRad: Double) = ActionResult.BLOCKED
}

@OptIn(ExperimentalCoroutinesApi::class)
class RuntimeExternalStopConfirmTest {
    private fun TestScope.runtimeWith(body: BodyService, type: BodyType = BodyType.USB): RobotRuntime {
        val world = WorldStateStore(WorldState(system = SystemInfo(SystemState.READY),
            body = BodyInfo(bodyType = type, bodyConnected = true)))
        return RobotRuntime(backgroundScope, world, body, monotonicMs = { 0L }).also { it.start() }
    }

    @Test fun realBodyStopStaysUnconfirmedUntilTheMatchingEpochAckArrives() = runTest {
        val body = AckDependentBody()
        val robot = runtimeWith(body)
        runCurrent()
        robot.stop()
        val epoch = robot.world.value.safety.motionEpoch
        assertFalse(robot.world.value.safety.stopConfirmed,
            "a real body's local stop() must not confirm itself (2A)")
        assertFalse(robot.confirmExternalStop(epoch - 1), "a stale epoch must not confirm")
        assertFalse(robot.world.value.safety.stopConfirmed)
        assertTrue(robot.confirmExternalStop(epoch))
        assertTrue(robot.world.value.safety.stopConfirmed)
        // Confirmation is evidence of standstill only; it must not cut, ARM or clear the latch.
        assertEquals(1, body.stopCalls)
        assertEquals(0, body.emergencyCalls)
        assertTrue(robot.world.value.safety.motionStopLatch, "confirmExternalStop must not clear the STOP latch")
        robot.close()
    }

    @Test fun mockBodyKeepsItsExistingSynchronousConfirmation() = runTest {
        val body = MockBodyService(monotonicMs = { 0L }, isSimulated = true)
        val robot = runtimeWith(body, BodyType.MOCK)
        runCurrent()
        robot.stop()
        assertTrue(robot.world.value.safety.stopConfirmed, "the MOCK body's synchronous confirmation is unchanged")
        robot.close()
    }

    @Test fun confirmingARealEmergencyStopDoesNotClearEmergencyOrLatch() = runTest {
        val body = AckDependentBody()
        val robot = runtimeWith(body)
        runCurrent()
        robot.stop(emergency = true)
        val epoch = robot.world.value.safety.motionEpoch
        assertEquals(SystemState.EMERGENCY, robot.world.value.system.runtimeState)
        assertFalse(robot.world.value.safety.stopConfirmed)
        assertTrue(robot.confirmExternalStop(epoch))
        assertTrue(robot.world.value.safety.stopConfirmed)
        assertEquals(SystemState.EMERGENCY, robot.world.value.system.runtimeState,
            "a STOP ACK is not an emergency release")
        assertTrue(robot.world.value.safety.motionStopLatch)
        robot.close()
    }

    @Test fun externalEmergencyClearNeedsLatchClearEvidenceAndMatchingEpochAndNeverArms() = runTest {
        val body = AckDependentBody()
        val robot = runtimeWith(body)
        runCurrent()
        robot.stop(emergency = true)
        val epoch = robot.world.value.safety.motionEpoch
        assertEquals(SystemState.EMERGENCY, robot.world.value.system.runtimeState)
        assertFalse(robot.confirmExternalEmergencyClear(epoch - 1), "a stale epoch must not clear EMERGENCY")
        assertEquals(SystemState.EMERGENCY, robot.world.value.system.runtimeState)
        assertTrue(robot.confirmExternalEmergencyClear(epoch))
        assertEquals(SystemState.READY, robot.world.value.system.runtimeState)
        assertTrue(robot.world.value.safety.stopConfirmed, "the same evidence proves standstill for the press gate")
        assertTrue(robot.world.value.safety.motionStopLatch,
            "clearing EMERGENCY must not clear the STOP latch, ARM or replay a goal")
        assertEquals(1, body.emergencyCalls, "no further stop/ARM-side effect may be produced by an acknowledgment")
        assertEquals(1, body.stopCalls)
        robot.close()
    }

    @Test fun externalEmergencyClearIsRefusedWhenTheBodyIsNotStandingStill() = runTest {
        val body = AckDependentBody()
        val robot = runtimeWith(body)
        runCurrent()
        robot.stop(emergency = true)
        val epoch = robot.world.value.safety.motionEpoch
        body.state.update { it.copy(motionState = BodyState.MOVING) }
        robot.world.update { it.copy(body = body.state.value) }
        assertFalse(robot.confirmExternalEmergencyClear(epoch))
        assertEquals(SystemState.EMERGENCY, robot.world.value.system.runtimeState)
        robot.close()
    }
}
