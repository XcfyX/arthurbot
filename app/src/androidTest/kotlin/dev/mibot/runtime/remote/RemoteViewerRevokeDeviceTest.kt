package dev.mibot.runtime.remote

import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.mibot.runtime.MiBotActivityHarness
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The cloud-viewer revocation through the code the panel actually calls.
 *
 * The JVM test can only build the scoped key set by hand; `RemoteCloudGateway.revokeViewer` is
 * Android-bound and was therefore never exercised. This runs it with a real [android.content.SharedPreferences]
 * store and a real [RemoteCloudGateway] instance, then asserts the store and the authorization guard
 * agree. It never opens a socket: the gateway is only used for the local revocation write.
 */
@RunWith(AndroidJUnit4::class)
class RemoteViewerRevokeDeviceTest : MiBotActivityHarness() {

    @Test fun revokingAViewerRemovesOnlyItsDeviceScopedKeyAndJudgesItRevoked() {
        // Literal preference keys: RemoteCloudGateway's constants are private to its companion.
        val prefs = InstrumentationRegistry.getInstrumentation().targetContext
            .getSharedPreferences("mibot-cloud-remote-test-${System.nanoTime()}", Context.MODE_PRIVATE)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val gateway = RemoteCloudGateway(model, scope, preferences = prefs)
        try {
            prefs.edit()
                .putString("endpoint", "wss://example.invalid")
                .putString("device_id", "device-a")
                .putStringSet("control_viewers", setOf("device-a:viewer-1", "device-b:viewer-1"))
                .commit()
            assertTrue(gateway.revokeViewer("viewer-1"))

            val approved = prefs.getStringSet("control_viewers", emptySet()).orEmpty()
            assertEquals(setOf("device-b:viewer-1"), approved)
            val pending = prefs.getStringSet("pending_revoked_viewers", emptySet()).orEmpty()
            assertTrue("the revoked device-scoped key must be remembered", "device-a:viewer-1" in pending)

            // The guard is what the command path reads, so assert it against the store's new contents.
            assertFalse(viewerControlAuthorized("device-a", "viewer-1", approved))
            assertTrue(viewerControlAuthorized("device-b", "viewer-1", approved))
            // An invalid viewer id is refused before any store is touched.
            assertFalse(gateway.revokeViewer("bad viewer"))
            assertEquals(setOf("device-b:viewer-1"),
                prefs.getStringSet("control_viewers", emptySet()).orEmpty())
        } finally {
            scope.cancel()
            gateway.close()
            prefs.edit().clear().commit()
        }
    }
}
