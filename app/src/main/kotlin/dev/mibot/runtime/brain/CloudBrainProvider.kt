package dev.mibot.runtime.brain

import android.content.Context
import dev.mibot.core.brain.*
import dev.mibot.core.security.HttpBearerPolicy
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

data class CloudCallStatus(val calls: Int = 0, val outcome: String = "NOT_CALLED", val latencyMs: Long? = null,
    val promptTokens: Long? = null, val completionTokens: Long? = null, val totalTokens: Long? = null)

/**
 * OpenAI 兼容云端 provider：一次 POST、不重试、不跟随重定向、不推断上游身份。
 *
 * VC11 起端点与模型都由用户给定（[CloudEndpoint] 归一化后拼 `/chat/completions`），旧的
 * `api.inai.top` 只是默认值，不再是唯一准入地址。云端 API Key 不是局域网口令，所以明文 `http://`
 * 只允许本机回环端点；其余端点必须 `https://`，否则不构造 provider、也不发送密钥。
 * **不**把 API Key 写进任何日志或状态——`status` 只保留结果码、耗时和 token 数。
 */
class CloudBrainProvider internal constructor(
    context: Context,
    override val modelName: String,
    private val apiKey: () -> String?,
    endpoint: String = CloudEndpoint.DEFAULT_BASE_URL,
    timeoutMs: Long = 25_000,
) : BrainProvider {
    companion object {
        /** 旧端点保留成默认 base：从旧版本升级、没配过地址时行为不变。 */
        const val ENDPOINT = CloudEndpoint.DEFAULT_BASE_URL
    }

    override val name = "inai-cloud"
    /** Answers are canonical JSON decoded by [ProductBrainProvider]: the Runtime may use its canonical path. */
    override val speaksCanonical: Boolean = true
    val status = MutableStateFlow(CloudCallStatus())

    /** 归一化后的最终请求地址；地址非法或明文远程端点都要求调用方先拒绝，不会静默退回默认值。 */
    private val chatUrl: String = when (val normalized = CloudEndpoint.normalize(endpoint)) {
        is CloudEndpoint.Normalized.Ok -> normalized.chatUrl.also { url ->
            require(HttpBearerPolicy.allowsCloudApiKey(url)) { "ENDPOINT_NOT_ALLOWED:INSECURE_ENDPOINT" }
        }
        is CloudEndpoint.Normalized.Invalid -> throw IllegalArgumentException("ENDPOINT_NOT_ALLOWED:${normalized.reason}")
    }

    init {
        require(CloudEndpoint.isValidModel(modelName)) { "MODEL_ID_INVALID" }
    }

    private val client = OkHttpClient.Builder().retryOnConnectionFailure(true).followRedirects(false)
        .followSslRedirects(false).authenticator(Authenticator.NONE).proxyAuthenticator(Authenticator.NONE)
        .callTimeout(timeoutMs, TimeUnit.MILLISECONDS).connectTimeout(minOf(timeoutMs, 10_000L), TimeUnit.MILLISECONDS).build()
    private val contract = loadProductBrainContract(context)
    private val product = ProductBrainProvider(contract, ::post, name, modelName,
        payloadProjection = { request -> CloudCanonicalPayload.encode(contract, request, modelName, android.os.SystemClock.elapsedRealtime()) })
    override suspend fun infer(request: BrainRequest) = product.infer(request)
    override suspend fun nextDecision(request: BrainRequest) = product.nextDecision(request)
    private suspend fun post(payload: String): String = suspendCancellableCoroutine { continuation ->
        val key = runCatching { apiKey() }.getOrNull()
        if (key == null || key.length !in 16..512 || key.any { it.code !in 33..126 }) {
            continuation.resumeWithException(CloudBrainFailure("KEY_UNAVAILABLE")); return@suspendCancellableCoroutine
        }
        if (!HttpBearerPolicy.allowsCloudApiKey(chatUrl)) {
            continuation.resumeWithException(CloudBrainFailure("INSECURE_ENDPOINT")); return@suspendCancellableCoroutine
        }
        val request = Request.Builder().url(chatUrl).header("Authorization", "Bearer $key")
            .post(payload.toRequestBody("application/json; charset=utf-8".toMediaType())).build()
        val call = client.newCall(request)
        val begin = android.os.SystemClock.elapsedRealtime()
        val calls = status.value.calls + 1
        status.value = CloudCallStatus(calls, "PENDING")
        continuation.invokeOnCancellation { call.cancel(); status.value = CloudCallStatus(calls, "CANCELLED", android.os.SystemClock.elapsedRealtime() - begin) }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (!continuation.isActive) return
                val code = if (e is java.io.InterruptedIOException) "CLOUD_TIMEOUT" else "NETWORK_UNAVAILABLE"
                status.value = CloudCallStatus(calls, code, android.os.SystemClock.elapsedRealtime() - begin)
                continuation.resumeWithException(CloudBrainFailure(code))
            }
            override fun onResponse(call: Call, response: Response) {
                response.use {
                    try {
                        if (!continuation.isActive) return
                        if (it.code != 200) throw CloudBrainFailure("HTTP_${it.code}")
                        val source = it.body?.source() ?: throw CloudBrainFailure("EMPTY_RESPONSE")
                        val buffer = java.io.ByteArrayOutputStream()
                        val chunk = ByteArray(2048)
                        while (true) {
                            val size = source.read(chunk)
                            if (size < 0) break
                            if (buffer.size() + size > 32_768) throw CloudBrainFailure("RESPONSE_TOO_LARGE")
                            buffer.write(chunk, 0, size)
                        }
                        val bytes = buffer.toByteArray()
                        val root = JSONObject(bytes.toString(Charsets.UTF_8))
                        val returnedModel = root.optString("model")
                        if (returnedModel.isNotBlank() && returnedModel != modelName && !returnedModel.startsWith("$modelName-")) {
                            throw CloudBrainFailure("MODEL_MISMATCH")
                        }
                        val choices = root.getJSONArray("choices")
                        if (choices.length() != 1) throw CloudBrainFailure("INVALID_RESPONSE")
                        if (choices.getJSONObject(0).optString("finish_reason") != "stop") throw CloudBrainFailure("INCOMPLETE_RESPONSE")
                        val content = choices.getJSONObject(0).getJSONObject("message").get("content")
                        if (content !is String) throw CloudBrainFailure("INVALID_RESPONSE")
                        // Strict parsing happens before declaring success; capability and Runtime validation follow.
                        val canonical = CanonicalDecisionJson.decode(content)
                        if (content.contains(key) || canonical.text?.contains(key) == true) throw CloudBrainFailure("SENSITIVE_RESPONSE")
                        fun tokens(name: String): Long? {
                            val value = root.optJSONObject("usage")?.opt(name) as? Number ?: return null
                            val n = value.toLong()
                            return n.takeIf { it in 0..1_000_000 && value.toDouble() == it.toDouble() }
                        }
                        if (!continuation.isActive) return
                        status.value = CloudCallStatus(calls, "CANONICAL_RECEIVED", android.os.SystemClock.elapsedRealtime() - begin,
                            tokens("prompt_tokens"), tokens("completion_tokens"), tokens("total_tokens"))
                        continuation.resume(content)
                    } catch (e: Exception) {
                        if (!continuation.isActive) return
                        val code = when {
                            e is CloudBrainFailure -> e.code
                            e is java.io.InterruptedIOException || call.isCanceled() -> "CLOUD_TIMEOUT"
                            else -> "INVALID_RESPONSE"
                        }
                        status.value = CloudCallStatus(calls, code, android.os.SystemClock.elapsedRealtime() - begin)
                        continuation.resumeWithException(CloudBrainFailure(code))
                    }
                }
            }
        })
    }
}
