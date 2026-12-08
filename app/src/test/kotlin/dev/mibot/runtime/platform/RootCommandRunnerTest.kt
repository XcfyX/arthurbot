package dev.mibot.runtime.platform

import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * B6a-07: a rooted phone's `su -c` call can block for seconds. Running it inline from
 * `refresh()` froze the UI thread, and with it the STOP button. The command must be queued onto
 * a background dispatcher and its result delivered later.
 */
class RootCommandRunnerTest {
    @Test fun rootCommandIsQueuedAndNeverRunsInline() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        var executed = 0
        val runner = RootCommandRunner(this, dispatcher, exec = {
            executed++
            RootCommandResult(exitCode = 0, output = "started", timedOut = false)
        })
        var delivered: Boolean? = null
        runner.run("cmd wifi start-softap MiBot-AP-1234 wpa2 pass -b 2") { delivered = it }

        // StandardTestDispatcher queues the coroutine: the caller's thread cannot be blocked.
        assertEquals(0, executed)
        assertNull(delivered)

        advanceUntilIdle()
        assertEquals(1, executed)
        assertEquals(true, delivered)
    }

    @Test fun aThrownRootExecutionBecomesAFailureInsteadOfACrash() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val runner = RootCommandRunner(this, dispatcher, exec = {
            throw IllegalStateException("su unavailable")
        })
        var delivered: Boolean? = null
        runner.run("cmd wifi stop-softap") { delivered = it }
        advanceUntilIdle()
        assertEquals(false, delivered)
    }

    @Test fun refusedTimedOutOrNonZeroCommandsAreFailures() {
        assertTrue(RootCommandPolicy.succeeded(exitCode = 0, output = "", timedOut = false))
        assertFalse(RootCommandPolicy.succeeded(exitCode = 1, output = "", timedOut = false))
        assertFalse(RootCommandPolicy.succeeded(
            exitCode = 0, output = "Error: failed to start softap", timedOut = false))
        assertFalse(RootCommandPolicy.succeeded(exitCode = null, output = "", timedOut = true))
    }
}
