package dev.mibot.runtime.remote

import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.json.JSONObject

class RemoteCloudGatewayTest {
    @Before fun reset() = RemoteCloudCommandGuard.resetForTests()

    @Test fun cameraForegroundServiceIsPromotedOnlyWithPermissionWhileActivityIsVisible() {
        assertFalse(RemoteCameraStartPolicy.canPromote(cameraPermissionGranted = true, activityVisible = false))
        assertFalse(RemoteCameraStartPolicy.canPromote(cameraPermissionGranted = false, activityVisible = true))
        assertTrue(RemoteCameraStartPolicy.canPromote(cameraPermissionGranted = true, activityVisible = true))
    }

    @Test fun backgroundCameraRequiresAnAlreadyActiveCameraForegroundService() {
        assertFalse(RemoteCameraStartPolicy.canStart(cameraPermissionGranted = false, activityVisible = true, cameraServiceActive = true))
        assertFalse(RemoteCameraStartPolicy.canStart(cameraPermissionGranted = true, activityVisible = false, cameraServiceActive = false))
        assertTrue(RemoteCameraStartPolicy.canStart(cameraPermissionGranted = true, activityVisible = true, cameraServiceActive = false))
        assertTrue(RemoteCameraStartPolicy.canStart(cameraPermissionGranted = true, activityVisible = false, cameraServiceActive = true))
    }

    @Test fun configRequiresWssAndBoundedValues() {
        assertTrue(RemoteCloudConfig.validate("wss://example.invalid/", "mi9")?.endpoint == "wss://example.invalid")
        assertFalse(RemoteCloudConfig.validate("ws://example.invalid", "mi9") != null)
        assertFalse(RemoteCloudConfig.validate("wss://example.invalid/path", "mi9") != null)
        assertFalse(RemoteCloudConfig.validate("wss://user@example.invalid", "mi9") != null)
        assertFalse(RemoteCloudConfig.validate("wss://example.invalid?x=1", "mi9") != null)
        assertFalse(RemoteCloudConfig.validate("wss://example.invalid", "bad id") != null)
        assertFalse(RemoteCloudConfig.validate("wss://example.invalid", "bad:id") != null)
    }

    @Test fun configChangeDecisionRestartsForEndpointOrDeviceIdentityChanges() {
        val original = RemoteCloudConfig.validate("wss://one.example", "device-a")!!
        assertFalse(remoteConfigChanged(original, original.copy()))
        assertTrue(remoteConfigChanged(original, original.copy(deviceId = "device-b")))
        assertTrue(remoteConfigChanged(original, original.copy(endpoint = "wss://two.example")))
        assertTrue(remoteConfigChanged(null, original))
    }

    @Test fun envelopeIdsAndRateAreBounded() {
        assertTrue(RemoteCloudCommandGuard.validViewer("viewer-1"))
        assertTrue(RemoteCloudCommandGuard.validRequestId("r:1"))
        assertFalse(RemoteCloudCommandGuard.validRequestId("bad space"))
        repeat(30) { assertTrue(RemoteCloudCommandGuard.allow("viewer-1", 1000)) }
        assertFalse(RemoteCloudCommandGuard.allow("viewer-1", 1000))
        assertTrue(RemoteCloudCommandGuard.allow("viewer-1", 2001))
    }

    @Test fun cameraSwitchRequiresViewerAdmittedByAuthenticatedSignal() {
        val admitted = setOf("viewer-1")
        assertTrue(cameraSwitchAuthorized("viewer-1", admitted))
        assertFalse(cameraSwitchAuthorized("viewer-2", admitted))
        assertFalse(cameraSwitchAuthorized("bad viewer", admitted))
    }

    @Test fun deviceAcceptsCommandsOnlyFromLocallyApprovedControlViewers() {
        val approved = setOf("device-a:viewer-1")
        assertTrue(viewerControlAuthorized("device-a", "viewer-1", approved))
        assertFalse(viewerControlAuthorized("device-a", "viewer-2", approved))
        assertFalse(viewerControlAuthorized("device-a", "bad viewer", approved))
        assertFalse(viewerControlAuthorized("device-b", "viewer-1", approved))
    }

    /**
     * The scoping rule itself, without pretending to exercise production revocation: the mutation lives
     * in the Android-bound `RemoteCloudGateway.revokeViewer` and is covered by
     * `RemoteViewerRevokeDeviceTest` (instrumentation). This unit test only pins the key format the
     * guard consumes, so a device/console mix-up in the stored set is still caught on the JVM.
     */
    @Test fun revocationDecisionUsesDeviceScopedKeys() {
        val approved = setOf("device-a:viewer-1", "device-b:viewer-1")
        // What production writes for device-a's revocation: only the scoped key is eligible.
        assertTrue(viewerControlAuthorized("device-a", "viewer-1", approved))
        assertTrue(viewerControlAuthorized("device-b", "viewer-1", approved))
        val afterRevoke = approved - "device-a:viewer-1"
        assertFalse(viewerControlAuthorized("device-a", "viewer-1", afterRevoke))
        assertTrue(viewerControlAuthorized("device-b", "viewer-1", afterRevoke))
        // An unscoped viewer id can never be authorized on any device.
        assertFalse(viewerControlAuthorized("device-c", "viewer-1", afterRevoke))
    }

    /**
     * B5-19: re-pairing a revoked viewer must not leave a pending revocation that the next
     * `auth_ok` replays against the freshly issued certificate.
     */
    @Test fun reApprovingAViewerClearsItsPendingRevocation() {
        val key = "device-a:viewer-1"
        val revoked = ViewerApprovalPolicy.revoke(setOf(key), emptySet(), key)
        assertFalse(viewerControlAuthorized("device-a", "viewer-1", revoked.approved))
        assertTrue("revocation is queued", key in revoked.pendingRevoked)

        val reissued = ViewerApprovalPolicy.issue(
            revoked.approved, revoked.pendingRevoked, key, allowControl = true,
        )
        assertTrue(viewerControlAuthorized("device-a", "viewer-1", reissued.approved))
        assertFalse("fresh certificate is not revoked on reconnect", key in reissued.pendingRevoked)
    }

    @Test fun signalOnlyReissueAlsoClearsPendingRevocation() {
        val key = "device-a:viewer-1"
        val state = ViewerApprovalPolicy.issue(setOf(key), setOf(key), key, allowControl = false)
        assertFalse(key in state.approved)
        assertFalse(key in state.pendingRevoked)
    }

    @Test fun legacyUnscopedViewerIdsFailClosed() {
        val legacy = setOf("viewer-1")
        assertTrue(locallyApprovedViewersForDevice(legacy, "device-a").isEmpty())
        assertFalse(viewerControlAuthorized("device-a", "viewer-1", legacy))
    }

    @Test fun earlyIceIsBoundedDrainedAfterOfferAndClearedOnViewerLifecycle() {
        val pending = PendingRemoteIce(maxViewers = 2, maxPerViewer = 2)
        val candidate1 = JSONObject().put("candidate", "candidate:1")
        val candidate2 = JSONObject().put("candidate", "candidate:2")
        assertTrue(pending.add("viewer-1", candidate1)) // candidate arrives before offer
        assertTrue(pending.add("viewer-1", candidate2))
        assertFalse(pending.add("viewer-1", JSONObject().put("candidate", "overflow")))
        assertTrue(pending.add("viewer-2", candidate1))
        assertFalse(pending.add("viewer-3", candidate1)) // viewer cap

        // The offer establishes the peer; drain then feeds the same candidates to addIce.
        val delivered = mutableListOf<JSONObject>()
        delivered += pending.drain("viewer-1")
        assertEquals(listOf("candidate:1", "candidate:2"), delivered.map { it.getString("candidate") })
        assertTrue(pending.drain("viewer-1").isEmpty())
        pending.remove("viewer-2") // bye/revoke cleanup
        assertTrue(pending.drain("viewer-2").isEmpty())
        pending.add("viewer-1", candidate1)
        pending.clear() // socket reconnect cleanup
        assertTrue(pending.drain("viewer-1").isEmpty())
    }
}
