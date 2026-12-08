package dev.mibot.core.vision.cloudvlm

import kotlinx.coroutines.delay as coroutineDelay

/**
 * Cloud VLM upload contract for Phase 1.
 *
 * Scope: the request shape, the pre-upload image budget, bounded retries, and the offline queue.
 * This module contains **no real model and no camera wiring**: the HTTP exchange is behind
 * [VlmTransport] (an app supplies the real client), and unit tests drive both a Mock client and a
 * fake transport. Nothing here sends a motion command.
 *
 * Contract: docs/contracts/system-contract.md §15 (`VLM-CLOUD/1`).
 */

/** Stable failure codes. Unknown/absent data is `null`, these codes say why a call failed. */
enum class VlmFailureCode {
    NOT_CONFIGURED,
    INSECURE_ENDPOINT,
    REQUEST_INVALID,
    IMAGE_INVALID,
    IMAGE_TOO_LARGE,
    COMPRESSION_FAILED,
    TIMEOUT,
    OFFLINE,
    TRANSPORT_ERROR,
    RATE_LIMITED,
    SERVER_ERROR,
    HTTP_ERROR,
    BAD_RESPONSE,
    QUEUE_FULL,
    EXPIRED,
    TOO_MANY_ATTEMPTS,
}

/**
 * Failures the client may retry **inside** one call. Bounded by [VlmRetryPolicy.maxAttempts];
 * `OFFLINE` is deliberately excluded — the offline queue handles it so a dead link cannot burn
 * the retry budget.
 */
val VlmFailureCode.retryableInClient: Boolean
    get() = when (this) {
        VlmFailureCode.TIMEOUT, VlmFailureCode.TRANSPORT_ERROR,
        VlmFailureCode.SERVER_ERROR, VlmFailureCode.RATE_LIMITED -> true
        else -> false
    }

/** Restrictions applied before any upload. Compression is mandatory when these are exceeded. */
data class VlmImageBudget(
    val maxWidthPx: Int = 640,
    val maxHeightPx: Int = 480,
    val maxPixels: Int = 307_200,
    val maxBytes: Int = 262_144,
) {
    init {
        require(maxWidthPx in 32..4096 && maxHeightPx in 32..4096)
        require(maxPixels in 1_024..16_000_000)
        require(maxBytes in 4_096..8_000_000)
    }

    fun fits(widthPx: Int, heightPx: Int, byteCount: Int): Boolean =
        widthPx in 1..maxWidthPx && heightPx in 1..maxHeightPx &&
            widthPx.toLong() * heightPx.toLong() <= maxPixels.toLong() &&
            byteCount in 1..maxBytes
}

/** One image to upload. [bytes] are the encoded file bytes, never raw pixels. */
class VlmImage(
    val bytes: ByteArray,
    val widthPx: Int,
    val heightPx: Int,
    val mimeType: String = "image/jpeg",
) {
    init {
        require(bytes.isNotEmpty()) { "image bytes must not be empty" }
        require(widthPx in 1..16_384 && heightPx in 1..16_384)
        require(mimeType.isNotBlank() && mimeType.length <= 40)
    }

    val byteCount: Int get() = bytes.size

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is VlmImage) return false
        return widthPx == other.widthPx && heightPx == other.heightPx &&
            mimeType == other.mimeType && bytes.contentEquals(other.bytes)
    }

    override fun hashCode(): Int {
        var result = widthPx
        result = 31 * result + heightPx
        result = 31 * result + mimeType.hashCode()
        result = 31 * result + bytes.contentHashCode()
        return result
    }

    override fun toString(): String = "VlmImage(${widthPx}x${heightPx} $mimeType ${byteCount}b)"
}

/**
 * Pre-upload compression port.
 *
 * The app injects an Android `Bitmap`-based implementation; `core` stays JVM-only. Tests inject a
 * deterministic fake. Returning `null` means "could not reach the budget"; throwing is also
 * treated as a failure by [VlmImagePreparer] and never retried.
 */
fun interface ImageCompressor {
    fun compress(image: VlmImage, budget: VlmImageBudget): VlmImage?
}

sealed interface PreparedImage {
    /** Ready to upload; [compressed] records whether the original was reduced. */
    data class Ready(val image: VlmImage, val compressed: Boolean) : PreparedImage
    data class Rejected(val code: VlmFailureCode, val detail: String) : PreparedImage
}

/** Enforces [VlmImageBudget]; compresses first, rejects rather than uploading an oversize image. */
class VlmImagePreparer(
    val budget: VlmImageBudget = VlmImageBudget(),
    private val compressor: ImageCompressor? = null,
) {
    fun prepare(image: VlmImage): PreparedImage {
        if (budget.fits(image.widthPx, image.heightPx, image.byteCount)) {
            return PreparedImage.Ready(image, compressed = false)
        }
        val compressor = this.compressor
            ?: return PreparedImage.Rejected(
                VlmFailureCode.IMAGE_TOO_LARGE,
                "image ${image.widthPx}x${image.heightPx} ${image.byteCount}b exceeds budget " +
                    "(${budget.maxWidthPx}x${budget.maxHeightPx}, ${budget.maxBytes}b) and no " +
                    "compressor is configured",
            )
        val compressed = try {
            compressor.compress(image, budget)
        } catch (e: Exception) {
            return PreparedImage.Rejected(VlmFailureCode.COMPRESSION_FAILED, e.message ?: "compressor failed")
        }
        if (compressed == null) {
            return PreparedImage.Rejected(VlmFailureCode.COMPRESSION_FAILED, "compressor returned no image")
        }
        return if (budget.fits(compressed.widthPx, compressed.heightPx, compressed.byteCount)) {
            PreparedImage.Ready(compressed, compressed = true)
        } else {
            PreparedImage.Rejected(
                VlmFailureCode.IMAGE_TOO_LARGE,
                "compressed image ${compressed.widthPx}x${compressed.heightPx} " +
                    "${compressed.byteCount}b still exceeds budget",
            )
        }
    }
}

const val DEFAULT_VLM_TIMEOUT_MS: Long = 12_000
const val MAX_VLM_PROMPT_CHARS: Int = 400

/**
 * Hard upper bound on one model description, shared by [VlmDescription], the response parser and
 * the semantic note that stores the text. Keeping a single constant is the point: two different
 * limits (4000 here, 2000 in the note) meant a valid result could crash note construction.
 *
 * 4,000 is the limit the existing client and parser already enforced; lowering it would silently
 * truncate descriptions that used to be accepted.
 */
const val MAX_VLM_DESCRIPTION_CHARS: Int = 4_000

/**
 * Where a description came from. A [VlmProvenance.MOCK] result is useful for UI/tests but must not
 * be presented as a real cloud observation; callers must carry this value into
 * `SemanticVlmNote` instead of defaulting every note to "real".
 */
enum class VlmProvenance {
    /** Text produced by a configured remote model from the uploaded frame. */
    REAL,

    /** Fixed/offline text from [MockVlmClient] or another test fixture. Never real perception. */
    MOCK,
}

/** One describe request. [timeoutMs] is per HTTP attempt; total call time is bounded too. */
data class VlmRequest(
    val image: VlmImage,
    val prompt: String,
    val correlationId: String,
    val timeoutMs: Long = DEFAULT_VLM_TIMEOUT_MS,
    val maxTokens: Int = 256,
) {
    init {
        require(prompt.isNotBlank() && prompt.length <= MAX_VLM_PROMPT_CHARS)
        require(correlationId.isNotBlank() && correlationId.length <= 64)
        require(timeoutMs in 500..60_000)
        require(maxTokens in 32..2_048)
    }
}

data class VlmDescription(
    val description: String,
    val model: String,
    val thumbRef: String? = null,
    val provenance: VlmProvenance = VlmProvenance.REAL,
) {
    init {
        require(description.isNotBlank() && description.length <= MAX_VLM_DESCRIPTION_CHARS)
        require(model.isNotBlank() && model.length <= 80)
        require(thumbRef == null || thumbRef.length <= 160)
    }
}

sealed interface VlmOutcome {
    data class Success(
        val description: VlmDescription,
        val attempts: Int,
        val latencyMs: Long,
    ) : VlmOutcome

    data class Failure(
        val code: VlmFailureCode,
        val detail: String,
        val attempts: Int,
        /** Present for 429; the caller may wait at most [VlmRetryPolicy.maxRetryAfterMs]. */
        val retryAfterMs: Long? = null,
    ) : VlmOutcome
}

/** Client seam. Both the Mock and the HTTP skeleton implement this. */
fun interface VlmClient {
    suspend fun describe(request: VlmRequest): VlmOutcome
}

data class VlmHttpRequest(
    val url: String,
    val headers: Map<String, String>,
    val bodyJson: String,
) {
    override fun toString(): String =
        "VlmHttpRequest(url=${dev.mibot.core.security.Redaction.text(url)}, " +
            "headers=${dev.mibot.core.security.Redaction.headers(headers)}, " +
            "bodyBytes=${bodyJson.length})"
}

data class VlmHttpResponse(
    val statusCode: Int,
    val body: String,
    val headers: Map<String, String> = emptyMap(),
) {
    init { require(statusCode in 100..599) }
}

/** A transport-level failure. [offline] lets the client skip retries and hand off to the queue. */
class VlmTransportException(
    val offline: Boolean,
    detail: String,
    cause: Throwable? = null,
) : RuntimeException(detail, cause)

/** The only place bytes touch a network. The app supplies the real implementation. */
fun interface VlmTransport {
    suspend fun post(request: VlmHttpRequest): VlmHttpResponse
}

/** Endpoint settings. [apiKey] is never serialized into a body, logged or put in [toString]. */
class CloudVlmConfig(
    val baseUrl: String,
    val model: String = "cloud-vlm",
    private val apiKey: String? = null,
    val chatPath: String = "/v1/chat/completions",
    val maxResponseBytes: Int = 64 * 1024,
) {
    init {
        require(baseUrl.isNotBlank() && baseUrl.length <= 500)
        require(model.isNotBlank() && model.length <= 80)
        require(chatPath.startsWith("/") && chatPath.length <= 200)
        require(maxResponseBytes in 1_024..1_000_000)
    }

    val configured: Boolean
        get() = (baseUrl.startsWith("https://") || baseUrl.startsWith("http://")) &&
            model.isNotBlank() && hasApiKey

    val hasApiKey: Boolean
        get() = apiKey?.isNotBlank() == true

    fun authorizationHeader(): String? = apiKey?.takeIf { it.isNotBlank() }?.let { "Bearer $it" }

    val endpointUrl: String
        get() = baseUrl.trimEnd('/') + chatPath

    override fun toString(): String =
        "CloudVlmConfig(baseUrl=$baseUrl, model=$model, hasApiKey=$hasApiKey, chatPath=$chatPath)"
}

data class VlmRetryPolicy(
    val maxAttempts: Int = 3,
    val baseBackoffMs: Long = 500,
    val maxBackoffMs: Long = 8_000,
    /** A 429 asking for a longer pause than this is not retried inside the call. */
    val maxRetryAfterMs: Long = 15_000,
    /**
     * Wall-clock ceiling for one [VlmClient.describe] call, covering every attempt, backoff and
     * `Retry-After` wait. Without it the per-attempt timeout plus retries and pauses stacked into a
     * multi-minute block that callers could not bound.
     */
    val maxTotalMs: Long = 45_000,
) {
    init {
        require(maxAttempts in 1..5)
        require(baseBackoffMs in 0..30_000)
        require(maxBackoffMs in baseBackoffMs..120_000)
        require(maxRetryAfterMs in 0..120_000)
        require(maxTotalMs in 1_000..600_000)
    }
}

fun interface VlmClock {
    fun nowMs(): Long
}

fun interface VlmDelay {
    suspend fun waitMs(ms: Long)
}

object VlmDefaults {
    val clock: VlmClock = VlmClock { System.nanoTime() / 1_000_000 }
    val coroutineDelayScheduler: VlmDelay = VlmDelay { ms -> coroutineDelay(ms) }
}
