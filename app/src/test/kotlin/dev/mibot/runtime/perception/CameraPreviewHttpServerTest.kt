package dev.mibot.runtime.perception

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.TimeUnit
import dev.mibot.host.HostBridge
import dev.mibot.host.HostIdentity
import dev.mibot.host.HostServer
import dev.mibot.host.PairingStore
import dev.mibot.host.protocol.*

class CameraPreviewHttpServerTest {
    private val http = OkHttpClient.Builder().readTimeout(3, TimeUnit.SECONDS).build()
    private val control = "a".repeat(64)
    private var token = "test-camera-only-token"
    private var lastPairing: PairingStore? = null
    private var denied = false
    private var reads = 0
    private var recoveryRequests = 0
    private val store = CameraPreviewStore()
    private val camera = CameraPreviewHttp({ _ -> true }, {
        reads++
        store.snapshot(1000, !denied, true, true, true, true, null)
    }, onUnavailable = { recoveryRequests++ })
    private var commands = 0
    private val bridge = object : HostBridge {
        override fun nowMs() = 1000L
        override fun identity() = HostIdentity("test", "UNKNOWN", 1000)
        override fun telemetry() = TelemetryFrame.unknown(nowMs(), DriverTelemetry(false, null, null, 0, 120, 600, 300))
        override fun recentEvents(limit: Int) = emptyList<HostEventView>()
        override fun execute(command: HostCommand, respond: (CommandOutcome) -> Unit) { commands++ }
        override fun cameraRead(bearerToken: String, jpeg: Boolean) = camera.read(bearerToken, jpeg)
    }
    private fun server(): HostServer {
        // B5e-15: the camera credential must be a pairing entry so revocation reaches it.
        val pairing = PairingStore(now = { 1000 })
        pairing.addApprovedToken(control, "camera console", token)
        lastPairing = pairing
        return HostServer(bridge, pairing, port = 0, bindAddress = "127.0.0.1")
    }
    private fun request(server: HostServer, path: String = HostServer.PATH_CAMERA_STATUS,
        bearer: String? = token, post: Boolean = false): okhttp3.Response {
        val builder = Request.Builder().url("http://127.0.0.1:${server.boundPort}$path")
        if (bearer != null) builder.header("Authorization", "Bearer $bearer")
        if (post) builder.post(byteArrayOf().toRequestBody())
        return http.newCall(builder.build()).execute()
    }

    @Test fun authFailsClosedAndReadsCannotReachControlRoutes() {
        server().use { server ->
            server.start()
            request(server, bearer = null).use { assertEquals(401, it.code) }
            request(server, bearer = "incorrect").use { assertEquals(401, it.code) }
            request(server, bearer = " ").use { assertEquals(401, it.code) }
            // B5e-15: revoking the paired console immediately kills its camera credential.
            lastPairing!!.revoke(control)
            request(server, bearer = "test-camera-only-token").use { assertEquals(401, it.code) }
            for (path in listOf(HostServer.PATH_COMMAND, HostServer.PATH_DRIVER_CLAIM, HostServer.PATH_DRIVER_RELEASE)) {
                request(server, path, post = true).use { assertEquals(401, it.code) }
            }
            request(server, HostServer.PATH_WS).use { assertEquals(401, it.code) }
            request(server, HostServer.PATH_TELEMETRY).use { assertEquals(401, it.code) }
            request(server, post = true).use { assertEquals(405, it.code) }
            assertEquals(0, reads)
            assertEquals(0, commands)
            assertFalse(server.driver.held())
        }
    }

    @Test fun onlyAuthenticatedUnavailableVideoMayRequestCameraRecovery() {
        server().use { server ->
            server.start()
            request(server, HostServer.PATH_CAMERA_FRAME, bearer = "wrong").use { assertEquals(401, it.code) }
            assertEquals(0, recoveryRequests)
            request(server, HostServer.PATH_CAMERA_FRAME).use { assertEquals(503, it.code) }
            assertEquals(1, recoveryRequests)
            assertEquals(0, commands)
        }
    }

    @Test fun statusPreservesNullAndVersionAndBootId() {
        server().use { server ->
            server.start()
            request(server).use {
                assertEquals(200, it.code)
                assertEquals("no-store", it.header("Cache-Control"))
                val body = it.body!!.string()
                assertTrue(body.contains("\"version\":1"))
                assertTrue(body.contains("\"bootId\":\""))
                assertTrue(body.contains("\"frameAgeMs\":null"))
                assertTrue(body.contains("\"live\":false"))
            }
            request(server, HostServer.PATH_CAMERA_FRAME).use { assertEquals(503, it.code) }
        }
    }

    @Test fun jpegHeadersAndBytesDescribeSameSnapshotAndPermissionRevokesIt() {
        store.publish(store.beginFrame(900)!!, CameraPreviewStore.Frame(23, 900, 640, 480, byteArrayOf(-1, -40, -1, -39)))
        val boot = store.snapshot(1000, true, true, true, true, true, null).status.bootId
        server().use { server ->
            server.start()
            request(server, HostServer.PATH_CAMERA_FRAME).use {
                assertEquals(200, it.code)
                assertEquals("image/jpeg", it.header("Content-Type"))
                assertEquals(boot, it.header("X-Camera-Boot-Id"))
                assertEquals("23", it.header("X-Frame-Id"))
                assertEquals("100", it.header("X-Frame-Age-Ms"))
                assertArrayEquals(byteArrayOf(-1, -40, -1, -39), it.body!!.bytes())
            }
            denied = true
            request(server, HostServer.PATH_CAMERA_FRAME).use { assertEquals(403, it.code) }
            request(server).use { assertEquals(200, it.code) }
            denied = false
            request(server, HostServer.PATH_CAMERA_FRAME).use { assertEquals(503, it.code) }
        }
    }
}
