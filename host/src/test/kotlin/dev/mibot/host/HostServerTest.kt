package dev.mibot.host

import dev.mibot.host.protocol.AckStatus
import dev.mibot.host.protocol.CommandOutcome
import dev.mibot.host.protocol.DriverTelemetry
import dev.mibot.host.protocol.HostCommand
import dev.mibot.host.protocol.HostProtocol
import dev.mibot.host.protocol.TelemetryFrame
import dev.mibot.host.remoteconfig.CloudProbeJson
import dev.mibot.host.remoteconfig.ConfigField
import dev.mibot.host.remoteconfig.ConfigGroup
import dev.mibot.host.remoteconfig.ConfigUpdateResult
import dev.mibot.host.remoteconfig.GimbalJson
import dev.mibot.host.remoteconfig.NetworkFace
import dev.mibot.host.remoteconfig.RemoteConfigApi
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.net.http.WebSocket
import java.time.Duration
import java.util.concurrent.CompletionStage
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * End-to-end coverage of the real socket server, driven by the JDK HTTP and WebSocket clients so the
 * wire format is exercised exactly as a console sees it. Only the robot is faked.
 */
class HostServerTest {

    private val bridge = FakeBridge()
    private var codeCounter = 0
    private var tokenCounter = 0
    private val pairing = PairingStore(
        now = { 1_000_000 },
        codeGenerator = { "%06d".format(++codeCounter) },
        tokenGenerator = { "%064x".format(++tokenCounter) },
    )
    private val server = HostServer(bridge, pairing, port = 0, bindAddress = "127.0.0.1")

    private val http: HttpClient = HttpClient.newBuilder()
        .version(HttpClient.Version.HTTP_1_1)
        .connectTimeout(Duration.ofSeconds(3))
        .build()

    @AfterTest
    fun tearDown() = server.close()

    // ------------------------------------------------------------------ helpers

    private fun uri(path: String) = URI.create("http://127.0.0.1:${server.boundPort}$path")

    private fun wsUri(path: String) = URI.create("ws://127.0.0.1:${server.boundPort}$path")

    private fun get(path: String, token: String? = null): HttpResponse<String> {
        val builder = HttpRequest.newBuilder(uri(path)).GET()
        if (token != null) builder.header("Authorization", "Bearer $token")
        return http.send(builder.build(), HttpResponse.BodyHandlers.ofString())
    }

    private fun post(path: String, body: String, token: String? = null): HttpResponse<String> {
        val builder = HttpRequest.newBuilder(uri(path)).header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(body))
        if (token != null) builder.header("Authorization", "Bearer $token")
        return http.send(builder.build(), HttpResponse.BodyHandlers.ofString())
    }

    private fun await(timeoutMs: Long = 2_000, condition: () -> Boolean) {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000
        while (System.nanoTime() < deadline) {
            if (condition()) return
            Thread.sleep(10)
        }
        assertTrue(condition(), "condition not met within ${timeoutMs}ms")
    }

    private fun start(): String {
        server.start()
        return ""
    }

    private fun tokenFor(code: String, label: String): String {
        val token = "%064x".format(++tokenCounter)
        pairing.addApprovedToken(token, label)
        return token
    }

    // ------------------------------------------------------------------ tests

    @Test
    fun `health is reachable without a token and leaks nothing secret`() {
        server.start()
        // A code has to exist before "the body does not contain it" can fail: with no window open the
        // old assertion could never go red, whatever health published.
        val code = pairing.openWindow()
        val paired = tokenFor("", "already paired console")
        val response = get(HostServer.PATH_HEALTH)
        assertEquals(200, response.statusCode())
        val body = response.body()
        assertTrue(body.contains("\"protocol\":\"MIBOT-REMOTE/1\""), body)
        // The window and the token are both live, and the unauthenticated surface still says only that.
        assertTrue(body.contains("\"pairingOpen\":true"), body)
        assertTrue(body.contains("\"paired\":true"), body)
        assertFalse(body.contains(code), "health must not publish the outstanding pairing code: $code")
        assertFalse(body.contains(paired), "health must not publish the bearer token")
        // The complete public field set. Health is reachable without any credential, so a new field
        // here has to be a deliberate decision rather than a convenient extra.
        val keys = com.google.gson.JsonParser.parseString(body).asJsonObject.keySet()
        assertEquals(
            setOf("v", "protocol", "service", "boot", "appVersion", "buildSha", "paired", "pairingOpen"),
            keys,
            body,
        )
    }

    @Test
    fun cameraStreamAcceptsThreeIndependentViewersAndBoundsTheFourth() {
        val cameraBridge = object : HostBridge by bridge {
            override fun cameraStream(
                bearerToken: String, output: java.io.OutputStream, active: () -> Boolean,
            ): dev.mibot.host.http.HttpResponse? {
                if (bearerToken != "camera-token") return dev.mibot.host.http.HttpResponse.json(401, "{}")
                output.write(("HTTP/1.1 200 OK\r\n" +
                    "Content-Type: multipart/x-mixed-replace; boundary=mibot-camera-frame\r\n\r\n")
                    .toByteArray(Charsets.ISO_8859_1))
                output.flush()
                while (active()) Thread.sleep(30)
                return null
            }
        }
        val multi = HostServer(cameraBridge, pairing, port = 0, bindAddress = "127.0.0.1")
        val sockets = mutableListOf<java.net.Socket>()
        try {
            // B5e-15: a camera credential is valid only while its pairing lives in the store.
            pairing.addApprovedToken("%064x".format(101), "camera console", "camera-token")
            multi.start()
            fun viewer(): String {
                val sock = java.net.Socket("127.0.0.1", multi.boundPort)
                sock.soTimeout = 3000
                sockets += sock
                sock.getOutputStream().write(("GET /api/v1/camera/stream.mjpg HTTP/1.1\r\n" +
                    "Host: 127.0.0.1\r\nAuthorization: Bearer camera-token\r\n\r\n")
                    .toByteArray(Charsets.US_ASCII))
                return sock.getInputStream().bufferedReader().readLine()
            }
            repeat(3) { assertTrue(viewer().contains("200 OK")) }
            await { multi.activeCameraViewers() == 3 }
            assertTrue(viewer().contains("429"), "fourth viewer should be bounded independently")
        } finally {
            sockets.forEach { runCatching { it.close() } }
            multi.close()
        }
    }

    @Test
    fun trajectoryPaginationIsReadOnlyAndRequiresAuthentication() {
        start()
        bridge.trajectoryPayload = """{"ok":true,"result":"TRAJECTORY_PAGE","boot":"7",
            "originId":1,"nextAfter":3,"hasMore":false,"points":[]}"""
        val route = HostServer.PATH_ROBOT_TRAJECTORY
        assertEquals(401, get(route).statusCode())
        val spectator = tokenFor("", "read only iPad")
        assertEquals(400, get(route + "?after=-1&limit=40", spectator).statusCode())
        assertEquals(400, get(route + "?after=0&limit=90", spectator).statusCode())
        val valid = get(route + "?after=0&limit=40", spectator)
        assertEquals(200, valid.statusCode())
        assertTrue(valid.body().contains("TRAJECTORY_PAGE"))
        bridge.taskHistoryPayload = """{"ok":true,"boot":"7","tasks":[{"id":"x"}]}"""
        assertEquals(401, get(HostServer.PATH_ROBOT_TASKS).statusCode())
        assertEquals(200, get(HostServer.PATH_ROBOT_TASKS, spectator).statusCode())
        assertNull(server.driver.seat(), "history reads must not claim driving authority")
        assertTrue(bridge.commands.isEmpty(), "history reads must not issue a motor command")
    }

    @Test
    fun `authorized routes refuse a missing or wrong token`() {
        start()
        assertEquals(401, get(HostServer.PATH_TELEMETRY).statusCode())
        assertEquals(401, get(HostServer.PATH_TELEMETRY, "deadbeef").statusCode())
        assertEquals(401, post(HostServer.PATH_COMMAND, """{"v":1,"cmdId":"a","cmd":{"type":"STOP"}}""").statusCode())
        assertEquals(401, post("${HostServer.PATH_COMMAND}", """{"v":1,"cmdId":"a","cmd":{"type":"STOP"}}""", "not-a-token").statusCode())
    }

    @Test
    fun remoteViewerCredentialRequiresPairedLANSession() {
        val code = start()
        val request = """{"viewerId":"v_123","publicJwk":"{}"}"""
        assertEquals(401, post(HostServer.PATH_REMOTE_VIDEO_VIEWER, request).statusCode())
        assertEquals(401, post(HostServer.PATH_REMOTE_VIDEO_VIEWER, request, "unpaired").statusCode())
        val token = tokenFor(code, "安卓遥控")
        // The fake bridge has no internet service: a paired viewer sees explicit 503, not success.
        assertEquals(503, post(HostServer.PATH_REMOTE_VIDEO_VIEWER, request, token).statusCode())
        assertEquals(405, get(HostServer.PATH_REMOTE_VIDEO_VIEWER, token).statusCode())
    }

    @Test
    fun legacyCodePairingEndpointReturnsNotFound() {
        start()
        assertEquals(404, post(HostServer.PATH_PAIR, """{"code":"999999","label":"x"}""").statusCode())
    }

    @Test
    fun legacyCodePairingNeverOpens() {
        start()
        repeat(6) { assertEquals(404, post(HostServer.PATH_PAIR, """{"code":"000000","label":"x"}""").statusCode()) }
        // Six 404s are only half the claim: the endpoint must also leave the pairing store untouched.
        // Otherwise a window could be open (a guessable code live) behind an honest-looking 404.
        assertFalse(pairing.pairingOpen(), "the legacy endpoint must not open a pairing window")
        assertNull(pairing.displayCode(), "the legacy endpoint must not display a code")
        assertTrue(pairing.sessions().isEmpty(), "the legacy endpoint must not issue a token")
    }

    @Test
    fun `telemetry reports the arbiter driver section, not the bridge's`() {
        val code = start()
        val token = tokenFor(code, "台机")
        val body = get(HostServer.PATH_TELEMETRY, token).body()
        assertTrue(body.contains("\"driver\":{"), body)
        assertTrue(body.contains("\"held\":false"))
        assertTrue(body.contains("\"owner\":null"))
        assertTrue(body.contains("\"renewIntervalMs\":${HostProtocol.DRIVER_RENEW_INTERVAL_MS}"))
        // The host must not leak the bearer token that authorizes everything.
        assertTrue(!body.contains(token))
    }

    @Test
    fun `pressing on a free seat claims it so a console that never calls claim still drives`() {
        // CB-E's console shape: pair, connect, press. It never calls driver/claim, so requiring an
        // explicit claim made every press NOT_DRIVER and remote driving looked broken.
        val token = tokenFor(start(), "E-style console")
        val hold = post(HostServer.PATH_COMMAND, """{"v":1,"cmdId":"h","cmd":{"type":"HOLD","left":40,"right":40}}""", token)
        assertTrue(hold.body().contains("DONE"), hold.body())
        assertTrue(server.driver.isOwner(token), "the press should have taken the free seat")

        // A second console is still refused: an implicit claim never displaces an incumbent.
        val other = tokenFor("", "second")
        val refused = post(HostServer.PATH_COMMAND, """{"v":1,"cmdId":"h2","cmd":{"type":"HOLD","left":10,"right":10}}""", other)
        assertTrue(refused.body().contains("NOT_DRIVER"), refused.body())
        assertTrue(server.driver.isOwner(token))
    }

    @Test
    fun `release alone never acquires the seat`() {
        // Letting go must not be the act that takes control.
        val token = tokenFor(start(), "A")
        val release = post(HostServer.PATH_COMMAND, """{"v":1,"cmdId":"r","cmd":{"type":"RELEASE"}}""", token)
        assertTrue(release.body().contains("NOT_DRIVER"), release.body())
        assertNull(server.driver.seat())
    }

    @Test
    fun `a console without the seat cannot press`() {
        val code = start()
        val driver = tokenFor(code, "A")
        val bystander = tokenFor("", "B")
        assertEquals(200, post(HostServer.PATH_DRIVER_CLAIM, "{}", driver).statusCode())

        val response = post(HostServer.PATH_COMMAND, """{"v":1,"cmdId":"h1","cmd":{"type":"HOLD","left":50,"right":50}}""", bystander)
        assertEquals(200, response.statusCode())
        assertTrue(response.body().contains("NOT_DRIVER"), response.body())
        // Nothing reached the robot, and the seat was not taken by the attempt.
        assertTrue(bridge.commands.none { it is HostCommand.Hold })
        assertTrue(server.driver.isOwner(driver))
    }

    @Test
    fun `two consoles that never call claim cannot both take the free seat`() {
        // The implicit claim must still be exclusive: the first press wins, the second is refused.
        val first = tokenFor(start(), "A")
        val second = tokenFor("", "B")
        val a = post(HostServer.PATH_COMMAND, """{"v":1,"cmdId":"a","cmd":{"type":"HOLD","left":30,"right":30}}""", first)
        assertTrue(a.body().contains("DONE"), a.body())
        val b = post(HostServer.PATH_COMMAND, """{"v":1,"cmdId":"b","cmd":{"type":"HOLD","left":30,"right":30}}""", second)
        assertTrue(b.body().contains("NOT_DRIVER"), b.body())
        assertTrue(server.driver.isOwner(first))
    }

    @Test
    fun `the driver seat is exclusive and a press reaches the bridge`() {
        val first = tokenFor(start(), "A")
        val claim = post(HostServer.PATH_DRIVER_CLAIM, "{}", first)
        assertEquals(200, claim.statusCode())
        assertTrue(claim.body().contains("\"granted\":true"))

        val held = post(HostServer.PATH_COMMAND, """{"v":1,"cmdId":"h1","cmd":{"type":"HOLD","left":40,"right":-20}}""", first)
        assertEquals(200, held.statusCode())
        assertTrue(held.body().contains("DONE"), held.body())
        assertEquals(HostCommand.Hold(40, -20), bridge.commands.single())

        val second = tokenFor("", "B")
        val busy = post(HostServer.PATH_DRIVER_CLAIM, "{}", second)
        assertEquals(409, busy.statusCode())
        assertTrue(busy.body().contains("\"granted\":false"))
    }

    @Test
    fun `seat release revokes the chassis hold and fences the next claim`() {
        // B5e-04: clearing the seat alone leaves the old press inside the ESP lease, so a second
        // console can claim and send its own HOLD while the first is still live. The host must both
        // issue the bridge RELEASE and keep the seat closed until standstill is proven.
        val clock = TestClock(1_000_000)
        val fake = FakeBridge(clock::now)
        val unknown = TelemetryFrame.unknown(clock.now(), DriverTelemetry(false, null, null, 0, 120, 600, 300))
        fake.frame = unknown.copy(
            // The firmware still reports an active Wi-Fi owner at the moment of release: not yet
            // proven stopped, so the fence must hold.
            esp = unknown.esp.copy(connection = "CONNECTED", fresh = true, owner = "WIFI"),
            safety = unknown.safety.copy(stopConfirmed = false),
        )
        val fenced = HostServer(fake, pairing, port = 0, bindAddress = "127.0.0.1")
        fun send(path: String, token: String): HttpResponse<String> = http.send(
            HttpRequest.newBuilder(URI.create("http://127.0.0.1:${fenced.boundPort}$path"))
                .header("Authorization", "Bearer $token")
                .POST(HttpRequest.BodyPublishers.ofString("{}"))
                .build(),
            HttpResponse.BodyHandlers.ofString(),
        )
        try {
            fenced.start()
            val first = tokenFor("", "A")
            val second = tokenFor("", "B")
            assertEquals(200, send(HostServer.PATH_DRIVER_CLAIM, first).statusCode())
            val hold = postTo(fenced, HostServer.PATH_COMMAND,
                """{"v":1,"cmdId":"h","cmd":{"type":"HOLD","left":40,"right":40}}""", first)
            assertTrue(hold.body().contains("DONE"), hold.body())
            assertTrue(fenced.driver.held())

            assertEquals(200, send(HostServer.PATH_DRIVER_RELEASE, first).statusCode())
            assertNull(fenced.driver.seat())
            assertTrue(fake.commands.contains(HostCommand.Release),
                "releasing the seat must also revoke the chassis hold")

            val immediate = send(HostServer.PATH_DRIVER_CLAIM, second)
            assertEquals(409, immediate.statusCode(), "a new claim must wait for the old press to stop")
            assertEquals(true, immediate.body().contains("CHASSIS_STOPPING"), immediate.body())

            clock.advance(301)
            assertEquals(200, send(HostServer.PATH_DRIVER_CLAIM, second).statusCode())
            assertTrue(fenced.driver.isOwner(second))
        } finally {
            fenced.close()
        }
    }

    private fun postTo(server: HostServer, path: String, body: String, token: String): HttpResponse<String> {
        val request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:${server.boundPort}$path"))
            .header("Content-Type", "application/json")
            .header("Authorization", "Bearer $token")
            .POST(HttpRequest.BodyPublishers.ofString(body))
            .build()
        return http.send(request, HttpResponse.BodyHandlers.ofString())
    }

    @Test
    fun `a refused press does not make the seat look held`() {
        // The ESP being unreachable is the normal way a press is refused. If the seat recorded the
        // press before the bridge answered, telemetry would claim held=true while nothing runs, and
        // the hold watchdog would then fire a RELEASE for a press that never started.
        val token = tokenFor(start(), "A")
        post(HostServer.PATH_DRIVER_CLAIM, "{}", token)
        bridge.autoRespond = { CommandOutcome(AckStatus.REJECTED, "ESP unreachable") }

        val response = post(HostServer.PATH_COMMAND, """{"v":1,"cmdId":"h","cmd":{"type":"HOLD","left":40,"right":40}}""", token)
        assertEquals(200, response.statusCode())
        assertTrue(response.body().contains("REJECTED"), response.body())
        assertTrue(!server.driver.held(), "a refused press must not be recorded as held")

        // The watchdog must not later revoke a press that never started: ticking past the hold window
        // has to produce no revocation at all.
        Thread.sleep(HostProtocol.DRIVER_HOLD_TIMEOUT_MS + 50)
        assertTrue(server.driver.tick().isEmpty(), "a refused press must not become a timeout revocation")
    }

    @Test
    fun `an accepted press is recorded so the watchdog can revoke it`() {
        val token = tokenFor(start(), "A")
        post(HostServer.PATH_DRIVER_CLAIM, "{}", token)
        bridge.autoRespond = { CommandOutcome(AckStatus.ACCEPTED, "queued") }
        post(HostServer.PATH_COMMAND, """{"v":1,"cmdId":"h","cmd":{"type":"HOLD","left":10,"right":10}}""", token)
        assertTrue(server.driver.held(), "an accepted press must be tracked")
    }

    @Test
    fun `stop is allowed from any paired console and clears the press bookkeeping`() {
        val driverToken = tokenFor(start(), "A")
        post(HostServer.PATH_DRIVER_CLAIM, "{}", driverToken)
        post(HostServer.PATH_COMMAND, """{"v":1,"cmdId":"h","cmd":{"type":"HOLD","left":40,"right":40}}""", driverToken)
        assertTrue(server.driver.held())

        val monitorToken = tokenFor("", "只读监控")
        val stop = post(HostServer.PATH_COMMAND, """{"v":1,"cmdId":"s","cmd":{"type":"STOP"}}""", monitorToken)
        assertEquals(200, stop.statusCode())
        assertTrue(bridge.commands.last() == HostCommand.Stop)
        assertTrue(!server.driver.held())
        // The seat is not stolen by a bystander issuing STOP.
        assertTrue(server.driver.isOwner(driverToken))
    }

    @Test
    fun `an invalid command is rejected with its cmdId and never reaches the bridge`() {
        val token = tokenFor(start(), "A")
        post(HostServer.PATH_DRIVER_CLAIM, "{}", token)
        val response = post(HostServer.PATH_COMMAND, """{"v":1,"cmdId":"bad-1","cmd":{"type":"HOLD","left":9999,"right":0}}""", token)
        assertEquals(400, response.statusCode())
        assertTrue(response.body().contains("\"cmdId\":\"bad-1\""), response.body())
        assertTrue(response.body().contains("\"status\":\"REJECTED\""))
        assertTrue(bridge.commands.isEmpty())
    }

    @Test
    fun `unknown routes and methods are refused`() {
        val token = tokenFor(start(), "A")
        assertEquals(404, get("/api/v1/nope", token).statusCode())
        assertEquals(405, post(HostServer.PATH_HEALTH, "", token).statusCode())
        assertEquals(405, get(HostServer.PATH_COMMAND, token).statusCode())
    }

    @Test
    fun `a websocket console gets a snapshot then telemetry and can command`() {
        val code = start()
        val token = tokenFor(code, "Windows 驾驶舱")
        post(HostServer.PATH_DRIVER_CLAIM, "{}", token)

        val received = LinkedBlockingQueue<String>()
        val opened = CountDownLatch(1)
        val socket = http.newWebSocketBuilder()
            .header("Authorization", "Bearer $token")
            .buildAsync(wsUri(HostServer.PATH_WS), object : WebSocket.Listener {
                override fun onOpen(webSocket: WebSocket) {
                    opened.countDown()
                    webSocket.request(1)
                }
                override fun onText(webSocket: WebSocket, data: CharSequence, last: Boolean): CompletionStage<*>? {
                    received += data.toString()
                    webSocket.request(1)
                    return null
                }
                override fun onError(webSocket: WebSocket, error: Throwable) { opened.countDown() }
            }).get(5, TimeUnit.SECONDS)
        assertTrue(opened.await(5, TimeUnit.SECONDS), "websocket handshake failed")

        val snapshot = received.poll(5, TimeUnit.SECONDS)
        assertNotNull(snapshot)
        assertTrue(snapshot.contains("\"type\":\"DRIVER\""), snapshot)

        // The periodic telemetry tick must arrive without the console asking.
        val telemetry = generateSequence { received.poll(5, TimeUnit.SECONDS) }
            .take(40).firstOrNull { it.contains("\"type\":\"TELEMETRY\"") }
        assertNotNull(telemetry, "no telemetry frame arrived")
        assertTrue(telemetry.contains("\"data\""))
        assertTrue(telemetry.contains("\"driver\""))

        socket.sendText("""{"v":1,"type":"CMD","cmdId":"ws-1","cmd":{"type":"HOLD","left":30,"right":30}}""", true).get(5, TimeUnit.SECONDS)
        val ack = generateSequence { received.poll(5, TimeUnit.SECONDS) }
            .take(40).firstOrNull { it.contains("\"type\":\"ACK\"") }
        assertNotNull(ack, "no ack arrived")
        assertTrue(ack.contains("\"cmdId\":\"ws-1\""), ack)
        assertTrue(ack.contains("\"status\":\"DONE\""), ack)
        assertEquals(HostCommand.Hold(30, 30), bridge.commands.filterIsInstance<HostCommand.Hold>().single())

        // A driver whose socket goes away must lose the seat, and its press must be released.
        socket.abort()
        await { server.driver.seat() == null && bridge.commands.contains(HostCommand.Release) }
        assertTrue(bridge.commands.contains(HostCommand.Release))
        assertTrue(!server.driver.held())
    }

    @Test
    fun `closing an older socket must not revoke the replacement console press`() {
        val token = tokenFor(start(), "Android remote")

        fun connect(): WebSocket = http.newWebSocketBuilder()
            .header("Authorization", "Bearer $token")
            .buildAsync(wsUri(HostServer.PATH_WS), object : WebSocket.Listener {
                override fun onOpen(webSocket: WebSocket) { webSocket.request(1) }
                override fun onText(webSocket: WebSocket, data: CharSequence, last: Boolean): CompletionStage<*>? {
                    webSocket.request(1)
                    return null
                }
            }).get(5, TimeUnit.SECONDS)

        val previous = connect()
        val replacement = connect()
        try {
            val hold = post(HostServer.PATH_COMMAND,
                """{"v":1,"cmdId":"replaced-1","cmd":{"type":"HOLD","left":55,"right":55}}""", token)
            assertTrue(hold.body().contains("\"status\":\"DONE\""), hold.body())
            assertTrue(server.driver.isOwner(token))

            // The old TCP socket may close *after* the new websocket already authenticated.
            previous.abort()
            Thread.sleep(180)
            assertTrue(server.driver.isOwner(token), "old socket stole the replacement's seat")
            assertTrue(bridge.commands.none { it == HostCommand.Release }, "old socket released live press")

            val renewed = post(HostServer.PATH_COMMAND,
                """{"v":1,"cmdId":"replaced-2","cmd":{"type":"HOLD","left":55,"right":55}}""", token)
            assertTrue(renewed.body().contains("\"status\":\"DONE\""), renewed.body())
            assertTrue(server.driver.isOwner(token))
        } finally {
            previous.abort()
            replacement.abort()
        }
        await { server.driver.seat() == null && bridge.commands.contains(HostCommand.Release) }
    }

    @Test
    fun `a stalled console cannot freeze the tick broadcast or block another console's STOP`() {
        // A console that stops reading used to hold the single telemetry tick thread inside
        // WsClient.send, which also stalled driver.tick() (the watchdog) and the STOP broadcast
        // issued by another console before bridge.execute. Sends are now per-client queues.
        val localBridge = FakeBridge()
        val localPairing = PairingStore(now = { 1_000_000 }, tokenGenerator = { "%064x".format(11) })
        val localServer = HostServer(
            localBridge, localPairing, port = 0, bindAddress = "127.0.0.1", tickIntervalMs = 1,
        )
        val socket = java.net.Socket()
        try {
            localServer.start()
            localPairing.addApprovedToken("%064x".format(12), "stalled console")
            val monitor = "%064x".format(13)
            localPairing.addApprovedToken(monitor, "monitor")

            socket.receiveBufferSize = 1024
            socket.connect(java.net.InetSocketAddress("127.0.0.1", localServer.boundPort))
            socket.getOutputStream().write((
                "GET ${HostServer.PATH_WS} HTTP/1.1\r\n" +
                    "Host: 127.0.0.1\r\n" +
                    "Upgrade: websocket\r\n" +
                    "Connection: Upgrade\r\n" +
                    "Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\n" +
                    "Sec-WebSocket-Version: 13\r\n" +
                    "Authorization: Bearer ${"%064x".format(12)}\r\n\r\n"
                ).toByteArray(Charsets.US_ASCII))
            // Never read: the OS buffers and the per-client queue fill.
            Thread.sleep(2_000)
            val stop = http.send(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:${localServer.boundPort}${HostServer.PATH_COMMAND}"))
                    .header("Content-Type", "application/json")
                    .header("Authorization", "Bearer $monitor")
                    .POST(HttpRequest.BodyPublishers.ofString("""{"v":1,"cmdId":"s","cmd":{"type":"STOP"}}"""))
                    .build(),
                HttpResponse.BodyHandlers.ofString(),
            )
            assertEquals(200, stop.statusCode(), stop.body())
            await(3_000) { localBridge.commands.contains(HostCommand.Stop) }
            assertTrue(stop.body().contains("DONE"), stop.body())
        } finally {
            runCatching { socket.close() }
            localServer.close()
        }
    }

    @Test
    fun `a HOLD already being dispatched is fenced off by a concurrent STOP`() {
        val token = tokenFor(start(), "driver")
        val monitor = tokenFor("", "monitor")
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        server.beforeBridgeExecute = { command ->
            if (command is HostCommand.Hold) {
                entered.countDown()
                release.await(3, TimeUnit.SECONDS)
            }
        }
        val hold = Thread {
            post(HostServer.PATH_COMMAND,
                """{"v":1,"cmdId":"h","cmd":{"type":"HOLD","left":30,"right":30}}""", token)
        }.apply { isDaemon = true; start() }
        try {
            assertTrue(entered.await(3, TimeUnit.SECONDS), "HOLD never reached the dispatch fence")
            val stop = post(HostServer.PATH_COMMAND, """{"v":1,"cmdId":"s","cmd":{"type":"STOP"}}""", monitor)
            assertEquals(200, stop.statusCode(), stop.body())
            // The STOP is already through while the HOLD is still inside its dispatch.
            await(2_000) { bridge.commands.contains(HostCommand.Stop) }
            release.countDown()
            hold.join(3_000)
            assertTrue(bridge.commands.none { it is HostCommand.Hold }, bridge.commands.toString())
        } finally {
            release.countDown()
            server.beforeBridgeExecute = null
        }
    }

    @Test
    fun `a telemetry sample failure still runs the driver watchdog`() {
        // B5e-09: safeTick used to swallow the whole tick, including driver.tick(), whenever
        // bridge.telemetry() threw. A dead sample must not stop the stale-press revocation.
        val localPairing = PairingStore(now = { 1_000_000 }, tokenGenerator = { "%064x".format(21) })
        val local = HostServer(
            object : HostBridge by bridge {
                override fun telemetry(): TelemetryFrame = error("telemetry unavailable")
            },
            localPairing, port = 0, bindAddress = "127.0.0.1", tickIntervalMs = 20,
        )
        try {
            local.start()
            val token = "%064x".format(22)
            localPairing.addApprovedToken(token, "driver")
            bridge.autoRespond = { CommandOutcome(AckStatus.DONE, "held") }
            val hold = postTo(local, HostServer.PATH_COMMAND,
                """{"v":1,"cmdId":"h","cmd":{"type":"HOLD","left":30,"right":30}}""", token)
            assertTrue(hold.body().contains("DONE"), hold.body())
            assertTrue(local.driver.held())
            await(3_000) { bridge.commands.contains(HostCommand.Release) }
            assertFalse(local.driver.held(), "the watchdog must revoke the press even without a frame")
        } finally {
            local.close()
        }
    }

    @Test
    fun `driver grant is only sent to the console that actually owns the seat`() {
        // B5e-13: a broadcast carried the claimant's granted=true to every socket, so a second
        // console rendered itself as the driver while its own HOLD would be refused.
        val owner = tokenFor(start(), "owner")
        val bystander = tokenFor("", "bystander")
        val ownerFrames = LinkedBlockingQueue<String>()
        val bystanderFrames = LinkedBlockingQueue<String>()
        fun connect(token: String, target: LinkedBlockingQueue<String>): WebSocket =
            http.newWebSocketBuilder().header("Authorization", "Bearer $token")
                .buildAsync(wsUri(HostServer.PATH_WS), object : WebSocket.Listener {
                    override fun onOpen(webSocket: WebSocket) { webSocket.request(1) }
                    override fun onText(webSocket: WebSocket, data: CharSequence, last: Boolean): CompletionStage<*>? {
                        target += data.toString()
                        webSocket.request(1)
                        return null
                    }
                }).get(5, TimeUnit.SECONDS)
        val a = connect(owner, ownerFrames)
        val b = connect(bystander, bystanderFrames)
        try {
            assertEquals(200, post(HostServer.PATH_DRIVER_CLAIM, "{}", owner).statusCode())
            await(2_000) {
                ownerFrames.any { it.contains("\"type\":\"DRIVER\"") && it.contains("\"granted\":true") }
            }
            assertTrue(bystanderFrames.none { it.contains("\"granted\":true") },
                "bystander received a driver grant: ${bystanderFrames.toList()}")
            assertTrue(post(HostServer.PATH_COMMAND,
                """{"v":1,"cmdId":"b","cmd":{"type":"HOLD","left":20,"right":20}}""", bystander)
                .body().contains("NOT_DRIVER"))
        } finally {
            a.abort(); b.abort()
        }
    }

    @Test
    fun `host enforces its qualified manual ceiling instead of advertising 255`() {
        // B5e-18: HostBridge.maxMagnitude() was never read and HOLD accepted the protocol 255.
        val localPairing = PairingStore(now = { 1_000_000 }, tokenGenerator = { "%064x".format(31) })
        val local = HostServer(
            object : HostBridge by bridge { override fun maxMagnitude(): Int = 120 },
            localPairing, port = 0, bindAddress = "127.0.0.1",
        )
        try {
            local.start()
            val token = "%064x".format(32)
            localPairing.addApprovedToken(token, "local")
            val telemetry = getTo(local, HostServer.PATH_TELEMETRY, token).body()
            assertTrue(telemetry.contains("\"maxMagnitude\":120"), telemetry)
            assertEquals(200, postTo(local, HostServer.PATH_DRIVER_CLAIM, "{}", token).statusCode())
            val rejected = postTo(local, HostServer.PATH_COMMAND,
                """{"v":1,"cmdId":"over","cmd":{"type":"HOLD","left":121,"right":0}}""", token)
            assertTrue(rejected.body().contains("REJECTED"), rejected.body())
            assertTrue(bridge.commands.none { it is HostCommand.Hold }, "over-limit HOLD reached the bridge")
            val accepted = postTo(local, HostServer.PATH_COMMAND,
                """{"v":1,"cmdId":"ok","cmd":{"type":"HOLD","left":120,"right":-120}}""", token)
            assertTrue(accepted.body().contains("DONE"), accepted.body())
        } finally { local.close() }
    }

    @Test
    fun `an incomplete HTTP request is closed by the read timeout`() {
        // B5e-14: no read timeout let a half-open request pin a handler thread indefinitely.
        val local = HostServer(bridge, pairing, port = 0, bindAddress = "127.0.0.1",
            httpReadTimeoutMs = 300)
        val socket = java.net.Socket()
        try {
            local.start()
            socket.soTimeout = 3_000
            socket.connect(java.net.InetSocketAddress("127.0.0.1", local.boundPort))
            socket.getOutputStream().write("GET /api/v1/health HTTP/1.1\r\nHost: x\r\n".toByteArray())
            socket.getOutputStream().flush()
            val started = System.nanoTime()
            val read = socket.getInputStream().read()
            assertEquals(-1, read, "the server must close an unfinished request")
            assertTrue((System.nanoTime() - started) / 1_000_000 < 2_000)
        } finally {
            runCatching { socket.close() }
            local.close()
        }
    }

    private fun getTo(server: HostServer, path: String, token: String): HttpResponse<String> =
        http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:${server.boundPort}$path"))
            .header("Authorization", "Bearer $token").GET().build(),
            HttpResponse.BodyHandlers.ofString())

    @Test
    fun `a websocket without a token is refused`() {
        start()
        val failure = runCatching {
            http.newWebSocketBuilder().buildAsync(wsUri(HostServer.PATH_WS), object : WebSocket.Listener {})
                .get(5, TimeUnit.SECONDS)
        }.exceptionOrNull()
        // "Some exception" would also be raised by a broken upgrade path. The refusal has to be the
        // server's own 401 on the handshake, the same answer an unauthenticated HTTP GET receives.
        val handshake = generateSequence(failure) { it.cause }
            .filterIsInstance<java.net.http.WebSocketHandshakeException>()
            .firstOrNull()
        assertNotNull(handshake, "the handshake must fail with an HTTP response, got $failure")
        assertEquals(401, handshake.response.statusCode())
    }

    @Test
    fun `config routes and control routes are both reachable on one port`() {
        val configApi = object : RemoteConfigApi {
            override fun readConfig(): List<ConfigGroup> = listOf(
                ConfigGroup("brain", "大脑与云端模型", listOf(
                    ConfigField("cloud.model", "模型 ID", "text", "gpt-6-terra"),
                ))
            )
            override fun applyUpdates(updates: Map<String, String>) = ConfigUpdateResult(true, updates.keys.toList())
            override fun testCloud() = CloudProbeJson(true, 200, 5, "ok")
            override fun gimbalRecenter() = GimbalJson(true, 0.0, "已回中")
            override fun gimbalZero() = GimbalJson(true, 0.0, "已设为零点")
            override fun html(): String? = "<html><body>merged-config-page</body></html>"
            override fun networkFaces(): List<NetworkFace> = emptyList()
        }
        val merged = HostServer(
            bridge, pairing, port = 0, bindAddress = "127.0.0.1", configApi = configApi,
        )
        try {
            merged.start()
            val pageToken = assertNotNull(merged.openConfigPage(), "the page session must open on the merged listener")
            assertTrue(pageToken.length in 16..24, pageToken)
            assertEquals(merged.boundPort, merged.configPort())
            assertTrue(merged.configPageRunning())

            fun send(path: String, pageToken: String? = null): HttpResponse<String> {
                val builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:${merged.boundPort}$path"))
                if (pageToken != null) builder.header("X-Token", pageToken)
                return http.send(builder.GET().build(), HttpResponse.BodyHandlers.ofString())
            }

            // Page route and config API share the port; the session token travels in a header.
            val page = send("/")
            assertEquals(200, page.statusCode())
            assertEquals("text/html; charset=utf-8", page.headers().firstValue("content-type").orElse(""))
            assertTrue(page.body().contains("merged-config-page"), page.body())
            assertEquals(200, send("/api/config", pageToken).statusCode())
            assertEquals(401, send("/api/config").statusCode())

            // Control routes stay reachable and keep their own Bearer authentication: the page
            // token can never authorize a control route.
            assertEquals(200, send(HostServer.PATH_HEALTH).statusCode())
            assertEquals(401, send(HostServer.PATH_TELEMETRY).statusCode())
            assertEquals(401, send("${HostServer.PATH_TELEMETRY}?token=$pageToken").statusCode())

            // Closing the page session releases only the page; the listener and control routes stay.
            merged.closeConfigPage()
            assertFalse(merged.configPageRunning())
            assertEquals(404, send("/").statusCode())
            assertEquals(200, send(HostServer.PATH_HEALTH).statusCode())
        } finally {
            merged.close()
        }
    }

    @Test
    fun `the config API can be attached after the listener was constructed`() {
        // The App builds HostRemoteController before its settings bridge exists, so the listener
        // starts with configApi = null and the routes are attached later.
        val merged = HostServer(bridge, pairing, port = 0, bindAddress = "127.0.0.1")
        try {
            merged.start()
            assertNull(merged.openConfigPage(), "no config API attached yet")
            merged.attachConfigApi(object : RemoteConfigApi {
                override fun readConfig(): List<ConfigGroup> = listOf(
                    ConfigGroup("brain", "大脑与云端模型", listOf(ConfigField("cloud.model", "模型 ID", "text", "x"))),
                )
                override fun applyUpdates(updates: Map<String, String>) = ConfigUpdateResult(true, updates.keys.toList())
                override fun testCloud() = CloudProbeJson(true, 200, 1, "ok")
                override fun gimbalRecenter() = GimbalJson(true, 0.0, "ok")
                override fun gimbalZero() = GimbalJson(true, 0.0, "ok")
                override fun html(): String? = "<html><body>late</body></html>"
                override fun networkFaces(): List<NetworkFace> = emptyList()
            })
            val pageToken = assertNotNull(merged.openConfigPage(), "attaching after start must make the page reachable")
            val page = http.send(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:${merged.boundPort}/")).GET().build(),
                HttpResponse.BodyHandlers.ofString(),
            )
            assertEquals(200, page.statusCode())
            assertTrue(page.body().contains("late"), page.body())
        } finally {
            merged.close()
        }
    }

    @Test
    fun `server-side unbind removes a paired token immediately`() {
        server.start()
        val token = tokenFor("", "console to unbind")
        assertEquals(200, get(HostServer.PATH_TELEMETRY, token).statusCode())
        val revoked = post(HostServer.PATH_PAIR_REVOKE, "", token)
        assertEquals(204, revoked.statusCode())
        assertEquals(401, get(HostServer.PATH_TELEMETRY, token).statusCode(),
            "a revoked token must not authenticate again")
        assertTrue(pairing.sessions().none { it.token == token })
    }

    @Test
    fun `cloud dispatch requires a paired console and stops when every token is revoked`() {
        val command = """{"v":1,"type":"CMD","cmdId":"cloud-1","cmd":{"type":"HOLD","left":10,"right":10}}"""
        val acks = mutableListOf<String>()
        val token = "%064x".format(++tokenCounter)
        pairing.addApprovedToken(token, "console")

        // No paired console means no trust root: the loopback gateway cannot invent one.
        pairing.revoke(token)
        assertFalse(server.dispatchAuthenticatedRemote("cloud:viewer", "cloud:viewer", command) { acks += it })

        pairing.addApprovedToken(token, "console")
        assertTrue(server.dispatchAuthenticatedRemote("cloud:viewer", "cloud:viewer", command) { acks += it })
        assertTrue(acks.isNotEmpty())

        pairing.revoke(token)
        assertFalse(server.dispatchAuthenticatedRemote("cloud:viewer", "cloud:viewer", command) { acks += it },
            "revoking all consoles must close the cloud path too")
    }
}
