package dev.mibot.runtime.personality

import dev.mibot.core.personality.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.IOException
import java.io.InputStreamReader
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Open Design 云端性格主脑客户端（默认对接 `deepseek-v4.1-flash-eco`）：
 * - 支持真实多轮 `user`/`assistant` 对话上下文结构；
 * - 支持 SSE 流式解析 + 首句抢跑 TTS（`decideStreaming`），将语音首字响应压到 ~1.2s；
 * - 支持前后双摄 + 微信入站图片多模态，传图失败时显式降级并标注 `visionFallbackReason` 防视觉幻觉。
 */
class OpenDesignPersonalityClient(
    private val apiKeyProvider: () -> String?,
    private val endpointUrl: String = DEFAULT_ENDPOINT,
    private val modelId: String = DEFAULT_MODEL,
    private val temperature: Double = 0.75,
    timeoutMs: Long = 45_000L,
) : PersonalityBrainClient {

    companion object {
        const val DEFAULT_ENDPOINT = "https://amr-link.open-design.ai/v1/chat/completions"
        const val DEFAULT_MODEL = "deepseek-v4.1-flash-eco"

        private val sharedBaseClient: OkHttpClient = OkHttpClient.Builder()
            .retryOnConnectionFailure(true)
            .connectionPool(ConnectionPool(4, 3, TimeUnit.MINUTES))
            .connectTimeout(12_000L, TimeUnit.MILLISECONDS)
            .readTimeout(40_000L, TimeUnit.MILLISECONDS)
            .writeTimeout(15_000L, TimeUnit.MILLISECONDS)
            .callTimeout(45_000L, TimeUnit.MILLISECONDS)
            .build()
    }

    override val name: String = "opendesign:$modelId"

    private val client: OkHttpClient = if (timeoutMs == 45_000L) {
        sharedBaseClient
    } else {
        sharedBaseClient.newBuilder()
            .connectTimeout(minOf(timeoutMs, 12_000L), TimeUnit.MILLISECONDS)
            .readTimeout(timeoutMs, TimeUnit.MILLISECONDS)
            .callTimeout(timeoutMs, TimeUnit.MILLISECONDS)
            .build()
    }

    override suspend fun decide(request: AgentTurnRequest): AgentTurnDecision =
        decideStreaming(request, onSpeechSentence = null)

    override suspend fun decideStreaming(
        request: AgentTurnRequest,
        onSpeechSentence: ((String) -> Unit)?,
    ): AgentTurnDecision {
        val key = apiKeyProvider()?.trim()
        require(!key.isNullOrBlank()) { "Open Design API Key 未配置" }

        val systemPrompt = AgenticBrainProtocol.buildSystemPrompt(request.personality, request.quietModeActive)
        val userContext = AgenticBrainProtocol.buildUserContextJson(request)

        val hasFront = !request.cameraFrameJpegBase64.isNullOrBlank()
        val hasBack = !request.backCameraFrameJpegBase64.isNullOrBlank()
        val hasInboundWxImg = !request.inboundWechatImageBase64.isNullOrBlank()
        val hasImage = hasFront || hasBack || hasInboundWxImg

        fun buildPayload(includeImage: Boolean, stream: Boolean, fallbackReason: String? = null): String {
            val effectiveReq = if (fallbackReason != null) {
                request.copy(
                    cameraFrameJpegBase64 = null,
                    backCameraFrameJpegBase64 = null,
                    inboundWechatImageBase64 = null,
                    visionFallbackReason = fallbackReason,
                )
            } else {
                request
            }
            val effectiveUserContext = if (fallbackReason != null) {
                AgenticBrainProtocol.buildUserContextJson(effectiveReq)
            } else {
                userContext
            }

            val userContent: Any = if (includeImage && hasImage) {
                JSONArray().apply {
                    put(JSONObject().put("type", "text").put("text", effectiveUserContext))
                    if (hasFront) {
                        put(
                            JSONObject().put("type", "text").put(
                                "text",
                                "【前置摄像头 · 机器人正前方视角（屏幕那一面，已按第一人称去镜像：画面左侧=机器人左方，画面右侧=机器人右方）】",
                            ),
                        )
                        put(
                            JSONObject().put("type", "image_url").put(
                                "image_url",
                                JSONObject().put("url", "data:image/jpeg;base64,${request.cameraFrameJpegBase64}"),
                            ),
                        )
                    }
                    if (hasBack) {
                        put(
                            JSONObject().put("type", "text").put(
                                "text",
                                "【后置摄像头 · 机器人正后方视角（机身背面朝后拍摄：画面左侧对应机器人前进方向的右侧）】",
                            ),
                        )
                        put(
                            JSONObject().put("type", "image_url").put(
                                "image_url",
                                JSONObject().put("url", "data:image/jpeg;base64,${request.backCameraFrameJpegBase64}"),
                            ),
                        )
                    }
                    if (hasInboundWxImg) {
                        put(JSONObject().put("type", "text").put("text", "【主人通过微信刚刚发给你的照片】"))
                        put(
                            JSONObject().put("type", "image_url").put(
                                "image_url",
                                JSONObject().put("url", "data:image/jpeg;base64,${request.inboundWechatImageBase64}"),
                            ),
                        )
                    }
                    if (request.referencePersonPhotos.isNotEmpty() && (hasFront || hasBack)) {
                        for ((personName, photoB64) in request.referencePersonPhotos.entries.take(4)) {
                            if (photoB64.isBlank()) continue
                            put(
                                JSONObject().put(
                                    "type",
                                    "text",
                                ).put(
                                    "text",
                                    "【已建档人物参考照：$personName（请与上方实时摄像头画面中的人物比对，若认出请在 recognizedPeople 中填入「$personName」）】",
                                ),
                            )
                            put(
                                JSONObject().put("type", "image_url").put(
                                    "image_url",
                                    JSONObject().put("url", "data:image/jpeg;base64,$photoB64"),
                                ),
                            )
                        }
                    }
                }
            } else {
                effectiveUserContext
            }

            // 真实多轮对话 messages：系统设定 + 最近 4 轮对话（不含本轮重复输入）+ 本轮完整感知上下文
            val messages = JSONArray().put(JSONObject().put("role", "system").put("content", systemPrompt))
            val historyTurns = request.recentDialogue.dropLast(if (request.trigger == MindTriggerKind.USER_MESSAGE) 1 else 0).takeLast(4)
            for (turn in historyTurns) {
                val role = if (turn.role == "assistant") "assistant" else "user"
                val content = if (role == "assistant") {
                    JSONObject().put("speech", turn.content).put("thought", "历史对话记录").toString()
                } else {
                    turn.content
                }
                messages.put(JSONObject().put("role", role).put("content", content))
            }
            messages.put(JSONObject().put("role", "user").put("content", userContent))

            return JSONObject().apply {
                put("model", modelId)
                put("temperature", temperature)
                put("max_tokens", 2048)
                put("stream", stream)
                put("response_format", JSONObject().put("type", "json_object"))
                put("messages", messages)
            }.toString()
        }

        suspend fun postWithRetry(payload: String): String {
            var lastErr: Throwable? = null
            for (attempt in 0..1) {
                val res = runCatching { postChat(key, payload) }
                if (res.isSuccess) return res.getOrThrow()
                val err = res.exceptionOrNull()!!
                lastErr = err
                val msg = err.message.orEmpty()
                val nonRetryable = msg.startsWith("HTTP_401") || msg.startsWith("HTTP_403") ||
                    msg.startsWith("HTTP_400") || msg.startsWith("HTTP_404") || msg.startsWith("HTTP_422")
                if (nonRetryable || attempt == 1) break
                delay(800L)
            }
            throw lastErr ?: IOException("CLOUD_UNKNOWN_FAILURE")
        }

        // 纯文本 + 需要抢跑播报时优先走 SSE 流式解析，失败自动回退非流式
        if (!hasImage && onSpeechSentence != null) {
            val streamed = runCatching {
                postChatStream(key, buildPayload(includeImage = false, stream = true), onSpeechSentence)
            }.getOrNull()
            if (!streamed.isNullOrBlank()) {
                return AgenticBrainProtocol.parseDecision(streamed)
            }
        }

        val rawContent = if (hasImage) {
            runCatching { postChat(key, buildPayload(includeImage = true, stream = false)) }.getOrElse { err ->
                val reason = "本次抓拍传图失败(${err.message?.take(60) ?: "unknown"})，你没有看到摄像头画面，切勿编造画面内容"
                postWithRetry(buildPayload(includeImage = false, stream = false, fallbackReason = reason))
            }
        } else {
            postWithRetry(buildPayload(includeImage = false, stream = false))
        }
        return AgenticBrainProtocol.parseDecision(rawContent)
    }

    private suspend fun postChatStream(
        apiKey: String,
        payload: String,
        onSpeechSentence: (String) -> Unit,
    ): String = withContext(Dispatchers.IO) {
        val req = Request.Builder()
            .url(endpointUrl)
            .header("Authorization", "Bearer $apiKey")
            .header("Accept", "text/event-stream")
            .post(payload.toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()
        val full = StringBuilder()
        val extractor = StreamingSpeechExtractor(onSpeechSentence)
        client.newCall(req).execute().use { res ->
            if (!res.isSuccessful) {
                throw IOException("HTTP_${res.code}: ${res.body?.string()?.take(160).orEmpty()}")
            }
            val body = res.body ?: throw IOException("EMPTY_STREAM_BODY")
            BufferedReader(InputStreamReader(body.byteStream(), Charsets.UTF_8)).use { reader ->
                while (true) {
                    val line = reader.readLine() ?: break
                    val trimmed = line.trim()
                    if (!trimmed.startsWith("data:")) continue
                    val data = trimmed.removePrefix("data:").trim()
                    if (data == "[DONE]") break
                    if (data.isEmpty()) continue
                    val delta = runCatching {
                        val obj = JSONObject(data)
                        val choices = obj.optJSONArray("choices") ?: return@runCatching ""
                        if (choices.length() == 0) return@runCatching ""
                        choices.getJSONObject(0).optJSONObject("delta")?.optString("content", "").orEmpty()
                    }.getOrDefault("")
                    if (delta.isNotEmpty()) {
                        full.append(delta)
                        extractor.feed(delta)
                    }
                }
            }
        }
        extractor.finish()
        full.toString()
    }

    private suspend fun postChat(apiKey: String, payload: String): String = suspendCancellableCoroutine { cont ->
        val req = Request.Builder()
            .url(endpointUrl)
            .header("Authorization", "Bearer $apiKey")
            .post(payload.toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()
        val call = client.newCall(req)
        cont.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (cont.isActive) cont.resumeWithException(e)
            }

            override fun onResponse(call: Call, response: Response) {
                response.use { res ->
                    if (!cont.isActive) return
                    val text = runCatching { res.body?.string().orEmpty() }.getOrDefault("")
                    if (!res.isSuccessful) {
                        cont.resumeWithException(IOException("HTTP_${res.code}: ${text.take(200)}"))
                        return
                    }
                    try {
                        val root = JSONObject(text)
                        val content = root.getJSONArray("choices")
                            .getJSONObject(0)
                            .getJSONObject("message")
                            .getString("content")
                        cont.resume(content)
                    } catch (e: Exception) {
                        cont.resumeWithException(IOException("INVALID_CLOUD_JSON: ${e.message}", e))
                    }
                }
            }
        })
    }
}
