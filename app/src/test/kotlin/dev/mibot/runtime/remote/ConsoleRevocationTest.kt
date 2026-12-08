package dev.mibot.runtime.remote

import dev.mibot.host.HostBridge
import dev.mibot.host.HostIdentity
import dev.mibot.host.HostServer
import dev.mibot.host.PairingStore
import dev.mibot.host.protocol.AckStatus
import dev.mibot.host.protocol.CommandOutcome
import dev.mibot.host.protocol.DriverTelemetry
import dev.mibot.host.protocol.HostCommand
import dev.mibot.host.protocol.HostEventView
import dev.mibot.host.protocol.TelemetryFrame
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The revoke sequence, driven through the production entry point.
 *
 * [ConsoleRevocation] is the code `HostRemoteController.revokeAllConsoles` runs; the controller itself
 * only supplies the two Android-bound callbacks (stop the service, release the remote press) and wraps
 * the result in a notice. A unit test cannot construct the controller — it needs `Application` and
 * `SharedPreferences` — so this exercises the sequence with a real [PairingStore], a real [HostServer]
 * on a real socket and a real okhttp WebSocket, and substitutes only those two callbacks.
 *
 * What makes these tests evidence rather than decoration: each asserts an outcome a console can see,
 * and each fails if the corresponding step is deleted from `ConsoleRevocation.revokeAll`:
 *
 * - drop `stopService()` → the console's socket stays open, its next HOLD reaches the bridge, and the
 *   "no command after revoke" assertion fails;
 * - drop `releaseRemotePress()` → the press-release assertion fails;
 * - drop the token removal → the store-level assertions fail: the console is still listed by
 *   `pairing.sessions()`, and its old token still authenticates through `pairing.authenticate`.
 *
 * The token removal is asserted against the store rather than over HTTP, because the service these
 * tests just stopped is the thing that would answer such a request.
 */
class ConsoleRevocationTest {

    /** Records what reached the robot and answers like an accepted press. */
    private class RecordingBridge : HostBridge {
        val commands = CopyOnWriteArrayList<HostCommand>()
        private val startedAtMs = System.nanoTime() / 1_000_000

        override fun nowMs(): Long = System.nanoTime() / 1_000_000
        override fun identity() = HostIdentity("test", "UNKNOWN", startedAtMs)
        override fun telemetry(): TelemetryFrame =
            TelemetryFrame.unknown(nowMs(), DriverTelemetry(false, null, null, 0, 120, 600, 300))
        override fun recentEvents(limit: Int): List<HostEventView> = emptyList()
        override fun execute(command: HostCommand, respond: (CommandOutcome) -> Unit) {
            commands += command
            respond(CommandOutcome(AckStatus.DONE, "fake-done"))
        }
    }

    private val bridge = RecordingBridge()
    private var codes = 0
    private var tokens = 0
    private val pairing = PairingStore(
        now = { 1_000_000 },
        codeGenerator = { "%06d".format(++codes) },
        tokenGenerator = { "%064x".format(++tokens) },
    )
    private val server = HostServer(bridge, pairing, port = 0, bindAddress = "127.0.0.1")
    private val http = OkHttpClient.Builder().readTimeout(5, TimeUnit.SECONDS).build()

    private fun await(timeoutMs: Long = 3_000, condition: () -> Boolean): Boolean {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000
        while (System.nanoTime() < deadline) {
            if (condition()) return true
            Thread.sleep(10)
        }
        return condition()
    }

    private fun pair(): String {
        val token = "%064x".format(++tokens)
        pairing.addApprovedToken(token, "Windows 驾驶舱")
        return token
    }

    private fun openConsole(token: String, received: LinkedBlockingQueue<String>): WebSocket {
        val request = Request.Builder()
            .url("ws://127.0.0.1:${server.boundPort}${HostServer.PATH_WS}")
            .header("Authorization", "Bearer $token")
            .build()
        return http.newWebSocket(request, object : WebSocketListener() {
            override fun onMessage(webSocket: WebSocket, text: String) { received.put(text) }
        })
    }

    private fun nextOfType(received: LinkedBlockingQueue<String>, marker: String): String? =
        generateSequence { received.poll(5, TimeUnit.SECONDS) }.take(40).firstOrNull { it.contains(marker) }

    @Test
    fun `revoking through the production sequence ends the live console and releases the press`() {
        var socket: WebSocket? = null
        try {
            server.start()
            val token = pair()
            val received = LinkedBlockingQueue<String>()
            socket = openConsole(token, received)
            assertNotNull("no driver snapshot arrived", nextOfType(received, "\"type\":\"DRIVER\""))

            socket.send("""{"v":1,"type":"CMD","cmdId":"h1","cmd":{"type":"HOLD","left":30,"right":30}}""")
            assertNotNull("no ack for the press", nextOfType(received, "\"cmdId\":\"h1\""))
            assertEquals(listOf(HostCommand.Hold(30, 30)), bridge.commands.toList())
            assertTrue(server.driver.held())

            val releases = AtomicInteger()
            val cloudRevocations = AtomicInteger()
            val revocation = ConsoleRevocation(
                pairing = pairing,
                // Stands in for `model.links.endHold(REMOTE_OWNER)`, which is covered by
                // PressOwnershipTest and RemoteDriveGateTest; here only the fact that the production
                // sequence calls it is under test.
                releaseRemotePress = { releases.incrementAndGet() },
                revokeCloudAccess = { cloudRevocations.incrementAndGet() },
            )

            val removed = revocation.revokeAll(stopService = { server.close() })

            assertEquals("every paired console is removed", 1, removed)
            assertEquals("the remote press must be released exactly once", 1, releases.get())
            assertEquals("cloud viewer access must be revoked with the LAN consoles", 1, cloudRevocations.get())
            assertTrue("the service must be stopped", await { !server.isRunning() })
            // The seat is given up by the socket's own reader thread once it notices the close, so
            // this is awaited rather than read immediately. The press itself is released above, which
            // is the part a person can be hurt by; the seat is bookkeeping on a server being discarded.
            assertTrue("a revoked console must not keep the driver seat", await { server.driver.seat() == null })
            assertFalse(server.driver.held())
            // The token is gone. Checked against the store rather than over HTTP because the service
            // this test just stopped is the thing that would answer: a request now proves nothing.
            assertTrue("every session must be removed", pairing.sessions().isEmpty())
            assertNull("the revoked token must no longer authenticate", pairing.authenticate(token))

            // The console's own socket is closed, so a further press cannot reach the robot. The
            // release the teardown issues arrives from the socket's reader thread, so it is awaited
            // before the snapshot is taken.
            assertTrue("the press must be released", await { bridge.commands.contains(HostCommand.Release) })
            val afterRevoke = bridge.commands.toList()
            assertEquals("only the press that was running, released — never resumed", 1, afterRevoke.count { it is HostCommand.Hold })

            var accepted = true
            val closed = await(5_000) {
                accepted = socket.send("""{"v":1,"type":"CMD","cmdId":"h2","cmd":{"type":"HOLD","left":80,"right":80}}""")
                !accepted
            }
            assertTrue("the host must close a revoked console's socket", closed)
            Thread.sleep(200)
            assertEquals("a revoked console must not be able to command", afterRevoke, bridge.commands.toList())
        } finally {
            socket?.cancel()
            server.close()
            http.dispatcher.executorService.shutdown()
            http.connectionPool.evictAll()
        }
    }
}
