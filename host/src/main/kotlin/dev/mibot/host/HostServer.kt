package dev.mibot.host

import dev.mibot.host.http.HttpCodec
import dev.mibot.host.http.HttpProtocolException
import dev.mibot.host.http.HttpRequest
import dev.mibot.host.http.HttpResponse
import dev.mibot.host.protocol.AckStatus
import dev.mibot.host.protocol.CommandOutcome
import dev.mibot.host.protocol.CommandParse
import dev.mibot.host.protocol.CommandType
import dev.mibot.host.protocol.DriverTelemetry
import dev.mibot.host.protocol.EnvelopeType
import dev.mibot.host.protocol.HostCommand
import dev.mibot.host.protocol.HostEventView
import dev.mibot.host.protocol.HostJson
import dev.mibot.host.protocol.HostProtocol
import dev.mibot.host.protocol.TelemetryFrame
import dev.mibot.host.remoteconfig.RemoteConfigApi
import dev.mibot.host.remoteconfig.RemoteConfigRoutes
import dev.mibot.host.ws.WsCodec
import dev.mibot.host.ws.WsFrame
import dev.mibot.host.ws.WsProtocolException
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.security.MessageDigest
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import com.google.gson.JsonObject
import com.google.gson.JsonParser

/** Live view of the host for the on-device control surface. */
data class HostStatus(
    val running: Boolean,
    val port: Int,
    val pairingOpen: Boolean,
    val connections: Int,
    val driverLabel: String?,
    val driverHeld: Boolean,
    val pairedLabels: List<String>,
)

/**
 * `MIBOT-REMOTE/1` host: HTTP/1.1 + WebSocket on a plain TCP socket.
 *
 * Responsibilities, and deliberately nothing else:
 * - admit consoles by pairing code, then authorize every request by token;
 * - arbitrate the single driver seat and the staleness of a press;
 * - push telemetry, driver and journal events;
 * - forward commands to [HostBridge], which is where the robot's existing control paths live.
 *
 * It never generates motor output, never fabricates a sample and never holds a second stop path.
 * Every safety-relevant action is expressed as a bridge command, so the host cannot diverge from
 * what the on-device controls do.
 *
 * All blocking work runs on daemon threads; the object is usable from anywhere and closed with
 * [close].
 */
class HostServer(
    private val bridge: HostBridge,
    private val pairing: PairingStore,
    private val port: Int = HostProtocol.DEFAULT_PORT,
    private val bindAddress: String? = null,
    private val tickIntervalMs: Long = HostProtocol.TELEMETRY_DEFAULT_INTERVAL_MS,
    /**
     * B5e-18: the bridge owns the body's qualified manual ceiling. A caller may pass a lower value,
     * but it is never allowed above the protocol/firmware hard bound. Null means "read the bridge
     * every time", so a later degraded-mode ceiling is picked up without rebuilding the server.
     */
    private val maxMagnitude: Int? = null,
    private val pairingV2: PairingV2Store = PairingV2Store(bridge::nowMs),
    configApi: RemoteConfigApi? = null,
    /** B5e-14: a client that never finishes its request must not pin a handler thread forever. */
    private val httpReadTimeoutMs: Long = HTTP_READ_TIMEOUT_MS,
) : AutoCloseable {

    val driver = DriverArbiter(bridge::nowMs)
    /** A seat release also revokes the chassis hold; new claims wait for that stop (B5e-04). */
    private val releaseFence = ChassisReleaseFence(bridge::nowMs)

    /**
     * 配置类路由挂在同一个监听上；页面会话（Token）可以独立开启/关闭，监听与线程不归它管。
     * 先构造服务、后接设置接口也合法（App 的初始化顺序就是这样）。
     */
    private val configLock = Any()
    @Volatile private var configRoutes: RemoteConfigRoutes? = configApi?.let { RemoteConfigRoutes(it) }

    private val clients = ConcurrentHashMap<Long, WsClient>()
    private val cameraStreams = ConcurrentHashMap.newKeySet<Socket>()
    // Share the same CameraX latest-frame source across a few independent MJPEG sockets.
    // A slow viewer must never block or evict the others.
    private val cameraStreamSlots = java.util.concurrent.Semaphore(MAX_CAMERA_VIEWERS)
    private val clientIds = AtomicLong()
    // B5e-14: bounded handler pool + bounded queue. An unbounded cached pool let a connection flood
    // create unlimited threads on a phone and starve STOP/telemetry handling.
    private val acceptExecutor = ThreadPoolExecutor(
        ACCEPT_CORE_THREADS, ACCEPT_MAX_THREADS, ACCEPT_KEEPALIVE_SECONDS, TimeUnit.SECONDS,
        ArrayBlockingQueue<Runnable>(ACCEPT_QUEUE_CAPACITY), daemonFactory("mibot-host-conn"),
        ThreadPoolExecutor.AbortPolicy(),
    )
    private val scheduler: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor(daemonFactory("mibot-host-tick"))
    private val pairRateLock = Any()
    private val pairRate = mutableMapOf<String, Pair<Long, Int>>()

    /**
     * Monotonic STOP fence for command dispatch. A HOLD/ACTION/TEXT/FUNCTION whose dispatch
     * started before a STOP is not handed to the bridge after it: that is the "late HOLD revived
     * motion" path. The epoch is never reset, so it only ever moves forward.
     */
    private val stopEpoch = AtomicLong(0)

    /** Test seam: runs after the fence check point is reached but before the bridge call. */
    @Volatile internal var beforeBridgeExecute: ((HostCommand) -> Unit)? = null

    private var serverSocket: ServerSocket? = null
    private var acceptThread: Thread? = null
    private val lifecycle = Any()

    @Volatile private var running = false
    @Volatile private var seq = 0L
    @Volatile private var lastFrame: TelemetryFrame? = null
    @Volatile private var deliveredEvents: List<HostEventView> = emptyList()

    /** Actual bound port; meaningful after [start] and equal to the configured port unless it was 0. */
    var boundPort: Int = -1
        private set

    fun isRunning(): Boolean = running
    fun activeCameraViewers(): Int = cameraStreams.size

    fun start() {
        synchronized(lifecycle) {
            if (running) return
            val socket = ServerSocket(port, BACKLOG, bindAddress?.let { InetAddress.getByName(it) })
            socket.soTimeout = ACCEPT_TIMEOUT_MS
            serverSocket = socket
            boundPort = socket.localPort
            running = true
            acceptThread = Thread({ acceptLoop(socket) }, "mibot-host-accept").apply {
                isDaemon = true
                start()
            }
            scheduler.scheduleAtFixedRate({ safeTick() }, tickIntervalMs, tickIntervalMs, TimeUnit.MILLISECONDS)
        }
    }

    override fun close() {
        // The page address is only meaningful while this listener is alive; closing the service
        // invalidates it so a stale URL cannot be reused after a restart.
        synchronized(configLock) { configRoutes?.close() }
        val socket: ServerSocket?
        synchronized(lifecycle) {
            if (!running && serverSocket == null) return
            running = false
            socket = serverSocket
            serverSocket = null
        }
        runCatching { socket?.close() }
        clients.values.toList().forEach { it.close(1001, "host stopping") }
        clients.clear()
        cameraStreams.toList().forEach { runCatching { it.close() } }
        cameraStreams.clear()
        acceptExecutor.shutdownNow()
        scheduler.shutdownNow()
    }

    fun status(): HostStatus = HostStatus(
        running = running,
        port = boundPort,
        pairingOpen = pairing.pairingOpen(),
        connections = clients.size,
        driverLabel = driver.seat()?.label,
        driverHeld = driver.held(),
        pairedLabels = pairing.sessions().map { it.label },
    )

    // ------------------------------------------------------------------ config page session

    /**
     * Attaches the settings surface after construction.
     *
     * The App constructs `HostRemoteController` (and therefore this listener) before its settings
     * bridge exists, so `configApi` is null at construction there. Attaching twice is a no-op, and
     * an existing page session survives: only the API behind the routes changes hands.
     */
    fun attachConfigApi(api: RemoteConfigApi) {
        synchronized(configLock) {
            if (configRoutes == null) configRoutes = RemoteConfigRoutes(api)
        }
    }

    /**
     * Opens a new page session on the already-bound port and returns its token, or null when no
     * config API is attached or the listener is not running. Opening the page never starts a
     * listener; that lifecycle belongs to [start].
     */
    fun openConfigPage(): String? {
        val routes = configRoutes ?: return null
        synchronized(lifecycle) {
            if (!running) return null
            return routes.open(boundPort)
        }
    }

    /** Closes the page session; the listener and control routes stay up. */
    fun closeConfigPage() {
        configRoutes?.close()
    }

    /** Rotates the page token; the old URL is invalid immediately. Null when no page is open. */
    fun refreshConfigToken(): String? = configRoutes?.refreshToken()

    fun configPageRunning(): Boolean = configRoutes?.running == true

    fun configPort(): Int? = configRoutes?.port

    fun configToken(): String? = configRoutes?.token

    /** Address to open in a browser; only a one-time bootstrap fragment, never the session token. */
    fun configUrlFor(host: String): String? = configRoutes?.urlFor(host)

    // ------------------------------------------------------------------ accept / routing

    private fun acceptLoop(socket: ServerSocket) {
        while (running) {
            val accepted = try {
                socket.accept()
            } catch (_: SocketTimeoutException) {
                continue
            } catch (_: Exception) {
                if (running) continue else break
            }
            accepted.tcpNoDelay = true
            try {
                acceptExecutor.execute {
                    try {
                        handleConnection(accepted)
                    } catch (_: Throwable) {
                        runCatching { accepted.close() }
                    }
                }
            } catch (_: RejectedExecutionException) {
                // The bounded pool and queue are full. Refuse the socket instead of spawning yet
                // another thread; the operator's STOP route remains on the already-admitted sockets.
                runCatching { accepted.close() }
            }
        }
    }

    private fun handleConnection(socket: Socket) {
        socket.use { connection ->
            // Also bounds slowloris header/body reads for every route family. WebSocket readLoop and
            // camera streaming set their own longer timeouts after the request has been admitted.
            connection.soTimeout = httpReadTimeoutMs.toInt()
            val input = connection.getInputStream()
            val request = try {
                HttpCodec.readRequest(input, HostProtocol.MAX_COMMAND_BODY_BYTES) { path ->
                    // Config forms are larger than control messages; each route family keeps its own
                    // bound even though both are served by this one listener.
                    if (isConfigPath(path) && configRoutes != null) RemoteConfigRoutes.MAX_BODY_BYTES
                    else HostProtocol.MAX_COMMAND_BODY_BYTES
                }
            } catch (_: SocketTimeoutException) {
                // No complete request arrived within the read budget. Closing is the whole answer;
                // there is no authenticated caller to reply to.
                return
            } catch (e: HttpProtocolException) {
                val response = if (e.path != null && isConfigPath(e.path) && configRoutes != null)
                    RemoteConfigRoutes.errorJson(400, e.message ?: "BAD_REQUEST")
                else HttpResponse.json(400, HostJson.errorJson("BAD_REQUEST"))
                HttpCodec.writeResponse(connection.getOutputStream(), response)
                return
            } ?: return

            // Config routes are a separate route family on the same socket. They keep their own
            // header/Cookie session; control routes keep the pairing Bearer token.
            val routes = configRoutes
            if (routes != null && isConfigPath(request.path)) {
                HttpCodec.writeResponse(connection.getOutputStream(),
                    routes.handle(request, connection.inetAddress.hostAddress ?: "unknown"))
                return
            }

            when (request.path) {
                PATH_CAMERA_STATUS, PATH_CAMERA_FRAME -> {
                    if (request.method != "GET") { methodNotAllowed(connection); return }
                    // B5e-15: camera credentials are pairing-issued and die with the control token,
                    // instead of a process-wide secret that survives revocation.
                    val camera = pairing.authenticateCamera(bearerToken(request).orEmpty())
                        ?: return unauthorized(connection)
                    val response = bridge.cameraRead(camera.cameraToken.orEmpty(), request.path == PATH_CAMERA_FRAME)
                        ?: HttpResponse.json(404, HostJson.errorJson("NOT_FOUND"))
                    HttpCodec.writeResponse(connection.getOutputStream(), response)
                }
                PATH_CAMERA_STREAM -> {
                    if (request.method != "GET") { methodNotAllowed(connection); return }
                    val camera = pairing.authenticateCamera(bearerToken(request).orEmpty())
                        ?: return unauthorized(connection)
                    if (!cameraStreamSlots.tryAcquire()) {
                        HttpCodec.writeResponse(connection.getOutputStream(), HttpResponse.json(429, HostJson.errorJson("CAMERA_STREAM_BUSY")))
                        return
                    }
                    cameraStreams.add(connection)
                    try {
                        val response = bridge.cameraStream(camera.cameraToken.orEmpty(), connection.getOutputStream()) {
                            running && !connection.isClosed && connection.isConnected
                        }
                        if (response != null) HttpCodec.writeResponse(connection.getOutputStream(), response)
                    } finally {
                        cameraStreams.remove(connection)
                        cameraStreamSlots.release()
                    }
                }
                PATH_HEALTH -> {
                    if (request.method != "GET") { methodNotAllowed(connection); return }
                    val identity = bridge.identity()
                    HttpCodec.writeResponse(connection.getOutputStream(), HttpResponse.json(200, HostJson.healthJson(
                        identity.bootMs, identity.appVersion, identity.buildSha, pairing.hasTokens(), pairing.pairingOpen())))
                }
                PATH_PAIR -> {
                    HttpCodec.writeResponse(connection.getOutputStream(), HttpResponse.json(404, HostJson.errorJson("NOT_FOUND")))
                }
                PATH_PAIR_REQUEST -> {
                    if (request.method != "POST") { methodNotAllowed(connection); return }
                    handlePairRequest(connection, request)
                }
                PATH_PAIR_STATUS -> {
                    if (request.method != "GET") { methodNotAllowed(connection); return }
                    handlePairStatus(connection, request)
                }
                PATH_PAIR_COMPLETE -> {
                    if (request.method != "POST") { methodNotAllowed(connection); return }
                    handlePairComplete(connection, request)
                }
                PATH_PAIR_REVOKE -> {
                    if (request.method != "POST") { methodNotAllowed(connection); return }
                    val session = authorize(request) ?: return unauthorized(connection)
                    // Server-side unbind: the token is removed from the authoritative store *before*
                    // the client clears its local copy, and its open sockets and drive seat end here.
                    val held = driver.isOwner(session.token) && driver.held()
                    pairing.revoke(session.token)
                    driver.release(session.token, "TOKEN_REVOKED")
                    HttpCodec.writeResponse(connection.getOutputStream(), HttpResponse.empty(204))
                    clients.values.toList().filter { it.token == session.token }
                        .forEach { it.close(1000, "pairing revoked") }
                    if (held) bridge.execute(HostCommand.Release) { }
                    broadcastDriver(granted = false, reason = "TOKEN_REVOKED")
                    return
                }
                PATH_WS -> {
                    if (request.method != "GET") { methodNotAllowed(connection); return }
                    val session = authorize(request) ?: return unauthorized(connection)
                    upgrade(connection, request, session)
                }
                PATH_REMOTE_VIDEO_VIEWER -> {
                    if (request.method != "POST") { methodNotAllowed(connection); return }
                    authorize(request) ?: return unauthorized(connection)
                    val payload = parsePairJson(request.body)
                    val valid = payload != null && payload.keySet() == setOf("viewerId", "publicJwk") &&
                        payload.get("viewerId")?.isJsonPrimitive == true && payload.get("viewerId").asJsonPrimitive.isString &&
                        payload.get("publicJwk")?.isJsonPrimitive == true && payload.get("publicJwk").asJsonPrimitive.isString
                    if (!valid) {
                        HttpCodec.writeResponse(connection.getOutputStream(), HttpResponse.json(400, HostJson.errorJson("BAD_VIEWER")))
                        return
                    }
                    val safePayload = payload!!
                    val response = bridge.remoteViewerCredential(safePayload.get("viewerId").asString, safePayload.get("publicJwk").asString)
                    HttpCodec.writeResponse(connection.getOutputStream(), if (response == null)
                        HttpResponse.json(503, HostJson.errorJson("INTERNET_VIDEO_NOT_CONFIGURED"))
                    else HttpResponse.json(200, response))
                }
                PATH_ROBOT_TASKS -> {
                    if (request.method != "GET") { methodNotAllowed(connection); return }
                    authorize(request) ?: return unauthorized(connection)
                    HttpCodec.writeResponse(connection.getOutputStream(),
                        bridge.robotTaskHistory()
                            ?: HttpResponse.json(404, HostJson.errorJson("ROBOT_TASKS_UNAVAILABLE")))
                }
                PATH_ROBOT_TRAJECTORY -> {
                    if (request.method != "GET") { methodNotAllowed(connection); return }
                    authorize(request) ?: return unauthorized(connection)
                    val after = request.query["after"]?.toLongOrNull() ?: 0L
                    val limit = request.query["limit"]?.toIntOrNull() ?: 40
                    if (after < 0 || limit !in 1..40 ||
                        (request.query.containsKey("after") && request.query["after"]?.toLongOrNull() == null) ||
                        (request.query.containsKey("limit") && request.query["limit"]?.toIntOrNull() == null)) {
                        HttpCodec.writeResponse(connection.getOutputStream(),
                            HttpResponse.json(400, HostJson.errorJson("BAD_CURSOR")))
                        return
                    }
                    val response = bridge.robotTrajectoryPage(after, limit)
                        ?: HttpResponse.json(404, HostJson.errorJson("ROBOT_TRAJECTORY_UNAVAILABLE"))
                    HttpCodec.writeResponse(connection.getOutputStream(), response)
                }
                PATH_TELEMETRY -> {
                    if (request.method != "GET") { methodNotAllowed(connection); return }
                    authorize(request) ?: return unauthorized(connection)
                    val frame = bridge.telemetry().copy(driver = driverTelemetry())
                    HttpCodec.writeResponse(connection.getOutputStream(), HttpResponse.json(200,
                        HostJson.telemetryEnvelope(++seq, frame)))
                }
                PATH_DRIVER_CLAIM -> {
                    if (request.method != "POST") { methodNotAllowed(connection); return }
                    val session = authorize(request) ?: return unauthorized(connection)
                    handleClaim(connection, session)
                }
                PATH_DRIVER_RELEASE -> {
                    if (request.method != "POST") { methodNotAllowed(connection); return }
                    val session = authorize(request) ?: return unauthorized(connection)
                    val released = driver.release(session.token, "HTTP_RELEASE")
                    if (released) {
                        // The seat is not the motor. Revoke the remote press through the same bridge
                        // entry point the console RELEASE uses, then fence the seat until the chassis
                        // is confirmed stopped; otherwise a second console can claim and press while
                        // the first press is still inside its ESP lease.
                        releaseFence.onSeatReleased()
                        bridge.execute(HostCommand.Release) { }
                        releaseFence.observe(bridge.telemetry())
                    }
                    HttpCodec.writeResponse(connection.getOutputStream(), HttpResponse.json(200, driverEnvelopeFor(
                        granted = driver.isOwner(session.token), reason = if (released) "RELEASED" else null)))
                    if (released) broadcastDriver(granted = false, reason = "RELEASED")
                }
                PATH_COMMAND -> {
                    if (request.method != "POST") { methodNotAllowed(connection); return }
                    val session = try {
                        authorize(request)
                    } catch (error: Exception) {
                        // Authentication failures must be answered, never silently close the
                        // request: a STOP arriving during token churn is still a STOP request.
                        HttpCodec.writeResponse(connection.getOutputStream(),
                            HttpResponse.json(500, HostJson.errorJson("AUTH_UNAVAILABLE")))
                        return
                    } ?: return unauthorized(connection)
                    try {
                        handleHttpCommand(connection, session, String(request.body, Charsets.UTF_8))
                    } catch (error: Exception) {
                        HttpCodec.writeResponse(connection.getOutputStream(),
                            HttpResponse.json(500, HostJson.errorJson("COMMAND_DISPATCH_FAILED")))
                    }
                }
                else -> HttpCodec.writeResponse(connection.getOutputStream(), HttpResponse.json(404, HostJson.errorJson("NOT_FOUND")))
            }
        }
    }

    private fun handlePairRequest(socket: Socket, request: HttpRequest) {
        val root = parsePairJson(request.body) ?: run { HttpCodec.writeResponse(socket.getOutputStream(), HttpResponse.json(400, HostJson.errorJson("BAD_REQUEST"))); return }
        if (root.keySet() != setOf("version", "clientId", "requestId", "label", "publicKey") || root.get("version")?.toString() != "2" ||
            listOf("clientId", "requestId", "label", "publicKey").any { !root.get(it).isJsonPrimitive || !root.get(it).asJsonPrimitive.isString }) {
            HttpCodec.writeResponse(socket.getOutputStream(), HttpResponse.json(400, HostJson.errorJson("BAD_REQUEST"))); return
        }
        if (pairRateLimited("request:" + (socket.inetAddress.hostAddress ?: "unknown"), PAIR_REQUEST_RATE_LIMIT)) { HttpCodec.writeResponse(socket.getOutputStream(), HttpResponse.json(429, HostJson.errorJson("RATE_LIMITED"))); return }
        val view = pairingV2.request(root.get("clientId").asString, root.get("requestId").asString,
            root.get("label").asString, root.get("publicKey").asString,
            socket.inetAddress.hostAddress ?: "UNKNOWN")
        if (view == null) { HttpCodec.writeResponse(socket.getOutputStream(), HttpResponse.json(400, HostJson.errorJson("BAD_REQUEST"))); return }
        val body = JsonObject().apply { addProperty("version", 2); addProperty("state", "pending"); addProperty("requestId", view.requestId); addProperty("expiresAtMs", view.expiresAtMs) }.toString()
        HttpCodec.writeResponse(socket.getOutputStream(), HttpResponse.json(202, body))
    }

    private fun handlePairStatus(socket: Socket, request: HttpRequest) {
        val requestId = request.query["requestId"].orEmpty(); val clientId = request.query["clientId"].orEmpty()
        if (!requestId.matches(Regex("[0-9a-f]{32}")) || !clientId.matches(Regex("[0-9a-f]{32}"))) { HttpCodec.writeResponse(socket.getOutputStream(), HttpResponse.json(400, HostJson.errorJson("BAD_REQUEST"))); return }
        if (pairRateLimited("status:" + (socket.inetAddress.hostAddress ?: "unknown"), PAIR_STATUS_RATE_LIMIT)) { HttpCodec.writeResponse(socket.getOutputStream(), HttpResponse.json(429, HostJson.errorJson("RATE_LIMITED"))); return }
        val s = pairingV2.status(requestId, clientId)
        val body = JsonObject().apply { addProperty("version", 2); addProperty("state", s.state); s.expiresAtMs?.let { addProperty("expiresAtMs", it) }; s.serverPublicKey?.let { addProperty("serverPublicKey", it) }; s.nonce?.let { addProperty("nonce", it) }; s.sealed?.let { addProperty("sealed", it) } }.toString()
        HttpCodec.writeResponse(socket.getOutputStream(), HttpResponse.json(200, body))
    }

    private fun handlePairComplete(socket: Socket, request: HttpRequest) {
        val root = parsePairJson(request.body)
        if (root == null || root.keySet() != setOf("version", "clientId", "requestId", "proof") || root.get("version")?.toString() != "2" ||
            listOf("clientId", "requestId", "proof").any { !root.get(it).isJsonPrimitive || !root.get(it).asJsonPrimitive.isString }) { HttpCodec.writeResponse(socket.getOutputStream(), HttpResponse.json(400, HostJson.errorJson("BAD_REQUEST"))); return }
        val client = root.get("clientId").asString; val requestId = root.get("requestId").asString
        if (pairRateLimited("complete:" + client, PAIR_COMPLETE_RATE_LIMIT)) { HttpCodec.writeResponse(socket.getOutputStream(), HttpResponse.json(429, HostJson.errorJson("RATE_LIMITED"))); return }
        if (!pairingV2.complete(requestId, client, root.get("proof").asString)) { HttpCodec.writeResponse(socket.getOutputStream(), HttpResponse.json(409, HostJson.errorJson("PAIR_NOT_APPROVED"))); return }
        val completed = pairingV2.takeCompletedPairing(requestId, client)
        if (completed == null) { HttpCodec.writeResponse(socket.getOutputStream(), HttpResponse.json(409, HostJson.errorJson("PAIR_NOT_APPROVED"))); return }
        pairing.addApprovedToken(completed.controlToken, completed.label, completed.cameraToken)
        HttpCodec.writeResponse(socket.getOutputStream(), HttpResponse.empty(204))
    }

    private fun parsePairJson(body: ByteArray): com.google.gson.JsonObject? = runCatching {
        if (body.size > 2048) return null
        JsonParser.parseString(String(body, Charsets.UTF_8)).takeIf { it.isJsonObject }?.asJsonObject
    }.getOrNull()

    private fun pairRateLimited(key: String, limit: Int): Boolean = synchronized(pairRateLock) {
        val now = bridge.nowMs()
        pairRate.entries.removeIf { now - it.value.first >= PAIR_RATE_WINDOW_MS }
        val (started, count) = pairRate[key] ?: (now to 0)
        if (now - started >= PAIR_RATE_WINDOW_MS) { pairRate[key] = now to 1; false }
        else if (count >= limit) true
        else { pairRate[key] = started to (count + 1); false }
    }

    fun pendingPairingRequests(): List<PairingRequestView> = pairingV2.pending()

    fun decidePairing(requestId: String, approve: Boolean): Boolean {
        val pending = pairingV2.pending().firstOrNull { it.requestId == requestId } ?: return false
        if (!approve) return pairingV2.decide(requestId, false) != null || pairingV2.status(requestId, pending.clientId).state == "denied"
        if (pairingV2.decide(requestId, true) == null) return false
        return true
    }

    private fun handleClaim(socket: Socket, session: PersistedToken) {
        // A released seat leaves the OLD remote press possibly still inside its ESP lease. The new
        // claimant must wait for the chassis stop, not just the seat bookkeeping.
        if (!releaseFence.canClaim()) {
            HttpCodec.writeResponse(socket.getOutputStream(),
                HttpResponse.json(409, driverEnvelopeFor(granted = false, reason = releaseFence.refusalReason())))
            return
        }
        val outcome = when (val claim = driver.claim(session.token, session.label)) {
            is DriverArbiter.Claim.Granted -> {
                broadcastDriver(granted = true, reason = "CLAIMED")
                HttpResponse.json(200, driverEnvelopeFor(granted = true, reason = "GRANTED"))
            }
            is DriverArbiter.Claim.Busy -> HttpResponse.json(409, driverEnvelopeFor(granted = false, reason = "BUSY"))
        }
        HttpCodec.writeResponse(socket.getOutputStream(), outcome)
    }

    private fun handleHttpCommand(socket: Socket, session: PersistedToken, rawBody: String) {
        when (val parsed = HostJson.parseCommand(rawBody)) {
            is CommandParse.Invalid -> HttpCodec.writeResponse(socket.getOutputStream(),
                HttpResponse.json(400, HostJson.ackEnvelope(parsed.cmdId, parsed.outcome)))
            is CommandParse.Ok -> {
                val latch = CountDownLatch(1)
                val slot = AtomicReference(CommandOutcome(AckStatus.ACCEPTED,
                    "pending; the terminal result is delivered on the WebSocket"))
                dispatch(session.token, parsed.command) { outcome -> slot.set(outcome); latch.countDown() }
                latch.await(HostProtocol.HTTP_RESPONSE_WAIT_MS, TimeUnit.MILLISECONDS)
                HttpCodec.writeResponse(socket.getOutputStream(), HttpResponse.json(200,
                    HostJson.ackEnvelope(parsed.cmdId, slot.get())))
            }
        }
    }

    /**
     * Dispatches a command received by an already-authenticated external gateway. The gateway
     * supplies a stable, per-viewer driver token; parsing and all driver/safety rules remain here.
     */
    fun dispatchAuthenticatedRemote(token: String, label: String, rawBody: String, respond: (String) -> Unit): Boolean {
        if (token.isBlank() || token.length > 128 || label.isBlank() || label.length > HostProtocol.MAX_LABEL_CHARS) return false
        // A cloud gateway is not a separate trust root.  If the operator revoked every paired
        // console, no cloud viewer may keep driving through a loopback HostServer that the gateway
        // silently restarts.  A new console must pair again before cloud control is reachable.
        if (!pairing.hasTokens()) return false
        return when (val parsed = HostJson.parseCommand(rawBody)) {
            is CommandParse.Invalid -> { respond(HostJson.ackEnvelope(parsed.cmdId, parsed.outcome)); true }
            is CommandParse.Ok -> {
                dispatch(token, parsed.command) { outcome -> respond(HostJson.ackEnvelope(parsed.cmdId, outcome)) }
                true
            }
        }
    }

    /** Snapshot used by an external telemetry gateway; it never changes motion state. */
    fun remoteTelemetrySnapshot(): String = HostJson.telemetryEnvelope(++seq, bridge.telemetry().copy(driver = driverTelemetry()))

    // ------------------------------------------------------------------ command dispatch

    private fun dispatch(token: String, command: HostCommand, respond: (CommandOutcome) -> Unit) {
        val epochAtEntry = stopEpoch.get()
        driver.noteActivity(token)
        // B5e-18: the bridge's qualified manual ceiling is enforced here, not only advertised.
        // Parse still accepts the protocol hard bound; this is the body-specific limit.
        if (command is HostCommand.Hold) {
            val limit = effectiveMaxMagnitude()
            if (command.left !in -limit..limit || command.right !in -limit..limit) {
                respond(CommandOutcome(AckStatus.REJECTED,
                    "HOLD magnitude exceeds the host limit ±$limit"))
                return
            }
        }
        // A console that presses on a free seat takes it. Without this, a client that never calls
        // driver/claim (a natural shape - press and see) had every press refused as NOT_DRIVER and
        // looked broken, while an incumbent's seat was still never displaced.
        if (requiresDriver(command) && !driver.isOwner(token) && driver.seatIsFree() &&
            (command is HostCommand.Hold || command is HostCommand.Action ||
                command is HostCommand.Text || command is HostCommand.Function)
        ) {
            // RELEASE deliberately does not qualify: letting go must never be the act that acquires
            // control, and a release with nothing held is simply a no-op.
            if (!releaseFence.canClaim()) {
                respond(CommandOutcome(AckStatus.NOT_DRIVER,
                    "the previous chassis press is still stopping (${releaseFence.refusalReason()})"))
                return
            }
            if (driver.claim(token, labelFor(token), implicit = true) is DriverArbiter.Claim.Busy) {
                respond(CommandOutcome(AckStatus.NOT_DRIVER, "another console holds the driver seat"))
                return
            }
            broadcastDriver(granted = true, reason = "IMPLICIT_CLAIM")
        }
        if (requiresDriver(command) && !driver.isOwner(token)) {
            respond(CommandOutcome(AckStatus.NOT_DRIVER, "another console holds the driver seat"))
            return
        }
        when (command) {
            is HostCommand.Hold -> {
                // Record the press only once the bridge has accepted it. Recording first made the seat
                // believe a press was live even when the gate refused it (no motion permit, stale
                // telemetry, ESP unreachable), so telemetry reported held=true with nothing running and
                // the watchdog then fired a spurious RELEASE at a press that never started.
                if (!driver.isOwner(token)) {
                    respond(CommandOutcome(AckStatus.NOT_DRIVER, "another console holds the driver seat"))
                    return
                }
                beforeBridgeExecute?.invoke(command)
                // A HOLD whose dispatch was already in progress when a STOP was processed is
                // the exact "late HOLD revives motion" case; it must not reach the robot.
                if (epochAtEntry != stopEpoch.get()) {
                    respond(CommandOutcome(AckStatus.REJECTED, "STOP 已发生，过期 HOLD 未下发"))
                    return
                }
                bridge.execute(command) { outcome ->
                    if (outcome.status == AckStatus.DONE || outcome.status == AckStatus.ACCEPTED) driver.noteHold(token)
                    respond(outcome)
                }
                return
            }
            HostCommand.Release -> driver.noteRelease(token)
            HostCommand.Stop -> {
                // Advance the fence before any bridge call, so a HOLD/GOAL that was already being
                // dispatched cannot be delivered after this STOP.
                stopEpoch.incrementAndGet()
                // A safety STOP from any console ends the outstanding press; the seat itself is kept so
                // the operator who just stopped does not silently lose control to someone else.
                if (driver.forceHoldRelease("STOP") != null) broadcastDriver(granted = driver.isOwner(token), reason = "STOP")
            }
            HostCommand.EmergencyStop -> {
                stopEpoch.incrementAndGet()
                if (driver.forceHoldRelease("EMERGENCY_STOP") != null) broadcastDriver(granted = driver.isOwner(token), reason = "EMERGENCY_STOP")
            }
            HostCommand.ClearStop -> {
                // Releasing the latch is a safety action like STOP: any paired console may ask.
                if (driver.forceHoldRelease("CLEAR_STOP") != null) broadcastDriver(granted = driver.isOwner(token), reason = "CLEAR_STOP")
            }
            else -> Unit
        }
        // Fence: a motion-producing command parsed before the STOP must not reach the robot after it.
        if (epochAtEntry != stopEpoch.get() && command !is HostCommand.Stop &&
            command !is HostCommand.EmergencyStop && command !is HostCommand.ClearStop
        ) {
            respond(CommandOutcome(AckStatus.REJECTED, "STOP 已发生，过期指令未下发"))
            return
        }
        beforeBridgeExecute?.invoke(command)
        if (!isMotionProducing(command)) { bridge.execute(command, respond); return }
        if (epochAtEntry != stopEpoch.get()) {
            respond(CommandOutcome(AckStatus.REJECTED, "STOP 已发生，过期指令未下发"))
            return
        }
        bridge.execute(command, respond)
    }

    private fun isMotionProducing(command: HostCommand): Boolean = when (command) {
        is HostCommand.Hold, is HostCommand.Action, is HostCommand.Text, is HostCommand.Function -> true
        else -> false
    }

    private fun requiresDriver(command: HostCommand): Boolean = when (command) {
        is HostCommand.Hold, HostCommand.Release, is HostCommand.Action, is HostCommand.Text, is HostCommand.Function -> true
        HostCommand.Stop, HostCommand.EmergencyStop, HostCommand.ClearStop -> false
    }

    // ------------------------------------------------------------------ websocket

    private fun upgrade(socket: Socket, request: HttpRequest, session: PersistedToken) {
        val key = request.header("sec-websocket-key")
        val version = request.header("sec-websocket-version")
        val upgradeHeader = request.header("upgrade")?.lowercase()
        if (key == null || !key.matches(Regex("[A-Za-z0-9+/]{22}==")) || version != "13" || upgradeHeader != "websocket") {
            HttpCodec.writeResponse(socket.getOutputStream(), HttpResponse.json(400, HostJson.errorJson("BAD_WEBSOCKET_HANDSHAKE")))
            return
        }
        val handshake = StringBuilder("HTTP/1.1 101 Switching Protocols\r\n")
            .append("Upgrade: websocket\r\n")
            .append("Connection: Upgrade\r\n")
            .append("Sec-WebSocket-Accept: ${WsCodec.acceptKey(key)}\r\n\r\n")
            .toString()
        val output = socket.getOutputStream()
        output.write(handshake.toByteArray(Charsets.ISO_8859_1))
        output.flush()

        val client = WsClient(clientIds.incrementAndGet(), session.token, session.label, socket)
        clients[client.id] = client
        // Replay recent history so a console can render context immediately instead of waiting.
        deliveredEvents.takeLast(HostProtocol.EVENTS_REPLAY_LIMIT).forEach { client.send(HostJson.eventEnvelope(it)) }
        client.send(HostJson.driverEnvelope(driverTelemetry(), driver.isOwner(session.token), "SNAPSHOT"))
        lastFrame?.let { client.send(HostJson.telemetryEnvelope(seq, it.copy(driver = driverTelemetry()))) }
        try {
            client.readLoop(socket.getInputStream())
        } finally {
            clients.remove(client.id)
            client.close()
            // A reconnect may already have opened a replacement socket with this same paired
            // token. Closing the superseded socket must not revoke that console's driver seat
            // or release its new press. Only the last socket for the token owns teardown.
            if (clients.values.none { it.token == session.token && !it.closed }) {
                driver.onSocketClosed(session.token)?.let { revocation ->
                    if (revocation.holdRevoked) {
                        stopEpoch.incrementAndGet()
                        releaseFence.onSeatReleased()
                        bridge.execute(HostCommand.Release) { }
                        releaseFence.observe(bridge.telemetry())
                    }
                    broadcastDriver(granted = false, reason = revocation.reason)
                } ?: broadcastDriver(granted = driver.isOwner(session.token), reason = null)
            }
        }
    }

    private inner class WsClient(
        val id: Long,
        val token: String,
        val label: String,
        private val socket: Socket,
    ) {
        private val output = socket.getOutputStream()
        private val writeLock = Any()

        /**
         * Every send is enqueued and drained by this client's own writer thread. A console that
         * stops reading therefore fills only its own bounded queue; it can never hold the
         * telemetry tick, the driver watchdog or a STOP broadcast for the other consoles.
         */
        private val outbound = ArrayBlockingQueue<ByteArray>(MAX_OUTBOUND_FRAMES)
        private val sender = Thread({ writeLoop() }, "mibot-host-ws-$id").apply {
            isDaemon = true
            start()
        }

        @Volatile var closed = false
        @Volatile var intervalMs = HostProtocol.TELEMETRY_DEFAULT_INTERVAL_MS
        private var nextFrameAtMs = 0L
        private var continuation: ByteArrayOutputStream? = null

        private fun writeLoop() {
            while (!closed) {
                val bytes = try {
                    outbound.poll(OUTBOUND_POLL_MS, TimeUnit.MILLISECONDS)
                } catch (_: InterruptedException) {
                    return
                } ?: continue
                synchronized(writeLock) {
                    if (closed) return
                    try {
                        WsCodec.write(output, bytes)
                    } catch (_: Exception) {
                        closed = true
                        runCatching { socket.close() }
                        return
                    }
                }
            }
        }

        fun readLoop(input: InputStream) {
            socket.soTimeout = READ_TIMEOUT_MS
            while (!closed) {
                val frame = try {
                    WsCodec.readFrame(input, HostProtocol.MAX_MESSAGE_BYTES)
                } catch (_: SocketTimeoutException) {
                    // Idle is normal: probe the peer so a half-open socket is detected instead of
                    // holding the driver seat on a connection nobody is reading.
                    sendRaw(WsCodec.ping())
                    continue
                } catch (_: WsProtocolException) {
                    close(1002, "protocol error")
                    return
                } catch (_: EOFException) {
                    return
                } catch (_: Exception) {
                    return
                } ?: return
                if (!handleFrame(frame)) return
            }
        }

        /** Returns false when the connection should be torn down. */
        private fun handleFrame(frame: WsFrame): Boolean {
            when (frame.opcode) {
                WsCodec.OP_TEXT -> {
                    if (continuation != null) { close(1002, "unexpected data frame during fragmentation"); return false }
                    if (frame.fin) onMessage(String(frame.payload, Charsets.UTF_8))
                    else { continuation = ByteArrayOutputStream().apply { write(frame.payload) } }
                }
                WsCodec.OP_CONTINUATION -> {
                    val buffer = continuation ?: run { close(1002, "continuation without start"); return false }
                    buffer.write(frame.payload)
                    if (buffer.size() > HostProtocol.MAX_MESSAGE_BYTES) { close(1009, "message too large"); return false }
                    if (frame.fin) { continuation = null; onMessage(String(buffer.toByteArray(), Charsets.UTF_8)) }
                }
                WsCodec.OP_BINARY -> { close(1003, "binary frames are not accepted"); return false }
                WsCodec.OP_PING -> sendRaw(WsCodec.pong(frame.payload))
                WsCodec.OP_PONG -> Unit
                WsCodec.OP_CLOSE -> { close(1000, ""); return false }
            }
            return true
        }

        private fun onMessage(text: String) {
            when (val parsed = HostJson.parseCommand(text)) {
                is CommandParse.Ok -> dispatch(token, parsed.command) { outcome -> send(HostJson.ackEnvelope(parsed.cmdId, outcome)) }
                is CommandParse.Invalid -> send(HostJson.ackEnvelope(parsed.cmdId, parsed.outcome))
            }
        }

        fun send(text: String) {
            sendRaw(WsCodec.text(text))
        }

        fun sendRaw(bytes: ByteArray) {
            if (closed) return
            if (!outbound.offer(bytes)) {
                // A stalled console is dropped instead of delaying the tick and every other
                // console. The reader notices the closed socket and the driver seat is revoked
                // by the normal teardown path.
                closed = true
                runCatching { socket.close() }
            }
        }

        fun tickFrame(frame: TelemetryFrame, seq: Long) {
            val now = bridge.nowMs()
            if (now >= nextFrameAtMs) {
                nextFrameAtMs = now + intervalMs
                send(HostJson.telemetryEnvelope(seq, frame))
            }
        }

        fun close(code: Int = 1000, reason: String = "") {
            // Never wait on a slow peer here: close the socket, which unblocks the writer thread.
            if (closed) { runCatching { socket.close() }; return }
            closed = true
            outbound.offer(WsCodec.close(code, reason))
            runCatching { socket.close() }
        }
    }

    // ------------------------------------------------------------------ telemetry tick

    private fun safeTick() {
        try {
            tick()
        } catch (_: Throwable) {
            // A failing bridge sample must never kill the ticker, and must never turn into a fake
            // frame: the clients simply keep the last known state and its age keeps growing.
        }
    }

    private fun tick() {
        // A claimed seat must still be timed out when the claimant is an HTTP-only console with no
        // WebSocket, otherwise a silent client would strand the seat and nobody else could drive.
        // A pending chassis-release fence also needs the tick even with no clients, otherwise its
        // telemetry confirmation would never be observed.
        if (clients.isEmpty() && !driver.held() && driver.seat() == null && !releaseFence.pending()) return
        // B5e-09: a failing telemetry sample must never skip the driver watchdog. The sample is
        // optional; the watchdog, seat timeouts and the release-fence fallback still run. Clients
        // simply keep the last known frame, whose age keeps growing.
        val frame = runCatching { bridge.telemetry() }.getOrNull()?.copy(driver = driverTelemetry())
        if (frame != null) {
            releaseFence.observe(frame)
            lastFrame = frame
        }
        // Evaluate the fence on every tick as well, so it clears (and stops waking the scheduler)
        // as soon as the stop evidence or the lease bound says so.
        releaseFence.canClaim()
        driver.tick().forEach { revocation ->
            if (revocation.holdRevoked) {
                // The press is revoked: a HOLD that was already being dispatched must not revive it.
                stopEpoch.incrementAndGet()
                runCatching { bridge.execute(HostCommand.Release) { } }
            }
            broadcastDriver(granted = driver.isOwner(revocation.token), reason = revocation.reason)
        }
        if (frame == null) return
        val currentSeq = ++seq
        val events = newEvents()
        clients.values.toList().forEach { client ->
            if (client.closed) { clients.remove(client.id); return@forEach }
            client.tickFrame(frame, currentSeq)
            events.forEach { client.send(HostJson.eventEnvelope(it)) }
        }
    }

    /**
     * Journal increments. The journal is a bounded ring, so the new entries are the suffix of the
     * current list beyond the longest overlap with what was already delivered. When the ring has
     * wrapped past any overlap the whole window is re-sent rather than guessing; a consumer that
     * needs exactly-once can key on (timestampMs, module, event).
     */
    private fun newEvents(): List<HostEventView> {
        val current = bridge.recentEvents(HostProtocol.EVENTS_REPLAY_LIMIT)
        val previous = deliveredEvents
        deliveredEvents = current
        if (current.isEmpty()) return emptyList()
        if (previous.isEmpty()) return current
        val maxOverlap = minOf(previous.size, current.size)
        for (overlap in maxOverlap downTo 1) {
            if (previous.takeLast(overlap) == current.take(overlap)) return current.drop(overlap)
        }
        return current
    }

    // ------------------------------------------------------------------ helpers

    /** B5e-18: dynamic manual ceiling, clamped to the protocol/firmware safety bound. */
    private fun effectiveMaxMagnitude(): Int =
        (maxMagnitude ?: bridge.maxMagnitude()).coerceIn(1, HostProtocol.MAX_MAGNITUDE)

    private fun driverTelemetry(): DriverTelemetry {
        val seat = driver.seat()
        return DriverTelemetry(
            held = driver.held(),
            // The raw token grants full access, so peers only ever see an opaque seat id.
            owner = seat?.let { seatId(it.token) },
            ownerLabel = seat?.label,
            sinceMs = seat?.sinceMs ?: 0L,
            maxMagnitude = effectiveMaxMagnitude(),
            holdTimeoutMs = HostProtocol.DRIVER_HOLD_TIMEOUT_MS,
            renewIntervalMs = HostProtocol.DRIVER_RENEW_INTERVAL_MS,
        )
    }

    private fun driverEnvelopeFor(granted: Boolean, reason: String?): String =
        HostJson.driverEnvelope(driverTelemetry(), granted, reason)

    private fun broadcastDriver(granted: Boolean, reason: String?) {
        // B5e-13: `granted` is a per-console fact. Broadcasting one claimant's true flag to every
        // socket made other consoles believe they held the driver seat. Derive it per recipient.
        val envelope = { token: String -> driverEnvelopeFor(driver.isOwner(token), reason) }
        clients.values.toList().forEach { it.send(envelope(it.token)) }
    }

    private fun authorize(request: HttpRequest): PersistedToken? {
        return bearerToken(request)?.let(pairing::authenticate)
    }

    private fun bearerToken(request: HttpRequest): String? {
        val header = request.header("authorization") ?: return null
        if (!header.regionMatches(0, "Bearer ", 0, 7, ignoreCase = true)) return null
        val token = header.substring(7).trim()
        if (token.isEmpty()) return null
        return token
    }

    /**
     * Human label for a paired console, used when a press takes a free seat without a claim call.
     * Falls back to a neutral label rather than exposing any part of the token.
     */
    private fun labelFor(token: String): String =
        pairing.sessions().firstOrNull { it.token == token }?.label ?: "未命名终端"

    private fun unauthorized(socket: Socket) {
        HttpCodec.writeResponse(socket.getOutputStream(), HttpResponse.json(401, HostJson.errorJson("UNAUTHORIZED")))
    }

    private fun methodNotAllowed(socket: Socket) {
        HttpCodec.writeResponse(socket.getOutputStream(), HttpResponse.json(405, HostJson.errorJson("METHOD_NOT_ALLOWED")))
    }

    /**
     * The config page owns the document root and its three API endpoints; every control route lives
     * under `/api/v1/…`. No path is claimed by both families, so the split is unambiguous.
     */
    private fun isConfigPath(path: String): Boolean =
        path == "/" || path == "/index.html" || path == RemoteConfigRoutes.PATH_SESSION ||
            path == "/api/config" || path == "/api/test-cloud" || path.startsWith("/api/gimbal/")

    companion object {
        const val PATH_HEALTH = "/api/v1/health"
        const val PATH_PAIR = "/api/v1/pair"
        const val PATH_PAIR_REQUEST = "/api/v1/pair/request"
        const val PATH_PAIR_STATUS = "/api/v1/pair/status"
        const val PATH_PAIR_COMPLETE = "/api/v1/pair/complete"
        const val PATH_PAIR_REVOKE = "/api/v1/pair/revoke"
        private const val PAIR_REQUEST_RATE_LIMIT = 10
        private const val PAIR_STATUS_RATE_LIMIT = 60
        private const val PAIR_COMPLETE_RATE_LIMIT = 10
        private const val PAIR_RATE_WINDOW_MS = 60_000L
        const val PATH_TELEMETRY = "/api/v1/telemetry"
        const val PATH_ROBOT_TRAJECTORY = "/api/v1/robot/trajectory"
        const val PATH_ROBOT_TASKS = "/api/v1/robot/tasks"
        const val PATH_WS = "/api/v1/ws"
        const val PATH_DRIVER_CLAIM = "/api/v1/driver/claim"
        const val PATH_DRIVER_RELEASE = "/api/v1/driver/release"
        const val PATH_COMMAND = "/api/v1/command"
        const val PATH_CAMERA_STATUS = "/api/v1/camera/status"
        const val PATH_CAMERA_FRAME = "/api/v1/camera/frame.jpg"
        const val PATH_CAMERA_STREAM = "/api/v1/camera/stream.mjpg"
        const val PATH_REMOTE_VIDEO_VIEWER = "/api/v1/remote/viewer"

        private const val MAX_CAMERA_VIEWERS = 3
        /**
         * B5e-14: handler pool bound. A handful of consoles plus a few config/camera requests fit;
         * excess connections are refused instead of spawning unbounded threads on the phone.
         */
        private const val ACCEPT_CORE_THREADS = 4
        private const val ACCEPT_MAX_THREADS = 16
        private const val ACCEPT_QUEUE_CAPACITY = 32
        private const val ACCEPT_KEEPALIVE_SECONDS = 30L
        private const val HTTP_READ_TIMEOUT_MS = 10_000L
        /**
         * Larger than EVENTS_REPLAY_LIMIT so the connect-time replay (up to 200 events + snapshot
         * + telemetry) fits without being mistaken for a stalled peer.
         */
        private const val MAX_OUTBOUND_FRAMES = 256
        /** Writer wake-up interval; keeps a closed client's thread from lingering a full read timeout. */
        private const val OUTBOUND_POLL_MS = 1_000L
        private const val BACKLOG = 16
        private const val ACCEPT_TIMEOUT_MS = 500
        private const val READ_TIMEOUT_MS = 30_000

        private fun daemonFactory(prefix: String) = ThreadFactory { runnable ->
            Thread(runnable, "$prefix-${System.nanoTime()}").apply { isDaemon = true }
        }

        fun seatId(token: String): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(token.toByteArray(Charsets.UTF_8))
            return digest.take(6).joinToString("") { "%02x".format(it) }
        }
    }
}
