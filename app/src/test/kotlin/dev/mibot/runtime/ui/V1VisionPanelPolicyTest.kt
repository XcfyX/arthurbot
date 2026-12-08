package dev.mibot.runtime.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class V1VisionPanelPolicyTest {

    private fun healthyWifi(
        armed: Boolean = false,
        fault: Boolean = false,
        estopLatched: Boolean = false,
        receivedAtMs: Long = 9_900L,
    ) = V1VisionPanelPolicy.WifiLinkSnapshot(
        connected = true,
        armed = armed,
        fault = fault,
        estopLatched = estopLatched,
        receivedAtMs = receivedAtMs,
    )

    private fun disconnectedBle() = V1VisionPanelPolicy.BleLinkSnapshot(
        connected = false,
        armed = null,
        fault = false,
        estopLatched = false,
        freshFlag = false,
        receivedAtMs = 0L,
    )

    private fun disconnectedUsb() = V1VisionPanelPolicy.UsbLinkSnapshot(
        connected = false,
        enabled = false,
        fault = false,
        receivedAtMs = 0L,
    )

    private fun readyGateInput(
        link: V1VisionPanelPolicy.ResolvedLinkStatus = V1VisionPanelPolicy.resolveLinkStatus(
            mode = "DUAL",
            activeLink = "WIFI",
            wifi = healthyWifi(armed = false),
            ble = disconnectedBle(),
            usb = disconnectedUsb(),
            nowMs = 10_000L,
            telemetryMaxAgeMs = 1_500L,
        ),
    ) = V1VisionPanelPolicy.AutonomyGateInput(
        experimentEnabled = true,
        navigatorActive = false,
        calibrationVerified = true,
        emergencyState = false,
        motionStopLatch = false,
        link = link,
        depthFresh = true,
        floorFresh = true,
        targetValid = true,
    )

    @Test
    fun `B6d-01 allows autonomy when unlatched healthy and fresh even before pre-ARM`() {
        val verdict = V1VisionPanelPolicy.evaluateAutonomyGate(readyGateInput())
        assertTrue(verdict.canStartAutonomy)
        assertTrue(verdict.blockers.isEmpty())
        assertTrue(verdict.statusSummary.contains("ARM：未 ARM"))
        assertTrue(verdict.statusSummary.contains("链路：Wi-Fi"))
    }

    @Test
    fun `B6d-01 displays armed state explicitly when link is already armed`() {
        val link = V1VisionPanelPolicy.resolveLinkStatus(
            mode = "DUAL",
            activeLink = "WIFI",
            wifi = healthyWifi(armed = true),
            ble = disconnectedBle(),
            usb = disconnectedUsb(),
            nowMs = 10_000L,
            telemetryMaxAgeMs = 1_500L,
        )
        val verdict = V1VisionPanelPolicy.evaluateAutonomyGate(readyGateInput(link))
        assertTrue(verdict.canStartAutonomy)
        assertTrue(verdict.statusSummary.contains("ARM：已 ARM"))
    }

    @Test
    fun `B6d-01 blocks on emergency state motion latch or ESP estop latch`() {
        val emergencyVerdict = V1VisionPanelPolicy.evaluateAutonomyGate(
            readyGateInput().copy(emergencyState = true),
        )
        assertFalse(emergencyVerdict.canStartAutonomy)
        assertTrue(emergencyVerdict.blockers.contains("急停锁存未复位"))

        val stopLatchVerdict = V1VisionPanelPolicy.evaluateAutonomyGate(
            readyGateInput().copy(motionStopLatch = true),
        )
        assertFalse(stopLatchVerdict.canStartAutonomy)
        assertTrue(stopLatchVerdict.blockers.contains("急停锁存未复位"))

        val espLatchedLink = V1VisionPanelPolicy.resolveLinkStatus(
            mode = "DUAL",
            activeLink = "WIFI",
            wifi = healthyWifi(estopLatched = true),
            ble = disconnectedBle(),
            usb = disconnectedUsb(),
            nowMs = 10_000L,
            telemetryMaxAgeMs = 1_500L,
        )
        val espLatchVerdict = V1VisionPanelPolicy.evaluateAutonomyGate(readyGateInput(espLatchedLink))
        assertFalse(espLatchVerdict.canStartAutonomy)
        assertTrue(espLatchVerdict.blockers.contains("急停锁存未复位"))
    }

    @Test
    fun `B6d-01 blocks on disconnected faulted or stale telemetry links`() {
        val disconnected = V1VisionPanelPolicy.resolveLinkStatus(
            mode = "DUAL",
            activeLink = "NONE",
            wifi = healthyWifi().copy(connected = false),
            ble = disconnectedBle(),
            usb = disconnectedUsb(),
            nowMs = 10_000L,
            telemetryMaxAgeMs = 1_500L,
        )
        val vDisconnected = V1VisionPanelPolicy.evaluateAutonomyGate(readyGateInput(disconnected))
        assertFalse(vDisconnected.canStartAutonomy)
        assertTrue(vDisconnected.blockers.contains("ESP 链路未连接"))

        val faulted = V1VisionPanelPolicy.resolveLinkStatus(
            mode = "DUAL",
            activeLink = "WIFI",
            wifi = healthyWifi(fault = true),
            ble = disconnectedBle(),
            usb = disconnectedUsb(),
            nowMs = 10_000L,
            telemetryMaxAgeMs = 1_500L,
        )
        val vFaulted = V1VisionPanelPolicy.evaluateAutonomyGate(readyGateInput(faulted))
        assertFalse(vFaulted.canStartAutonomy)
        assertTrue(vFaulted.blockers.contains("ESP 链路故障"))

        val staleTelemetry = V1VisionPanelPolicy.resolveLinkStatus(
            mode = "DUAL",
            activeLink = "WIFI",
            wifi = healthyWifi(receivedAtMs = 8_000L),
            ble = disconnectedBle(),
            usb = disconnectedUsb(),
            nowMs = 10_000L,
            telemetryMaxAgeMs = 1_500L,
        )
        val vStale = V1VisionPanelPolicy.evaluateAutonomyGate(readyGateInput(staleTelemetry))
        assertFalse(vStale.canStartAutonomy)
        assertTrue(vStale.blockers.contains("ESP 遥测过期"))
    }

    @Test
    fun `B6d-01 blocks on stale depth or floor evidence and unverified calibration`() {
        val staleDepth = V1VisionPanelPolicy.evaluateAutonomyGate(
            readyGateInput().copy(depthFresh = false),
        )
        assertFalse(staleDepth.canStartAutonomy)
        assertTrue(staleDepth.blockers.contains("深度帧过期或不可用"))

        val staleFloor = V1VisionPanelPolicy.evaluateAutonomyGate(
            readyGateInput().copy(floorFresh = false),
        )
        assertFalse(staleFloor.canStartAutonomy)
        assertTrue(staleFloor.blockers.contains("地面证据过期"))

        val unverified = V1VisionPanelPolicy.evaluateAutonomyGate(
            readyGateInput().copy(calibrationVerified = false),
        )
        assertFalse(unverified.canStartAutonomy)
        assertTrue(unverified.blockers.contains("相机标定未核对"))
    }

    @Test
    fun `B6d-01 resolves USB_ONLY mode properly`() {
        val usbReady = V1VisionPanelPolicy.resolveLinkStatus(
            mode = "USB_ONLY",
            activeLink = "WIFI",
            wifi = healthyWifi(),
            ble = disconnectedBle(),
            usb = V1VisionPanelPolicy.UsbLinkSnapshot(
                connected = true,
                enabled = true,
                fault = false,
                receivedAtMs = 9_500L,
            ),
            nowMs = 10_000L,
            telemetryMaxAgeMs = 1_500L,
        )
        assertTrue(V1VisionPanelPolicy.evaluateAutonomyGate(readyGateInput(usbReady)).canStartAutonomy)

        val usbDisabled = V1VisionPanelPolicy.resolveLinkStatus(
            mode = "USB_ONLY",
            activeLink = "WIFI",
            wifi = healthyWifi(),
            ble = disconnectedBle(),
            usb = V1VisionPanelPolicy.UsbLinkSnapshot(
                connected = true,
                enabled = false,
                fault = false,
                receivedAtMs = 9_500L,
            ),
            nowMs = 10_000L,
            telemetryMaxAgeMs = 1_500L,
        )
        assertFalse(V1VisionPanelPolicy.evaluateAutonomyGate(readyGateInput(usbDisabled)).canStartAutonomy)
    }

    @Test
    fun `B6d-03 stops navigation before disabling depth when navigation is active`() {
        val events = mutableListOf<String>()
        V1VisionPanelPolicy.onPanelDispose(
            navigationActive = true,
            stopNavigation = { events.add("stop") },
            disableDepth = { events.add("depth_off") },
        )
        assertEquals(listOf("stop", "depth_off"), events)
    }

    @Test
    fun `B6d-03 only disables depth when navigation is inactive`() {
        val events = mutableListOf<String>()
        V1VisionPanelPolicy.onPanelDispose(
            navigationActive = false,
            stopNavigation = { events.add("stop") },
            disableDepth = { events.add("depth_off") },
        )
        assertEquals(listOf("depth_off"), events)
    }

    @Test
    fun `B6d-03 still disables depth if stopping navigation throws`() {
        var depthDisabled = false
        try {
            V1VisionPanelPolicy.onPanelDispose(
                navigationActive = true,
                stopNavigation = { error("boom") },
                disableDepth = { depthDisabled = true },
            )
        } catch (_: IllegalStateException) {
        }
        assertTrue(depthDisabled)
    }

    @Test
    fun `B6d-04 exposes frozen 20x15 chassis constants and sweep radius`() {
        assertEquals(20.0, V1VisionPanelPolicy.BODY_LENGTH_CM, 0.0)
        assertEquals(15.0, V1VisionPanelPolicy.BODY_WIDTH_CM, 0.0)
        assertEquals("20.0", V1VisionPanelPolicy.BODY_LENGTH_CM_TEXT)
        assertEquals("15.0", V1VisionPanelPolicy.BODY_WIDTH_CM_TEXT)
        assertEquals(0.145, V1VisionPanelPolicy.fixedChassisRadiusM(), 1e-6)
    }

    @Test
    fun `B6d-04 rejects NaN Infinity negative and out-of-range target distances`() {
        val badCases = listOf(
            "NaN" to "0",
            "80" to "NaN",
            "Infinity" to "0",
            "80" to "-Infinity",
            "-10" to "0",
            "0" to "0",
            "19.9" to "0",
            "180.1" to "0",
            "80" to "-80.1",
            "80" to "80.1",
            "" to "0",
            "abc" to "0",
        )
        for ((fwd, left) in badCases) {
            val result = V1VisionPanelPolicy.parseTargetDistance(fwd, left)
            assertTrue(
                "Expected invalid for ($fwd, $left), got $result",
                result is V1VisionPanelPolicy.TargetDistanceResult.Invalid,
            )
        }
    }

    @Test
    fun `B6d-04 accepts valid boundary and decimal target distances`() {
        val min = V1VisionPanelPolicy.parseTargetDistance("20", "-80")
        assertEquals(V1VisionPanelPolicy.TargetDistanceResult.Valid(20.0, -80.0), min)

        val max = V1VisionPanelPolicy.parseTargetDistance(" 180.0 ", " 80.0 ")
        assertEquals(V1VisionPanelPolicy.TargetDistanceResult.Valid(180.0, 80.0), max)
    }

    @Test
    fun `B6d-05 newly arrived frame between 500ms poll ticks is not falsely marked stale`() {
        val pollNow = 10_000L
        val frameCapturedAt = 10_180L
        val actualNow = 10_185L
        val effectiveNow = V1VisionPanelPolicy.effectiveNow(pollNow, actualNow)
        assertTrue(V1VisionPanelPolicy.isFrameFresh(frameCapturedAt, effectiveNow, 2_200L))
    }

    @Test
    fun `B6d-05 genuine future or expired timestamps remain non-fresh`() {
        val effectiveNow = V1VisionPanelPolicy.effectiveNow(10_000L, 10_200L)
        assertFalse(V1VisionPanelPolicy.isFrameFresh(10_500L, effectiveNow, 2_200L))
        assertFalse(V1VisionPanelPolicy.isFrameFresh(7_999L, effectiveNow, 2_200L))
        assertFalse(V1VisionPanelPolicy.isFrameFresh(0L, effectiveNow, 2_200L))
        assertFalse(V1VisionPanelPolicy.isFrameFresh(null, effectiveNow, 2_200L))
    }

    @Test
    fun `B6d-07 disabling experiment switch stops vision motion and invokes full stop`() {
        val events = mutableListOf<String>()
        V1VisionPanelPolicy.onExperimentDisabled(
            stopVisionMotion = { events.add("vision_stop") },
            stopAll = { events.add("full_stop") },
        )
        assertEquals(listOf("vision_stop", "full_stop"), events)
    }

    @Test
    fun `B6d-07 still invokes full stop if vision motion stop throws`() {
        var fullStopped = false
        try {
            V1VisionPanelPolicy.onExperimentDisabled(
                stopVisionMotion = { error("vision fail") },
                stopAll = { fullStopped = true },
            )
        } catch (_: IllegalStateException) {
        }
        assertTrue(fullStopped)
    }
}
