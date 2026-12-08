package dev.mibot.core.ble

import java.util.concurrent.atomic.AtomicLong

/**
 * STOP generation fence for a finite-goal upload.
 *
 * [BleOperationScheduler.stopQueued] only answers "is a STOP queued *right now*". It clears as soon as
 * the STOP finishes, so an upload that captured "no STOP" earlier can still reach `TASKCOMMIT` after
 * the STOP has already cut the motors. This fence is bumped by every STOP/ESTOP and never cleared: a
 * submission takes a token at entry and must still hold the same token at commit. A STOP in between
 * therefore voids the upload even after the scheduler flag has drained.
 */
class FiniteGoalCommitFence {
    private val generation = AtomicLong(0)

    /** Called the moment a STOP/ESTOP is issued, before the frame is queued. */
    fun stop() = generation.incrementAndGet()

    /** Token captured by one upload at entry. */
    fun token(): Long = generation.get()

    /** True only when no STOP happened since [token] was taken and none is queued now. */
    fun mayCommit(token: Long, stopQueued: Boolean = false): Boolean =
        !stopQueued && generation.get() == token
}
