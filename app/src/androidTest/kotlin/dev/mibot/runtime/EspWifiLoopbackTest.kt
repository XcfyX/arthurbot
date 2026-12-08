package dev.mibot.runtime

import android.content.Context
import android.content.ContextWrapper
import android.os.SystemClock
import android.os.PowerManager
import androidx.test.platform.app.InstrumentationRegistry
import dev.mibot.runtime.esp.EspWifiClient
import dev.mibot.runtime.esp.StopCallerTag
import kotlinx.coroutines.*
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.net.InetAddress
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/** Real Android HTTP/WebSocket I/O against localhost synthetic ESP. Never device/firmware evidence. */
class EspWifiLoopbackTest {
    private class Fixture {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val server = MockWebServer()
        val commands = CopyOnWriteArrayList<String>()
        val motionTimes = CopyOnWriteArrayList<Long>()
        val sockets = CopyOnWriteArrayList<WebSocket>()
        val telemetry = CopyOnWriteArrayList<WebSocket>()
        val authenticated = CopyOnWriteArrayList<WebSocket>()
        val requests = AtomicInteger()
        val httpPaths = CopyOnWriteArrayList<String>()
        val boot = AtomicLong(7)
        var httpClockBoot = 7L
        var httpClockSkewMs = 0L
        val issued = AtomicInteger(100)
        @Volatile var control: WebSocket? = null
        @Volatile var currentSession = 0L
        @Volatile var epoch = 1L
        @Volatile var statusMode = "NORMAL"
        @Volatile var stopMode = "NORMAL"
        @Volatile var heartbeatReplies = true
        /** Models the phone's radio being taken away for a few seconds by a Wi-Fi scan. */
        @Volatile var telemetrySilent = false
        @Volatile var httpCode = 200
        @Volatile var ticket = "a".repeat(32)
        @Volatile var sessionDelayMs = 0L
        @Volatile var foreignOwner = false
        @Volatile var ownerNone = true
        @Volatile var omitOwnerSession = false
        @Volatile var holdArmReply = false
        @Volatile var retireTakeover = false
        @Volatile var allowMotion = false
        @Volatile var armed = false
        @Volatile var watchdogExpired = false
        @Volatile var firmware = "LOOPBACK_ONLY"
        @Volatile var speedAvailable: Boolean? = true
        @Volatile var speedHealthy: Int? = 15
        @Volatile var motionReply = "NORMAL"
        lateinit var client: EspWifiClient
        fun ack(session: Long, epoch: Long, sequence: Long, result: String, ok: Boolean = true) = JSONObject()
            .put("session", session).put("epoch", epoch).put("seq", sequence).put("result", result).put("ok", ok)
        fun snapshot(ack: JSONObject? = null): String = JSONObject()
            .put("protocol", "ESP-COMM/1.1").put("boot", boot.get()).put("at", SystemClock.elapsedRealtime() and 0xffffffffL)
            .put("ownerSession", if (foreignOwner) 999L else if (ownerNone) 0L else currentSession).put("epoch", epoch).put("firmware", firmware)
            .put("ip", "127.0.0.1").put("owner", if (foreignOwner) "BLE" else if (ownerNone) "NONE" else "WIFI").put("enabled", true).put("armed", armed)
            .put("fault", false).put("watchdogExpired", watchdogExpired).put("counts", JSONArray(listOf(0, 0, 0, 0)))
            .put("manualPwmCeiling", 255)
            .put("pwm", JSONArray(listOf(0, 0, 0, 0))).put("ack", ack ?: JSONObject.NULL)
            .also {
                if (omitOwnerSession) it.remove("ownerSession")
                speedAvailable?.let { value -> it.put("speedAvailable", value) }
                speedHealthy?.let { value -> it.put("speedHealthy", value) }
            }.toString()
        fun start(context: Context) {
            server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    httpPaths += request.path.orEmpty()
                    return when (request.path) {
                    "/api/status" -> MockResponse().setBody(JSONObject(snapshot()).put("boot", httpClockBoot)
                        .put("at", (SystemClock.elapsedRealtime() + httpClockSkewMs) and 0xffffffffL).toString())
                    "/session" -> {
                        requests.incrementAndGet()
                        assertEquals("Bearer loopback-fixture", request.getHeader("Authorization"))
                        if (sessionDelayMs > 0) Thread.sleep(sessionDelayMs)
                        if (httpCode == 302) MockResponse().setResponseCode(302).setHeader("Location", server.url("/must-not-follow"))
                        else MockResponse().setResponseCode(httpCode).setBody(ticket)
                    }
                    "/ws" -> MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                        override fun onOpen(webSocket: WebSocket, response: Response) { control = webSocket; sockets += webSocket }
                        override fun onMessage(webSocket: WebSocket, text: String) {
                            commands += text
                            if (text.startsWith("SESSION ") || text == "SESSION_RENEW") {
                                currentSession = issued.incrementAndGet().toLong(); epoch = 1; armed = false
                                webSocket.send(snapshot(ack(currentSession, 1, 0, "SESSION"))); return
                            }
                            val parts = text.split(' ')
                            if (parts.size < 5 || parts[0] != "W1") return
                            val sid = parts[1].toLong(); val e = parts[2].toLong(); val seq = parts[3].toLong(); val command = parts[4]
                            epoch = e
                            if (command == "TAKEOVER" && retireTakeover) {
                                retireTakeover=false;webSocket.send(snapshot(ack(sid,e,seq,"RETIRED_SESSION",false)));return
                            }
                            if (command == "TAKEOVER" && foreignOwner) {
                                webSocket.send(snapshot(ack(sid,e,seq,"OWNER_ACTIVE",false)));return
                            }
                            if (command == "ARM" && holdArmReply) return
                            if (command == "ARM" && allowMotion) { armed = true; watchdogExpired = false }
                            if (command == "STOP") armed = false
                            if (command in listOf("SPEED", "DRIVE")) {
                                motionTimes += SystemClock.elapsedRealtime()
                                if (motionReply == "DROP") return
                                if (motionReply == "REJECT") {
                                    webSocket.send(snapshot(ack(sid, e, seq, "SPEED_UNAVAILABLE", false))); return
                                }
                                if (motionReply == "WRONG_RESULT") {
                                    webSocket.send(snapshot(ack(sid, e, seq, "DRIVE"))); return
                                }
                            }
                            if (command == "HELLO" && foreignOwner) {
                                webSocket.send(snapshot(ack(sid,e,seq,"OWNER_BUSY",false)));return
                            }
                            if (command in listOf("HELLO", "TAKEOVER")) { ownerNone = false; foreignOwner = false }
                            if (command == "STATUS" && statusMode == "DROP" || command == "HEARTBEAT" && !heartbeatReplies) return
                            if (command == "STOP" && stopMode == "WRONG_EPOCH") { webSocket.send(snapshot(ack(sid, e - 1, seq, command))); return }
                            if (command == "STATUS" && statusMode == "DELAY") {
                                scope.launch { delay(150); webSocket.send(snapshot(ack(sid, e, seq, command))) }; return
                            }
                            webSocket.send(snapshot(ack(sid, e, seq, command, command != "STATUS" || statusMode != "REJECT")))
                        }
                        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(code, reason) }
                    })
                    "/telemetry" -> MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                        override fun onOpen(webSocket: WebSocket, response: Response) { sockets += webSocket }
                        override fun onMessage(webSocket: WebSocket, text: String) {
                            commands += text
                            if (text == "AUTH loopback-fixture") authenticated += webSocket
                            if (text == "SUB 500" && webSocket in authenticated) telemetry += webSocket
                        }
                        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { telemetry.remove(webSocket); webSocket.close(code, reason) }
                    })
                    else -> MockResponse().setResponseCode(404)
                    }
                }
            }
            server.start(InetAddress.getByName("127.0.0.1"), 0)
            val name = "loopback-${UUID.randomUUID()}"
            val isolated = object : ContextWrapper(context) {
                override fun getSharedPreferences(key: String, mode: Int) = super.getSharedPreferences("$name-$key", mode)
            }
            client = EspWifiClient(isolated, scope)
            client.setAutoReconnect(false)
            scope.launch { while (isActive) { delay(100); if (!telemetrySilent) telemetry.forEach { it.send(snapshot()) } } }
        }
        suspend fun connect() { withContext(Dispatchers.Main) { client.connect("127.0.0.1:${server.port}", "loopback-fixture") } }
        suspend fun connected() { connect(); await { client.state.value.connection == "CONNECTED" } }
        /** Explicitly model a fresh human press: authentication alone never grants ownership. */
        suspend fun ready() {
            connected()
            withContext(Dispatchers.Main) { assertTrue(client.takeoverSession()) }
            await { client.state.value.motionOwned }
        }
        suspend fun armForMotion(pi: Boolean = true) {
            allowMotion = true
            firmware = if (pi) EspWifiClient.MANUAL_PI_FIRMWARE else "LOOPBACK_ONLY"
            ready(); await { client.state.value.motionOwned }
            withContext(Dispatchers.Main) { client.arm() }
            await { client.state.value.motionPermit }
        }
        suspend fun await(withinMs: Long = 9_000, predicate: () -> Boolean) {
            try { withTimeout(withinMs) { while (!predicate()) delay(20) } }
            catch (error: TimeoutCancellationException) { throw AssertionError("fixture timeout: ${client.state.value}; commands=${commands.joinToString()}", error) }
        }
        suspend fun close() {
            withContext(Dispatchers.Main) { client.close(); scope.cancel() }
            // MockWebServer upgraded peers have no client Call; cancel() dereferences null.
            sockets.forEach { it.close(1000, "fixture finished") }; server.shutdown()
        }
        fun assertNoMotion() { if (!allowMotion) assertFalse(commands.any { (!holdArmReply && it.contains(" ARM")) || it.contains(" DRIVE") || it.contains(" WHEEL") || it.contains(" SPEED") }) }
    }
    private fun fixture(block: suspend Fixture.() -> Unit) = runBlocking {
        val instrument = InstrumentationRegistry.getInstrumentation()
        val isolatedField = instrument.targetContext.packageName == "dev.mibot.runtime.dlink" &&
            InstrumentationRegistry.getArguments().getString("isolatedLoopback") == "true"
        assumeTrue(android.os.Build.HARDWARE in listOf("ranchu", "goldfish") || isolatedField)
        val wake = (instrument.targetContext.getSystemService(Context.POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "MiBot:WifiRegression")
        wake.acquire(30_000)
        val f = Fixture()
        try {
            withContext(Dispatchers.Main) { f.start(instrument.targetContext) }
            try { f.block(); f.assertNoMotion() } finally { f.close() }
        } finally { if (wake.isHeld) wake.release() }
    }
    @Test fun sessionAuthenticationDoesNotAcquireMotionOwnership() = fixture {
        connected()
        await { commands.count { it.endsWith(" STATUS") } >= 2 }
        assertEquals("CONNECTED", client.state.value.connection)
        assertEquals(1, requests.get())
        assertEquals(0, commands.count { it.endsWith(" HELLO") })
        assertEquals(0, commands.count { it.endsWith(" TAKEOVER") })
        assertFalse(client.state.value.motionOwned)
        assertFalse(client.state.value.motionPermit)
    }

    @Test fun explicitTakeoverKeepsHeartbeatAndSingleSession() = fixture {
        ready()
        await { commands.count { it.endsWith(" HEARTBEAT") } >= 3 }
        assertEquals("CONNECTED", client.state.value.connection)
        assertEquals(1, requests.get())
        assertEquals(1, commands.count { it.endsWith(" TAKEOVER") })
        assertEquals(0, commands.count { it.endsWith(" HELLO") })
        assertTrue(client.state.value.motionOwned)
        assertFalse(client.state.value.motionPermit)
    }

    @Test fun slowHeartbeatNeverQueuesAnotherAndStopBypassesIt() = fixture {
        ready(); await { client.state.value.motionOwned }
        heartbeatReplies = false
        await { commands.any { it.endsWith(" HEARTBEAT") } }
        delay(150)
        val count = commands.count { it.endsWith(" HEARTBEAT") }
        delay(350)
        assertEquals(count, commands.count { it.endsWith(" HEARTBEAT") })
        withContext(Dispatchers.Main) { client.stop(StopCallerTag.USER_STOP_BTN) }
        await { client.state.value.stopAck == "ESP_ACK_STOP" }
        assertFalse(client.state.value.motionPermit)
    }

    @Test fun inactivePageReleaseDoesNotCancelHealthyControlOwnership() = fixture {
        firmware = EspWifiClient.MANUAL_PI_FIRMWARE
        ready(); await { client.state.value.motionOwned }
        withContext(Dispatchers.Main) { client.releaseHold() }
        delay(250)
        assertTrue(client.state.value.motionOwned)
        assertFalse(commands.any { it.endsWith(" STOP") || it.endsWith(" ARM") })
        assertFalse(client.state.value.motionPermit)
    }

    @Test fun watchdogExpiryRevokesRenewalAndLateAckCannotRestoreIt() = fixture {
        armForMotion()
        withContext(Dispatchers.Main) { client.hold(80, 80) }
        await { client.lastMotionAckAtMs > 0 }
        watchdogExpired = true; armed = false
        control!!.send(snapshot())
        await { client.state.value.stopAck == "ESP_ACK_STOP" }
        val count = commands.count { it.contains(" SPEED ") }
        delay(350)
        assertEquals(count, commands.count { it.contains(" SPEED ") })
        assertFalse(client.state.value.motionPermit)
    }

    @Test fun piUnqualifiedLowManualTargetStopsWithoutSendingMotion() = fixture {
        armForMotion()
        withContext(Dispatchers.Main) { client.hold(40, 40) }
        await { client.state.value.stopAck == "ESP_ACK_STOP" }
        assertEquals("PI_TARGET_UNQUALIFIED", client.state.value.error)
        assertFalse(commands.any { it.contains(" SPEED ") || it.contains(" DRIVE ") })
    }

    @Test fun piHoldUsesSpeedAckWithoutRestartAndReleaseStopsRenewal() = fixture {
        httpClockBoot = 8; httpClockSkewMs = 5000
        armForMotion(); motionReply = "DROP"
        withContext(Dispatchers.Main) { client.hold(120, -80) }
        await { commands.any { it.contains(" SPEED ") } }
        val first = commands.first { it.contains(" SPEED ") }.split(' ')
        assertEquals(listOf("1800", "-1200", "200"), first.subList(5, 8))
        assertTrue(first.last().toLong() <= ((SystemClock.elapsedRealtime() + 250) and 0xffffffffL))
        repeat(5) { withContext(Dispatchers.Main) { client.hold(120, -80) } }
        delay(110)
        assertTrue(commands.count { it.contains(" SPEED ") } >= 2)
        assertTrue(motionTimes.zipWithNext().all { (a, b) -> b - a >= 50 })
        assertEquals(0L, client.lastMotionAckAtMs)
        motionReply = "NORMAL"
        commands.filter { it.contains(" SPEED ") }.toList().forEach {
            val frame = it.split(' ')
            control!!.send(snapshot(ack(frame[1].toLong(), frame[2].toLong(), frame[3].toLong(), "SPEED")))
        }
        await { client.lastMotionAckAtMs > 0 && commands.count { it.contains(" SPEED ") } >= 3 }
        withContext(Dispatchers.Main) { client.hold(-120, 120) }
        await { commands.any { it.contains(" SPEED -1800 1800 200 ") } }
        assertFalse(commands.any { it.contains(" DRIVE ") })
        withContext(Dispatchers.Main) { client.releaseHold() }
        await { client.state.value.stopAck == "ESP_ACK_STOP" }
        val count = commands.count { it.contains(" SPEED ") }
        val heartbeats = commands.count { it.endsWith(" HEARTBEAT") }
        delay(1_700)
        assertEquals(count, commands.count { it.contains(" SPEED ") })
        assertFalse(client.state.value.motionPermit)
        assertFalse(client.state.value.motionOwned)
        assertTrue(commands.count { it.endsWith(" HEARTBEAT") } > heartbeats)
        withContext(Dispatchers.Main) { client.arm() }
        await { client.state.value.motionPermit }
        withContext(Dispatchers.Main) { client.hold(80, 80) }
        await { commands.count { it.contains(" SPEED ") } > count }
        withContext(Dispatchers.Main) { client.releaseHold() }
    }

    @Test fun stoppedPiAcquisitionRequiresFreshZeroAndOwnPeerThenNeverArms() = fixture {
        firmware = EspWifiClient.MANUAL_PI_FIRMWARE
        ready(); await { client.state.value.motionOwned }
        ownerNone = true; control!!.send(snapshot())
        await { client.state.value.owner == "NONE" }
        withContext(Dispatchers.Main) { assertTrue(client.acquireStoppedPiControl()) }
        await { client.state.value.motionOwned && client.state.value.owner == "WIFI" }
        assertFalse(client.state.value.motionPermit)
        assertFalse(commands.any { it.endsWith(" ARM") || it.contains(" SPEED ") })
        foreignOwner = true; control!!.send(snapshot())
        await { client.state.value.owner == "BLE" }
        withContext(Dispatchers.Main) {
            assertFalse(client.acquireStoppedPiControl())
            assertFalse(client.acquireStoppedPiControl(998))
            assertTrue(client.canAcquireStoppedPiControl(999))
        }
        armed = true; control!!.send(snapshot())
        await { client.state.value.armed }
        withContext(Dispatchers.Main) { assertFalse(client.acquireStoppedPiControl(999)) }
        armed = false; foreignOwner = false
    }

    @Test fun rawManualUsesPwm255AndModeChangeStopsWithoutRearming() = fixture {
        withContext(Dispatchers.Main) { client.setManualPwmMode(true) }
        armForMotion()
        withContext(Dispatchers.Main) { client.hold(255, -255) }
        await { commands.any { it.contains(" DRIVE 255 -255 200 ") } }
        assertFalse(commands.any { it.contains(" SPEED ") })
        withContext(Dispatchers.Main) { client.setManualPwmMode(false) }
        await { client.state.value.stopAck == "ESP_ACK_STOP" }
        val arms = commands.count { it.endsWith(" ARM") }
        val drives = commands.count { it.contains(" DRIVE ") }
        delay(350)
        assertEquals(arms, commands.count { it.endsWith(" ARM") })
        assertEquals(drives, commands.count { it.contains(" DRIVE ") })
        assertFalse(client.state.value.motionPermit)
    }

    @Test fun piStopCancelsRenewalUntilAnotherExplicitPressAndArm() = fixture {
        armForMotion()
        withContext(Dispatchers.Main) { client.hold(80, 80) }
        await { client.lastMotionAckAtMs > 0 }
        withContext(Dispatchers.Main) { client.stop(StopCallerTag.USER_STOP_BTN); client.hold(80, 80) }
        await { client.state.value.stopAck == "ESP_ACK_STOP" }
        val count = commands.count { it.contains(" SPEED ") }
        delay(350)
        assertEquals(count, commands.count { it.contains(" SPEED ") })
        assertFalse(client.state.value.motionPermit)
    }

    @Test fun piRejectedMissingOrWrongMotionAckStopsAndLateAckCannotRevive() = runBlocking {
        for (reply in listOf("DROP", "REJECT", "WRONG_RESULT")) fixture {
            armForMotion(); motionReply = reply
            withContext(Dispatchers.Main) { client.hold(80, 80) }
            await { commands.any { it.contains(" SPEED ") } && client.state.value.stopAck == "ESP_ACK_STOP" }
            assertEquals(0L, client.lastMotionAckAtMs)
            if (reply != "DROP") assertTrue(client.state.value.error.startsWith("SPEED_REJECTED:"))
            val frame = commands.first { it.contains(" SPEED ") }.split(' ')
            control!!.send(snapshot(ack(frame[1].toLong(), frame[2].toLong(), frame[3].toLong(), "SPEED")))
            val count = commands.count { it.contains(" SPEED ") }
            delay(300)
            assertEquals(count, commands.count { it.contains(" SPEED ") })
            assertEquals(0L, client.lastMotionAckAtMs)
            assertFalse(client.state.value.motionPermit)
        }
    }

    @Test fun piMissingOrUnhealthyCapabilityRefusesArmAndSpeed() = runBlocking {
        for (capability in listOf("MISSING", "UNAVAILABLE", "UNHEALTHY")) fixture {
            firmware = EspWifiClient.MANUAL_PI_FIRMWARE
            speedAvailable = if (capability == "MISSING") null else capability != "UNAVAILABLE"
            speedHealthy = if (capability == "MISSING") null else if (capability == "UNHEALTHY") 7 else 15
            ready(); await { client.state.value.motionOwned }
            withContext(Dispatchers.Main) {
                client.arm(); client.hold(80, 80)
                assertFalse(client.speed(900, 900))
            }
            assertEquals("PI_SPEED_UNAVAILABLE", client.state.value.error)
            assertFalse(commands.any { it.endsWith(" ARM") || it.contains(" SPEED ") || it.contains(" DRIVE ") })
        }
    }

    @Test fun piCapabilityLossDuringHoldStopsRenewal() = fixture {
        armForMotion()
        withContext(Dispatchers.Main) { client.hold(80, 80) }
        await { client.lastMotionAckAtMs > 0 }
        speedHealthy = null
        await { client.state.value.stopAck == "ESP_ACK_STOP" }
        assertEquals("PI_SPEED_UNAVAILABLE", client.state.value.error)
        val count = commands.count { it.contains(" SPEED ") }
        delay(350)
        assertEquals(count, commands.count { it.contains(" SPEED ") })
        assertFalse(client.state.value.motionPermit)
    }

    @Test fun legacyHoldStillUsesDriveAndNeutralWithoutSpeed() = fixture {
        armForMotion(pi = false)
        withContext(Dispatchers.Main) { client.hold(60, -60) }
        await { client.lastMotionAckAtMs > 0 }
        withContext(Dispatchers.Main) { client.releaseHold() }
        await { commands.any { it.contains(" DRIVE 0 0 200 ") } }
        assertTrue(commands.any { it.contains(" DRIVE 60 -60 200 ") })
        assertFalse(commands.any { it.contains(" SPEED ") })
    }

    @Test fun piSingleSpeedCannotUseStaleState() = fixture {
        armForMotion()
        telemetry.clear(); heartbeatReplies = false
        delay(150)
        val before = client.state.value.samples
        control!!.send(snapshot())
        await { client.state.value.samples > before }
        await { SystemClock.elapsedRealtime() - client.state.value.receivedAt >= 550 }
        assertTrue(SystemClock.elapsedRealtime() - client.state.value.receivedAt >= 500)
        withContext(Dispatchers.Main) { assertFalse(client.speed(900, 900)); client.stop(StopCallerTag.USER_STOP_BTN) }
        assertFalse(commands.any { it.contains(" SPEED ") })
    }

    @Test fun piReconnectNeverReplaysAnArmedHold() = fixture {
        armForMotion()
        withContext(Dispatchers.Main) { client.setAutoReconnect(true); client.hold(80, 80) }
        await { client.lastMotionAckAtMs > 0 }
        val oldSession = client.state.value.session
        withContext(Dispatchers.Main) { client.interruptConnectionForDiagnostics() }
        await { client.state.value.connection == "CONNECTED" && client.state.value.session != oldSession }
        val count = commands.count { it.contains(" SPEED ") }
        delay(350)
        assertEquals(count, commands.count { it.contains(" SPEED ") })
        assertEquals(1, commands.count { it.endsWith(" ARM") })
        assertFalse(client.state.value.motionPermit)
    }

    @Test fun telemetryLossKeepsHealthyControlSessionAndStop() = fixture {
        ready(); await { client.state.value.motionOwned && telemetry.isNotEmpty() }
        val sid = client.state.value.session
        telemetry.toList().forEach { it.close(1001, "fixture telemetry interruption") }
        await { client.state.value.socketFailure.startsWith("TELEMETRY:") }
        await { commands.count { it.endsWith(" HEARTBEAT") } >= 4 }
        repeat(15) {
            delay(30)
            assertTrue("ACK fallback must retain motion freshness", SystemClock.elapsedRealtime() - client.state.value.receivedAt < 500)
        }
        assertEquals("CONNECTED", client.state.value.connection)
        assertEquals(sid, client.state.value.session); assertEquals(1, requests.get())
        assertTrue(client.state.value.motionOwned); assertFalse(client.state.value.motionPermit)
        withContext(Dispatchers.Main) { client.query() }
        await { client.state.value.statusResult == "ESP_ACK_STATUS" }
        withContext(Dispatchers.Main) { client.stop(StopCallerTag.USER_STOP_BTN) }
        await { client.state.value.stopAck == "ESP_ACK_STOP" }
    }
    @Test fun telemetryLossCancelsPendingArmAndLateAckCannotEnable() = fixture {
        holdArmReply = true; ready(); await { client.state.value.motionOwned && telemetry.isNotEmpty() }
        withContext(Dispatchers.Main) { client.arm() }
        await { commands.any { it.endsWith(" ARM") } }
        val arm = commands.single { it.endsWith(" ARM") }.split(' ')
        telemetry.toList().forEach { it.close(1001, "fixture pending ARM interruption") }
        await { client.state.value.stopAck == "ESP_ACK_STOP" }
        control!!.send(snapshot(ack(arm[1].toLong(), arm[2].toLong(), arm[3].toLong(), "ARM")))
        delay(150)
        assertFalse(client.state.value.motionPermit)
        assertFalse(client.state.value.motionOwned)
        assertFalse(commands.any { it.contains(" DRIVE") })
    }
    @Test fun controlLossStillRevokesWhileTelemetryIsHealthy() = fixture {
        ready(); await { client.state.value.motionOwned }
        control!!.close(1001, "fixture control interruption")
        await { client.state.value.error == "SOCKET_CLOSED" }
        assertEquals(0L, client.state.value.session)
        assertFalse(client.state.value.motionOwned); assertFalse(client.state.value.motionPermit)
    }
    @Test fun mainQueueDelayCannotMakeOldTransportFrameFresh() = fixture {
        ready(); await { client.state.value.motionOwned && telemetry.isNotEmpty() }
        telemetry.toList().forEach { it.close(1001, "fixture no telemetry") }
        await { client.state.value.socketFailure.startsWith("TELEMETRY:") }
        heartbeatReplies = false
        delay(150)
        val before = client.state.value.samples
        withContext(Dispatchers.Main) {
            control!!.send(snapshot())
            Thread.sleep(700)
        }
        await { client.state.value.samples > before }
        assertTrue("Queued old data must keep its arrival time", SystemClock.elapsedRealtime() - client.state.value.receivedAt >= 500)
        withContext(Dispatchers.Main) { client.arm() }
        delay(100)
        assertFalse(client.state.value.motionPermit)
        assertFalse(commands.any { it.endsWith(" ARM") })
    }
    @Test fun missingOwnerSessionDoesNotAuthorizeArm() = fixture {
        omitOwnerSession = true; connected()
        await { client.state.value.samples >= 4 }
        assertFalse(commands.any { it.endsWith(" HELLO") })
        assertEquals(0L, client.state.value.ownerSession)
        assertFalse(client.state.value.motionOwned)
        withContext(Dispatchers.Main) { client.arm() }
        delay(150)
        assertFalse(client.state.value.motionPermit)
    }

    @Test fun retiredNonceIsRefreshedWithoutReconnectingOrArming() = fixture {
        foreignOwner=true;connected();val previous=client.state.value.session;retireTakeover=true;statusMode="DROP"
        withContext(Dispatchers.Main) { client.query();assertTrue(client.takeoverSession()) }
        await { client.state.value.session != previous }
        assertEquals("CANCELLED_BY_SESSION_RENEW",client.state.value.statusResult)
        statusMode="NORMAL"
        withContext(Dispatchers.Main) { client.query() }
        await { client.state.value.statusResult == "ESP_ACK_STATUS" }
        assertEquals(1,requests.get());assertEquals("CONNECTED",client.state.value.connection)
        assertEquals(1,commands.count { it == "SESSION_RENEW" })
        assertFalse(client.state.value.motionOwned)
    }
    @Test fun ownerActiveTakeoverRefusalKeepsLinkConnectedAndCanRetry() = fixture {
        foreignOwner = true
        connected()
        withContext(Dispatchers.Main) { assertTrue(client.takeoverSession()) }
        await { client.state.value.error == "TAKEOVER_OWNER_ACTIVE" }
        assertEquals("CONNECTED", client.state.value.connection)
        assertFalse(client.state.value.motionOwned)
        assertFalse(client.state.value.motionPermit)

        // Once the incumbent releases, the same authenticated transport can retry TAKEOVER.
        foreignOwner = false
        ownerNone = true
        control!!.send(snapshot())
        await { client.state.value.owner == "NONE" }
        withContext(Dispatchers.Main) { assertTrue(client.takeoverSession()) }
        await { client.state.value.motionOwned }
        assertEquals(2, commands.count { it.endsWith(" TAKEOVER") })
        assertEquals("CONNECTED", client.state.value.connection)
    }

    @Test fun foreignBleOwnerDoesNotBlockWifiConnectionOrStatus() = fixture {
        foreignOwner=true; connected()
        assertFalse(client.state.value.motionOwned)
        assertEquals("BLE",client.state.value.owner)
        assertFalse(commands.any { it.endsWith(" HELLO") })
        withContext(Dispatchers.Main) { client.query() }
        await { client.state.value.statusResult == "ESP_ACK_STATUS" }
        assertFalse(client.state.value.motionPermit)
    }
    @Test fun nonOwnerDisconnectDoesNotSendGlobalStopOrRelease() = fixture {
        foreignOwner=true;connected()
        withContext(Dispatchers.Main) { client.disconnect() }
        delay(150)
        assertFalse(commands.any { it.endsWith(" STOP") || it.endsWith(" RELEASE") })
    }
    @Test fun liveHandshakeCorrelatedStatusStopAndRttWithoutArm() = fixture {
        ready(); statusMode = "DELAY"
        withContext(Dispatchers.Main) { client.query(); client.query() }
        await { client.state.value.statusResult == "ESP_ACK_STATUS" }
        assertEquals(1, commands.count { it.endsWith(" STATUS") })
        assertTrue(client.state.value.roundTripMs!! >= 100)
        withContext(Dispatchers.Main) { client.stop(StopCallerTag.USER_STOP_BTN) }
        await { client.state.value.stopAck == "ESP_ACK_STOP" }
        assertFalse(client.state.value.motionPermit)
    }
    @Test fun duplicateSessionDoesNotAcquireOwnershipAndChangedSessionRevokes() = fixture {
        connected(); val sid = currentSession
        control!!.send(snapshot(ack(sid, 1, 0, "SESSION")))
        delay(200); assertEquals(0, commands.count { it.endsWith(" HELLO") })
        control!!.send(snapshot(ack(sid + 1, 1, 0, "SESSION")))
        await { client.state.value.error == "SESSION_CHANGED" }
        assertEquals(0L, client.state.value.session); assertFalse(client.state.value.motionPermit)
    }
    @Test fun bootChangeReconnectsWithNewSessionAndNeverRestoresMotion() = fixture {
        withContext(Dispatchers.Main) { client.setAutoReconnect(true) }
        ready(); val old = client.state.value.session
        boot.incrementAndGet()
        await { client.state.value.connection == "CONNECTED" && client.state.value.session != old }
        assertEquals(8L, client.state.value.boot); assertFalse(client.state.value.armed)
        withContext(Dispatchers.Main) { client.disconnect() }
        val count = requests.get(); delay(2_300)
        assertEquals(count, requests.get()); assertEquals("DISCONNECTED", client.state.value.connection)
    }
    @Test fun staleStopAckNeverConfirmsStopDespiteFreshTelemetry() = fixture {
        ready(); stopMode = "WRONG_EPOCH"
        withContext(Dispatchers.Main) { client.stop(StopCallerTag.USER_STOP_BTN) }
        await { client.state.value.error == "STOP_ACK_TIMEOUT" }
        assertEquals("TIMEOUT_UNKNOWN", client.state.value.stopAck)
        assertFalse(client.state.value.motionPermit)
    }
    @Test fun missingStatusAckIsDroppedWithoutTearingDownTheLink() = fixture {
        ready(); await { client.state.value.motionOwned }; statusMode = "DROP"
        withContext(Dispatchers.Main) { client.query() }
        await { client.state.value.statusResult == "TIMEOUT_UNKNOWN" }
        // A lost reply is a lost read: the socket stays up and the heartbeat still gets acknowledged.
        assertEquals("CONNECTED", client.state.value.connection)
        assertEquals("", client.state.value.error)
        assertFalse(client.state.value.linkHold)
    }
    @Test fun aMultiSecondRadioGapIsHeldInsteadOfReconnecting() = fixture {
        ready()
        // Simulate the phone's Wi-Fi scan: both streams go silent for four seconds, then return.
        heartbeatReplies = false; telemetrySilent = true
        await { client.state.value.linkHold }
        assertNull(client.state.value.error)
        assertEquals("CONNECTED", client.state.value.connection)
        delay(4_000)
        // Still one socket, still no reconnect: the hold is not a teardown.
        assertEquals("CONNECTED", client.state.value.connection)
        assertNull(client.state.value.error)
        heartbeatReplies = true; telemetrySilent = false
        await { !client.state.value.linkHold }
        assertEquals("CONNECTED", client.state.value.connection)
    }
    @Test fun healthyTelemetryCannotHideDeadControlAcknowledgements() = fixture {
        ready(); heartbeatReplies = false
        scope.launch { while (isActive) { delay(100); control?.send(snapshot(ack(currentSession, 1, 1, "HELLO"))) } }
        await(withinMs = 20_000) { client.state.value.error == "CONTROL_ACK_STALE" }
        assertEquals(0L, client.state.value.receivedAt); assertTrue(client.state.value.pwm.isEmpty())
    }
    @Test fun authenticationRedirectAndOversizedTicketFailWithoutRetryOrRedirect() = runBlocking {
        for (kind in listOf("AUTH", "REDIRECT", "OVERSIZED")) fixture {
            httpCode = if (kind == "AUTH") 401 else if (kind == "REDIRECT") 302 else 200
            if (kind == "OVERSIZED") ticket = "a".repeat(1000)
            connect(); await { client.state.value.connection in listOf("AUTH_FAILED", "ERROR") }
            assertEquals(1, requests.get())
            assertEquals(listOf("/api/status", "/session"), httpPaths.toList())
            assertEquals(0L, client.state.value.session)
        }
    }
    @Test fun disconnectDuringSessionRequestRejectsLateHttpAndNoSocketsOpen() = fixture {
        sessionDelayMs = 1_000
        connect(); await { requests.get() == 1 }
        withContext(Dispatchers.Main) { client.disconnect() }
        delay(1_200)
        assertEquals("DISCONNECTED", client.state.value.connection)
        assertTrue(commands.isEmpty()); assertEquals(1, requests.get())
        assertEquals(listOf("/api/status", "/session"), httpPaths.toList())
    }
}
