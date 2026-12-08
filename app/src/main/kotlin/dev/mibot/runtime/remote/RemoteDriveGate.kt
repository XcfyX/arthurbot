package dev.mibot.runtime.remote

/**
 * Remote HOLD has the same one-gesture acquisition path as the Mi9 pad.
 * It checks the link and the human-press owner, not whether ARM/TAKEOVER has
 * already succeeded: DualLinkController starts those after beginHold().
 * The ESP remains the authority on motion ownership, ARM, tasks, STOP and watchdog.
 */
data class RemoteDriveInputs(
    val connection: String,
    val enabled: Boolean,
    val fault: Boolean,
    val receivedAtMs: Long,
    val magnitude: Int,
    val nowMs: Long,
    val pressAlreadyLive: Boolean,
    val pressOwnedByRemote: Boolean,
    /** Runtime STOP latch or a firmware e-stop latch. A latched controller may not accept HOLD. */
    val stopLatched: Boolean = false,
)

data class RemoteBleDriveInputs(
    val connected: Boolean,
    val fresh: Boolean,
    val enabled: Boolean,
    val fault: Boolean,
    val magnitude: Int,
    val pressAlreadyLive: Boolean,
    val pressOwnedByRemote: Boolean,
    val stopLatched: Boolean = false,
)

/** USB is a first-class manual link (D041); it is gated by its own live sample, not Wi-Fi's. */
data class RemoteUsbDriveInputs(
    val connection: String,
    val enabled: Boolean,
    val fault: Boolean,
    val receivedAtMs: Long,
    val nowMs: Long,
    val magnitude: Int,
    val pressAlreadyLive: Boolean,
    val pressOwnedByRemote: Boolean,
    val stopLatched: Boolean = false,
    /** USB polling pauses during a live press; a recent control ACK is the liveness signal then. */
    val lastControlAckAtMs: Long = 0,
)

sealed interface RemoteDriveDecision {
    data object Allow : RemoteDriveDecision
    data class Refuse(val reason: String) : RemoteDriveDecision
}

object RemoteDriveGate {
    /** On by default on this host; flip this single switch to false to disable remote continuous drive globally. */
    const val REMOTE_MANUAL_DRIVE_ENABLED = true
    const val DISABLED_REASON =
        "remote continuous drive is switched off on this host " +
            "(STOP / emergency stop / semantic actions still work)"
    const val STOP_LATCHED_REASON =
        "STOP/急停锁存中，远程手动驾驶已封锁；解除锁存并重新接管后才能驾驶"

    fun evaluate(inputs: RemoteDriveInputs, driveEnabled: Boolean = REMOTE_MANUAL_DRIVE_ENABLED): RemoteDriveDecision {
        if (!driveEnabled) return RemoteDriveDecision.Refuse(DISABLED_REASON)
        if (inputs.stopLatched) return RemoteDriveDecision.Refuse(STOP_LATCHED_REASON)
        if (inputs.pressAlreadyLive && !inputs.pressOwnedByRemote)
            return RemoteDriveDecision.Refuse("another control surface is already pressing")
        val reason = when {
            inputs.connection != "CONNECTED" -> "Wi-Fi 未连接"
            inputs.receivedAtMs <= 0 || inputs.nowMs - inputs.receivedAtMs !in 0..2_000L ->
                "Wi-Fi 遥测过期"
            !inputs.enabled -> "ESP enabled=false"
            inputs.fault -> "ESP 故障中"
            inputs.magnitude == 0 -> "幅值为 0"
            else -> null
        }
        return if (reason == null) RemoteDriveDecision.Allow else RemoteDriveDecision.Refuse(reason)
    }

    fun evaluateBle(inputs: RemoteBleDriveInputs, driveEnabled: Boolean = REMOTE_MANUAL_DRIVE_ENABLED): RemoteDriveDecision {
        if (!driveEnabled) return RemoteDriveDecision.Refuse(DISABLED_REASON)
        if (inputs.stopLatched) return RemoteDriveDecision.Refuse(STOP_LATCHED_REASON)
        if (inputs.pressAlreadyLive && !inputs.pressOwnedByRemote)
            return RemoteDriveDecision.Refuse("another control surface is already pressing")
        val reason = when {
            !inputs.connected -> "BLE 未连接"
            !inputs.fresh -> "BLE 遥测过期"
            !inputs.enabled -> "ESP enabled=false"
            inputs.fault -> "ESP 故障中"
            inputs.magnitude == 0 -> "幅值为 0"
            else -> null
        }
        return if (reason == null) RemoteDriveDecision.Allow else RemoteDriveDecision.Refuse(reason)
    }

    fun evaluateUsb(inputs: RemoteUsbDriveInputs, driveEnabled: Boolean = REMOTE_MANUAL_DRIVE_ENABLED): RemoteDriveDecision {
        if (!driveEnabled) return RemoteDriveDecision.Refuse(DISABLED_REASON)
        if (inputs.stopLatched) return RemoteDriveDecision.Refuse(STOP_LATCHED_REASON)
        if (inputs.pressAlreadyLive && !inputs.pressOwnedByRemote)
            return RemoteDriveDecision.Refuse("another control surface is already pressing")
        val sampleFresh = inputs.receivedAtMs > 0 && inputs.nowMs - inputs.receivedAtMs in 0..2_000L
        // While this console owns a live press, the USB client stops read-only polling to protect
        // the 200 ms motor lease. A fresh control ACK is then the honest liveness signal, not a
        // read-only sample the client deliberately did not take.
        val controlFresh = inputs.pressAlreadyLive && inputs.pressOwnedByRemote &&
            inputs.lastControlAckAtMs > 0 && inputs.nowMs - inputs.lastControlAckAtMs in 0..1_000L
        val reason = when {
            inputs.connection != "CONNECTED" -> "USB 未连接"
            !sampleFresh && !controlFresh -> "USB 遥测过期"
            !inputs.enabled -> "ESP enabled=false"
            inputs.fault -> "ESP 故障中"
            inputs.magnitude == 0 -> "幅值为 0"
            else -> null
        }
        return if (reason == null) RemoteDriveDecision.Allow else RemoteDriveDecision.Refuse(reason)
    }
}
