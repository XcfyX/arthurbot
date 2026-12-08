package dev.mibot.runtime.remote

/**
 * One remote joystick gesture's ownership of the remote HOLD.
 *
 * The composable ends a press from `onDragEnd`, `onDragCancel` **and** from the `finally` around
 * the drag detector. Compose cancels the pointer-input coroutine without delivering
 * `onDragCancel` when the pad flips to disabled or the page leaves, and the old remote joystick
 * only released inside those callbacks — the chassis then kept renewing its last vector until the
 * Host/ESP lease expired.
 *
 * One release per gesture: whichever path runs first wins, and a cancelled gesture cannot resume
 * from the stale vector.
 */
internal class RemotePressSession(private val releaseDrive: () -> Unit) {
    var holding: Boolean = false
        private set
    private var active = false

    /** A new drag gesture. */
    fun begin() {
        active = true
        holding = false
    }

    /** Mirrors the result of `beginRemoteDrive`; a cancelled gesture can never look held. */
    fun markHolding(value: Boolean) {
        if (active) holding = value
    }

    /** Joystick back to the dead zone: end this vector but keep the gesture alive. */
    fun endVector() {
        if (!active) return
        val wasHolding = holding
        holding = false
        if (wasHolding) releaseDrive()
    }

    /** End/cancel/finally converge here. */
    fun cancel() {
        if (!active) return
        active = false
        val wasHolding = holding
        holding = false
        if (wasHolding) releaseDrive()
    }
}
