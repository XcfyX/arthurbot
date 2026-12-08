package dev.mibot.runtime.ui

/**
 * One pointer gesture's ownership of the manual hold and of [dev.mibot.core.link.ManualGestureGate].
 *
 * The joystick ends a press from three places: a normal drag end, `onDragCancel`, and the `finally`
 * around the gesture detector. The `finally` is the one that matters when the pointer-input
 * coroutine is cancelled by a key change (the pad flipping to disabled, or the page leaving):
 * Compose does not deliver `onDragCancel` for that, so without a single guarded release the hold
 * stays live, the gesture gate stays occupied, and a later speed change re-sends motion from the
 * stale position.
 */
internal class PadHoldSession(
    private val endHold: (reason: String) -> Unit,
    private val endGate: () -> Unit,
) {
    var gateHeld: Boolean = false
        private set
    var held: Boolean = false
        private set
    private var released = true

    /** A new gesture may claim the gate. Reuses the instance: the previous gesture must have ended. */
    fun beginGate(begin: () -> Boolean): Boolean {
        if (gateHeld) return false
        released = false
        gateHeld = begin()
        return gateHeld
    }

    /** Mirrors the result of the actual `beginHold`; a released session can never look held. */
    fun markHeld(value: Boolean) {
        if (released) return
        held = value
    }

    /** Exactly one release per gesture. Safe to call from end, cancel and `finally`. */
    fun release(reason: String) {
        if (released) return
        released = true
        val hadHold = held
        val hadGate = gateHeld
        held = false
        gateHeld = false
        if (hadHold) endHold(reason)
        if (hadGate) endGate()
    }
}
