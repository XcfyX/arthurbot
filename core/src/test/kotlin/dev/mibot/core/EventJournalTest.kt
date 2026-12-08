package dev.mibot.core

import dev.mibot.core.events.EventJournal
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.*

/**
 * EventJournal is the diagnostics ring buffer for the whole runtime; it advertises itself as bounded.
 * These tests pin the boundedness contract: configuration bounds, per-field bounds, retention order
 * and behaviour under high-frequency/concurrent writers.
 */
class EventJournalTest {

    private fun journal(capacity: Int = 16, clock: () -> Long = { 0L }) = EventJournal(capacity, clock)

    @Test fun capacityMustBePositive() {
        // A zero or negative capacity previously either silently dropped every event (0)
        // or threw from takeLast(-1) deep inside record() on the first log line.
        assertFailsWith<IllegalArgumentException> { EventJournal(0) }
        assertFailsWith<IllegalArgumentException> { EventJournal(-1) }
        assertFailsWith<IllegalArgumentException> { EventJournal(Int.MIN_VALUE) }
    }

    @Test fun capacityIsCappedToKeepTheBufferBounded() {
        assertFailsWith<IllegalArgumentException> { EventJournal(1_000_000) }
        assertFailsWith<IllegalArgumentException> { EventJournal(Int.MAX_VALUE) }
        EventJournal(4096) // boundary value is accepted
        EventJournal(1)
    }

    @Test fun retentionKeepsTheMostRecentEntriesInOrder() {
        val j = journal(capacity = 3)
        repeat(10) { j.record("test", "event$it") }
        assertEquals(listOf("event7", "event8", "event9"), j.events.value.map { it.event })
    }

    @Test fun defaultCapacityRetainsExactlyCapacityEntries() {
        val j = EventJournal()
        repeat(200) { j.record("test", "e$it") }
        assertEquals(160, j.events.value.size)
        assertEquals("e40", j.events.value.first().event)
        assertEquals("e199", j.events.value.last().event)
    }

    @Test fun everyFieldIsLengthBounded() {
        val j = journal()
        j.record("m".repeat(5000), "e".repeat(5000), state = "s".repeat(5000),
            result = "r".repeat(5000), error = "x".repeat(5000))
        val e = j.events.value.single()
        assertEquals(600, e.module.length)
        assertEquals(600, e.event.length)
        assertEquals(600, e.state?.length)
        assertEquals(600, e.result?.length)
        assertEquals(600, e.error?.length)
    }

    @Test fun lengthCapBoundaryIsExact() {
        val j = journal()
        j.record("m", "e", state = "s".repeat(600), result = "r".repeat(600))
        assertEquals(600, j.events.value.single().state?.length)
        assertEquals(600, j.events.value.single().result?.length)
    }

    @Test fun optionalFieldsStayNullAndLongsPassThrough() {
        val j = journal()
        j.record("safety", "MotionDenied")
        val e = j.events.value.single()
        assertNull(e.state); assertNull(e.latencyMs); assertNull(e.result); assertNull(e.error)
        j.record("brain", "BrainDecision", latencyMs = 42)
        assertEquals(42L, j.events.value.last().latencyMs)
    }

    @Test fun highFrequencyRecordingStaysBounded() {
        val j = journal(capacity = 128)
        repeat(20_000) { j.record("test", "e$it") }
        assertEquals(128, j.events.value.size)
        assertEquals("e19999", j.events.value.last().event)
    }

    @Test fun singleWriterOrderIsCommitOrder() {
        val j = journal(capacity = 64)
        repeat(500) { j.record("test", "e$it") }
        val retained = j.events.value.map { it.event.removePrefix("e").toInt() }
        assertEquals(retained.sorted(), retained)
        assertEquals((436..499).toList(), retained)
    }

    @Test fun concurrentWritersStayBoundedAndLoseNoCommittedTail() {
        val capacity = 256
        val j = journal(capacity = capacity)
        val threads = 8
        val perThread = 1_000
        val pool = Executors.newFixedThreadPool(threads)
        val start = CountDownLatch(1)
        val futures = (0 until threads).map { t ->
            pool.submit {
                start.await()
                for (k in 0 until perThread) j.record("worker$t", "event", state = "t=$t,k=$k", result = "OK")
            }
        }
        start.countDown()
        futures.forEach { it.get(60, TimeUnit.SECONDS) }
        pool.shutdown()

        val events = j.events.value
        assertEquals(capacity, events.size)
        assertTrue(events.all { it.event == "event" && it.result == "OK" && it.module.startsWith("worker") })
        assertEquals(capacity, events.map { it.state }.distinct().size, "no slot may be duplicated")
        // Each writer commits its own k in ascending order, so whatever survives must be a gap-free
        // suffix of that writer's sequence. Any hole would mean a committed record was lost.
        for ((module, group) in events.groupBy { it.module }) {
            val ks = group.map { it.state!!.substringAfter("k=").toInt() }.sorted()
            assertEquals((ks.first()..perThread - 1).toList(), ks, "$module retained a non-contiguous suffix")
        }
    }

    @Test fun capacityOneAlwaysHoldsTheLatestRecord() {
        val j = journal(capacity = 1)
        j.record("a", "first")
        j.record("b", "second")
        assertEquals(1, j.events.value.size)
        assertEquals("second", j.events.value.single().event)
    }

    @Test fun timestampComesFromTheInjectedClockOncePerRecord() {
        val calls = AtomicInteger()
        val j = journal(clock = { calls.incrementAndGet().toLong() })
        j.record("m", "e1")
        j.record("m", "e2")
        assertEquals(2, calls.get())
        assertEquals(listOf(1L, 2L), j.events.value.map { it.timestampMs })
    }

    /** Characterisation, not a defect: user-facing text is stored verbatim (truncated) for "刚才/之前" recall. */
    @Test fun callerTextIsStoredVerbatimUpToTheCap() {
        val j = journal()
        j.record("interaction", "UserInputReceived", state = "我的身份证号是1234")
        assertEquals("我的身份证号是1234", j.events.value.single().state)
    }
}
