package dev.mibot.core.link

/**
 * Whether a transport should be told to STOP before its teardown closes it.
 *
 * A finite `MOVE`/`ROT`/`ARC`/`TASK` keeps running on the ESP after the app drops its socket, so a
 * close that just disconnects can leave the car moving until its firmware deadline. `UsbEspClient`
 * already sends one best-effort STOP in `close()`; BLE and the direct Wi-Fi link use this policy so
 * they make the same decision instead of relying on a manual press having been released.
 *
 * The statuses are the ones each client publishes. "SENT" is not "acknowledged": only an ESP
 * acknowledgement counts as already stopped. A frame that is already queued must be flushed rather
 * than duplicated.
 */
object LinkCloseStopPolicy {
    private val wifiAcknowledged = setOf("ESP_ACK_STOP", "HTTP_ACK_STOP")
    private val bleInFlight = setOf("SENDING", "SENT_UNCONFIRMED")

    /** True when the direct Wi-Fi link still needs one STOP written before `disconnect()`. */
    fun wifiSendStop(
        connected: Boolean,
        hasSession: Boolean,
        stopAck: String,
        estopLatched: Boolean?,
    ): Boolean = connected && hasSession && estopLatched != true &&
        stopAck !in wifiAcknowledged && stopAck != "SENT_NOT_ACKNOWLEDGED" &&
        !(stopAck == "ESP_ACK_ESTOP" && estopLatched == false)

    /** True when BLE still needs one STOP request before the GATT is closed. */
    fun bleSendStop(
        connected: Boolean,
        hasSession: Boolean,
        stopQueued: Boolean,
        stopResult: String,
        estopLatched: Boolean?,
    ): Boolean = connected && hasSession && estopLatched != true && !stopQueued &&
        stopResult !in bleInFlight && stopResult != "ACK_ACCEPTED"

    /** True when a STOP frame may already be on the wire and must be flushed before closing. */
    fun bleWaitForFlush(
        connected: Boolean,
        hasSession: Boolean,
        stopQueued: Boolean,
        stopResult: String,
    ): Boolean = connected && hasSession && (stopQueued || stopResult in bleInFlight)

    /** True when the direct Wi-Fi link sent its STOP but has no acknowledgement or failure yet. */
    fun wifiStopUnconfirmed(stopAck: String): Boolean = stopAck == "SENT_NOT_ACKNOWLEDGED"

    /** True when the link is up and a sent STOP has not settled; the close must wait for it. */
    fun wifiWaitForFlush(
        connected: Boolean,
        hasSession: Boolean,
        stopAck: String,
    ): Boolean = connected && hasSession && wifiStopUnconfirmed(stopAck)

    /** What the BLE close-time flush loop should do next: wait for the wire, send one STOP, or close. */
    enum class BleFlushStep { WAIT, SEND, CLOSE }

    /**
     * One iteration of the close-time STOP flush.
     *
     * A queued STOP, an ATT operation still in flight or a STOP result that is only `SENDING`/
     * `SENT_UNCONFIRMED` is not a reason to send again: it is a reason to keep the GATT open until the
     * frame lands. Sending beside that queued STOP was the race `BleOperationFence.begin()` rejected.
     */
    fun bleFlushStep(
        connected: Boolean,
        hasSession: Boolean,
        stopQueued: Boolean,
        operationActive: Boolean,
        stopResult: String,
        estopLatched: Boolean?,
    ): BleFlushStep = when {
        !connected || !hasSession -> BleFlushStep.CLOSE
        operationActive || bleWaitForFlush(connected, hasSession, stopQueued, stopResult) -> BleFlushStep.WAIT
        bleSendStop(connected, hasSession, stopQueued, stopResult, estopLatched) -> BleFlushStep.SEND
        else -> BleFlushStep.CLOSE
    }
}
