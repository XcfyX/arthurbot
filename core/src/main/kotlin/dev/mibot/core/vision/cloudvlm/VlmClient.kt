package dev.mibot.core.vision.cloudvlm

import com.google.gson.JsonParser
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.min

/**
 * Real-shape HTTP client for the cloud VLM: builds the OpenAI-compatible chat-completions body,
 * enforces a per-attempt timeout, retries only the transient codes with bounded exponential backoff,
 * honors `Retry-After` up to [VlmRetryPolicy.maxRetryAfterMs], and parses the first assistant text.
 *
 * The bytes are moved by an injected [VlmTransport]; this class performs **no** networking itself.
 * Until an app wires a transport it is a skeleton, which the unit tests exercise against a fake.
 */
class VlmHttpClient(
    private val config: CloudVlmConfig,
    private val transport: VlmTransport,
    private val retryPolicy: VlmRetryPolicy = VlmRetryPolicy(),
    private val delayScheduler: VlmDelay = VlmDefaults.coroutineDelayScheduler,
    private val preparer: VlmImagePreparer = VlmImagePreparer(),
    private val clock: VlmClock = VlmDefaults.clock,
    private val parseResponse: (String) -> VlmDescription? = ::parseChatCompletions,
) : VlmClient {

    override suspend fun describe(request: VlmRequest): VlmOutcome {
        if (!config.configured) {
            return VlmOutcome.Failure(VlmFailureCode.NOT_CONFIGURED, config.toString(), attempts = 0)
        }
        if (config.hasApiKey && !dev.mibot.core.security.HttpBearerPolicy.allows(config.endpointUrl)) {
            return VlmOutcome.Failure(
                VlmFailureCode.INSECURE_ENDPOINT,
                "API key refused over cleartext HTTP; use https:// (loopback or a trusted local link is allowed)",
                attempts = 0,
            )
        }
        // Compression is a precondition, not a retry: an oversize image is refused before any byte
        // touches the transport.
        val prepared = when (val result = preparer.prepare(request.image)) {
            is PreparedImage.Ready -> request.copy(image = result.image)
            is PreparedImage.Rejected ->
                return VlmOutcome.Failure(result.code, result.detail, attempts = 0)
        }
        val startedAt = clock.nowMs()
        var attempt = 0
        var lastFailure = VlmOutcome.Failure(VlmFailureCode.TRANSPORT_ERROR, "no attempt made", 0)
        // The whole result is one deadline, not per-attempt × attempts × backoff. Returning null
        // specifically means this ceiling fired; cancellation of the caller still propagates.
        val result = withTimeoutOrNull(retryPolicy.maxTotalMs) {
            while (attempt < retryPolicy.maxAttempts) {
                attempt++
                val httpRequest = try {
                    buildRequest(prepared)
                } catch (e: IllegalArgumentException) {
                    return@withTimeoutOrNull VlmOutcome.Failure(
                        VlmFailureCode.REQUEST_INVALID, e.message ?: "invalid request", attempt)
                }
                val outcome = try {
                    executeOnce(prepared, httpRequest, attempt)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    VlmOutcome.Failure(VlmFailureCode.TRANSPORT_ERROR, e.message
                        ?: e::class.simpleName ?: "transport error", attempt)
                }
                if (outcome is VlmOutcome.Success) {
                    return@withTimeoutOrNull outcome.copy(latencyMs = clock.nowMs() - startedAt)
                }
                lastFailure = outcome as VlmOutcome.Failure
                val exhausted = attempt >= retryPolicy.maxAttempts
                if (!lastFailure.code.retryableInClient || exhausted) {
                    return@withTimeoutOrNull lastFailure.copy(
                        code = if (lastFailure.code.retryableInClient && exhausted)
                            VlmFailureCode.TOO_MANY_ATTEMPTS else lastFailure.code,
                        attempts = attempt,
                    )
                }
                val retryAfter = lastFailure.retryAfterMs
                if (retryAfter != null && retryAfter > retryPolicy.maxRetryAfterMs) {
                    return@withTimeoutOrNull lastFailure.copy(attempts = attempt)
                }
                val waitMs = retryAfter ?: backoffMs(attempt)
                delayScheduler.waitMs(waitMs)
            }
            lastFailure.copy(attempts = attempt)
        }
        return result ?: VlmOutcome.Failure(
            VlmFailureCode.TIMEOUT,
            "total budget ${retryPolicy.maxTotalMs}ms exceeded after $attempt attempt(s)",
            attempt,
        )
    }

    /** One HTTP attempt. Exposed for tests; not part of the public contract. */
    internal suspend fun executeOnce(request: VlmRequest, httpRequest: VlmHttpRequest, attempt: Int): VlmOutcome {
        val response = try {
            withTimeout(request.timeoutMs) { transport.post(httpRequest) }
        } catch (e: TimeoutCancellationException) {
            return VlmOutcome.Failure(VlmFailureCode.TIMEOUT, "timeout after ${request.timeoutMs}ms", attempt)
        } catch (e: CancellationException) {
            throw e
        } catch (e: VlmTransportException) {
            return if (e.offline) VlmOutcome.Failure(VlmFailureCode.OFFLINE, e.message ?: "offline", attempt)
            else VlmOutcome.Failure(VlmFailureCode.TRANSPORT_ERROR, e.message ?: "transport error", attempt)
        } catch (e: Exception) {
            return VlmOutcome.Failure(VlmFailureCode.TRANSPORT_ERROR, e.message ?: "transport error", attempt)
        }
        if (response.body.length > config.maxResponseBytes) {
            return VlmOutcome.Failure(VlmFailureCode.BAD_RESPONSE,
                "response ${response.body.length}b exceeds ${config.maxResponseBytes}b", attempt)
        }
        val code = response.statusCode
        return when {
            code in 200..299 -> {
                val parsed = try {
                    parseResponse(response.body)
                } catch (e: Exception) {
                    null
                }
                if (parsed == null) VlmOutcome.Failure(VlmFailureCode.BAD_RESPONSE,
                    "unparseable response body", attempt)
                else VlmOutcome.Success(parsed, attempt, 0)
            }
            code == 429 -> VlmOutcome.Failure(VlmFailureCode.RATE_LIMITED, "HTTP 429", attempt,
                retryAfterMs = parseRetryAfterMs(response.headers, response.body))
            code in 500..599 -> VlmOutcome.Failure(VlmFailureCode.SERVER_ERROR,
                "HTTP $code", attempt)
            else -> VlmOutcome.Failure(VlmFailureCode.HTTP_ERROR, "HTTP $code", attempt)
        }
    }

    internal fun buildRequest(request: VlmRequest): VlmHttpRequest {
        val dataUrl = "data:${request.image.mimeType};base64," +
            base64Encode(request.image.bytes)
        val body = buildString {
            append("{\"model\":")
            append(jsonString(config.model))
            append(",\"max_tokens\":").append(request.maxTokens)
            append(",\"temperature\":0,")
            append("\"messages\":[{\"role\":\"user\",\"content\":[")
            append("{\"type\":\"text\",\"text\":").append(jsonString(request.prompt)).append("},")
            append("{\"type\":\"image_url\",\"image_url\":{\"url\":").append(jsonString(dataUrl)).append("}}")
            append("]}]}")
        }
        val headers = linkedMapOf(
            "Content-Type" to "application/json",
            "X-Correlation-Id" to request.correlationId,
        )
        config.authorizationHeader()
            ?.takeIf { dev.mibot.core.security.HttpBearerPolicy.allows(config.endpointUrl) }
            ?.let { headers["Authorization"] = it }
        return VlmHttpRequest(config.endpointUrl, headers, body)
    }

    private fun backoffMs(attempt: Int): Long {
        val raw = retryPolicy.baseBackoffMs * (1L shl (attempt - 1).coerceIn(0, 20))
        return min(raw, retryPolicy.maxBackoffMs)
    }
}

/** Standard base64; Android has `java.util.Base64` from API 26 and the JVM always does. */
internal fun base64Encode(bytes: ByteArray): String = java.util.Base64.getEncoder().encodeToString(bytes)

internal fun jsonString(value: String): String = buildString {
    append('"')
    for (c in value) {
        when (c) {
            '"' -> append("\\\"")
            '\\' -> append("\\\\")
            '\n' -> append("\\n")
            '\r' -> append("\\r")
            '\t' -> append("\\t")
            else -> if (c.code < 0x20) append("\\u%04x".format(c.code)) else append(c)
        }
    }
    append('"')
}

/** Parses `choices[0].message.content` (string or text parts). Returns null on any shape mismatch. */
fun parseChatCompletions(body: String): VlmDescription? {
    val root = try {
        JsonParser.parseString(body)
    } catch (e: Exception) {
        return null
    }
    if (!root.isJsonObject) return null
    val choices = root.asJsonObject.getAsJsonArray("choices") ?: return null
    if (choices.isEmpty) return null
    val message = choices[0].takeIf { it.isJsonObject }?.asJsonObject?.get("message") ?: return null
    if (!message.isJsonObject) return null
    val content = message.asJsonObject.get("content") ?: return null
    val text = when {
        content.isJsonPrimitive && content.asJsonPrimitive.isString -> content.asString
        content.isJsonArray -> buildString {
            for (part in content.asJsonArray) {
                if (!part.isJsonObject) continue
                val type = part.asJsonObject.get("type")?.takeIf { it.isJsonPrimitive }?.asString
                if (type == null || type == "text") {
                    val value = part.asJsonObject.get("text")?.takeIf { it.isJsonPrimitive }?.asString
                    if (value != null) append(value)
                }
            }
        }
        else -> null
    } ?: return null
    if (text.isBlank() || text.length > MAX_VLM_DESCRIPTION_CHARS) return null
    val model = root.asJsonObject.get("model")?.takeIf { it.isJsonPrimitive }?.asString
        ?: "cloud-vlm"
    return VlmDescription(text.trim(), model.take(80))
}

/** `Retry-After` header first (seconds), then a `retry_after` field in a JSON body. */
internal fun parseRetryAfterMs(headers: Map<String, String>, body: String): Long? {
    val header = headers.entries.firstOrNull { it.key.equals("Retry-After", ignoreCase = true) }?.value
    val seconds = header?.trim()?.toLongOrNull()
    if (seconds != null) return (seconds * 1000).coerceIn(0, 3_600_000)
    val bodyValue = try {
        val root = JsonParser.parseString(body)
        if (!root.isJsonObject) null
        else root.asJsonObject.get("retry_after")?.takeIf { it.isJsonPrimitive }?.asLong
            ?: root.asJsonObject.getAsJsonObject("error")?.get("retry_after")
                ?.takeIf { it.isJsonPrimitive }?.asLong
    } catch (e: Exception) {
        null
    }
    return bodyValue?.let { (it * 1000).coerceIn(0, 3_600_000) }
}

/**
 * Offline mock: no network, no model. Returns a fixed description after an optional artificial
 * delay. Used for UI development and for the offline test path; never reports `CLOUD` provenance
 * on its own — the caller decides how to label a mock result.
 */
class MockVlmClient(
    private val description: String = "（Mock 描述）画面中有一名人和一张椅子。",
    private val model: String = "mock-vlm",
    private val delayScheduler: VlmDelay? = null,
    private val delayMs: Long = 0,
    private val alwaysFail: VlmOutcome.Failure? = null,
) : VlmClient {
    override suspend fun describe(request: VlmRequest): VlmOutcome {
        if (alwaysFail != null) return alwaysFail
        if (delayMs > 0) (delayScheduler ?: VlmDefaults.coroutineDelayScheduler).waitMs(delayMs)
        return VlmOutcome.Success(
            VlmDescription(description, model, provenance = VlmProvenance.MOCK),
            attempts = 1,
            latencyMs = delayMs,
        )
    }
}

/** Why a queue item was refused or dropped. */
enum class VlmQueueDropReason {
    OVERSIZE,
    INVALID_REQUEST,
    QUEUE_FULL,
    TOO_OLD,
    TOO_MANY_ATTEMPTS,
    NOT_RETRYABLE,
    REPLACED,
}

/**
 * Pending annotations whose descriptions never arrived, kept while offline.
 *
 * Rules enforced here:
 * - a bounded queue ([maxEntries], [maxBytes]); the oldest entry is dropped first and the drop
 *   reason is counted, never silently;
 * - an expiry window ([maxAgeMs]) relative to **enqueue** time, so a replay after a long outage
 *   does not describe a stale scene;
 * - per-frame attempt budget ([maxAttemptsPerFrame]) so a permanently broken upload never loops
 *   forever;
 * - no polling thread: [drain] is called by the caller (link restored) and each entry is attempted
 *   once per drain.
 */
class OfflineVlmQueue(
    private val maxEntries: Int = 32,
    private val maxBytes: Int = 8 * 1024 * 1024,
    private val maxAgeMs: Long = 30 * 60 * 1000,
    private val maxAttemptsPerFrame: Int = 3,
    private val budget: VlmImageBudget = VlmImageBudget(),
) {
    init {
        require(maxEntries in 1..4_096)
        require(maxBytes in 65_536..64 * 1024 * 1024)
        require(maxAgeMs in 1_000..86_400_000)
        require(maxAttemptsPerFrame in 1..16)
    }

    private data class Entry(
        val request: VlmRequest,
        val enqueuedAtMs: Long,
        var attempts: Int = 0,
    )

    private val lock = Any()
    private val entries = ArrayDeque<Entry>()
    private var bytes = 0
    private var droppedCounts = LinkedHashMap<VlmQueueDropReason, Int>()

    val size: Int get() = synchronized(lock) { entries.size }
    val storedBytes: Int get() = synchronized(lock) { bytes }

    fun dropCounts(): Map<VlmQueueDropReason, Int> = synchronized(lock) { droppedCounts.toMap() }

    fun clear() = synchronized(lock) {
        entries.clear()
        bytes = 0
        droppedCounts.clear()
        Unit
    }

    /** Returns null when accepted, otherwise the reason it was refused. */
    fun enqueue(prepared: VlmImage, prompt: String, correlationId: String, nowMs: Long,
        timeoutMs: Long = DEFAULT_VLM_TIMEOUT_MS): VlmQueueDropReason? = synchronized(lock) {
        if (!budget.fits(prepared.widthPx, prepared.heightPx, prepared.byteCount)) {
            return@synchronized record(VlmQueueDropReason.OVERSIZE)
        }
        val request = try {
            VlmRequest(prepared, prompt, correlationId, timeoutMs)
        } catch (e: IllegalArgumentException) {
            return@synchronized record(VlmQueueDropReason.INVALID_REQUEST)
        }
        // A single item that cannot fit the queue must be refused **before** it is inserted. The
        // old code appended it, then evicted from the front until the byte budget was met; when the
        // new item itself exceeded the cap it evicted the whole queue and itself, yet returned null
        // ("accepted"). That was a silent data loss plus a false success.
        if (prepared.byteCount > maxBytes) {
            return@synchronized record(VlmQueueDropReason.QUEUE_FULL)
        }
        val entry = Entry(request, nowMs)
        entries.addLast(entry)
        bytes += prepared.byteCount
        while (entries.size > maxEntries || bytes > maxBytes) {
            val removed = entries.removeFirstOrNull() ?: break
            bytes -= removed.request.image.byteCount
            if (removed === entry) {
                // Defensive: with maxEntries >= 1 and the pre-check above this cannot happen, but if
                // capacity invariants ever change, never report success for a request we just dropped.
                record(VlmQueueDropReason.QUEUE_FULL)
                return@synchronized VlmQueueDropReason.QUEUE_FULL
            }
            record(VlmQueueDropReason.QUEUE_FULL)
        }
        null
    }

    data class DrainReport(
        val attempted: Int,
        val succeeded: List<Pair<String, VlmOutcome.Success>>,
        val failed: List<Pair<String, VlmOutcome.Failure>>,
        val dropped: List<Pair<String, VlmQueueDropReason>>,
        val remaining: Int,
    )

    /**
     * Replay everything pending. Called once when a link is restored; never self-schedules.
     * Each entry is attempted at most once per drain and at most [maxAttemptsPerFrame] overall.
     */
    suspend fun drain(client: VlmClient, nowMs: Long): DrainReport {
        val ready: List<Entry>
        val dropped = ArrayList<Pair<String, VlmQueueDropReason>>()
        synchronized(lock) {
            val iterator = entries.iterator()
            while (iterator.hasNext()) {
                val entry = iterator.next()
                val correlation = entry.request.correlationId
                if (nowMs - entry.enqueuedAtMs > maxAgeMs) {
                    iterator.remove()
                    bytes -= entry.request.image.byteCount
                    dropped += correlation to VlmQueueDropReason.TOO_OLD
                    record(VlmQueueDropReason.TOO_OLD)
                } else if (entry.attempts >= maxAttemptsPerFrame) {
                    iterator.remove()
                    bytes -= entry.request.image.byteCount
                    dropped += correlation to VlmQueueDropReason.TOO_MANY_ATTEMPTS
                    record(VlmQueueDropReason.TOO_MANY_ATTEMPTS)
                }
            }
            ready = entries.toList()
        }
        val succeeded = ArrayList<Pair<String, VlmOutcome.Success>>()
        val failed = ArrayList<Pair<String, VlmOutcome.Failure>>()
        var attempted = 0
        for (entry in ready) {
            synchronized(lock) { entry.attempts++ }
            attempted++
            val outcome = try {
                client.describe(entry.request)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                VlmOutcome.Failure(VlmFailureCode.TRANSPORT_ERROR, e.message ?: "transport error", 1)
            }
            when (outcome) {
                is VlmOutcome.Success -> {
                    synchronized(lock) { removeEntry(entry) }
                    succeeded += entry.request.correlationId to outcome
                }
                is VlmOutcome.Failure -> {
                    when {
                        !outcome.code.retryableInClient && outcome.code in permanentDropCodes -> {
                            synchronized(lock) { removeEntry(entry) }
                            dropped += entry.request.correlationId to VlmQueueDropReason.NOT_RETRYABLE
                            synchronized(lock) { record(VlmQueueDropReason.NOT_RETRYABLE) }
                        }
                        synchronized(lock) { entry.attempts >= maxAttemptsPerFrame } -> {
                            synchronized(lock) { removeEntry(entry) }
                            dropped += entry.request.correlationId to VlmQueueDropReason.TOO_MANY_ATTEMPTS
                            synchronized(lock) { record(VlmQueueDropReason.TOO_MANY_ATTEMPTS) }
                        }
                        else -> failed += entry.request.correlationId to outcome
                    }
                }
            }
        }
        return DrainReport(attempted, succeeded, failed, dropped, size)
    }

    private val permanentDropCodes = setOf(
        VlmFailureCode.NOT_CONFIGURED,
        VlmFailureCode.INSECURE_ENDPOINT,
        VlmFailureCode.REQUEST_INVALID,
        VlmFailureCode.IMAGE_INVALID,
        VlmFailureCode.IMAGE_TOO_LARGE,
        VlmFailureCode.COMPRESSION_FAILED,
        VlmFailureCode.BAD_RESPONSE,
        VlmFailureCode.HTTP_ERROR,
    )

    private fun removeEntry(entry: Entry) {
        if (entries.remove(entry)) bytes -= entry.request.image.byteCount
    }

    private fun record(reason: VlmQueueDropReason): VlmQueueDropReason {
        droppedCounts[reason] = (droppedCounts[reason] ?: 0) + 1
        return reason
    }
}
