package dev.mibot.runtime.platform

import kotlinx.coroutines.Job
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PhoneTelemetryIdempotencyTest {

    private fun guard(
        calls: MutableList<String>,
        launchSampler: () -> Job = { Job() },
    ) = TelemetryLifecycleGuard(
        registerBattery = { calls += "registerBattery" },
        unregisterBattery = { calls += "unregisterBattery" },
        registerNetwork = {
            calls += "registerNetwork"
            true
        },
        unregisterNetwork = { calls += "unregisterNetwork" },
        launchSampler = launchSampler,
    )

    @Test
    fun `B6a-18 start is idempotent and registers each source exactly once`() {
        val calls = mutableListOf<String>()
        val g = guard(calls)
        assertTrue(g.start())
        assertFalse(g.start())
        assertFalse(g.start())
        assertEquals(listOf("registerBattery", "registerNetwork"), calls)
        assertTrue(g.isStarted)
    }

    @Test
    fun `B6a-18 close before start is a no-op and never throws`() {
        val calls = mutableListOf<String>()
        val g = guard(calls)
        assertFalse(g.close())
        assertEquals(emptyList<String>(), calls)
        assertFalse(g.isStarted)
    }

    @Test
    fun `B6a-18 double close unregisters each source exactly once`() {
        val calls = mutableListOf<String>()
        val g = guard(calls)
        assertTrue(g.start())
        assertTrue(g.close())
        assertFalse(g.close())
        assertEquals(
            listOf("registerBattery", "registerNetwork", "unregisterBattery", "unregisterNetwork"),
            calls,
        )
        assertFalse(g.isStarted)
    }

    @Test
    fun `B6a-18 restart after close re-registers cleanly`() {
        val calls = mutableListOf<String>()
        val g = guard(calls)
        assertTrue(g.start())
        assertTrue(g.close())
        assertTrue(g.start())
        assertEquals(
            listOf(
                "registerBattery", "registerNetwork",
                "unregisterBattery", "unregisterNetwork",
                "registerBattery", "registerNetwork",
            ),
            calls,
        )
    }

    @Test
    fun `B6a-18 sampling job is cancelled exactly once on close`() {
        val calls = mutableListOf<String>()
        var cancelled = 0
        val job = Job().apply { invokeOnCompletion { cancelled++ } }
        val g = guard(
            calls,
            launchSampler = { job },
        )
        assertTrue(g.start())
        assertTrue(g.close())
        assertFalse(g.close())
        assertEquals(1, cancelled)
        assertTrue(job.isCancelled)
    }
}