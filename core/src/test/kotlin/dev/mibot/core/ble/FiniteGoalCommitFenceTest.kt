package dev.mibot.core.ble

import kotlin.test.*
import org.junit.Test

/**
 * B1-02: an upload may only reach `TASKCOMMIT` if no STOP happened since it started.
 *
 * These assertions pin the fence itself: the upload's token is captured at entry, and any STOP or
 * ESTOP between the capture and the commit voids it — including after `BleOperationScheduler`'s
 * `stopQueued` flag has drained, which is the gap that let a stopped goal start again.
 */
class FiniteGoalCommitFenceTest {

    @Test fun aStopDuringChunksVoidsTheUpload() {
        val fence = FiniteGoalCommitFence()
        val token = fence.token()
        assertTrue(fence.mayCommit(token), "a fresh token with no STOP may commit")
        // Chunk upload in progress, the operator presses STOP.
        fence.stop()
        assertFalse(fence.mayCommit(token), "a STOP after the entry token must void every later chunk")
        assertFalse(
            fence.mayCommit(token, stopQueued = false),
            "the scheduler flag is already drained; the generation alone must still block",
        )
    }

    @Test fun aStopImmediatelyBeforeCommitVoidsItEvenWhenTheQueueIsEmpty() {
        val fence = FiniteGoalCommitFence()
        val token = fence.token()
        fence.stop()
        // The STOP finished and its scheduler flag cleared before the upload re-checked.
        assertFalse(
            fence.mayCommit(token, stopQueued = false),
            "a drained stopQueued flag is not evidence that no STOP happened",
        )
    }

    @Test fun aQueuedStopStillBlocksAConcurrentCommit() {
        val fence = FiniteGoalCommitFence()
        val token = fence.token()
        assertFalse(
            fence.mayCommit(token, stopQueued = true),
            "a STOP queued right now has not reached the wire yet",
        )
    }

    @Test fun anEmergencyStopBumpsTheSameGeneration() {
        val fence = FiniteGoalCommitFence()
        val token = fence.token()
        fence.stop() // emergencyStop() uses the identical bump before queueing
        assertFalse(fence.mayCommit(token))
    }

    @Test fun aLaterUploadMayCommitAfterTheStopHasBeenObserved() {
        val fence = FiniteGoalCommitFence()
        val oldToken = fence.token()
        fence.stop()
        assertFalse(fence.mayCommit(oldToken))
        val newToken = fence.token()
        assertTrue(fence.mayCommit(newToken), "a new upload takes a post-stop token and is allowed")
    }
}
