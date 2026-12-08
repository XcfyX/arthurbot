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
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * What `HostServer.close()` does to a console that is still connected.
 *
 * Scope, stated plainly because it was previously overstated: this class does **not** enter
 * `HostRemoteController.revokeAllConsoles`. It removes the token and stops the server itself, so it
 * proves the *server's* teardown — not that the production revoke path performs it. That path is
 * covered by [ConsoleRevocationTest], which drives the production sequence.
 *
 * The behaviour here is still worth pinning: a WebSocket authorizes its bearer token once, at the
 * upgrade, so an open socket survives its token being deleted. Stopping the server is therefore the
 * only thing that ends such a console, and this asserts it ends it cleanly — press released, never
 * resumed, seat empty, socket closed.
 */
class HostServerTeardownTest {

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

    /** Opens a console the way a real one does: authenticated WebSocket, then it just listens. */
    private fun openConsole(token: String, received: LinkedBlockingQueue<String>): WebSocket {
        val request = Request.Builder()
            .url("ws://127.0.0.1:${server.boundPort}${HostServer.PATH_WS}")
            .header("Authorization", "Bearer $token")
            .build()
        return http.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) = received.put("OPEN")
            override fun onMessage(webSocket: WebSocket, text: String) { received.put(text) }
            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) = received.put("CLOSED")
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) = received.put("FAILED")
        })
    }

    private fun nextOfType(received: LinkedBlockingQueue<String>, marker: String): String? =
        generateSequence { received.poll(5, TimeUnit.SECONDS) }.take(40).firstOrNull { it.contains(marker) }

    private fun telemetryCode(token: String): Int {
        val request = Request.Builder()
            .url("http://127.0.0.1:${server.boundPort}${HostServer.PATH_TELEMETRY}")
            .header("Authorization", "Bearer $token")
            .build()
        return http.newCall(request).execute().use { it.code }
    }

    @Test
    fun `stopping the server ends a live console and releases its press once`() {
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

            // Deleting the token does not reach a socket that is already open. That fact is the reason
            // stopping the server is part of the revoke at all, and it is asserted here rather than
            // assumed.
            assertTrue(pairing.revoke(token))
            assertEquals("a revoked token is refused on HTTP", 401, telemetryCode(token))

            server.close()

            assertTrue(
                "stopping the server must release the outstanding press",
                await { bridge.commands.contains(HostCommand.Release) },
            )
            assertTrue(await { !server.driver.held() })
            assertNull("a stopped server must not keep a driver seat", server.driver.seat())

            val afterClose = bridge.commands.toList()
            assertEquals("the press is released, never resumed", 1, afterClose.count { it is HostCommand.Hold })
            assertEquals(1, afterClose.count { it == HostCommand.Release })

            // The socket is closed, so a further press cannot reach the robot.
            var accepted = true
            val closed = await(5_000) {
                accepted = socket.send("""{"v":1,"type":"CMD","cmdId":"h2","cmd":{"type":"HOLD","left":80,"right":80}}""")
                !accepted
            }
            assertTrue("the server must close a live console's socket", closed)
            Thread.sleep(200)
            assertEquals("a closed console must not be able to command", afterClose, bridge.commands.toList())
        } finally {
            socket?.cancel()
            server.close()
            http.dispatcher.executorService.shutdown()
            http.connectionPool.evictAll()
        }
    }
}
