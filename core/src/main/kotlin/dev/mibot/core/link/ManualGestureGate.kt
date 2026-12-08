package dev.mibot.core.link

/** One physical gesture at a time, including one cancelled by STOP until its pointer is released. */
class ManualGestureGate {
    private var active = false
    fun begin(authorize: () -> Boolean): Boolean {
        if (active || !authorize()) return false
        active = true
        return true
    }
    fun end() { active = false }
    fun continueWhileOwned(stillOwned: Boolean): Boolean {
        if (!stillOwned) active = false
        return active
    }
}

/** A local gesture may acknowledge one STOP epoch; a later STOP fences it again. */
class ManualStopFence {
    private var authorizedEpoch = Long.MIN_VALUE
    @Synchronized fun isLatched(latched: Boolean, epoch: Long) = latched && authorizedEpoch != epoch
    @Synchronized fun authorize(epoch: Long) { authorizedEpoch = epoch }
}
