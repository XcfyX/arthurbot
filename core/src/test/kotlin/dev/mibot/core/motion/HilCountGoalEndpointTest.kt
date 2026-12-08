package dev.mibot.core.motion

import dev.mibot.core.state.ActionResult
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import kotlin.test.*

/**
 * The HIL endpoint over a **fake transport**.
 *
 * These are HIL-evidence tests in shape but software in substance: the transport is a stub, no socket
 * is opened, no board is addressed and no wheel is driven. They pin the three rules that make a real
 * link safe to put behind [CountGoalEndpoint] — reply correlation, a latched stop counter, and "no
 * reply" being ordinary — and they re-run the completion rule end to end through the same seam a real
 * link would use.
 *
 * Nothing here raises `COUNT_TARGET_HARDWARE_QUALIFIED` or claims device acceptance.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class HilCountGoalEndpointTest {
    private val identity = CountGoalIdentity(boot = 5, session = 9, epoch = 2)

    /** A link that answers every frame with a well-formed reply, and can be told to misbehave. */
    private class StubTransport(
        private val identity: CountGoalIdentity,
        private val clock: () -> Long,
    ) : CountGoalFrameTransport {
        val sent = mutableListOf<String>()
        private val stops = java.util.concurrent.atomic.AtomicLong()
        /** Read through an atomic so the concurrency test measures the latch, not a torn `Long`. */
        var deviceStops: Long
            get() = stops.get()
            set(value) { stops.set(value) }
        fun advanceStops() = stops.incrementAndGet()
        var sendable = true
        var silent = false
        /** Shifts the sequence the reply *claims*, so it answers a different frame than the one sent. */
        var replySeqOffset = 0L
        var replySession = identity.session
        var replyEpoch = identity.epoch
        var replyBoot = identity.boot
        var result = "MOVECOUNTS"
        var ok = true
        var cuts = 0

        private val replies = HashMap<Long, ByteArray>()

        override fun send(frame: String): Long {
            sent += frame
            if (!sendable) return 0
            val seq = frame.trim().split(' ')[3].toLong()
            if (!silent) replies[seq] = json(seq + replySeqOffset)
            return seq
        }

        override fun awaitReply(sequence: Long, timeoutMs: Long): ByteArray? = replies.remove(sequence)
        override fun stopCounter(): Long = deviceStops
        override fun firmwareNow(): Long = clock()
        override fun cut() { cuts += 1 }

        private fun json(seq: Long) = (
            """{"protocol":"ESP-COMM/1.1","boot":$replyBoot,"at":${clock() and 0xffffffffL},""" +
                """"session":$replySession,"epoch":$replyEpoch,"seq":$seq,"ok":$ok,"result":"$result"}"""
            ).toByteArray(Charsets.UTF_8)
    }

    /** A fake link in front of the software firmware, so the completion rule runs over the seam. */
    private class SimulatedWire(
        private val firmware: SimulatedCountGoalEndpoint,
    ) : CountGoalFrameTransport {
        val frames = mutableListOf<String>()
        var cuts = 0
        private val pending = HashMap<Long, ByteArray?>()

        override fun send(frame: String): Long {
            frames += frame
            val seq = frame.trim().split(' ')[3].toLong()
            // The firmware is answered here and the bytes are buffered, exactly as an async link
            // would: the endpoint later asks for the reply that belongs to this sequence.
            pending[seq] = firmware.exchange(frame)
            return seq
        }

        override fun awaitReply(sequence: Long, timeoutMs: Long): ByteArray? = pending.remove(sequence)
        override fun stopCounter(): Long = firmware.stopCounter()
        override fun firmwareNow(): Long? = firmware.firmwareNow()
        override fun cut() { cuts += 1; firmware.stop() }
    }

    // --- the completion rule, unchanged, over a real-link-shaped seam -----------------------------

    @Test fun aRealLinkCompletesOnlyOnGoalStatusEncoderEvidence() = runTest {
        val firmware = SimulatedCountGoalEndpoint(identity, clock = { testScheduler.currentTime })
        val wire = SimulatedWire(firmware)
        val endpoint = HilCountGoalEndpoint(wire, identity, clock = { testScheduler.currentTime })
        val body = CountGoalBodyService(endpoint, identity, clock = { testScheduler.currentTime })
        body.connect()

        assertEquals(ActionResult.SUCCESS, body.move(0.2, 0.15))
        assertEquals(MotionTaskState.COMPLETED, body.lastOutcome?.state)
        // A HIL run is real-link evidence but still not a physical body: the label stays conservative.
        assertEquals(MotionSource.HIL, body.lastOutcome?.source)
        assertTrue(body.lastOutcome?.simulated == true, "HIL is not PHYSICAL; the body stays labelled simulated")
        assertEquals(0.2, body.state.value.pose.xM, 1e-9)
        assertTrue(wire.frames.any { it.contains("MOVECOUNTS") })
        assertTrue(wire.frames.any { it.contains("GOALSTATUS") })
        assertTrue(endpoint.staleReplies == 0L, "a well-behaved link must not lose a single reply")
        assertTrue(endpoint.lastReplyAgeMs >= 0L)
    }

    @Test fun anAcknowledgedFrameIsNotACompletion() = runTest {
        // The link accepts everything and answers every renewal, but no GOALSTATUS ever carries progress.
        val firmware = SimulatedCountGoalEndpoint(identity, clock = { testScheduler.currentTime })
            .apply { ackOnly = true }
        val wire = SimulatedWire(firmware)
        val body = CountGoalBodyService(
            HilCountGoalEndpoint(wire, identity, clock = { testScheduler.currentTime }),
            identity, clock = { testScheduler.currentTime },
        )
        body.connect()

        assertNotEquals(ActionResult.SUCCESS, body.move(0.2, 0.15))
        assertNotEquals(MotionTaskState.COMPLETED, body.lastOutcome?.state)
        assertEquals(0.0, body.state.value.pose.xM)
    }

    // --- rule 1: a reply belongs to exactly one frame --------------------------------------------

    @Test fun aReplyForAnotherSequenceIsDiscardedAndNeverSubstituted() = runTest {
        val wire = StubTransport(identity) { testScheduler.currentTime }
            .apply { replySeqOffset = -1 }
        val endpoint = HilCountGoalEndpoint(wire, identity, clock = { testScheduler.currentTime })

        assertNull(endpoint.exchange("W1 9 2 7 MOVECOUNTS 10 10 10 10 400 250 1000"))
        assertEquals(1L, endpoint.staleReplies, "a reply for another frame is a stale reply, not an answer")
        assertEquals(0L, endpoint.unansweredFrames, "it did answer — just not to this frame")
        assertEquals(-1L, endpoint.lastReplyAgeMs, "no matching reply has arrived")
    }

    @Test fun aReplyFromAnotherSessionOrBootIsDiscarded() = runTest {
        val wire = StubTransport(identity) { testScheduler.currentTime }
            .apply { replySession = identity.session + 1 }
        val endpoint = HilCountGoalEndpoint(wire, identity, clock = { testScheduler.currentTime })
        assertNull(endpoint.exchange("W1 9 2 7 GOALSTATUS"))
        assertEquals(1L, endpoint.staleReplies)

        // A rebooted board answers under a new boot id: that reply describes a body that no longer
        // exists, so it is discarded rather than read as progress.
        val rebooted = StubTransport(identity) { testScheduler.currentTime }
            .apply { replyBoot = identity.boot + 1 }
        val second = HilCountGoalEndpoint(rebooted, identity, clock = { testScheduler.currentTime })
        assertNull(second.exchange("W1 9 2 7 GOALSTATUS"))
        assertEquals(1L, second.staleReplies)
    }

    @Test fun aMatchingReplyIsReturnedUninterpreted() = runTest {
        val wire = StubTransport(identity) { testScheduler.currentTime }
            .apply { result = "GOALSTATUS"; ok = true }
        val endpoint = HilCountGoalEndpoint(wire, identity, clock = { testScheduler.currentTime })

        val reply = endpoint.exchange("W1 9 2 7 GOALSTATUS")
        assertNotNull(reply, "a matching reply must reach the driver, which classifies it")
        // The endpoint adds nothing: the same bytes the link carried are what the driver parses.
        assertTrue(String(reply).contains("\"result\":\"GOALSTATUS\""))
        assertEquals(0L, endpoint.staleReplies)
        assertEquals(0L, endpoint.unansweredFrames)
        assertTrue(endpoint.lastReplyAgeMs >= 0L)
    }

    // --- rule 2: the stop counter is latched, never mirrored -------------------------------------

    @Test fun theStopCounterNeverGoesBackwardsAcrossAReboot() = runTest {
        val wire = StubTransport(identity) { testScheduler.currentTime }
        val endpoint = HilCountGoalEndpoint(wire, identity, clock = { testScheduler.currentTime })

        wire.deviceStops = 5
        assertEquals(5L, endpoint.stopCounter())

        // The board restarts and reports 0. A decrease is not a stop: forwarding it would look like a
        // fresh confirmation to a task comparing against a baseline.
        wire.deviceStops = 0
        assertEquals(5L, endpoint.stopCounter(), "a reboot must not manufacture a stop confirmation")

        wire.deviceStops = 4
        assertEquals(5L, endpoint.stopCounter(), "still below the published value")

        wire.deviceStops = 6
        assertEquals(6L, endpoint.stopCounter(), "a real advance is still observed")
    }

    @Test fun aCounterThatKeepsCountingStaysMonotonicUnderConcurrency() = runTest {
        val wire = StubTransport(identity) { testScheduler.currentTime }
        val endpoint = HilCountGoalEndpoint(wire, identity, clock = { testScheduler.currentTime })

        val threads = (1..4).map {
            Thread {
                repeat(250) { wire.advanceStops(); endpoint.stopCounter() }
            }
        }
        threads.forEach { it.start() }
        threads.forEach { it.join() }

        assertEquals(1000L, endpoint.stopCounter(), "the published value tracks the highest observation")
    }

    // --- rule 3: no reply is the ordinary case ---------------------------------------------------

    @Test fun aFrameThatCouldNotBeSentCountsAsNoAnswer() = runTest {
        val wire = StubTransport(identity) { testScheduler.currentTime }.apply { sendable = false }
        val endpoint = HilCountGoalEndpoint(wire, identity, clock = { testScheduler.currentTime })

        assertNull(endpoint.exchange("W1 9 2 7 GOALSTATUS"))
        assertEquals(1L, endpoint.unansweredFrames)
        assertEquals(0L, endpoint.staleReplies, "nothing arrived, so nothing was stale")
    }

    @Test fun aSilentLinkCountsAsNoAnswer() = runTest {
        val wire = StubTransport(identity) { testScheduler.currentTime }.apply { silent = true }
        val endpoint = HilCountGoalEndpoint(wire, identity, clock = { testScheduler.currentTime })

        assertNull(endpoint.exchange("W1 9 2 7 GOALSTATUS"))
        assertEquals(1L, endpoint.unansweredFrames)
    }

    // --- STOP ------------------------------------------------------------------------------------

    @Test fun aStopCutsTheLinkWithoutWaitingForAnAcknowledgement() = runTest {
        val firmware = SimulatedCountGoalEndpoint(identity, clock = { testScheduler.currentTime })
        val wire = SimulatedWire(firmware)
        val body = CountGoalBodyService(
            HilCountGoalEndpoint(wire, identity, clock = { testScheduler.currentTime }),
            identity, clock = { testScheduler.currentTime },
        )
        body.connect()

        body.stop()
        assertTrue(wire.cuts >= 1, "STOP must cut locally, never wait for a reply")
        // The cut is what counts; an accepted STOP frame would not be evidence of anything.
        assertEquals(1L, firmware.stopCounter())
    }

    // --- the boundary is unchanged ----------------------------------------------------------------

    @Test fun theHilEndpointIsNotAPhysicalBody() = runTest {
        val wire = StubTransport(identity) { testScheduler.currentTime }
        val body = CountGoalBodyFactory.hil(wire, identity, clock = { testScheduler.currentTime })

        assertEquals(MotionSource.HIL, body.source)
        assertEquals(dev.mibot.core.state.BodyType.MOCK, body.state.value.bodyType)
        assertTrue(body.state.value.pose.simulated, "a HIL body is still labelled simulated")

        // A PHYSICAL endpoint stays unconstructible through this path.
        val physical = object : CountGoalEndpoint {
            override val source = MotionSource.PHYSICAL
            override fun stopCounter() = 0L
            override fun exchange(frame: String): ByteArray? = null
            override fun stop() = Unit
        }
        assertFailsWith<IllegalArgumentException> {
            CountGoalBodyService(physical, identity, clock = { testScheduler.currentTime })
        }
    }

    @Test fun theReplyTimeoutMustFitInsideAPoll() = runTest {
        val wire = StubTransport(identity) { testScheduler.currentTime }
        assertFailsWith<IllegalArgumentException> {
            HilCountGoalEndpoint(wire, identity, replyTimeoutMs = 0, clock = { testScheduler.currentTime })
        }
        assertFailsWith<IllegalArgumentException> {
            HilCountGoalEndpoint(wire, identity, replyTimeoutMs = 5_000, clock = { testScheduler.currentTime })
        }
    }
}
