package dev.mibot.core

import dev.mibot.core.behavior.RobotRuntime
import dev.mibot.core.body.*
import dev.mibot.core.motion.NativeFiniteGoalSink
import dev.mibot.core.motion.NativeGoalResult
import dev.mibot.core.motion.NativeGoalTicket
import dev.mibot.core.state.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

/**
 * The real-chassis contract B1.
 *
 * Everything here is a fake body/transport: it pins wiring, not device behaviour. A passing test is
 * never evidence that a physical chassis stopped or acknowledged anything.
 */
class BodyChassisContractTest {

    /** Records the STOP/ESTOP frames a finite-goal sink was asked to emit. */
    private class RecordingNativeSink : NativeFiniteGoalSink {
        override val boot: Long? = 71L
        val frames = mutableListOf<String>()
        override suspend fun submit(command: String): NativeGoalTicket? = null
        override suspend fun result(ticket: NativeGoalTicket): NativeGoalResult = NativeGoalResult.Unknown("unused")
        override fun stop() { frames += "STOP" }
        override fun emergencyStop() { frames += "ESTOP" }
    }

    private class FakeEspTransport : EspBodyTransport {
        override val frames = MutableStateFlow<EspBodyFrame?>(null)
        override suspend fun connect(): Long {
            frames.value = EspBodyFrame(7, 71, 1000, true, false, List(4) { 0 }, List(4) { 0 })
            return 7
        }
        override fun stop() = Unit
        override fun disconnect() = Unit
    }

    /** A non-simulated body: its emergency acknowledgement must be reached through the interface. */
    private class RealFakeBody : BodyService {
        override val state = MutableStateFlow(
            BodyInfo(bodyConnected = true, bodyType = BodyType.USB, pose = Pose(simulated = false)),
        )
        override val isSimulated: Boolean = false
        var acknowledgements = 0
        override suspend fun connect() = Unit
        override fun disconnect() = Unit
        override fun stop() = Unit
        override fun emergencyStop() = Unit
        override suspend fun acknowledgeEmergency(): Result<Unit> {
            acknowledgements++
            return Result.success(Unit)
        }
        override suspend fun move(distanceM: Double, speedMps: Double) = ActionResult.BLOCKED
        override suspend fun rotate(angleRad: Double) = ActionResult.BLOCKED
    }

    @Test
    fun stop_and_estop_must_emit_frame_to_native_sink() = runTest {
        val sink = RecordingNativeSink()
        val body = EspBodyService(FakeEspTransport(), CoroutineScope(backgroundScope.coroutineContext),
            { 1000 }, isSimulated = false, nativeSink = sink)
        val runtime = RobotRuntime(backgroundScope, WorldStateStore(), body, monotonicMs = { testScheduler.currentTime })
        runtime.stop()
        runtime.stop(emergency = true)
        assertEquals(listOf("STOP", "ESTOP"), sink.frames)
    }

    @Test
    fun real_chassis_pose_must_not_be_marked_simulated() = runTest {
        val body = EspBodyService(FakeEspTransport(), CoroutineScope(backgroundScope.coroutineContext),
            { 1000 }, isSimulated = false)
        body.connect()
        delay(80)
        assertFalse("a real chassis pose must not carry the simulated label", body.state.value.pose.simulated)
        assertFalse(body.isSimulated)
        assertEquals("esp.telemetry:boot=71:session=7", body.state.value.pose.source)
    }

    @Test
    fun acknowledge_emergency_delegates_to_body_interface() = runTest {
        val body = RealFakeBody()
        val runtime = RobotRuntime(backgroundScope, WorldStateStore(), body, monotonicMs = { testScheduler.currentTime })
        runtime.stop(emergency = true)
        runCurrent()
        assertEquals(SystemState.EMERGENCY, runtime.world.value.system.runtimeState)
        assertTrue(runtime.acknowledgeEmergency())
        assertEquals("the interface method must actually be invoked, never skipped by a cast", 1, body.acknowledgements)
        assertEquals(SystemState.READY, runtime.world.value.system.runtimeState)
    }
}
