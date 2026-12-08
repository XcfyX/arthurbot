package dev.mibot.core.usb

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex

/** Device identity is opaque above the platform adapter. */
data class SerialDevice(val id: String, val vendorId: Int, val productId: Int, val permission: Boolean)
enum class LinkStatus { DISCONNECTED, CONNECTING, CONNECTED, ERROR }
data class DiagnosticLinkState(
    val status: LinkStatus = LinkStatus.DISCONNECTED,
    val device: SerialDevice? = null,
    val permission: Boolean = false,
    val portOpen: Boolean = false,
    val healthy: Boolean = false,
    val busy: Boolean = false,
    val generation: Long = 0,
    val lastCommand: DiagnosticCommand? = null,
    val lastResponse: String? = null,
    val roundTripMs: Long? = null,
    val lastPingResponse: String? = null,
    val lastPingRoundTripMs: Long? = null,
    val successes: Int = 0,
    val lastError: String? = null,
)
interface DiagnosticSerialAdapter {
    fun discover(): SerialDevice?
    suspend fun authorize(device: SerialDevice): Boolean
    /** Implementations release every partial resource when opening fails. */
    fun open(device: SerialDevice): DiagnosticSerialPort
}
interface DiagnosticSerialPort {
    fun write(bytes: ByteArray, timeoutMs: Int)
    fun read(buffer: ByteArray, timeoutMs: Int): Int
    fun close()
}

/** Diagnostic link, intentionally separate from BodyService/WorldState physical observations. */
class DiagnosticLink(
    private val adapter: DiagnosticSerialAdapter,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val now: () -> Long = { System.nanoTime() / 1_000_000 },
    private val log: (String) -> Unit = {},
) {
    private val guard = Any()
    // ponytail: one in-flight operation, reject busy callers; a bounded queue only if needed later.
    private val operation = Mutex()
    private val wireFence = java.util.concurrent.atomic.AtomicInteger()
    private val safetyPending = java.util.concurrent.atomic.AtomicBoolean()
    private var generation = 0L
    private var port: DiagnosticSerialPort? = null
    private var closed = false
    private var closing: Job? = null
    private var authorization: Deferred<Boolean>? = null
    private val cleanup = CoroutineScope(SupervisorJob() + io)
    private val mutable = MutableStateFlow(DiagnosticLinkState())
    val state = mutable.asStateFlow()

    private fun update(token: Long, change: (DiagnosticLinkState) -> DiagnosticLinkState) = synchronized(guard) {
        if (token == generation && !closed) mutable.value = change(mutable.value)
    }
    private fun checkCurrent(token: Long) = synchronized(guard) {
        check(!closed && token == generation) { "USB connection invalidated" }
    }
    fun refresh() {
        val device = adapter.discover()
        synchronized(guard) {
            if (closed) return
            if (mutable.value.device?.id != device?.id && (port != null || mutable.value.busy)) disconnect("USB device changed")
            mutable.value = mutable.value.copy(device = device, permission = device?.permission == true)
        }
    }
    /** Invalidate synchronously; bounded blocking close runs off the UI thread. */
    fun disconnect(reason: String? = null) {
        synchronized(guard) {
            generation++
            safetyPending.set(false)
            wireFence.incrementAndGet()
            authorization?.cancel()
            val previous = port
            port = null
            mutable.value = mutable.value.copy(status = LinkStatus.DISCONNECTED, portOpen = false,
                healthy = false, busy = false, generation = generation, lastError = reason)
            if (previous != null) closing = cleanup.launch { closePort(previous) }
        }
    }
    private fun closePort(old: DiagnosticSerialPort) {
        try { old.close() } catch (e: Exception) {
            log("USB close failed: ${e.message}")

        }
    }
    suspend fun connect(): Boolean = withContext(io) {
        if (safetyPending.get() || !operation.tryLock()) return@withContext false
        val token = synchronized(guard) { generation }
        var opening: DiagnosticSerialPort? = null
        try {
            checkCurrent(token)
            if (state.value.portOpen) return@withContext true
            val device = adapter.discover() ?: error("CH343P not present")
            update(token) { it.copy(status = LinkStatus.CONNECTING, device = device, permission = device.permission, busy = true, lastError = null) }
            val allowed = coroutineScope {
                val pending = async { withTimeout(20_000) { adapter.authorize(device) } }
                synchronized(guard) { checkCurrent(token); authorization = pending }
                try { pending.await() } finally {
                    synchronized(guard) { if (authorization === pending) authorization = null }
                }
            }
            checkCurrent(token)
            check(allowed) { "USB permission denied" }
            update(token) { it.copy(permission = true) }
            synchronized(guard) { closing }?.join()
            checkCurrent(token)
            opening = adapter.open(device)
            currentCoroutineContext().ensureActive()
            synchronized(guard) {
                checkCurrent(token)
                port = opening
                opening = null
                mutable.value = mutable.value.copy(status = LinkStatus.CONNECTED, portOpen = true, healthy = false)
            }
            log("USB opened generation=$token ${device.vendorId.toString(16)}:${device.productId.toString(16)}")
            true
        } catch (e: CancellationException) {
            fail(token, "USB connect cancelled or timed out")
            throw e
        } catch (e: Exception) {
            fail(token, e.message ?: e.javaClass.simpleName)
            false
        } finally {
            opening?.let(::closePort)
            update(token) { it.copy(busy = false) }
            operation.unlock()
        }
    }
    private fun fail(token: Long, error: String) {
        synchronized(guard) {
            if (token != generation || closed) return
            val old = port
            safetyPending.set(false)
            port = null
            mutable.value = mutable.value.copy(status = LinkStatus.ERROR, portOpen = false, healthy = false, lastError = error)
            log("USB error generation=$token: $error")
            if (old != null) synchronized(guard) { closing = cleanup.launch { closePort(old) } }
        }
    }
    suspend fun request(command: DiagnosticCommand, timeoutMs: Int = 1500): Boolean = withContext(io) {
        val requestFence = wireFence.get()
        require(timeoutMs in 100..5000)
        if (safetyPending.get() || !operation.tryLock()) return@withContext false
        val token = synchronized(guard) { generation }
        try {
            if (safetyPending.get()) return@withContext false
            val active = synchronized(guard) { checkCurrent(token); port ?: error("USB port not open") }
            update(token) { it.copy(busy = true) }
            exchange(active, token, command, timeoutMs)
        } catch (e: CancellationException) {
            synchronized(guard) { if (requestFence == wireFence.get() && !safetyPending.get()) fail(token, "USB request cancelled") }
            throw e
        } catch (e: Exception) {
            synchronized(guard) { if (requestFence == wireFence.get() && !safetyPending.get()) fail(token, e.message ?: e.javaClass.simpleName) }
            false
        } finally {
            update(token) { it.copy(busy = false) }
            operation.unlock()
        }
    }
    private suspend fun exchange(active: DiagnosticSerialPort, token: Long, command: DiagnosticCommand, timeoutMs: Int): Boolean {
        val fence = wireFence.get()
        val start = now()
        val buffer = ByteArray(128)
        checkCurrent(token)
        currentCoroutineContext().ensureActive()
        check(active.read(buffer, 20) == 0) { "Unsolicited/stale input before ${command.name}" }
        checkCurrent(token)
        val sentAt = now()
        if (fence != wireFence.get() || safetyPending.get()) return false
        active.write(command.encode(), minOf(timeoutMs, 100))
        val parser = DiagnosticLineParser()
        while (true) {
            checkCurrent(token)
            currentCoroutineContext().ensureActive()
            if (fence != wireFence.get() || safetyPending.get()) return false
            val remaining = timeoutMs - (now() - start)
            check(remaining > 0) { "${command.name} response timeout" }
            val count = active.read(buffer, minOf(remaining, 20).toInt())
            val lines = parser.feed(buffer, count)
            if (lines.isEmpty()) continue
            check(lines.size == 1 && !parser.hasPartial && lines.single() == command.response) { "Unexpected response to ${command.name}: $lines" }
            val responseAt = now()
            check(active.read(buffer, 20) == 0) { "Extra response to ${command.name}" }
            check(now() - start <= timeoutMs) { "${command.name} response timeout" }
            checkCurrent(token)
            currentCoroutineContext().ensureActive()
            update(token) { it.copy(healthy = true, lastCommand = command, lastResponse = lines.single(),
                roundTripMs = responseAt - sentAt,
                lastPingResponse = if (command == DiagnosticCommand.PING) lines.single() else it.lastPingResponse,
                lastPingRoundTripMs = if (command == DiagnosticCommand.PING) responseAt - sentAt else it.lastPingRoundTripMs,
                successes = it.successes + 1, lastError = null) }
            log("USB ${command.name} ${lines.single()} rttMs=${responseAt - sentAt} generation=$token")
            return true
        }
    }
    /** Synchronous queue fence; current read yields within 20 ms, write is capped at 100 ms. */
    fun interruptWire(priority: Boolean = false): Int = synchronized(guard) {
        // Background-read preemption must never cancel an already pending STOP.
        if (priority) safetyPending.set(true)
        if (!priority && safetyPending.get()) wireFence.get()
        else wireFence.incrementAndGet()
    }
    suspend fun frame(request: String, matches: (String) -> Boolean, fence: Int = wireFence.get(), priority: Boolean = false): String? = withContext(io) {
        require(request.length < 128 && request.all { it.code in 32..126 })
        if (priority) operation.lock() else if (safetyPending.get() || !operation.tryLock()) return@withContext null
        val token = synchronized(guard) { generation }
        try {
            if (fence != wireFence.get() || (!priority && safetyPending.get())) return@withContext null
            val active = synchronized(guard) { checkCurrent(token); port ?: error("USB port not open") }
            update(token) { it.copy(busy = true) }
            currentCoroutineContext().ensureActive()
            if (fence != wireFence.get() || (!priority && safetyPending.get())) return@withContext null
            active.write((request + "\n").toByteArray(Charsets.US_ASCII), 100)
            log("TX $request")
            val start = now()
            val parser = DiagnosticLineParser()
            val buffer = ByteArray(128)
            while (now() - start < 300) {
                checkCurrent(token)
                currentCoroutineContext().ensureActive()
                if (fence != wireFence.get() || (!priority && safetyPending.get())) return@withContext null
                val lines = parser.feed(buffer, active.read(buffer, 20))
                for (line in lines) {
                    log("RX $line")
                    if (matches(line)) {
                        update(token) { it.copy(lastResponse = line, healthy = true, lastError = null) }
                        return@withContext line
                    }
                }
            }
            if (fence != wireFence.get() || (!priority && safetyPending.get())) return@withContext null
            error("Motor protocol ACK timeout")
        } catch (e: CancellationException) {
            synchronized(guard) { if (fence == wireFence.get() && (priority || !safetyPending.get())) fail(token, "Motor exchange cancelled") }; throw e
        } catch (e: Exception) {
            synchronized(guard) { if (fence == wireFence.get() && (priority || !safetyPending.get())) fail(token, e.message ?: "Motor protocol failure") }; null
        } finally {
            synchronized(guard) { if (priority && fence == wireFence.get()) safetyPending.set(false) }
            update(token) { it.copy(busy = false) }; operation.unlock()
        }
    }

    /**
     * Framed USB robot RPC. The existing CH343P port and operation mutex remain the
     * only serial owner. Unframed boot diagnostics and late unrelated replies are skipped.
     * The caller owns request IDs; no timed-out motion command is retransmitted.
     */
    suspend fun exchangeLine(
        request: String,
        responsePrefix: String,
        timeoutMs: Int = 600,
        priority: Boolean = false,
    ): String? = withContext(io) {
        require(request.length in 1..448 && request.all { it.code in 32..126 })
        require(responsePrefix.isNotBlank() && responsePrefix.length <= 128)
        require(timeoutMs in 100..2500)
        val fence = if (priority) interruptWire(true) else wireFence.get()
        operation.lock()
        val token = synchronized(guard) { generation }
        try {
            checkCurrent(token)
            if (fence != wireFence.get() || (!priority && safetyPending.get())) return@withContext null
            val active = synchronized(guard) { port ?: error("USB port not open") }
            update(token) { it.copy(busy = true) }
            active.write((request + "\n").toByteArray(Charsets.US_ASCII), 100)
            val started = now()
            val buffer = ByteArray(256)
            val line = StringBuilder()
            while (now() - started < timeoutMs) {
                checkCurrent(token)
                currentCoroutineContext().ensureActive()
                if (fence != wireFence.get() || (!priority && safetyPending.get())) return@withContext null
                val remaining = (timeoutMs - (now() - started)).coerceAtLeast(1).toInt()
                val bytes = active.read(buffer, minOf(remaining, 20))
                for (i in 0 until bytes) {
                    val b = buffer[i].toInt() and 255
                    if (b == 10) {
                        val received = line.toString()
                        line.setLength(0)
                        if (received.startsWith(responsePrefix))
                            return@withContext received.substring(responsePrefix.length)
                    } else if (b == 13) {
                        // Ignore CR in ESP boot log messages; wire replies use LF.
                    } else if (b in 32..126) {
                        if (line.length >= 2304) error("USB response too long")
                        line.append(b.toChar())
                    } else {
                        line.setLength(0)
                    }
                }
            }
            error("USB response timeout")
        } catch (e: CancellationException) {
            synchronized(guard) {
                if (fence == wireFence.get()) fail(token, "USB exchange cancelled")
            }
            throw e
        } catch (e: Exception) {
            synchronized(guard) {
                if (fence == wireFence.get()) {
                    // ESP may still be booting after CH343 opens. U1 has request IDs,
                    // so a delayed reply cannot satisfy a subsequent request. Keep the
                    // port open on a read timeout instead of reconnecting/resetting ESP.
                    if (request.startsWith("U1 ") && e.message == "USB response timeout")
                        update(token) { it.copy(lastError = "USB response timeout") }
                    else fail(token, e.message ?: "USB exchange failed")
                }
            }
            null
        } finally {
            if (priority) synchronized(guard) {
                if (fence == wireFence.get()) safetyPending.set(false)
            }
            update(token) { it.copy(busy = false) }
            operation.unlock()
        }
    }

    fun close() {
        val pending = synchronized(guard) {
            if (closed) return
            disconnect("USB owner cleared")
            closed = true
            closing
        }
        // Cleanup scope must outlive ViewModel cancellation to release native resources.
        if (pending == null) cleanup.cancel() else pending.invokeOnCompletion { cleanup.cancel() }
    }
}




