package dev.mibot.core.motion

import kotlin.test.*

class CountGoalDriverTest {
    private var clock = 1_000L
    private val session = 7L
    private val epoch = 1L
    private val boot = 71L

    private fun driver() = CountGoalDriver(session, epoch, boot, now = { clock })

    /** A plain command ACK, as the firmware sends for MOVECOUNTS / RENEWCOUNTS. */
    private fun ack(seq: Long, result: String = "RENEWCOUNTS") =
        """{"boot":$boot,"protocol":"ESP-COMM/1.1","session":$session,"epoch":$epoch,"seq":$seq,"at":$clock,"ok":true,"result":"$result"}""".toByteArray()

    /** A GOALSTATUS receipt, the only reply that carries state and progress. */
    private fun goalJson(
        seq: Long,
        state: String = "RUNNING",
        reason: String = "ACCEPTED",
        progress: List<Int> = listOf(0, 0, 0, 0),
        delta: List<Int> = listOf(100, 100, 100, 100),
        goalSeq: Long = 1,
    ) = """{"protocol":"ESP-COMM/1.1","boot":$boot,"at":$clock,"session":$session,"epoch":$epoch,"seq":$seq,"ok":true,"result":"GOALSTATUS","available":false,"goal":{"session":$session,"epoch":$epoch,"seq":$goalSeq,"state":"$state","reason":"$reason","delta":[${delta.joinToString(",")}],"progress":[${progress.joinToString(",")}]}}""".toByteArray()

    private fun started(): Pair<CountGoalDriver, CountGoalDriver.Next.Send> {
        val d = driver()
        val send = assertIs<CountGoalDriver.Next.Send>(
            d.start(DistanceCounts.Plan.Move(listOf(100, 100, 100, 100), 400)),
        )
        return d to send
    }

    @Test fun theFirstFrameIsAMoveCountsCarryingALeaseAndAnAbsoluteExpiry() {
        val (_, send) = started()
        assertEquals("W1 7 1 1 MOVECOUNTS 100 100 100 100 400 250 1250", send.frame)
        assertEquals(1L, send.seq)
    }

    @Test fun everyFrameUsesAFreshSequence() {
        val (d, first) = started()
        clock += 10
        val next = assertIs<CountGoalDriver.Next.Send>(d.next())
        assertTrue(next.seq > first.seq)
    }

    @Test fun aRenewalReferencesTheOriginSequenceNotTheLatestOne() {
        val (d, _) = started()
        clock += 150 // past half the lease, so a renewal is due
        val renewal = assertIs<CountGoalDriver.Next.Send>(d.next())
        val tokens = renewal.frame.split(' ')
        assertEquals("RENEWCOUNTS", tokens[4])
        assertEquals("1", tokens[5], "renewal must reference the MOVECOUNTS seq")
    }

    /**
     * A real ESP socket shares one sequence space between STATUS/HEARTBEAT and count goals; the
     * firmware answers `STALE` to any frame whose seq is not greater than the last accepted one. The
     * driver must therefore allocate from the link when one is supplied, and renewals must still carry
     * the *allocated* origin — not the private counter it did not use.
     */
    @Test fun aSharedLinkSequenceSpaceIsUsedForEveryFrameAndPreservesTheOrigin() {
        var next = 40L
        val shared = CountGoalDriver(session, epoch, boot, { clock }, allocateSequence = { next++ })
        val first = assertIs<CountGoalDriver.Next.Send>(
            shared.start(DistanceCounts.Plan.Move(listOf(100, 100, 100, 100), 400)),
        )
        assertEquals(40L, first.seq)
        assertEquals("W1 7 1 40 MOVECOUNTS 100 100 100 100 400 250 1250", first.frame)

        clock += 150
        val renewal = assertIs<CountGoalDriver.Next.Send>(shared.next())
        assertEquals(41L, renewal.seq)
        assertEquals("41", renewal.frame.split(' ')[3], "renewal frame must carry the link's sequence")
        assertEquals("40", renewal.frame.split(' ')[5], "renewal must reference the goal's real origin seq")

        clock += 10
        val read = assertIs<CountGoalDriver.Next.Send>(shared.next())
        assertEquals(42L, read.seq)
        assertEquals("W1 7 1 42 GOALSTATUS", read.frame)
    }

    /** A link that cannot allocate a sequence must not put a half-authorised frame on the wire. */
    @Test fun anExhaustedSequenceSpaceHaltsLocally() {
        val refused = CountGoalDriver(session, epoch, boot, { clock }, allocateSequence = { 0L })
        assertIs<CountGoalDriver.Next.Halted>(
            refused.start(DistanceCounts.Plan.Move(listOf(100, 100, 100, 100), 400)),
        )
        assertEquals(CountGoalDriver.Phase.IDLE, refused.phase)
    }

    @Test fun theExpiryComesFromTheFirmwareClockNotTheHostClock() {
        // 1_000ms is the host clock; the firmware's millis() is a different domain entirely.
        val d = CountGoalDriver(session, epoch, boot, { clock }, firmwareNow = { 900_000L })
        val first = assertIs<CountGoalDriver.Next.Send>(
            d.start(DistanceCounts.Plan.Move(listOf(100, 100, 100, 100), 400)),
        )
        assertEquals("W1 7 1 1 MOVECOUNTS 100 100 100 100 400 250 900250", first.frame)
        clock += 150
        val renewal = assertIs<CountGoalDriver.Next.Send>(d.next())
        // The renewal is issued at firmware 900_000 too (the provider is fixed in this test).
        assertEquals("900250", renewal.frame.split(' ').last())

        fun expiryOf(frame: String) = frame.split(' ').last().toLong()
        // A firmware clock near the 32-bit wrap stays in the firmware's unsigned domain.
        val wrapping = CountGoalDriver(session, epoch, boot, { clock }, firmwareNow = { 0xffff_ff00L })
        val wrapped = assertIs<CountGoalDriver.Next.Send>(
            wrapping.start(DistanceCounts.Plan.Move(listOf(100, 100, 100, 100), 400)),
        )
        assertEquals(((0xffff_ff00L + 250) and 0xffff_ffffL), expiryOf(wrapped.frame))
    }

    @Test fun aGoalWithoutAFirmwareClockIsRefusedBeforeTheWire() {
        val d = CountGoalDriver(session, epoch, boot, { clock }, firmwareNow = { null })
        val halted = assertIs<CountGoalDriver.Next.Halted>(
            d.start(DistanceCounts.Plan.Move(listOf(100, 100, 100, 100), 400)),
        )
        assertEquals("FIRMWARE_CLOCK_UNAVAILABLE", halted.reason)
        assertEquals(0L, d.originSeq)
    }

    @Test fun aStatusReadIsIssuedBetweenRenewals() {
        val (d, first) = started()
        clock += 10 // before the renewal is due
        val read = assertIs<CountGoalDriver.Next.Send>(d.next())
        assertEquals("W1 7 1 ${read.seq} GOALSTATUS", read.frame)
        assertTrue(read.seq > first.seq)
    }

    @Test fun aRenewalAckBuysTimeButIsNotProgress() {
        val (d, first) = started()
        clock += 150
        val renewal = assertIs<CountGoalDriver.Next.Send>(d.next())
        // The ACK must be accepted (it extends the lease) yet must not fabricate an outcome.
        assertNull(d.onReply(ack(renewal.seq), stopCounter = 0))
        assertNull(d.outcome)
        assertEquals(CountGoalDriver.Phase.RUNNING, d.phase)
    }

    @Test fun aRenewalAckActuallyExtendsTheLease() {
        val (d, first) = started()
        clock += 150
        val renewal = assertIs<CountGoalDriver.Next.Send>(d.next())
        assertNull(d.onReply(ack(renewal.seq), stopCounter = 0))
        // 300ms after the start: past the original 250ms deadline, but the ACK moved it.
        clock += 150
        assertIs<CountGoalDriver.Next.Send>(d.next())
        assertEquals(CountGoalDriver.Phase.RUNNING, d.phase)
    }

    @Test fun aReplyForAnOlderFrameNeverRefreshesAuthorisation() {
        val (d, first) = started()
        assertIs<GoalOutcome.Value.InProgress>(d.onReply(goalJson(first.seq), stopCounter = 0))
        clock += 10
        val read = assertIs<CountGoalDriver.Next.Send>(d.next())
        // A late reply to the *first* frame arrives now; it must be ignored.
        assertNull(d.onReply(goalJson(first.seq), stopCounter = 0))
        assertIs<GoalOutcome.Value.InProgress>(d.onReply(goalJson(read.seq), stopCounter = 0))
    }

    @Test fun aReplyFromAPreviousBootIsIgnored() {
        val (d, first) = started()
        val otherBoot = goalJson(first.seq).toString(Charsets.UTF_8).replace("\"boot\":71", "\"boot\":72")
        assertNull(d.onReply(otherBoot.toByteArray(), stopCounter = 0))
        assertEquals(CountGoalDriver.Phase.RUNNING, d.phase)
    }

    @Test fun authorisationLapsesAndRenewalIsRefused() {
        val (d, first) = started()
        assertIs<GoalOutcome.Value.InProgress>(d.onReply(goalJson(first.seq), stopCounter = 0))
        clock += CountGoalDriver.DEFAULT_LEASE_MS + 1
        val halted = assertIs<CountGoalDriver.Next.Halted>(d.next())
        assertEquals("AUTHORIZATION_LAPSED", halted.reason)
        assertEquals(CountGoalDriver.Phase.TERMINAL, d.phase)
    }

    @Test fun theGoalHasAHardDurationCap() {
        val (d, first) = started()
        assertIs<GoalOutcome.Value.InProgress>(d.onReply(goalJson(first.seq), stopCounter = 0))
        clock += CountGoalDriver.MAX_GOAL_DURATION_MS
        val halted = assertIs<CountGoalDriver.Next.Halted>(d.next())
        assertEquals("TARGET_TIMEOUT", halted.reason)
    }

    @Test fun aStopCounterAdvanceIsReportedAsStoppedEvenWhileTheGoalReadsRunning() {
        val (d, first) = started()
        assertIs<GoalOutcome.Value.InProgress>(d.onReply(goalJson(first.seq), stopCounter = 5))
        clock += 10
        val read = assertIs<CountGoalDriver.Next.Send>(d.next())
        assertEquals(GoalOutcome.Value.Stopped, d.onReply(goalJson(read.seq), stopCounter = 6))
        assertEquals(CountGoalDriver.Phase.TERMINAL, d.phase)
    }

    @Test fun aVerifiedCompletionIsDone() {
        val (d, first) = started()
        val delta = listOf(100, 100, 100, 100)
        val done = d.onReply(
            goalJson(first.seq, state = "COMPLETED", reason = "ENCODER_SETTLED", progress = delta),
            stopCounter = 0,
        )
        assertEquals(GoalOutcome.Value.Done, done)
        assertEquals(CountGoalDriver.Phase.TERMINAL, d.phase)
        assertIs<CountGoalDriver.Next.Halted>(d.next())
    }

    @Test fun completionForADifferentGoalIsNotTreatedAsOurs() {
        val (d, first) = started()
        val value = d.onReply(
            goalJson(
                first.seq, state = "COMPLETED", reason = "ENCODER_SETTLED",
                progress = listOf(100, 100, 100, 100), goalSeq = 99,
            ),
            stopCounter = 0,
        )
        assertIs<GoalOutcome.Value.InProgress>(value)
        assertEquals(CountGoalDriver.Phase.RUNNING, d.phase)
    }

    @Test fun aFaultCarriesTheFirmwareReason() {
        val (d, first) = started()
        val value = d.onReply(goalJson(first.seq, state = "FAULT", reason = "TARGET_SKEW"), stopCounter = 0)
        assertEquals(GoalOutcome.Value.Failed("TARGET_SKEW"), value)
    }

    @Test fun cancelStopsTheRenewalLoop() {
        val (d, first) = started()
        assertIs<GoalOutcome.Value.InProgress>(d.onReply(goalJson(first.seq), stopCounter = 0))
        d.cancel()
        assertIs<CountGoalDriver.Next.Halted>(d.next())
    }

    @Test fun anUnparseableReplyIsIgnoredRatherThanGuessed() {
        val (d, first) = started()
        assertNull(d.onReply("not json".toByteArray(), stopCounter = 0))
        assertNull(d.onReply("{}".toByteArray(), stopCounter = 0))
        assertEquals(CountGoalDriver.Phase.RUNNING, d.phase)
        assertIs<GoalOutcome.Value.InProgress>(d.onReply(goalJson(first.seq), stopCounter = 0))
    }

    @Test fun aReplyFromAnotherSessionOrEpochIsNotAnAnswerToThisGoal() {
        // Seq numbers are per session; a reply from a different session that happens to reuse our seq
        // must not be read as progress, completion or a renewal for this goal.
        val (d, first) = started()
        val otherSession = goalJson(first.seq).toString(Charsets.UTF_8).replace("\"session\":$session", "\"session\":8")
        assertNull(d.onReply(otherSession.toByteArray(), stopCounter = 0))
        val otherEpoch = goalJson(first.seq).toString(Charsets.UTF_8).replace("\"epoch\":$epoch", "\"epoch\":2")
        assertNull(d.onReply(otherEpoch.toByteArray(), stopCounter = 0))
        assertEquals(CountGoalDriver.Phase.RUNNING, d.phase)
        // Our own reply still reads normally.
        assertIs<GoalOutcome.Value.InProgress>(d.onReply(goalJson(first.seq), stopCounter = 0))
    }

    @Test fun aRejectedReplyIsNotReadAsProgress() {
        // ok=false on the frame in flight is a refusal, not progress and not noise: it carries the
        // firmware's reason and ends the goal. Reading it as progress would report a rejected command
        // as moving; discarding it would report the reason as "feedback stale".
        val (d, first) = started()
        val rejected = goalJson(first.seq).toString(Charsets.UTF_8).replace("\"ok\":true", "\"ok\":false")
        val value = d.onReply(rejected.toByteArray(), stopCounter = 0)
        assertIs<GoalOutcome.Value.Failed>(value)
        assertEquals(CountGoalDriver.Phase.TERMINAL, d.phase)
    }
}
