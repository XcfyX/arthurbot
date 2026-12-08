package dev.mibot.core

import dev.mibot.core.body.*
import dev.mibot.core.state.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.*
import org.junit.Test

class EspBodyServiceTest {
    private class Fake : EspBodyTransport {
        override val frames = MutableStateFlow<EspBodyFrame?>(null)
        var stops = 0; var disconnects = 0; var emergencyStops = 0
        var throwStop = false
        var connecting: CompletableDeferred<Unit>? = null
        override suspend fun connect(): Long {
            connecting?.await()
            frames.value = EspBodyFrame(7, 1, nowMs(), true, false, List(4) { 0 }, List(4) { 0 })
            return 7
        }
        var nowMs: () -> Long = { 1000 }
        override fun stop() { stops++; if (throwStop) error("Transport failed") }
        override fun emergencyStop() { emergencyStops++ }
        override fun disconnect() { disconnects++ }
    }
    @Test fun realLinkNeverAuthorizesUncalibratedDistanceOrAckCompletion() = runBlocking {
        val fake = Fake(); val body = EspBodyService(fake, this, { 1000 }, isSimulated = false)
        try {
            body.connect(); assertTrue(body.state.value.bodyConnected)
            // A real chassis is stopped on the wire as part of taking the session, not only in local
            // fields: without this STOP the body would report "connected" while the motors still turn.
            assertTrue("the initial STOP must reach the transport", fake.stops >= 1)
            assertFalse(body.state.value.pose.simulated)
            assertEquals(BodyType.USB, body.state.value.bodyType)
            assertEquals(ActionResult.BLOCKED, body.move(1.0, .1)); assertEquals(ActionResult.BLOCKED, body.rotate(1.0))
            assertEquals(EspExecution.STOP_REQUESTED, body.execution.value)
            fake.frames.value = fake.frames.value!!.copy(stopAcknowledged = true)
            delay(80); assertEquals(EspExecution.STOP_ACKNOWLEDGED, body.execution.value)
        } finally { body.close() }
    }
    @Test fun stopAndEmergencyStopUseTheTransportAndDisconnectCutsTheWire() = runBlocking {
        val fake = Fake(); val body = EspBodyService(fake, this, { 1000 }, isSimulated = false)
        try {
            body.connect(); val stopsAfterConnect = fake.stops
            body.stop()
            assertEquals(EspExecution.STOP_REQUESTED, body.execution.value)
            assertTrue("STOP must reach the transport", fake.stops > stopsAfterConnect)
            assertEquals(BodyState.STOPPED, body.state.value.motionState)
            body.emergencyStop()
            assertEquals("emergencyStop must use the transport's emergency cut", 1, fake.emergencyStops)
            body.disconnect()
            assertFalse(body.state.value.bodyConnected)
            assertEquals(EspExecution.DISCONNECTED, body.execution.value)
            assertTrue("disconnect must STO the transport before letting go", fake.stops > stopsAfterConnect)
            assertTrue("disconnect must close the transport", fake.disconnects >= 1)
        } finally { body.close() }
    }
    /**
     * The watchdog is a timeout, not only a bad-frame check: a frame that was valid when it arrived must
     * be revoked once the clock moves past the freshness window, even if nothing new arrives.
     */
    @Test fun watchdogTimeoutRevokesAndCutsWhenTheLastFrameGoesStale() = runBlocking {
        var now = 1_000L
        val fake = Fake().apply { this.nowMs = { now } }
        val body = EspBodyService(fake, this, { now }, isSimulated = false)
        try {
            body.connect(); assertTrue(body.state.value.bodyConnected)
            val stopsAfterConnect = fake.stops
            now = 2_100L // frame receivedAtMs = 1_000: 1100 ms > the 1000 ms window
            delay(150)
            assertFalse("a stale frame must revoke the body", body.state.value.bodyConnected)
            assertEquals(EspExecution.FAULT, body.execution.value)
            assertEquals(BodyState.STOPPED, body.state.value.motionState)
            assertTrue("the watchdog must cut the transport", fake.stops > stopsAfterConnect)
            assertTrue("the watchdog must close the transport", fake.disconnects >= 1)
        } finally { body.close() }
    }
    @Test fun staleFaultOldSessionAndUnexpectedOutputRevoke() = runBlocking {
        for (mutation in listOf<(EspBodyFrame) -> EspBodyFrame>(
            { it.copy(receivedAtMs = 0) }, { it.copy(fault = true) }, { it.copy(session = 6) },
            { it.copy(boot = 2) }, { it.copy(pwm = listOf(1, 0, 0, 0)) }, { it.copy(connected = false) })) {
            val fake = Fake(); val body = EspBodyService(fake, this, { 1000 }, isSimulated = false)
            try {
                body.connect(); fake.frames.value = mutation(fake.frames.value!!)
                // Exactly 1000ms is fresh; use a strictly expired timestamp.
                if (fake.frames.value!!.receivedAtMs == 0L) fake.frames.value = fake.frames.value!!.copy(receivedAtMs = -1)
                delay(80); assertFalse(body.state.value.bodyConnected); assertEquals(EspExecution.FAULT, body.execution.value)
            } finally { body.close() }
        }
    }
    @Test fun stopDuringConnectRejectsLateSession() = runBlocking {
        val fake = Fake(); fake.connecting = CompletableDeferred()
        val body = EspBodyService(fake, this, { 1000 }, isSimulated = false)
        try {
            val pending = async { runCatching { body.connect() } }
            yield(); body.stop(); fake.connecting!!.complete(Unit)
            assertTrue(pending.await().isFailure); assertFalse(body.state.value.bodyConnected)
        } finally { body.close() }
    }
    @Test fun brokenTransportStopRevokesLocallyAndDisconnects() = runBlocking {
        val fake = Fake(); val body = EspBodyService(fake, this, { 1000 }, isSimulated = false)
        try {
            body.connect(); fake.throwStop = true; body.stop()
            assertFalse(body.state.value.bodyConnected)
            assertEquals(BodyState.STOPPED, body.state.value.motionState)
            assertEquals(EspExecution.FAULT, body.execution.value)
            assertTrue(fake.disconnects > 0)
        } finally { body.close() }
    }
}
