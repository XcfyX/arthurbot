package dev.mibot.core.motion

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlin.math.abs
import kotlin.test.*

/**
 * The simulated endpoint is driven from two threads on the production path: the task's coroutine
 * exchanges frames, while `CountGoalBodyService.stop()` — reachable from the Runtime's STOP path, the
 * UI and the Host bridge — calls [SimulatedCountGoalEndpoint.stop] on whatever thread it is on.
 *
 * These tests only assert that the model stays internally consistent under that load. They are not a
 * device test: nothing here has a transport, and passing says nothing about real motion.
 */
class SimulatedCountGoalEndpointTest {
    private val identity = CountGoalIdentity(boot = 71, session = 7, epoch = 1)

    private fun goalFrame(seq: Long) = "W1 ${identity.session} ${identity.epoch} $seq MOVECOUNTS 100 100 100 100 400 250 1"
    private fun statusFrame(seq: Long) = "W1 ${identity.session} ${identity.epoch} $seq GOALSTATUS"

    @Test fun aStopFromAnotherThreadLosesNoCounterIncrement() {
        repeat(50) { round ->
            val endpoint = SimulatedCountGoalEndpoint(identity, clock = { 0L })
            endpoint.exchange(goalFrame(round.toLong() * 1000))
            val threads = 4
            val perThread = 250
            val start = CountDownLatch(1)
            val failed = AtomicBoolean(false)
            val workers = (0 until threads).map {
                thread {
                    start.await()
                    try {
                        repeat(perThread) { endpoint.stop() }
                    } catch (_: Throwable) {
                        failed.set(true)
                    }
                }
            }
            start.countDown()
            workers.forEach { it.join(TimeUnit.SECONDS.toMillis(10)) }
            assertFalse(failed.get(), "a concurrent stop must not throw (round $round)")
            // Every increment is kept: the counter is the sole stop evidence, so a lost update would
            // read as "output was never cut".
            assertEquals((threads * perThread).toLong(), endpoint.stopCounter(), "round $round")
        }
    }

    @Test fun anExchangeRacingAStopNeverSeesAHalfAppliedModel() {
        val endpoint = SimulatedCountGoalEndpoint(identity, clock = { 0L })
        endpoint.exchange(goalFrame(1))
        val writerDone = AtomicBoolean(false)
        val readFailure = AtomicBoolean(false)
        val writer = thread {
            var seq = 2L
            repeat(2_000) {
                endpoint.exchange(goalFrame(seq++))
                endpoint.exchange(statusFrame(seq++))
            }
            writerDone.set(true)
        }
        val stopper = thread { while (!writerDone.get()) endpoint.stop() }
        // Concurrent readers: an exchange that races a stop must still produce a well-formed reply or
        // none at all — never a torn frame that a caller would misparse as a fresh goal status.
        repeat(500) {
            val reply = endpoint.exchange(statusFrame(1)) ?: return@repeat
            val text = String(reply, Charsets.UTF_8)
            if (!text.contains("\"ok\":")) readFailure.set(true)
        }
        writer.join(TimeUnit.SECONDS.toMillis(30))
        stopper.join(TimeUnit.SECONDS.toMillis(10))
        assertFalse(readFailure.get(), "a concurrent exchange produced a malformed reply")
        assertTrue(endpoint.stopCounter() >= 1, "a stop that raced the writer still counts")
    }

    // ---- travel freezes when the output is cut ------------------------------------------------
    //
    // The model's contract is that a halt cuts the wheels. Travel has to follow, or a stopped body
    // reports a `progress` that climbs with the wall clock and can never be shown to have stopped —
    // which is exactly the evidence an interrupted-motion criterion has to be able to trust.

    private fun progressOf(reply: ByteArray?): List<Int> {
        val text = String(assertNotNull(reply, "the endpoint must answer"), Charsets.UTF_8)
        val start = text.indexOf("\"progress\":[") + "\"progress\":[".length
        return text.substring(start, text.indexOf(']', start)).split(',').map { it.trim().toInt() }
    }

    private fun travel(endpoint: SimulatedCountGoalEndpoint, seq: Long): List<Int> =
        progressOf(endpoint.exchange(statusFrame(seq)))

    /**
     * How much the model says the wheels have travelled, summed over the four wheels.
     *
     * Counts cannot be read past a goal's target — `progress` saturates there — so the tests below
     * read a figure that is still growing and then wait past the point where an uncut model would have
     * saturated: a halt that froze travel keeps reporting that figure, while a model that kept
     * integrating would jump to the commanded distance and fail the equality.
     */
    private fun progressSum(reply: ByteArray?): Int = progressOf(reply).sumOf { abs(it) }

    @Test fun travelGrowsWhileTheGoalIsStillDriving() {
        var now = 0L
        val endpoint = SimulatedCountGoalEndpoint(identity, clock = { now })
        // One wheel must travel 400 counts at 400 counts/s — a 1 s full stroke well past its lease.
        endpoint.exchange("W1 ${identity.session} ${identity.epoch} 1 MOVECOUNTS 400 400 400 400 400 5000 1")
        val first = progressSum(endpoint.exchange(statusFrame(2)))
        now += 200
        val second = progressSum(endpoint.exchange(statusFrame(3)))
        now += 200
        val third = progressSum(endpoint.exchange(statusFrame(4)))
        assertTrue(second > first, "first=$first second=$second")
        assertTrue(third > second, "second=$second third=$third")
        assertTrue(third <= 4 * 400, "travel must saturate at the commanded delta: third=$third")
    }

    @Test fun aStopFreezesTravel() {
        var now = 0L
        val endpoint = SimulatedCountGoalEndpoint(identity, clock = { now })
        endpoint.exchange("W1 ${identity.session} ${identity.epoch} 1 MOVECOUNTS 400 400 400 400 400 5000 1")
        now += 200
        val moving = progressSum(endpoint.exchange(statusFrame(2)))
        // `stop()` cuts the wheels at that instant; travel freezes on the clock, not on the next read.
        now += 100
        endpoint.stop()
        now += 5_000
        val atStop = progressSum(endpoint.exchange(statusFrame(3)))
        now += 5_000
        val later = progressSum(endpoint.exchange(statusFrame(4)))
        assertTrue(atStop > moving, "moving=$moving atStop=$atStop: the wheels stop where they were")
        assertEquals(atStop, later, "travel must not advance after the output was cut")
        assertEquals("LEASE_LAPSED", haltReason(endpoint, 5), "the cut itself is still declared")
    }

    @Test fun aLapsedLeaseFreezesTravelToo() {
        var now = 0L
        val endpoint = SimulatedCountGoalEndpoint(identity, clock = { now })
        endpoint.exchange("W1 ${identity.session} ${identity.epoch} 1 MOVECOUNTS 400 400 400 400 400 5000 1")
        now += 200
        val moving = progressSum(endpoint.exchange(statusFrame(2)))
        // Past the 5 s lease without a renewal: the wheels are cut, and travel must stop there.
        now += 6_000
        val cut = progressSum(endpoint.exchange(statusFrame(3)))
        now += 5_000
        val later = progressSum(endpoint.exchange(statusFrame(4)))
        assertTrue(cut > moving, "moving=$moving cut=$cut")
        assertEquals(cut, later, "a lapsed lease must freeze travel where it lapsed")
        assertEquals("LEASE_LAPSED", haltReason(endpoint, 5), "the lapse itself is still declared")
        assertEquals(1L, endpoint.stopCounter(), "a lapsed lease cuts the wheels exactly once")
    }

    @Test fun aNewGoalStartsADifferentTravelRecord() {
        var now = 0L
        val endpoint = SimulatedCountGoalEndpoint(identity, clock = { now })
        endpoint.exchange(goalFrame(1))
        now += 200
        endpoint.stop()
        now += 1_000
        // A fresh goal is a fresh travel record: the previous cut must not freeze this one at zero.
        endpoint.exchange(goalFrame(10))
        now += 250
        val moved = travel(endpoint, 11)
        assertTrue(moved.sumOf { abs(it) } > 0, "a new goal must drive after the previous cut: $moved")
    }

    private fun haltReason(endpoint: SimulatedCountGoalEndpoint, seq: Long): String? {
        val text = String(assertNotNull(endpoint.exchange(statusFrame(seq)), "the endpoint must answer"), Charsets.UTF_8)
        val marker = "\"reason\":\""
        val start = text.indexOf(marker) + marker.length
        return text.substring(start, text.indexOf('"', start))
    }
}
