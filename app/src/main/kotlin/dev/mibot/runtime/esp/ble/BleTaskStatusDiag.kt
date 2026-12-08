package dev.mibot.runtime.esp.ble

/**
 * Whether the TASKSTATUS "missing reply" diagnostics ladder runs.
 *
 * The ladder (RESP_RETRY_1 / STATUS_PROBE / RESP_RETRY_2, ~17 s of extra budget) was added on
 * 2026-11-26 while the link was losing TASKSTATUS replies, to tell "read never reached the host
 * task" apart from "reply never left the ESP" before a timeout tore the GATT down. With the link
 * healthy again (boot 1116001417: 925 exchanges in 2.5 min, 0 drops, TASKSTATUS 39 ms) the ladder
 * would only stretch one lost reply inside a poll path, so it stays [DEFAULT_ENABLED] = false.
 *
 * Off means the v15 behaviour: one RESPONSE read; a timeout closes the link exactly as before.
 * An engineer can turn it on from the BLE setup screen for field diagnosis only.
 */
internal object BleTaskStatusDiag {
    /** SharedPreferences key inside the "esp-ble" preferences. */
    const val PREF_KEY = "taskStatusDiagRetry"

    /** Default off: the retry ladder never runs unless someone enables it for field diagnosis. */
    const val DEFAULT_ENABLED = false

    /** The ladder is only meaningful for TASKSTATUS and only when the switch is on. */
    fun ladderEnabled(verb: String, preference: Boolean): Boolean = preference && verb == "TASKSTATUS"
}
