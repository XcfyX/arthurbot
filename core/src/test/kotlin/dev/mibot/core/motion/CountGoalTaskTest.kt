package dev.mibot.core.motion

import dev.mibot.core.state.ActionResult
import dev.mibot.core.state.BodyState
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.*

/**
 * Runtime-level tests for the count-goal adapter.
 *
 * Every case here is **software evidence**: the endpoint models the firmware, so a pass says the
 * Runtime correlates, cancels and refuses correctly. It says nothing about a real body, and
 * `COUNT_TARGET_HARDWARE_QUALIFIED` stays false.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class CountGoalTaskTest {
    private val identity = CountGoalIdentity(boot = 71, session = 7, epoch = 1)

    private fun endpoint(clock: () -> Long) = SimulatedCountGoalEndpoint(identity, clock = clock)

    private val plan = DistanceCounts.Plan.Move(listOf(40, 40, 40, 40), 400)

    @Test fun aVerifiedCompletionIsTheOnlySuccess() = runTest {
        val endpoint = endpoint { testScheduler.currentTime }
        val task = CountGoalTask(endpoint, identity, { testScheduler.currentTime }, pollMs = 20)
        val outcome = async { task.run(plan) }
        advanceUntilIdle()
        assertEquals(MotionTaskState.COMPLETED, outcome.await().state)
        assertEquals(MotionSource.SOFTWARE_SIM, outcome.await().source)
        assertTrue(outcome.await().simulated)
        // The first frame is MOVECOUNTS and it is on the wire before any status read.
        assertTrue(endpoint.received.first().contains("MOVECOUNTS"))
    }

    @Test fun anAcceptedCommandIsNotACompletion() = runTest {
        // A body that only ever ACKs never completes. The task must report stale feedback, not success.
        val endpoint = endpoint { testScheduler.currentTime }.apply { ackOnly = true }
        val task = CountGoalTask(endpoint, identity, { testScheduler.currentTime }, pollMs = 20)
        val outcome = async { task.run(plan) }
        advanceUntilIdle()
        val value = outcome.await()
        assertNotEquals(MotionTaskState.COMPLETED, value.state)
        assertEquals(MotionTaskState.LOST, value.state)
        assertEquals("FEEDBACK_STALE", value.detail)
    }

    @Test fun anAckOnlyStopsAtAcknowledgedAndNeverExecutes() = runTest {
        // The observable phase must stop at ACKNOWLEDGED: an accepted command is authorisation, not
        // progress. If this ever reads EXECUTING, something started counting ACKs as feedback.
        val endpoint = endpoint { testScheduler.currentTime }.apply { ackOnly = true }
        val task = CountGoalTask(endpoint, identity, { testScheduler.currentTime }, pollMs = 20)
        val outcome = async { task.run(plan) }
        advanceTimeBy(400)
        runCurrent()
        assertEquals(MotionTaskState.ACKNOWLEDGED, task.phase)
        advanceUntilIdle()
        assertEquals(MotionTaskState.LOST, outcome.await().state)
        assertEquals(MotionTaskState.LOST, task.phase)
    }

    @Test fun aSilentBodyCannotLookLikeProgress() = runTest {
        val endpoint = endpoint { testScheduler.currentTime }.apply { silent = true }
        val task = CountGoalTask(endpoint, identity, { testScheduler.currentTime }, pollMs = 20)
        val outcome = async { task.run(plan) }
        advanceUntilIdle()
        assertEquals(MotionTaskState.LOST, outcome.await().state)
    }

    @Test fun aRefusedGoalFailsWithTheFirmwareReason() = runTest {
        // The body answers the frame in flight with ok=false. That is a refusal, not a dropped frame:
        // it must surface as FAILED with the firmware's own reason, not as "stale feedback" after the
        // lease lapses on its own.
        val endpoint = endpoint { testScheduler.currentTime }.apply { refuseGoal = true }
        val task = CountGoalTask(endpoint, identity, { testScheduler.currentTime }, pollMs = 20)
        val outcome = task.run(plan)
        assertEquals(MotionTaskState.FAILED, outcome.state)
        assertEquals("TARGET_UNAVAILABLE", outcome.detail)
        assertFalse(outcome.completed)
        // One frame, not a renewal loop: the refusal ends the task immediately.
        assertEquals(1, endpoint.received.size)
    }

    @Test fun aFirmwareFaultIsRefusedWithItsReason() = runTest {
        val endpoint = endpoint { testScheduler.currentTime }.apply { faultReason = "TARGET_SKEW" }
        val task = CountGoalTask(endpoint, identity, { testScheduler.currentTime }, pollMs = 20)
        val outcome = async { task.run(plan) }
        advanceUntilIdle()
        assertEquals(MotionTaskState.FAILED, outcome.await().state)
        assertEquals("TARGET_SKEW", outcome.await().detail)
        assertFalse(outcome.await().completed)
    }

    @Test fun stopAndConfirmReportsTheStopCounterNotTheAck() = runTest {
        val endpoint = endpoint { testScheduler.currentTime }
        val task = CountGoalTask(endpoint, identity, { testScheduler.currentTime }, pollMs = 20)
        val before = endpoint.stopCounter()
        val outcome = async { task.run(plan) }
        runCurrent()
        task.cancel()
        advanceUntilIdle()
        val value = outcome.await()
        assertEquals(MotionTaskState.CANCELLED, value.state)
        assertEquals(StopPhase.ACKNOWLEDGED, value.stopPhase)
        assertTrue(endpoint.stopCounter() > before)
    }

    @Test fun aPlanRefusedLocallyNeverReachesTheWire() = runTest {
        val endpoint = endpoint { testScheduler.currentTime }
        val task = CountGoalTask(endpoint, identity, { testScheduler.currentTime }, pollMs = 20)
        // Above the firmware's per-wheel ceiling: refused before any frame is built.
        val refused = DistanceCounts.Plan.Move(listOf(20001, 20001, 20001, 20001), 400)
        val outcome = task.run(refused)
        assertEquals(MotionTaskState.FAILED, outcome.state)
        assertEquals("REJECTED_LOCALLY", outcome.detail)
        assertTrue(endpoint.received.isEmpty())
    }

    @Test fun aPhysicalEndpointCannotBeConstructed() {
        val physical = object : CountGoalEndpoint {
            override val source = MotionSource.PHYSICAL
            override fun stopCounter() = 0L
            override fun exchange(frame: String): ByteArray? = null
            override fun stop() = Unit
        }
        val failure = assertFailsWith<IllegalArgumentException> { CountGoalTask(physical, identity) }
        assertTrue(failure.message!!.contains("COUNT_TARGET_HARDWARE_QUALIFIED=false"))
        assertFailsWith<IllegalArgumentException> { CountGoalBodyService(physical, identity) }
    }

    @Test fun theHardDurationCapEndsTheTask() = runTest {
        // A body that reports progress forever still hits the 30 s cap rather than running unbounded.
        val endpoint = SlowEndpoint(identity, { testScheduler.currentTime })
        val task = CountGoalTask(endpoint, identity, { testScheduler.currentTime }, pollMs = 20)
        val outcome = async { task.run(plan) }
        advanceTimeBy(CountGoalDriver.MAX_GOAL_DURATION_MS + 500)
        advanceUntilIdle()
        assertEquals(MotionTaskState.TIMEOUT, outcome.await().state)
    }

    /** Reports steady progress that never reaches the target, so only the cap can end the task. */
    private class SlowEndpoint(
        private val identity: CountGoalIdentity,
        private val clock: () -> Long,
    ) : CountGoalEndpoint {
        override val source = MotionSource.SOFTWARE_SIM
        override fun firmwareNow(): Long = clock()
        private var sequence = 0L
        private var origin = 0L
        private var lease = 0L
        override fun stopCounter() = 0L
        override fun stop() = Unit
        override fun exchange(frame: String): ByteArray? {
            val tokens = frame.split(' ')
            if (tokens.size < 5) return null
            sequence = tokens[3].toLongOrNull() ?: return null
            return when (tokens[4]) {
                "MOVECOUNTS" -> { origin = sequence; lease = clock() + (tokens[10].toLongOrNull() ?: 0); ack("MOVECOUNTS") }
                "RENEWCOUNTS" -> { lease = clock() + (tokens[6].toLongOrNull() ?: 0); ack("RENEWCOUNTS") }
                "GOALSTATUS" -> goal()
                "STOP" -> ack("STOP")
                else -> null
            }
        }
        private fun ack(result: String) =
            """{"protocol":"ESP-COMM/1.1","boot":${identity.boot},"at":${clock() and 0xffffffffL},"session":${identity.session},"epoch":${identity.epoch},"seq":$sequence,"ok":true,"result":"$result"}"""
                .toByteArray()
        private fun goal() =
            """{"protocol":"ESP-COMM/1.1","boot":${identity.boot},"at":${clock() and 0xffffffffL},"session":${identity.session},"epoch":${identity.epoch},"seq":$sequence,"ok":true,"result":"GOALSTATUS","available":false,"goal":{"session":${identity.session},"epoch":${identity.epoch},"seq":$origin,"state":"RUNNING","reason":"ACCEPTED","delta":[40,40,40,40],"progress":[0,0,0,0]}}"""
                .toByteArray()
    }

    @Test fun theBodyServiceReportsThePoseOnlyAfterVerifiedCompletion() = runTest {
        val endpoint = endpoint { testScheduler.currentTime }
        val body = CountGoalBodyService(endpoint, identity, clock = { testScheduler.currentTime })
        body.connect()
        val move = async { body.move(0.1, 0.15) }
        runCurrent()
        assertEquals(BodyState.MOVING, body.state.value.motionState)
        assertEquals(0.0, body.state.value.pose.xM)
        advanceUntilIdle()
        assertEquals(ActionResult.SUCCESS, move.await())
        assertEquals(0.1, body.state.value.pose.xM, 1e-9)
        assertEquals(BodyState.STOPPED, body.state.value.motionState)
        assertTrue(body.state.value.pose.simulated)
        assertEquals(MotionTaskState.COMPLETED, body.lastOutcome?.state)
    }

    @Test fun theBodyServiceDoesNotMoveThePoseWhenTheGoalFails() = runTest {
        val endpoint = endpoint { testScheduler.currentTime }.apply { faultReason = "TARGET_SKEW" }
        val body = CountGoalBodyService(endpoint, identity, clock = { testScheduler.currentTime })
        body.connect()
        val move = async { body.move(0.1, 0.15) }
        advanceUntilIdle()
        assertEquals(ActionResult.FAILED, move.await())
        assertEquals(0.0, body.state.value.pose.xM)
        assertEquals(BodyState.STOPPED, body.state.value.motionState)
    }

    @Test fun stopCutsTheTaskAndLeavesTheBodyStopped() = runTest {
        val endpoint = endpoint { testScheduler.currentTime }
        val body = CountGoalBodyService(endpoint, identity, clock = { testScheduler.currentTime })
        body.connect()
        val move = async { body.move(0.9, 0.15) }
        runCurrent()
        body.stop()
        advanceUntilIdle()
        assertEquals(ActionResult.CANCELLED, move.await())
        assertEquals(BodyState.STOPPED, body.state.value.motionState)
        assertEquals(0.0, body.state.value.pose.xM)
    }

    @Test fun aStoppedRunCannotWriteOverTheNextOne() = runTest {
        // STOP bumps the generation, so the cancelled run's completion is discarded: it must not
        // clear the next run's MOVING state or write a pose it never earned.
        val endpoint = endpoint { testScheduler.currentTime }
        val body = CountGoalBodyService(endpoint, identity, clock = { testScheduler.currentTime })
        body.connect()
        val first = async { body.move(0.9, 0.15) }
        runCurrent()
        body.stop()
        runCurrent()
        val second = async { body.move(0.1, 0.15) }
        runCurrent()
        advanceUntilIdle()
        assertEquals(ActionResult.CANCELLED, first.await())
        assertEquals(ActionResult.SUCCESS, second.await())
        // Only the second run's distance is on the pose; the cancelled 0.9 m never landed.
        assertEquals(0.1, body.state.value.pose.xM, 1e-9)
        assertEquals(BodyState.STOPPED, body.state.value.motionState)
    }

    @Test fun aSupersededTaskNeverPutsAGoalOnTheWire() = runTest {
        // Ownership is checked before dispatch, so a task that lost the body while it was being built
        // cannot send MOVECOUNTS at all — a late goal is a second motion, not a stale one.
        val endpoint = endpoint { testScheduler.currentTime }
        var owned = true
        val task = CountGoalTask(endpoint, identity, { testScheduler.currentTime }, pollMs = 20, current = { owned })
        owned = false
        val outcome = task.run(plan)
        assertEquals(MotionTaskState.CANCELLED, outcome.state)
        assertEquals("SUPERSEDED", outcome.detail)
        assertEquals(StopPhase.NOT_REQUESTED, outcome.stopPhase)
        assertTrue(endpoint.received.isEmpty())
    }

    @Test fun lateFeedbackAfterStopCannotReviveTheMotion() = runTest {
        // The goal keeps reporting after STOP — the firmware leaves it bound, and a reply in flight can
        // still arrive. None of it may turn into a pose or a SUCCESS: the body was stopped, and only a
        // new typed action may move it again.
        val endpoint = endpoint { testScheduler.currentTime }
        val body = CountGoalBodyService(endpoint, identity, clock = { testScheduler.currentTime })
        body.connect()
        val move = async { body.move(0.9, 0.15) }
        runCurrent()
        body.stop()
        // Let the endpoint's own clock reach the target: the goal would now report COMPLETED.
        advanceTimeBy(5_000)
        runCurrent()
        advanceUntilIdle()
        assertEquals(ActionResult.CANCELLED, move.await())
        assertEquals(0.0, body.state.value.pose.xM)
        assertEquals(BodyState.STOPPED, body.state.value.motionState)
        assertNotEquals(MotionTaskState.COMPLETED, body.lastOutcome?.state)
    }

    @Test fun aLateReplyAboutAnotherGoalCannotCompleteThisOne() = runTest {
        // A COMPLETED receipt in flight from a previous goal is exactly the reply a fast retry can
        // receive. It names an origin seq this task never issued, so it is not evidence about this
        // goal: the task must not report COMPLETED and must not move the pose.
        val endpoint = StaleCompletionEndpoint(identity, { testScheduler.currentTime })
        val body = CountGoalBodyService(endpoint, identity, clock = { testScheduler.currentTime })
        body.connect()
        val move = async { body.move(0.1, 0.15) }
        advanceUntilIdle()
        assertNotEquals(ActionResult.SUCCESS, move.await())
        assertEquals(0.0, body.state.value.pose.xM)
        assertNotEquals(MotionTaskState.COMPLETED, body.lastOutcome?.state)
        assertEquals(BodyState.STOPPED, body.state.value.motionState)
    }

    /** Answers every read with a verified-looking `COMPLETED` for an origin seq nobody issued. */
    private class StaleCompletionEndpoint(
        private val identity: CountGoalIdentity,
        private val clock: () -> Long,
    ) : CountGoalEndpoint {
        override val source = MotionSource.SOFTWARE_SIM
        override fun firmwareNow(): Long = clock()
        private var sequence = 0L
        override fun stopCounter() = 0L
        override fun stop() = Unit
        override fun exchange(frame: String): ByteArray? {
            sequence = frame.split(' ').getOrNull(3)?.toLongOrNull() ?: return null
            val tokens = frame.trim().split(' ')
            if (tokens.getOrNull(4) != "GOALSTATUS") {
                return """{"protocol":"ESP-COMM/1.1","boot":${identity.boot},"at":${clock() and 0xffffffffL},"session":${identity.session},"epoch":${identity.epoch},"seq":$sequence,"ok":true,"result":"${tokens.getOrNull(4)}"}"""
                    .toByteArray()
            }
            return ("""{"protocol":"ESP-COMM/1.1","boot":${identity.boot},"at":${clock() and 0xffffffffL},""" +
                """"session":${identity.session},"epoch":${identity.epoch},"seq":$sequence,"ok":true,"result":"GOALSTATUS",""" +
                """"available":false,"goal":{"session":${identity.session},"epoch":${identity.epoch},"seq":424242,""" +
                """"state":"COMPLETED","reason":"ENCODER_SETTLED","delta":[4145,4145,4145,4145],""" +
                """"progress":[4145,4145,4145,4145]}}""").toByteArray()
        }
    }

    @Test fun theFactoryInstallsOneSimulatedBodyAndNeverAPhysicalOne() = runTest {
        // The app gets exactly one body for its lifetime, and whichever it is, it is simulated.
        val chassis = SimulatedBodyFactory.create(countGoal = false) { testScheduler.currentTime }
        val countGoal = SimulatedBodyFactory.create(countGoal = true) { testScheduler.currentTime }
        assertTrue(chassis is dev.mibot.core.body.MockBodyService)
        assertTrue(countGoal is CountGoalBodyService)
        for (body in listOf(chassis, countGoal)) {
            assertEquals(dev.mibot.core.state.BodyType.MOCK, body.state.value.bodyType)
            assertTrue(body.state.value.pose.simulated)
        }
    }

    @Test fun aMoveLongerThanTheCountCeilingIsRefusedNotShortened() = runTest {
        // 1.0 m is inside the Runtime's envelope but needs more than 20000 counts per wheel at the
        // placeholder calibration. It must be refused outright — never silently driven as 0.96 m.
        val endpoint = endpoint { testScheduler.currentTime }
        val body = CountGoalBodyService(endpoint, identity, clock = { testScheduler.currentTime })
        body.connect()
        assertEquals(ActionResult.BLOCKED, body.move(1.0, 0.15))
        assertEquals(0.0, body.state.value.pose.xM)
        assertTrue(endpoint.received.isEmpty())
        // 0.9 m is inside the ceiling and is accepted.
        assertEquals(ActionResult.SUCCESS, body.move(0.9, 0.15))
    }

    @Test fun aRefusedRenewalFailsWithTheFirmwareReason() = runTest {
        // The body accepted the goal and then revoked it. The refusal names the reason; the task must
        // report that, not wait for the lease to lapse and call it stale feedback.
        val endpoint = RevokingEndpoint(identity, { testScheduler.currentTime })
        val task = CountGoalTask(endpoint, identity, { testScheduler.currentTime }, pollMs = 20)
        val outcome = async { task.run(plan) }
        advanceUntilIdle()
        val value = outcome.await()
        assertEquals(MotionTaskState.FAILED, value.state)
        assertEquals("REVOKED", value.detail)
    }

    /** Accepts `MOVECOUNTS`, then refuses every `RENEWCOUNTS` the way `Safety.h` does. */
    private class RevokingEndpoint(
        private val identity: CountGoalIdentity,
        private val clock: () -> Long,
    ) : CountGoalEndpoint {
        override val source = MotionSource.SOFTWARE_SIM
        override fun firmwareNow(): Long = clock()
        override fun stopCounter() = 0L
        override fun stop() = Unit
        override fun exchange(frame: String): ByteArray? {
            val tokens = frame.trim().split(' ')
            if (tokens.size < 5) return null
            val seq = tokens[3].toLongOrNull() ?: return null
            val result = tokens[4]
            val ok = result == "MOVECOUNTS"
            return ("""{"protocol":"ESP-COMM/1.1","boot":${identity.boot},"at":${clock() and 0xffffffffL},""" +
                """"session":${identity.session},"epoch":${identity.epoch},"seq":$seq,"ok":$ok,""" +
                """"result":"${if (ok) "MOVECOUNTS" else "REVOKED"}"}""").toByteArray()
        }
    }

    @Test fun aCallerCancellationStopsTheEndpoint() = runTest {
        val endpoint = endpoint { testScheduler.currentTime }
        val body = CountGoalBodyService(endpoint, identity, clock = { testScheduler.currentTime })
        body.connect()
        val before = endpoint.stopCounter()
        val move = launch { body.move(0.9, 0.15) }
        runCurrent()
        move.cancel()
        runCurrent()
        assertTrue(endpoint.stopCounter() > before)
        assertEquals(BodyState.STOPPED, body.state.value.motionState)
    }

    @Test fun aTurnPlansBothSidesAndRotatesThePose() = runTest {
        val endpoint = endpoint { testScheduler.currentTime }
        val body = CountGoalBodyService(endpoint, identity, clock = { testScheduler.currentTime })
        body.connect()
        val turn = async { body.rotate(Math.PI / 2) }
        advanceUntilIdle()
        assertEquals(ActionResult.SUCCESS, turn.await())
        assertEquals(Math.PI / 2, body.state.value.pose.headingRad, 1e-9)
        // Positive radians are a LEFT turn: left wheels negative, right wheels positive.
        val first = endpoint.received.first { it.contains("MOVECOUNTS") }.split(' ')
        assertTrue(first[5].toInt() < 0 && first[6].toInt() < 0)
        assertTrue(first[7].toInt() > 0 && first[8].toInt() > 0)
    }

    @Test fun aTaskCancelledBeforeItRunsNeverPutsAGoalOnTheWire() = runTest {
        // Direct cancel is the path the review flagged: `cancel()` then `run()` must not send STOP and
        // then a MOVECOUNTS. Production reaches cancel only through `body.stop()`, which supersedes the
        // run first, but the task must not depend on that ordering to stay off the wire.
        val endpoint = endpoint { testScheduler.currentTime }
        val task = CountGoalTask(endpoint, identity, { testScheduler.currentTime }, pollMs = 20)
        task.cancel()
        val framesAfterCancel = endpoint.received.size
        val outcome = task.run(plan)
        assertEquals(MotionTaskState.CANCELLED, outcome.state)
        assertEquals("CANCELLED_BY_CALLER", outcome.detail)
        assertTrue(endpoint.received.drop(framesAfterCancel).none { it.contains("MOVECOUNTS") })
    }

    @Test fun anEmergencyLatchesUntilItIsAcknowledged() = runTest {
        // An emergency must not degrade into an ordinary stop. The next goal comes from the caller,
        // so without a latch this body would move again as soon as one arrived — while
        // MockBodyService would still refuse. The two simulated bodies must mean the same thing.
        val endpoint = endpoint { testScheduler.currentTime }
        val body = CountGoalBodyService(endpoint, identity, clock = { testScheduler.currentTime })
        body.connect()
        body.emergencyStop()
        val framesAfterEmergency = endpoint.received.size
        assertEquals(ActionResult.BLOCKED, body.move(0.1, 0.15))
        // Refused before dispatch: a latched body puts nothing on the wire.
        assertEquals(framesAfterEmergency, endpoint.received.size)
        assertEquals(0.0, body.state.value.pose.xM)
        body.acknowledgeEmergency()
        assertEquals(ActionResult.SUCCESS, body.move(0.1, 0.15))
    }

    @Test fun anObstacleBlocksBeforeAnyFrameIsSent() = runTest {
        val endpoint = endpoint { testScheduler.currentTime }
        val body = CountGoalBodyService(endpoint, identity, clock = { testScheduler.currentTime })
        body.connect()
        body.setObstacle(true)
        assertEquals(ActionResult.BLOCKED, body.move(0.1, 0.15))
        assertTrue(endpoint.received.isEmpty())
    }

    @Test fun aDisconnectedBodyRefusesMotion() = runTest {
        val endpoint = endpoint { testScheduler.currentTime }
        val body = CountGoalBodyService(endpoint, identity, clock = { testScheduler.currentTime })
        assertEquals(ActionResult.BLOCKED, body.move(0.1, 0.15))
        assertTrue(endpoint.received.isEmpty())
    }

    @Test fun aDroppedReplyDoesNotExtendTheLease() = runTest {
        // One silent frame in the middle must not be read as a live lease; the driver lapses and the
        // task reports stale feedback instead of hanging until the 30 s cap.
        val endpoint = DropOneEndpoint(identity, { testScheduler.currentTime })
        val task = CountGoalTask(endpoint, identity, { testScheduler.currentTime }, pollMs = 20)
        val outcome = async { task.run(plan) }
        advanceUntilIdle()
        assertEquals(MotionTaskState.LOST, outcome.await().state)
        assertEquals("FEEDBACK_STALE", outcome.await().detail)
    }

    /** Answers the first frame, then goes silent: the lease must lapse rather than renew itself. */
    private class DropOneEndpoint(
        private val identity: CountGoalIdentity,
        private val clock: () -> Long,
    ) : CountGoalEndpoint {
        override val source = MotionSource.SOFTWARE_SIM
        override fun firmwareNow(): Long = clock()
        private var answered = false
        private var sequence = 0L
        override fun stopCounter() = 0L
        override fun stop() = Unit
        override fun exchange(frame: String): ByteArray? {
            if (answered) return null
            answered = true
            sequence = frame.split(' ')[3].toLongOrNull() ?: return null
            return """{"protocol":"ESP-COMM/1.1","boot":${identity.boot},"at":${clock() and 0xffffffffL},"session":${identity.session},"epoch":${identity.epoch},"seq":$sequence,"ok":true,"result":"MOVECOUNTS"}"""
                .toByteArray()
        }
    }

    @Test fun progressStalenessUsesTheClockNotTheRenewalAck() = runTest {
        // Renewals are accepted forever but GOALSTATUS never arrives: the task must not wait for the
        // 30 s cap, and the ACKs must not refresh the progress bound.
        val endpoint = endpoint { testScheduler.currentTime }.apply { ackOnly = true }
        val task = CountGoalTask(endpoint, identity, { testScheduler.currentTime }, pollMs = 20)
        val outcome = async { task.run(plan) }
        advanceTimeBy(CountGoalTask.PROGRESS_STALE_MS + 500)
        advanceUntilIdle()
        assertEquals(MotionTaskState.LOST, outcome.await().state)
    }

    @Test fun aCancelledRunReportsAnUnconfirmedStopHonestly() = runTest {
        // A body whose stop counter never moves must not be reported as a confirmed stop.
        val endpoint = object : CountGoalEndpoint {
            override val source = MotionSource.SOFTWARE_SIM
            override fun firmwareNow(): Long = testScheduler.currentTime
            override fun stopCounter() = 0L
            override fun stop() = Unit
            override fun exchange(frame: String): ByteArray? = null
        }
        val task = CountGoalTask(endpoint, identity, { testScheduler.currentTime }, pollMs = 20)
        val outcome = async { task.run(plan) }
        runCurrent()
        task.cancel()
        advanceTimeBy(CountGoalTask.STOP_CONFIRM_MS + 100)
        advanceUntilIdle()
        assertEquals(MotionTaskState.CANCELLED, outcome.await().state)
        assertEquals(StopPhase.REQUESTED, outcome.await().stopPhase)
    }

    @Test fun thePollIntervalCannotOutrunTheLease() {
        assertFailsWith<IllegalArgumentException> {
            CountGoalTask(endpoint { 0 }, identity, pollMs = CountGoalTask.DEFAULT_LEASE_MS)
        }
    }

    @Test fun aLeaseLapseInsideTheEndpointSurfacesAsAStop() = runTest {
        // The task's renewals are dropped by the link, so its authorisation really lapses on the clock.
        // The old version never let the lease expire: the production simulator kept renewing and the test
        // ended the run with a manual `endpoint.stop()`. Here nothing is stopped by the test; the task
        // must reach LOST/FEEDBACK_STALE and confirm the stop by itself once the lease deadline passes.
        val clock = { testScheduler.currentTime }
        val endpoint = DroppedRenewalEndpoint(identity, clock)
        val task = CountGoalTask(endpoint, identity, clock, pollMs = 20)
        val before = endpoint.stopCounter()
        val outcome = async { task.run(plan) }
        advanceTimeBy(200); runCurrent()
        assertFalse(outcome.isCompleted, "inside the 250 ms lease the task must still be running")
        advanceTimeBy(200); runCurrent()
        advanceUntilIdle()
        val value = outcome.await()
        assertEquals(MotionTaskState.LOST, value.state, "a lapsed lease is stale feedback, not success")
        assertEquals("FEEDBACK_STALE", value.detail)
        assertEquals(StopPhase.ACKNOWLEDGED, value.stopPhase, "the task's own STOP must confirm the cut")
        assertTrue(endpoint.received.any { it.contains("RENEWCOUNTS") }, "the task really tried to renew")
        assertTrue(endpoint.droppedRenewals > 0, "the link really dropped those renewals")
        assertTrue(endpoint.stopCounter() > before, "the body was stopped without a test-side manual stop")
        assertEquals(1, endpoint.stopCalls, "the task, not the test, issued the stop")
    }

    /**
     * Accepts MOVECOUNTS, drops every RENEWCOUNTS on the floor, and answers GOALSTATUS with RUNNING.
     * No renewal ACK can extend the driver's deadline, so its own 250 ms lease really lapses.
     */
    private class DroppedRenewalEndpoint(
        private val identity: CountGoalIdentity,
        private val clock: () -> Long,
    ) : CountGoalEndpoint {
        override val source = MotionSource.SOFTWARE_SIM
        val received = mutableListOf<String>()
        var droppedRenewals = 0
        var stopCalls = 0
        private var sequence = 0L
        private var origin = 0L
        private var leaseExpiry = 0L
        private var bound = false
        private var stops = 0L

        override fun firmwareNow(): Long = clock()
        override fun stopCounter() = stops
        override fun stop() { stopCalls++; stops++ }

        override fun exchange(frame: String): ByteArray? {
            received += frame
            val tokens = frame.trim().split(' ')
            if (tokens.size < 5) return null
            val seq = tokens[3].toLongOrNull() ?: return null
            sequence = seq
            return when (tokens[4]) {
                "MOVECOUNTS" -> {
                    origin = seq
                    bound = true
                    leaseExpiry = clock() + (tokens.getOrNull(10)?.toLongOrNull() ?: 250L)
                    ack(seq, "MOVECOUNTS")
                }
                "RENEWCOUNTS" -> {
                    droppedRenewals++
                    // The frame never reached the firmware: the lease is not extended.
                    null
                }
                "GOALSTATUS" -> {
                    if (bound && clock() > leaseExpiry) { bound = false; stops++ }
                    goal(seq)
                }
                else -> null
            }
        }

        private fun ack(seq: Long, result: String) =
            """{"protocol":"ESP-COMM/1.1","boot":${identity.boot},"at":${clock() and 0xffffffffL},"session":${identity.session},"epoch":${identity.epoch},"seq":$seq,"ok":true,"result":"$result"}"""
                .toByteArray()

        private fun goal(seq: Long) =
            """{"protocol":"ESP-COMM/1.1","boot":${identity.boot},"at":${clock() and 0xffffffffL},"session":${identity.session},"epoch":${identity.epoch},"seq":$seq,"ok":true,"result":"GOALSTATUS","available":false,"goal":{"session":${identity.session},"epoch":${identity.epoch},"seq":$origin,"state":"RUNNING","reason":"ACCEPTED","delta":[40,40,40,40],"progress":[0,0,0,0]}}"""
                .toByteArray()
    }

    @Test fun aCancelledCoroutineStopsTheBodyBeforeItPropagates() = runTest {
        val endpoint = endpoint { testScheduler.currentTime }
        val task = CountGoalTask(endpoint, identity, { testScheduler.currentTime }, pollMs = 20)
        val before = endpoint.stopCounter()
        val job = launch { task.run(plan) }
        runCurrent()
        job.cancel()
        runCurrent()
        assertTrue(endpoint.stopCounter() > before)
    }

    @Test fun delayIsObservedSoTheLoopDoesNotSpin() = runTest {
        // Guards against a regression where the poll loop stops suspending: with a 20 ms poll the
        // first 100 ms of a 30 s cap must produce a handful of frames, not thousands.
        val endpoint = endpoint { testScheduler.currentTime }.apply { ackOnly = true }
        val task = CountGoalTask(endpoint, identity, { testScheduler.currentTime }, pollMs = 20)
        val job = launch { task.run(plan) }
        advanceTimeBy(100)
        runCurrent()
        assertTrue(endpoint.received.size in 2..12, "frames=${endpoint.received.size}")
        job.cancel()
        delay(1)
    }
}
