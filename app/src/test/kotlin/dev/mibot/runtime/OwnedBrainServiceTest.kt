package dev.mibot.runtime

import dev.mibot.runtime.brain.OwnedBrainService
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.net.ConnectException

/** New startup/warming paths, on JVM; never starts a device or substitutes for root acceptance. */
class OwnedBrainServiceTest {
    @Test fun phaseTimestampsAndAttemptDescribeActualProgressNotAReadyClaim() = runBlocking {
        var clock = 10L
        lateinit var service: OwnedBrainService
        service = OwnedBrainService(probe = {
            assertEquals(OwnedBrainService.State.CHECKING, service.state.value.state)
            clock = 20; "product"
        }, start = { error("Not needed") }, warm = {
            assertEquals(20L, service.state.value.phaseStartedAtMs)
            assertEquals(10L, service.state.value.operationStartedAtMs)
            clock = 40
        }, now = { clock })
        service.ensureReady()
        assertEquals(40L, service.state.value.phaseStartedAtMs)
        assertEquals(1, service.state.value.attempt)
    }
    @Test fun busyOrWrongModelNeverStartsOrWarmsAndCanBeRetriedExplicitly() = runBlocking {
        var problem: String? = "Product model busy or cancelling; retry a new request after ready"
        val service = OwnedBrainService(probe = { problem?.let { error(it) }; "product" },
            start = { error("Must not start another model") })
        assertTrue(runCatching { service.ensureReady() }.isFailure)
        assertEquals("MODEL_BUSY", service.state.value.errorCode)
        problem = "Unexpected product model"
        assertTrue(runCatching { service.ensureReady() }.isFailure)
        assertEquals("MODEL_MISMATCH", service.state.value.errorCode)
        problem = null
        assertEquals("product", service.ensureReady())
        assertEquals(3, service.state.value.attempt)
    }
    @Test fun startupFailureReportsUsefulCodeWithoutLateReady() = runBlocking {
        val service = OwnedBrainService(probe = { throw ConnectException("Connection refused") },
            start = { error("Root unavailable") })
        assertTrue(runCatching { service.ensureReady() }.isFailure)
        assertEquals(OwnedBrainService.State.FAILED, service.state.value.state)
        assertEquals("STARTUP_UNAVAILABLE", service.state.value.errorCode)
    }
    @Test fun anOwnershipOrIntegrityRefusalIsReportedAsStartupUnavailable() = runBlocking {
        // The su policy exits with a specific code; the service must surface that as a refusal, not
        // retry a different model or claim readiness. The command itself is unit-tested separately.
        val service = OwnedBrainService(probe = { throw ConnectException("Connection refused") },
            start = { error("Root startup refused: script SHA-256 does not match the pinned build") })
        assertTrue(runCatching { service.ensureReady() }.isFailure)
        assertEquals(OwnedBrainService.State.FAILED, service.state.value.state)
        assertEquals("STARTUP_UNAVAILABLE", service.state.value.errorCode)
        assertTrue(service.state.value.detail.orEmpty().contains("SHA-256"))
    }
    @Test fun actualAndroidLoopbackMessageStartsOnceThenWarms() = runBlocking {
        var started = 0
        var warmed = 0
        val service = OwnedBrainService(
            probe = { if (started == 0) throw ConnectException("Failed to connect to /127.0.0.1:18311") else "product" },
            start = { started++ }, warm = { warmed++ },
        )
        assertEquals("product", service.ensureReady())
        assertEquals(1, started); assertEquals(1, warmed)
        assertEquals(OwnedBrainService.State.READY, service.state.value.state)
    }
    @Test fun stopDuringWarmingNeverPublishesLateReady() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val service = OwnedBrainService(probe = { "product" }, start = { error("Already ready") },
            warm = { entered.complete(Unit); awaitCancellation() })
        val job = launch { service.ensureReady() }
        entered.await()
        assertEquals(OwnedBrainService.State.WARMING, service.state.value.state)
        job.cancelAndJoin()
        assertEquals(OwnedBrainService.State.FAILED, service.state.value.state)
        assertEquals("CANCELLED", service.state.value.detail)
    }
    @Test fun warmFailureIsVisibleAndNeverReportsReady() = runBlocking {
        val service = OwnedBrainService(probe = { "product" }, start = { error("Already ready") }, warm = { error("Prefill timed out") })
        assertNotNull(runCatching { service.ensureReady() }.exceptionOrNull())
        assertEquals(OwnedBrainService.State.FAILED, service.state.value.state)
        assertEquals("Prefill timed out", service.state.value.detail)
    }
}
