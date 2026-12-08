package dev.mibot.runtime.platform

import androidx.core.content.ContextCompat

/**
 * Debug-only `adb shell am broadcast` hooks for the scale.
 *
 * The receiver is **not exported**: only this app's own UID (or a shell/root broadcast on the device)
 * can deliver these actions. A third-party app must not be able to start a weigh or inject a bad
 * narration just by guessing an action string.
 */
object ScaleDebugReceiver {
    const val ACTION_SELFTEST = "dev.mibot.runtime.SCALE_SELFTEST"
    const val ACTION_WEIGH = "dev.mibot.runtime.SCALE_WEIGH"

    /** The exported flag every registration of this receiver must use. */
    val EXPORTED_FLAG = ContextCompat.RECEIVER_NOT_EXPORTED
}

/**
 * One registered handle with a guaranteed removal.
 *
 * Kept generic and Android-free so the register/unregister lifecycle can be unit-tested; the
 * `RobotViewModel` supplies the real receiver, filter and `ContextCompat` calls.
 */
class ReceiverRegistration<T>(
    private val create: () -> T,
    private val register: (T) -> Unit,
    private val unregister: (T) -> Unit,
) {
    private var handle: T? = null

    val registered: Boolean get() = handle != null

    /** Idempotent: a second call while registered does nothing. */
    fun open() {
        if (handle != null) return
        val next = create()
        register(next)
        handle = next
    }

    /** Idempotent and best-effort: a failed removal must not throw out of teardown. */
    fun close() {
        val current = handle ?: return
        handle = null
        runCatching { unregister(current) }
    }
}
