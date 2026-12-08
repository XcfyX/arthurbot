package dev.mibot.runtime.esp

import dev.mibot.core.motion.CountGoalBodyService
import dev.mibot.core.motion.CountGoalIdentity
import dev.mibot.core.motion.HilCountGoalEndpoint
import dev.mibot.core.motion.MotionSource
import dev.mibot.core.motion.MotionTaskState
import dev.mibot.core.motion.SimulatedCountGoalEndpoint
import dev.mibot.core.state.ActionResult
import dev.mibot.core.state.BodyType
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * The app-side transport over a **fake control channel**.
 *
 * No socket is opened, no board is addressed and no wheel is driven: [FakeControl] stands in for
 * `EspWifiClient` and answers from [SimulatedCountGoalEndpoint]. This pins the three rules the app layer
 * is responsible for — a reply belongs to exactly one sequence, the stop counter never advances on an
 * unknown or lower value, and a cut never waits for an acknowledgement — and then re-runs the core
 * completion rule through the whole chain [EspWifiCountGoalTransport] → [HilCountGoalEndpoint] →
 * [CountGoalBodyService].
 *
 * **SOFTWARE_SIM, not HIL_PASS.** Everything here runs on the JVM. Nothing in this file is evidence
 * about a real robot, and it does not raise `COUNT_TARGET_HARDWARE_QUALIFIED`.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class EspWifiCountGoalTransportTest {
    private val identity = CountGoalIdentity(boot = 5, session = 9, epoch = 2)

    /**
     * A link shaped like a control socket.
     *
     * [sendFrame] writes the frame, takes the answer, and pushes it back through
     * [EspWifiCountGoalTransport.deliverAck] from **another thread** — the way a socket callback does.
     * The delivery therefore races the return of [sendFrame], which is exactly what a real link does.
     */
    private inner class FakeControl(
        private val respond: (String) -> ByteArray?,
        private val transport: () -> EspWifiCountGoalTransport?,
    ) : EspCountGoalControl {
        val frames = mutableListOf<String>()
        var current: CountGoalIdentity? = identity
        var reported: Long? = null
        var cuts = 0
        var connected = true

        /** Answer the next frame under this sequence instead of the one it carried. */
        var answerAs: Long? = null

        /** Answer the next frame under this boot instead of the authorised one. */
        var answerBoot: Long? = identity.boot

        override fun identity(): CountGoalIdentity? = current

        override fun sendFrame(frame: String): Long {
            frames += frame
            if (!connected) return 0
            val own = frame.trim().split(' ')[3].toLong()
            val bytes = respond(frame) ?: return own
            val seq = answerAs ?: own
            val boot = answerBoot ?: identity.boot
            Thread { transport()?.deliverAck(bytes, seq, boot) }.apply { isDaemon = true }.start()
            return own
        }

        override fun reportedStopCounter(): Long? = reported
        override fun cutNow() { cuts += 1 }
    }

    /**
     * A monotonic millisecond clock, as the motion path expects.
     *
     * `EspLinkProtocol` puts an absolute lease deadline into a frame and refuses anything that does not
     * fit 32 bits, so the driver must be fed elapsed-style milliseconds rather than a wall-clock epoch.
     * This is the same clock the core defaults to.
     */
    private var mono = { System.nanoTime() / 1_000_000 }

    /** A transport whose fake link answers from the software firmware. */
    private fun wire(): Pair<EspWifiCountGoalTransport, FakeControl> {
        val firmware = SimulatedCountGoalEndpoint(identity, clock = mono)
        return wire { firmware.exchange(it) }
    }

    private fun wire(respond: (String) -> ByteArray?): Pair<EspWifiCountGoalTransport, FakeControl> {
        var transport: EspWifiCountGoalTransport? = null
        val control = FakeControl(respond) { transport }
        transport = EspWifiCountGoalTransport(identity, control, firmwareNowMs = mono)
        return transport to control
    }

    private fun body(transport: EspWifiCountGoalTransport) = CountGoalBodyService(
        HilCountGoalEndpoint(transport, identity, clock = mono),
        identity,
        clock = mono,
    )

    // --- the whole chain, on the JVM -------------------------------------------------------------

    @Test
    fun theAppTransportCarriesACountGoalToEncoderCompletion() = runTest {
        // Model time must not charge cold JVM loading against the firmware's 250 ms lease.
        mono = { testScheduler.currentTime }
        val (transport, control) = wire()
        val body = body(transport)
        body.connect()

        // The shortest executable move: the firmware's own rate ceiling sets the duration, so a small
        // goal keeps this a sub-second test.
        val result = body.move(0.02, 0.25)
        assertEquals("outcome=${body.lastOutcome}; unanswered=${transport.unansweredFrames}; frames=${control.frames}", ActionResult.SUCCESS, result)
        assertEquals(MotionTaskState.COMPLETED, body.lastOutcome?.state)
        // A HIL run is real-link-shaped evidence, but still not a physical body: the label stays honest.
        assertEquals(MotionSource.HIL, body.lastOutcome?.source)
        assertTrue(body.lastOutcome?.simulated == true)
        assertEquals(0.02, body.state.value.pose.xM, 1e-9)
        assertTrue(control.frames.any { it.contains("MOVECOUNTS") })
        assertTrue(control.frames.any { it.contains("GOALSTATUS") })
        assertEquals("a well-behaved link must not lose a single reply", 0L, transport.staleReplies)
        assertTrue(transport.lastReplyAgeMs >= 0L)
    }

    @Test
    fun anAcknowledgedRenewalIsNotACompletion() = runTest {
        mono = { testScheduler.currentTime }
        // The link accepts everything and answers every renewal, but no GOALSTATUS ever carries progress.
        val firmware = SimulatedCountGoalEndpoint(identity, clock = mono)
            .apply { ackOnly = true }
        val (transport, _) = wire { firmware.exchange(it) }
        val body = body(transport)
        body.connect()

        assertNotEquals(ActionResult.SUCCESS, body.move(0.02, 0.25))
        assertNotEquals(MotionTaskState.COMPLETED, body.lastOutcome?.state)
        assertEquals(0.0, body.state.value.pose.xM, 1e-9)
    }

    @Test
    fun theAppTransportIsNeverAPhysicalBody() {
        val (transport, _) = wire()
        val body = body(transport)
        assertEquals(MotionSource.HIL, body.source)
        assertEquals(BodyType.MOCK, body.state.value.bodyType)
        assertTrue(body.state.value.pose.simulated)
    }

    // --- rule 1: a reply belongs to exactly one sequence -----------------------------------------

    @Test
    fun aReplyForAnotherSequenceIsNeverSubstituted() {
        val (transport, control) = wire { cannedReply(sequence = 42L) }
        control.answerAs = 42L
        val sequence = transport.send("W1 9 2 41 GOALSTATUS")
        assertEquals(41L, sequence)

        assertNull(
            "a reply claiming another sequence must never stand in for this one",
            transport.awaitReply(sequence, 150),
        )
        assertTrue("it was answered, just not to this frame", transport.staleReplies >= 1)
        assertEquals(-1L, transport.lastReplyAgeMs)
    }

    @Test
    fun aReplyFromAnotherBootIsDiscarded() {
        val (transport, _) = wire { cannedReply(sequence = 60L, boot = identity.boot + 1) }
        val sequence = transport.send("W1 9 2 60 GOALSTATUS")

        assertNull(transport.awaitReply(sequence, 150))
        assertTrue("a foreign-boot reply is stale, not an answer", transport.staleReplies >= 1)
        assertEquals(-1L, transport.lastReplyAgeMs)
    }

    @Test
    fun aReplyFromARenewedSessionIsDiscarded() {
        // Same boot, same sequence, but the session was renewed: the old lease describes a body
        // that no longer exists and must not satisfy this goal's waiter.
        val (transport, _) = wire { cannedReply(sequence = 61L, session = identity.session + 1) }
        val sequence = transport.send("W1 9 2 61 GOALSTATUS")

        assertNull(transport.awaitReply(sequence, 150))
        assertTrue("a foreign-session reply is stale, not an answer", transport.staleReplies >= 1)
    }

    @Test
    fun aReplyFromASupersededEpochIsDiscarded() {
        val (transport, _) = wire { cannedReply(sequence = 62L, epoch = identity.epoch + 1) }
        val sequence = transport.send("W1 9 2 62 GOALSTATUS")

        assertNull(transport.awaitReply(sequence, 150))
        assertTrue("a foreign-epoch reply is stale, not an answer", transport.staleReplies >= 1)
    }

    @Test
    fun aReplyThatBeatsTheWaiterIsStillDeliveredToThatSequenceOnly() {
        val (transport, _) = wire { cannedReply(sequence = 70L) }
        val sequence = transport.send("W1 9 2 70 GOALSTATUS")

        val reply = transport.awaitReply(sequence, 500)
        assertNotNull("a reply buffered before the wait must still be handed over", reply)
        assertNull("a second wait for the same sequence has nothing left", transport.awaitReply(sequence, 10))
    }

    @Test
    fun aSequenceThatWasNeverSentIsNeverAnswered() {
        val (transport, _) = wire { cannedReply(sequence = 80L) }
        transport.send("W1 9 2 80 GOALSTATUS")
        assertNull("only a sent frame can be waited for", transport.awaitReply(81L, 20))
    }

    // --- rule 2: the stop counter never advances on nothing --------------------------------------

    @Test
    fun anUnreportedStopCounterNeverAdvances() {
        val (transport, control) = wire()
        control.reported = null
        assertEquals("unknown is unknown, and it is not zero", -1L, transport.stopCounter())
        assertEquals(-1L, transport.stopCounter())
    }

    @Test
    fun theStopCounterIsMonotonicAcrossAReboot() {
        val (transport, control) = wire()
        control.reported = 4L
        assertEquals(4L, transport.stopCounter())

        control.reported = 0L
        assertEquals("a rebooted board reporting 0 is not a stop confirmation", 4L, transport.stopCounter())

        control.reported = null
        assertEquals("a missing field must not reset it either", 4L, transport.stopCounter())

        control.reported = 5L
        assertEquals("a real advance is still observed", 5L, transport.stopCounter())
    }

    @Test
    fun aResetForgetsThePublishedCountSoItMustBeEarnedAgain() {
        val (transport, control) = wire()
        control.reported = 3L
        assertEquals(3L, transport.stopCounter())
        transport.reset()
        control.reported = null
        assertEquals("a new link starts unknown, not at the old value", -1L, transport.stopCounter())

        // After the reset a *lower* number is a real observation again: it is no longer compared with
        // the count published by the link that went away.
        control.reported = 1L
        assertEquals(1L, transport.stopCounter())
    }

    // --- rule 3: STOP never waits for an acknowledgement -----------------------------------------

    @Test
    fun aStopCutsWithoutWaitingForAnAcknowledgement() {
        val (transport, control) = wire()
        transport.send("W1 9 2 90 GOALSTATUS")

        val began = System.currentTimeMillis()
        transport.cut()
        assertTrue("cut must return immediately", System.currentTimeMillis() - began < 100)
        assertEquals(1, control.cuts)
    }

    @Test
    fun aStopReleasesAWaitInFlightWithoutBlamingTheLink() {
        val (transport, _) = wire { null } // a link that never answers
        val sequence = transport.send("W1 9 2 91 GOALSTATUS")
        assertTrue(sequence > 0)

        val answered = arrayOfNulls<ByteArray>(1)
        val waiter = Thread { answered[0] = transport.awaitReply(sequence, 5_000) }
        waiter.isDaemon = true
        waiter.start()
        Thread.sleep(30) // let the waiter enter its wait

        val began = System.currentTimeMillis()
        transport.cut()
        waiter.join(2_000)

        assertFalse("a cut must wake the wait, not leave it running", waiter.isAlive)
        assertTrue("it must wake long before the 5 s timeout", System.currentTimeMillis() - began < 1_000)
        assertNull(answered[0])
        assertEquals("a deliberate cut is not an unanswered frame", 0L, transport.unansweredFrames)
    }

    @Test
    fun aSilentLinkIsReportedAsNoAnswerRatherThanAsAnError() {
        val (transport, control) = wire { null }
        val sequence = transport.send("W1 9 2 92 GOALSTATUS")

        assertNull(transport.awaitReply(sequence, 30))
        assertEquals(1L, transport.unansweredFrames)
        assertEquals("nothing arrived, so nothing was stale", 0L, transport.staleReplies)
        assertEquals(1, control.frames.size)
    }

    @Test
    fun aLinkThatCannotSendReportsNoAnswerRatherThanAnError() {
        val (transport, control) = wire()
        control.connected = false
        assertEquals(0L, transport.send("W1 9 2 93 GOALSTATUS"))
        assertEquals("the frame was offered; the link refused it", 1, control.frames.size)
        assertEquals(-1L, transport.lastReplyAgeMs)
    }

    @Test
    fun aFrameIsRefusedWhenTheLinkIsNoLongerTheSameSession() {
        val (transport, control) = wire()
        control.current = identity.copy(session = identity.session + 1)
        assertEquals("a renewed session voids this goal", 0L, transport.send("W1 9 2 94 GOALSTATUS"))
        assertEquals("nothing was put on the wrong session's wire", 0, control.frames.size)
    }

    @Test
    fun aTelemetryOnlyMessageIsNotALostReply() {
        val (transport, _) = wire()
        assertFalse(transport.deliverAck("""{"protocol":"ESP-COMM/1.1"}""".toByteArray(), 0L, identity.boot))
        assertEquals(0L, transport.staleReplies)
        assertEquals(0L, transport.unansweredFrames)
    }

    // --- the correlation router on its own -------------------------------------------------------

    @Test
    fun theRouterBoundsWhatASilentLinkCanAccumulate() {
        val router = CountGoalReplyRouter(identity)
        val newest = CountGoalReplyRouter.MAX_PENDING + 4L
        repeat(newest.toInt()) { router.track(it + 1L) }

        assertEquals("the oldest slots are dropped first, and counted as lost", 4L, router.unansweredFrames)
        assertNull("a dropped frame is no longer awaited", router.awaitReply(1L))
        // The newest is still tracked, so a reply for it is accepted rather than written off as stale.
        assertTrue(router.onReply(cannedReply(newest), newest, identity.boot))
        assertEquals(0L, router.staleReplies)
        assertNotNull(router.awaitReply(newest))
    }

    @Test
    fun theRouterRefusesAnIdentityItCouldNotHaveReceived() {
        for (bad in listOf(CountGoalIdentity(0, 1, 1), CountGoalIdentity(1, 0, 1), CountGoalIdentity(1, 1, 0))) {
            try {
                CountGoalReplyRouter(bad)
                fail("an all-positive identity is required, got $bad")
            } catch (expected: IllegalArgumentException) {
                // expected
            }
        }
    }

    /** A well-formed reply that is not tied to any real frame, for the correlation tests. */
    private fun cannedReply(
        sequence: Long,
        session: Long = identity.session,
        epoch: Long = identity.epoch,
        boot: Long = identity.boot,
    ) = (
        """{"protocol":"ESP-COMM/1.1","boot":$boot,"at":1,"session":$session,""" +
            """"epoch":$epoch,"seq":$sequence,"ok":true,"result":"GOALSTATUS"}"""
        ).toByteArray(Charsets.UTF_8)
}
