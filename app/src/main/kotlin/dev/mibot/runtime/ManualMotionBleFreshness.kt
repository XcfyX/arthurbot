package dev.mibot.runtime

/**
 * The BLE snapshot freshness window of `RobotViewModel.evaluateManualMotionGate`.
 *
 * BLE STATUS READ was measured at roughly one read every 800 ms. While the manual gate shared the
 * Wi-Fi 500 ms window, about 300 ms of every cycle fell outside it, and a press started there was
 * refused as `PRESS_REFUSED ... ble=Unproven(reason=STALE_SNAPSHOT)`; `MotionStopAutoStop` then
 * classified the unconfirmed link as `AUTO_STOP_REFUSED:OTHER_REFUSAL`. One full read cycle plus
 * scheduling jitter is 1000 ms. The window is widened, not removed: a missed cycle still makes the
 * snapshot stale.
 *
 * This only decides freshness. Link generations, the STOP receipt and the latch remain the
 * authority in `SafetyStopProof.prove`, and `MotionStopAutoStop.MAX_STATUS_AGE_MS` (the firmware
 * snapshot used by the autonomous stop condition) stays 500 ms, independent of this gate.
 */
internal object ManualMotionBleFreshness {
    const val WINDOW_MS = 1_000L

    fun isFresh(
        connection: String,
        fresh: Boolean,
        fault: Boolean?,
        receivedAt: Long,
        now: Long,
    ): Boolean = connection == "CONNECTED" && fresh && fault == false && receivedAt > 0 &&
        now - receivedAt in 0..WINDOW_MS
}
