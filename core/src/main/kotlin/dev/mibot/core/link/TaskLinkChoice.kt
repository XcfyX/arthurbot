package dev.mibot.core.link

/**
 * How the AUTO task link falls back from Wi-Fi to BLE.
 *
 * `navigationTaskStatus()` used to treat "Wi-Fi telemetry is fresh" as "Wi-Fi is the task link". That
 * skipped the health ranking the dual-link scorer already applies, so a link that is fresh but
 * degraded (no acknowledged control frame, RTT over budget, repeated reconnects) still won every
 * task submission over a healthy BLE link. This helper makes the choice explicit and testable.
 *
 * The incumbent Wi-Fi link is kept while its score is within [margin] of BLE, which is the same
 * hysteresis used for motion selection: a single slightly-better sample must not flap the link.
 */
enum class TaskLinkChoice { WIFI, BLE }

/**
 * Rank the two task links. A null score means "not usable for a task right now" (disconnected or
 * stale), not "score zero".
 */
fun chooseAutoTaskLink(
    wifi: LinkScore?,
    ble: LinkScore?,
    margin: Int = TASK_LINK_DEFAULT_MARGIN,
): TaskLinkChoice? {
    if (wifi == null && ble == null) return null
    if (ble == null) return TaskLinkChoice.WIFI
    if (wifi == null) return TaskLinkChoice.BLE
    val wifiEligible = wifi.state == LinkState.ELIGIBLE
    val bleEligible = ble.state == LinkState.ELIGIBLE
    return when {
        wifiEligible && !bleEligible -> TaskLinkChoice.WIFI
        bleEligible && !wifiEligible -> TaskLinkChoice.BLE
        // Keep Wi-Fi unless BLE is clearly better; both degraded keeps the incumbent.
        wifi.score + margin >= ble.score -> TaskLinkChoice.WIFI
        else -> TaskLinkChoice.BLE
    }
}

/** Same 15-point gain the motion scorer uses before it moves an incumbent. */
const val TASK_LINK_DEFAULT_MARGIN = 15
