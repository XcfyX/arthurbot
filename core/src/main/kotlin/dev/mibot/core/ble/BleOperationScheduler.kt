package dev.mibot.core.ble

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Which priority lane an ATT operation belongs to (ruling #549 Q5).
 *
 * The ESP shares one ATT slot between a 250 ms DRIVE lease, the telemetry poll and the diagnostic
 * reads. Without an explicit lane a 600 ms TASKSTATUS read could take the slot in the middle of a
 * press and cost the operator a whole lease. Lanes make the intent explicit:
 *  - [CONTROL]    press hand-over, ARM, DRIVE renewals, STOP and finite-task control frames;
 *  - [TELEMETRY]  the status/heartbeat poll; yields to a queued CONTROL frame unless it is urgent
 *                 (the caller escalates when its own sample is about to fall out of the freshness
 *                 window);
 *  - [DIAGNOSTIC] snapshot/trajectory/odometry reads; never competes with a press or a queued
 *                 control frame, and is simply refused while either is live.
 */
enum class BleOpLane { CONTROL, TELEMETRY, DIAGNOSTIC }

/**
 * One in-flight ATT transaction.
 *
 * Background polls never queue, control acquisition may wait briefly, and every STOP takes the
 * priority lane:
 *  - a STOP waits at most [STOP_WAIT_MS] for the transaction that is already on GATT, so a
 *    stuck 8-second ATT read cannot hold the stop;
 *  - a second STOP arriving while the first is running is queued (never silently discarded),
 *    because STOP and ESTOP are different frames;
 *  - normal/control operations are refused as soon as a STOP is waiting, so they cannot jump
 *    ahead of the stop lane.
 *
 * On top of that, [BleOpLane] orders ordinary work: a live press ([motionHoldActive]) or a control
 * frame already waiting ([controlQueued]) shuts out diagnostic reads, and shuts out telemetry reads
 * unless the caller marks them urgent.
 */
class BleOperationScheduler {
    private val serial = Mutex()
    private val waiters = Any()
    private var stopWaiters = 0
    private var controlWaiters = 0

    /** True while any STOP/ESTOP is waiting for, or holding, the ATT slot. */
    val stopQueued: Boolean
        get() = synchronized(waiters) { stopWaiters > 0 }

    /** A second safety frame is waiting, so the current STOP should hand the link over promptly. */
    val anotherStopQueued: Boolean
        get() = synchronized(waiters) { stopWaiters > 1 }

    /** True while at least one [BleOpLane.CONTROL] operation is waiting for or holding the slot. */
    val controlQueued: Boolean
        get() = synchronized(waiters) { controlWaiters > 0 }

    /**
     * Set by the press renewal loop for as long as a hold is driving the wheels. A diagnostic read
     * must not take the shared ATT slot while this is true: the ESP answers the renewal inside a
     * 250 ms lease, and one lost slot is felt as "moved once then stopped".
     */
    @Volatile
    var motionHoldActive: Boolean = false

    suspend fun run(
        priorityStop: Boolean = false,
        waitForSlot: Boolean = false,
        lane: BleOpLane = BleOpLane.CONTROL,
        urgentTelemetry: Boolean = false,
        changed: () -> Unit = {},
        block: suspend () -> Unit,
    ): Boolean {
        if (priorityStop) return runStop(changed, block)

        if (laneBlocked(lane, urgentTelemetry)) return false
        val counted = lane == BleOpLane.CONTROL
        if (counted) synchronized(waiters) { controlWaiters++ }
        var locked = false
        try {
            locked = serial.tryLock()
            if (!locked && !waitForSlot) return false
            changed()
            if (!locked) {
                // One-shot TAKEOVER/ARM/RELEASE and finite-task operations may wait behind one
                // active ATT read, but never sit ahead of a queued STOP.
                val acquired = withTimeoutOrNull(CONTROL_QUEUE_WAIT_MS) {
                    serial.lock()
                    true
                } ?: false
                if (!acquired) return false
                locked = true
            }
            // Re-check after the lock: a STOP or a control frame may have arrived while waiting.
            if (laneBlocked(lane, urgentTelemetry)) return false
            block()
            return true
        } finally {
            if (locked) serial.unlock()
            if (counted) synchronized(waiters) { controlWaiters-- }
            changed()
        }
    }

    /**
     * A STOP is always refused; diagnostic work is refused while a press or a control frame is
     * live; telemetry work is refused while a control frame is live unless it declares itself
     * urgent. A control frame is never blocked by its own lane counter.
     */
    private fun laneBlocked(lane: BleOpLane, urgentTelemetry: Boolean): Boolean {
        if (stopQueued) return true
        return when (lane) {
            BleOpLane.CONTROL -> false
            BleOpLane.DIAGNOSTIC -> motionHoldActive || controlQueued
            BleOpLane.TELEMETRY -> !urgentTelemetry && controlQueued
        }
    }

    private suspend fun runStop(changed: () -> Unit, block: suspend () -> Unit): Boolean {
        val behindAnotherStop = synchronized(waiters) {
            stopWaiters++
            stopWaiters > 1
        }
        changed()
        var locked = false
        try {
            // Behind another STOP there is already a safety frame in flight, so waiting for that
            // one ATT round trip is correct. In front of an ordinary transaction the stop budget
            // is short: the caller turns a timeout into an explicit failure/unconfirmed result.
            locked = withTimeout(if (behindAnotherStop) EspBleProtocol.OPERATION_MS else STOP_WAIT_MS) {
                serial.lock()
                true
            }
            block()
            return true
        } finally {
            if (locked) serial.unlock()
            synchronized(waiters) { stopWaiters-- }
            changed()
        }
    }

    private companion object {
        const val CONTROL_QUEUE_WAIT_MS = 400L

        /** One ATT frame plus stack round trip; below this a normal read is not cut short. */
        const val STOP_WAIT_MS = 1_000L
    }
}