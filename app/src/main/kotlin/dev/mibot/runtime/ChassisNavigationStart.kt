package dev.mibot.runtime

import dev.mibot.core.body.BodyService

/**
 * The emergency-latch rule for starting navigation.
 *
 * A dashboard STOP latches the Runtime into `EMERGENCY`. Starting a new navigation is an explicit
 * operator request, and for a **simulated** body it may clear that Runtime latch after a confirmed
 * standstill. A **real** chassis keeps its own emergency latch until an explicit acknowledgment
 * reaches the body: starting navigation must never read a software model's state and conclude that a
 * real chassis latch is clear. [BodyService.isSimulated] is the only thing consulted here; the
 * body's own state is never reinterpreted as permission.
 */
object ChassisNavigationStart {
    /** True only when a navigation start may clear the Runtime's emergency latch. */
    fun mayClearEmergency(body: BodyService): Boolean = body.isSimulated

    /**
     * Clear the Runtime latch only for a simulated body. The [clearSimulatedLatch] action is not
     * invoked at all for a real chassis, so a real body's latch cannot be cleared as a side effect of
     * navigation.
     */
    suspend fun confirmStart(body: BodyService, clearSimulatedLatch: suspend () -> Boolean): Boolean {
        if (!mayClearEmergency(body)) return false
        return clearSimulatedLatch()
    }
}
