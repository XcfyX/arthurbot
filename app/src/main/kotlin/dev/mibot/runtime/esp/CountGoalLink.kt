package dev.mibot.runtime.esp

import dev.mibot.core.motion.CountGoalIdentity
import kotlinx.coroutines.flow.StateFlow

/**
 * The slice of the live ESP Wi-Fi client the count-goal observer needs.
 *
 * It exists so the observer can be tested on the JVM: `EspWifiClient` needs an Android `Context`
 * and a socket, while everything that decides *whether* to attach is this narrow surface — the
 * connection state, the firmware identity, the reply sink the wiring installs, and the three calls
 * a count-goal frame transport makes. The real client implements all of them, so it satisfies this
 * interface unchanged.
 */
interface CountGoalLink {
    /** The link's own state flow; only `connection`, `boot`, `session` and `espEpoch` are read. */
    val state: StateFlow<EspWifiState>

    /** The identity a count goal may be authorised under, or null when the link is not usable. */
    fun identity(): CountGoalIdentity?

    /** Where the attached transport's `ack` frames are delivered. Null = nothing attached. */
    var countGoalReplySink: ((ByteArray, Long, Long) -> Unit)?

    /**
     * Put one `W1 …` frame on the wire; the sequence it was sent under, or 0 when it could not be sent.
     *
     * Deliberately the same signatures [EspCountGoalControl] declares, because the transport already
     * speaks to that surface and [EspWifiClient] already implements both.
     */
    fun sendFrame(frame: String): Long

    /** The `stopCounter` last reported by telemetry, or null when the firmware reports none. */
    fun reportedStopCounter(): Long?

    /**
     * The firmware's own millisecond clock, as bounded by telemetry, or null when no clock sample
     * has been observed yet.
     *
     * Count-goal frames carry an absolute expiry the firmware checks against `millis()`; the phone
     * clock must never be used for that. Null is a refusal, not a zero.
     */
    fun firmwareNowMs(): Long? = null

    /** Cut output locally. Must not wait for an acknowledgement. */
    fun cutNow()
}
