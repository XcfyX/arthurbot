package dev.mibot.runtime.remote

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Host checks reachability and press identity; the ESP/dual-link stack own TAKEOVER and ARM. */
class RemoteDriveGateTest {
    private fun wifi() = RemoteDriveInputs(
        connection = "CONNECTED",
        enabled = true,
        fault = false,
        receivedAtMs = 1_000,
        magnitude = 60,
        nowMs = 1_100,
        pressAlreadyLive = false,
        pressOwnedByRemote = false,
    )

    private fun ble() = RemoteBleDriveInputs(
        connected = true, fresh = true, enabled = true, fault = false,
        magnitude = 70, pressAlreadyLive = false, pressOwnedByRemote = false,
    )

    private fun usb() = RemoteUsbDriveInputs(
        connection = "CONNECTED", enabled = true, fault = false,
        receivedAtMs = 1_000, nowMs = 1_100, magnitude = 60,
        pressAlreadyLive = false, pressOwnedByRemote = false,
    )

    @Test fun firstRemotePressCanStartTakeoverWithoutPreexistingOwnerOrArm() {
        assertEquals(RemoteDriveDecision.Allow, RemoteDriveGate.evaluate(wifi(), driveEnabled = true))
        assertEquals(RemoteDriveDecision.Allow, RemoteDriveGate.evaluateBle(ble(), driveEnabled = true))
    }

    @Test fun disconnectedStaleAndFaultedLinksStillRefuse() {
        // The exact cause is asserted, not merely "some refusal": a stale check that started
        // refusing everything would have satisfied `is Refuse` for every case below.
        assertEquals(RemoteDriveDecision.Refuse("Wi-Fi 未连接"),
            RemoteDriveGate.evaluate(wifi().copy(connection = "DISCONNECTED"), driveEnabled = true))
        assertEquals(RemoteDriveDecision.Refuse("Wi-Fi 遥测过期"),
            RemoteDriveGate.evaluate(wifi().copy(receivedAtMs = 100, nowMs = 3_000), driveEnabled = true))
        assertEquals(RemoteDriveDecision.Refuse("Wi-Fi 遥测过期"),
            RemoteDriveGate.evaluate(wifi().copy(receivedAtMs = 1_200, nowMs = 1_100), driveEnabled = true))
        assertEquals(RemoteDriveDecision.Refuse("ESP 故障中"),
            RemoteDriveGate.evaluate(wifi().copy(fault = true), driveEnabled = true))
        assertEquals(RemoteDriveDecision.Refuse("BLE 遥测过期"),
            RemoteDriveGate.evaluateBle(ble().copy(fresh = false), driveEnabled = true))
        assertEquals(RemoteDriveDecision.Refuse("ESP enabled=false"),
            RemoteDriveGate.evaluateBle(ble().copy(enabled = false), driveEnabled = true))
    }

    @Test fun onlyTheExistingPressOwnerMayRenew() {
        val anotherPress = RemoteDriveDecision.Refuse("another control surface is already pressing")
        assertEquals(anotherPress, RemoteDriveGate.evaluate(wifi().copy(pressAlreadyLive = true), driveEnabled = true))
        assertEquals(anotherPress, RemoteDriveGate.evaluateBle(ble().copy(pressAlreadyLive = true), driveEnabled = true))
        assertEquals(RemoteDriveDecision.Allow,
            RemoteDriveGate.evaluate(wifi().copy(pressAlreadyLive = true, pressOwnedByRemote = true), driveEnabled = true))
        assertEquals(RemoteDriveDecision.Allow,
            RemoteDriveGate.evaluateBle(ble().copy(pressAlreadyLive = true, pressOwnedByRemote = true), driveEnabled = true))
    }

    @Test fun neutralHoldDoesNotCreateMotion() {
        assertEquals(RemoteDriveDecision.Refuse("幅值为 0"),
            RemoteDriveGate.evaluate(wifi().copy(magnitude = 0), driveEnabled = true))
        assertEquals(RemoteDriveDecision.Refuse("幅值为 0"),
            RemoteDriveGate.evaluateBle(ble().copy(magnitude = 0), driveEnabled = true))
    }

    @Test fun explicitDisableStillBlocksRemoteMotion() {
        // Refuse() with some other reason would pass `is Refuse`; the switch-off path must be the one
        // that answers, with its documented reason.
        assertEquals(RemoteDriveDecision.Refuse(RemoteDriveGate.DISABLED_REASON),
            RemoteDriveGate.evaluate(wifi(), driveEnabled = false))
        assertEquals(RemoteDriveDecision.Refuse(RemoteDriveGate.DISABLED_REASON),
            RemoteDriveGate.evaluateBle(ble(), driveEnabled = false))
    }

    @Test fun remoteManualDriveIsOnByDefault() {
        // The shipped default is on: a plain call (no explicit driveEnabled) reaches the link checks
        // and the healthy fixtures pass. Disabling is still possible per call.
        assertEquals(true, RemoteDriveGate.REMOTE_MANUAL_DRIVE_ENABLED)
        assertEquals(RemoteDriveDecision.Allow, RemoteDriveGate.evaluate(wifi()))
        assertEquals(RemoteDriveDecision.Allow, RemoteDriveGate.evaluateBle(ble()))
    }

    @Test
    fun aLatchedStopBlocksEveryManualLink() {
        // The gate previously had no STOP input at all: with fault=false/enabled=true a latched board
        // looked drivable, the HOLD reached DualLinkController and only then got voided. Refuse up
        // front with the latch reason, on all three first-class links.
        assertEquals(RemoteDriveDecision.Refuse(RemoteDriveGate.STOP_LATCHED_REASON),
            RemoteDriveGate.evaluate(wifi().copy(stopLatched = true), driveEnabled = true))
        assertEquals(RemoteDriveDecision.Refuse(RemoteDriveGate.STOP_LATCHED_REASON),
            RemoteDriveGate.evaluateBle(ble().copy(stopLatched = true), driveEnabled = true))
        assertEquals(RemoteDriveDecision.Refuse(RemoteDriveGate.STOP_LATCHED_REASON),
            RemoteDriveGate.evaluateUsb(usb().copy(stopLatched = true), driveEnabled = true))
    }

    @Test
    fun usbOnlyModeEvaluatesItsOwnLiveSampleNotWifi() {
        // In USB_ONLY the wired ESP is the manual link. The old call path fed Wi-Fi inputs into the
        // gate, so a working USB bench could be refused as "Wi-Fi 未连接" (or a dead Wi-Fi sample
        // could be substituted for the wired one).
        assertEquals(RemoteDriveDecision.Allow, RemoteDriveGate.evaluateUsb(usb(), driveEnabled = true))
        assertEquals(RemoteDriveDecision.Refuse("USB 未连接"),
            RemoteDriveGate.evaluateUsb(usb().copy(connection = "DISCONNECTED"), driveEnabled = true))
        assertEquals(RemoteDriveDecision.Refuse("USB 遥测过期"),
            RemoteDriveGate.evaluateUsb(usb().copy(receivedAtMs = 100, nowMs = 3_000), driveEnabled = true))
        assertEquals(RemoteDriveDecision.Refuse("ESP 故障中"),
            RemoteDriveGate.evaluateUsb(usb().copy(fault = true), driveEnabled = true))
        assertEquals(RemoteDriveDecision.Refuse("ESP enabled=false"),
            RemoteDriveGate.evaluateUsb(usb().copy(enabled = false), driveEnabled = true))
    }

    @Test
    fun usbPressOwnershipUsesTheSameOneGestureRule() {
        val anotherPress = RemoteDriveDecision.Refuse("another control surface is already pressing")
        assertEquals(anotherPress, RemoteDriveGate.evaluateUsb(usb().copy(pressAlreadyLive = true), driveEnabled = true))
        assertEquals(RemoteDriveDecision.Allow,
            RemoteDriveGate.evaluateUsb(usb().copy(pressAlreadyLive = true, pressOwnedByRemote = true), driveEnabled = true))
    }
}
