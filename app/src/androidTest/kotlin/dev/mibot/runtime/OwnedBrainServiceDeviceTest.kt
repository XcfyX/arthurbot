package dev.mibot.runtime

import dev.mibot.runtime.brain.OwnedBrainService
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.*
import org.junit.Test
import java.net.ConnectException

/** Pure fake lifecycle checks: no root, HTTP, real model, or device process is touched. */
class OwnedBrainServiceDeviceTest {
    @Test fun deployedOwnedServiceRecovery() = runBlocking {
        val instrumentation = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation()
        org.junit.Assume.assumeTrue(androidx.test.platform.app.InstrumentationRegistry.getArguments().getString("mibotOwnedServiceRecovery") == "true")
        val service = OwnedBrainService(instrumentation.targetContext)
        val model = service.ensureReady()
        // Any accepted product model: v1 rollbacks plus the 2026-11-23 v2 fix1 exports.
        assertTrue("Unexpected product model: $model",
            model.substringAfterLast('/') in dev.mibot.runtime.brain.LocalBrainProvider.ACCEPTED_MODELS)
        assertEquals(OwnedBrainService.State.READY, service.state.value.state)
    }
    @Test fun existingReadyServiceNeedsNoStartup() = runBlocking {
        var starts = 0
        val service = OwnedBrainService(probe = { "product" }, start = { starts++ })
        assertEquals("product", service.ensureReady())
        assertEquals(0, starts)
        assertEquals(OwnedBrainService.State.READY, service.state.value.state)
    }

    @Test fun concurrentReadinessStartsOnceAndReprobes() = runBlocking {
        var starts = 0
        var probes = 0
        var ready = false
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val service = OwnedBrainService(
            probe = { probes++; if (!ready) throw ConnectException("Failed to connect to /127.0.0.1:18311"); "product" },
            start = { starts++; started.complete(Unit); release.await(); ready = true },
        )
        val first = async { service.ensureReady() }
        started.await()
        assertEquals(OwnedBrainService.State.STARTING, service.state.value.state)
        val second = async { service.ensureReady() }
        release.complete(Unit)
        assertEquals("product", first.await())
        assertEquals("product", second.await())
        assertEquals(1, starts)
        assertEquals(3, probes)
        assertEquals(OwnedBrainService.State.READY, service.state.value.state)
    }

    @Test fun busyWrongModelAndOtherNetworkErrorsNeverStart() = runBlocking {
        for (failure in listOf(
            IllegalStateException("Product model busy or cancelling; retry a new request after ready"),
            IllegalStateException("Unexpected product model"),
            IllegalStateException("HTTP 503"),
            ConnectException("Network is unreachable"),
        )) {
            var starts = 0
            val service = OwnedBrainService(probe = { throw failure }, start = { starts++ })
            assertSame(failure, runCatching { service.ensureReady() }.exceptionOrNull())
            assertEquals(0, starts)
            assertEquals(OwnedBrainService.State.FAILED, service.state.value.state)
        }
    }

    @Test fun startupFailureIsReportedWithoutRetry() = runBlocking {
        var starts = 0
        val failure = IllegalStateException("Restore root/script and explicitly retry")
        val service = OwnedBrainService(
            probe = { throw ConnectException("Connection refused") },
            start = { starts++; throw failure },
        )
        assertSame(failure, runCatching { service.ensureReady() }.exceptionOrNull())
        assertEquals(1, starts)
        assertEquals(failure.message, service.state.value.detail)
        assertEquals(OwnedBrainService.State.FAILED, service.state.value.state)
    }

    @Test fun wrongModelAfterStartupFailsWithoutRestart() = runBlocking {
        var starts = 0
        val service = OwnedBrainService(
            probe = {
                if (starts == 0) throw ConnectException("Connection refused")
                error("Unexpected product model")
            },
            start = { starts++ },
        )
        assertEquals("Unexpected product model", runCatching { service.ensureReady() }.exceptionOrNull()?.message)
        assertEquals(1, starts)
        assertEquals(OwnedBrainService.State.FAILED, service.state.value.state)
    }

    @Test fun cancellationStopsOnlyInjectedHelperAndNeverPublishesReady() = runBlocking {
        val started = CompletableDeferred<Unit>()
        var helperFinished = false
        var probes = 0
        var starts = 0
        val service = OwnedBrainService(
            probe = { probes++; throw ConnectException("Connection refused") },
            start = {
                starts++; started.complete(Unit)
                try { awaitCancellation() } finally { helperFinished = true }
            },
        )
        val job = launch { service.ensureReady() }
        started.await()
        job.cancelAndJoin()
        assertTrue(helperFinished)
        assertEquals(1, probes)
        assertEquals(1, starts)
        assertEquals(OwnedBrainService.State.FAILED, service.state.value.state)
        assertEquals("CANCELLED", service.state.value.detail)
    }

    @Test fun absentCustomPortCannotLaunchFixedProductService() = runBlocking {
        var starts = 0
        val service = OwnedBrainService(
            probe = { throw ConnectException("Connection refused") }, start = { starts++ },
        )
        assertNotNull(runCatching { service.ensureReady(18312) }.exceptionOrNull())
        assertEquals(0, starts)
    }

    @Test fun cancelledProbeCannotPublishLateReady() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var starts = 0
        val service = OwnedBrainService(
            probe = { entered.complete(Unit); withContext(NonCancellable) { release.await() }; "product" },
            start = { starts++ },
        )
        val job = launch { service.ensureReady() }
        entered.await()
        job.cancel()
        release.complete(Unit)
        job.join()
        assertEquals(0, starts)
        assertEquals(OwnedBrainService.State.FAILED, service.state.value.state)
        assertEquals("CANCELLED", service.state.value.detail)
    }
    @Test fun warmingIsVisibleAndCancellationCannotPublishReady() = runBlocking {
        val warming = CompletableDeferred<Unit>()
        val service = OwnedBrainService(probe = { "product" }, start = { error("Already ready") }, warm = { warming.complete(Unit); awaitCancellation() })
        val job = launch { service.ensureReady() }
        warming.await()
        assertEquals(OwnedBrainService.State.WARMING, service.state.value.state)
        job.cancelAndJoin()
        assertEquals("CANCELLED", service.state.value.detail)
        assertEquals(OwnedBrainService.State.FAILED, service.state.value.state)
    }
}
