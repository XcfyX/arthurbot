package dev.mibot.runtime.remote

/**
 * Owns a native media handle that one producer thread uses while another thread may
 * tear the whole stream down.
 *
 * [publish] and [release] run under the same monitor. That is exactly the property
 * the WebRTC path needs: a native `VideoSource` is never disposed while a frame is
 * inside its `capturerObserver`, and no later publish can observe a disposed handle.
 *
 * Keep the publish block short: it holds the monitor, so a teardown waits for at
 * most one in-flight frame.
 */
internal class ExclusiveMedia<T : Any>(private val dispose: (T) -> Unit) {
    private val lock = Any()
    private var handle: T? = null

    /** Install [value] for subsequent publishes. The caller owns any previous handle. */
    fun install(value: T) = synchronized(lock) { handle = value }

    /**
     * Runs [block] with the installed handle, serialised against [release].
     * Returns null when nothing is installed; the block is never called after the
     * handle has been released.
     */
    fun <R> publish(block: (T) -> R): R? = synchronized(lock) {
        val current = handle ?: return@synchronized null
        block(current)
    }

    /**
     * Disposes the installed handle. Waits for an in-flight [publish] to return before
     * touching the native object. [onReleased] runs under the same monitor, so
     * producer-only state can be cleared atomically with the handle.
     */
    fun release(onReleased: () -> Unit = {}) {
        synchronized(lock) {
            val current = handle ?: run {
                onReleased()
                return
            }
            handle = null
            onReleased()
            dispose(current)
        }
    }

    /** Current handle; exposed for lifecycle assertions. */
    fun current(): T? = synchronized(lock) { handle }
}
