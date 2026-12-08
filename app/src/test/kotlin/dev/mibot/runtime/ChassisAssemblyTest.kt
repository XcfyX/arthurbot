package dev.mibot.runtime

import dev.mibot.core.body.BodyService
import dev.mibot.core.body.EspBodyService
import dev.mibot.core.body.EspBodyFrame
import dev.mibot.core.body.EspBodyTransport
import dev.mibot.core.body.StopReason
import dev.mibot.core.motion.CountGoalBodyService
import dev.mibot.core.motion.CountGoalIdentity
import dev.mibot.core.motion.NativeFiniteGoalSink
import dev.mibot.core.motion.NativeGoalResult
import dev.mibot.core.motion.NativeGoalTicket
import dev.mibot.core.motion.SimulatedCountGoalEndpoint
import dev.mibot.core.state.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

/**
 * Production assembly and navigation-start rules for the chassis.
 *
 * All bodies here are fakes: this pins which implementations production may build and when a
 * navigation start may clear an emergency latch. It is not device evidence.
 */
class ChassisAssemblyTest {
    private val identity = CountGoalIdentity(boot = 7, session = 3, epoch = 5)

    private class RecordingSink : NativeFiniteGoalSink {
        override val boot: Long = 7L
        override suspend fun submit(command: String): NativeGoalTicket? = null
        override suspend fun result(ticket: NativeGoalTicket): NativeGoalResult = NativeGoalResult.Unknown("unused")
        override fun stop() = Unit
    }

    /** Real chassis fake that owns its own latch; a navigation start must never clear it. */
    private class LatchedRealBody : BodyService {
        override val state = MutableStateFlow(
            BodyInfo(bodyConnected = true, bodyType = BodyType.USB, pose = Pose(simulated = false)),
        )
        override val isSimulated: Boolean = false
        var latch = true
        var ackCalls = 0
        override suspend fun connect() = Unit
        override fun disconnect() = Unit
        override fun stop() = Unit
        override fun emergencyStop() = Unit
        override suspend fun sendEmergencyStop(reason: StopReason) = dev.mibot.core.body.StopAck(reason, true)
        override suspend fun acknowledgeEmergency(): Result<Unit> {
            ackCalls++
            return Result.failure(UnsupportedOperationException("REAL_CHASSIS_ESTOP_RELEASE_REQUIRES_DEVICE"))
        }
        override suspend fun move(distanceM: Double, speedMps: Double) = ActionResult.BLOCKED
        override suspend fun rotate(angleRad: Double) = ActionResult.BLOCKED
    }

    @Test
    fun navigation_start_cannot_clear_real_estop_latch() = runTest {
        val body = LatchedRealBody()
        var cleared = 0
        val confirmed = ChassisNavigationStart.confirmStart(body) {
            cleared++
            body.latch = false
            true
        }
        assertFalse("a real chassis is not cleared by a navigation start", confirmed)
        assertEquals("the clear action must not even run", 0, cleared)
        assertTrue("the real latch stays set", body.latch)
        assertEquals(0, body.ackCalls)
    }

    @Test
    fun simulatedBodyStillClearsThroughNavigationStart() = runTest {
        val body = SimulatedCountGoalBodyServiceForTest()
        assertTrue(ChassisNavigationStart.mayClearEmergency(body))
        assertTrue(ChassisNavigationStart.confirmStart(body) { true })
    }

    @Test
    fun production_factory_rejects_countgoal_real_sink() {
        val sink = RecordingSink()
        val countGoal = CountGoalBodyService(
            endpoint = SimulatedCountGoalEndpoint(identity),
            identity = identity,
            nativeSink = sink,
        )
        val failure = runCatching {
            ProductionBodyAssembly.create(
                mode = BodyAssemblyMode.REAL_ESP,
                monotonicMs = { 0L },
                realEspBody = { countGoal },
            )
        }.exceptionOrNull()
        assertNotNull(failure)
        assertTrue(failure!!.message.orEmpty().contains("COUNT_GOAL_BODY_WITH_NATIVE_SINK_IN_PRODUCTION"))
        assertTrue(countGoal.nativeSinkBound)
    }

    /**
     * 覆盖「REAL_ESP 装配不要求预先配置 endpoint」：这里只给工厂一个 EspBodyService + FakeTransport，
     * 没有任何已配对地址/端点参数，工厂照样构建实车本体；解析地址是 transport 自己的事。
     * 同一例也钉住“显式 SIMULATED 时绝不构建实车路径”。
     */
    @Test
    fun production_factory_acceptsEspBodyOnRealModeAndSimulatedOnExplicitSim() = runTest {
        val real = EspBodyService(FakeTransport(), CoroutineScope(backgroundScope.coroutineContext),
            { 0L }, isSimulated = false)
        val realAssembly = ProductionBodyAssembly.create(
            mode = BodyAssemblyMode.REAL_ESP,
            monotonicMs = { 0L },
            realEspBody = { real },
        )
        assertSame(real, realAssembly)
        assertFalse(realAssembly.isSimulated)

        val simulated = ProductionBodyAssembly.create(
            mode = BodyAssemblyMode.SIMULATED,
            monotonicMs = { 0L },
            realEspBody = { error("must not build a real body when simulation is explicit") },
        )
        assertTrue(simulated.isSimulated)
    }

    private class FakeTransport : EspBodyTransport {
        override val frames = MutableStateFlow<EspBodyFrame?>(null)
        override suspend fun connect(): Long = 0
        override fun stop() = Unit
        override fun disconnect() = Unit
    }

    /** A simulated body over the real CountGoal implementation, used only to test the gate. */
    private class SimulatedCountGoalBodyServiceForTest : BodyService by CountGoalBodyService(
        endpoint = SimulatedCountGoalEndpoint(CountGoalIdentity(7, 3, 5), clock = { 0L }),
        identity = CountGoalIdentity(7, 3, 5),
        clock = { 0L },
    )
}
