package dev.mibot.runtime.voice

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.util.Base64
import dev.mibot.core.events.EventJournal
import dev.mibot.core.security.HttpBearerPolicy
import dev.mibot.core.voice.SpeechOutputService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Authenticator
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

/**
 * 云端 Gemini TTS 为主、Android 系统 TTS 为离线兜底。
 *
 * 只实现既有 [SpeechOutputService]：`speak()` 在云端合成并播完（或失败回落系统 TTS）后返回，
 * `stop()` 立刻取消在途 HTTP 与本地 [AudioTrack]，让在途 `speak()` 尽快返回。播报队列
 * （`TtsQueue`）、SkillExecutor、ScaleRuntime 都只看到这一个接口，不感知提供方。
 *
 * 回落策略（全部不阻塞队列，失败即切本地，不做重试等待）：
 * - 没有可用 API Key、端点不被 [HttpBearerPolicy] 允许 → 直接系统 TTS；
 * - 合成超时 / 网络失败 / 非 200 / 响应无音频 → 本次系统 TTS，并进入冷却期；
 * - 429（额度）→ 本次系统 TTS，冷却更久；401/403 → 视为密钥问题，冷却最久；
 * - 冷却期内不再发起云端请求，直接系统 TTS，避免每条播报都等一次超时。
 *
 * 密钥只从调用方注入的读取器取，不落日志、不进 URL（放在 `x-goog-api-key` 头里），
 * 也不出现在 [status] / journal 里。
 */
class GeminiTtsSpeechOutput(
    private val fallback: SpeechOutputService,
    private val journal: EventJournal,
    private val apiKey: () -> String? = { null },
    private val clock: () -> Long = android.os.SystemClock::elapsedRealtime,
    private val settings: GeminiTtsSettings = GeminiTtsSettings(),
    private val closeFallback: () -> Unit = {},
) : SpeechOutputService {

    /** 只给诊断用：最近一次走的是哪条路/哪类失败，绝不含密钥。 */
    val status = MutableStateFlow("starting")

    private val cooldown = GeminiTtsCooldown()
    private val player = GeminiPcmPlayer(clock)
    private val endpointAllowed = HttpBearerPolicy.allowsCloudApiKey(settings.endpoint)

    private val client = OkHttpClient.Builder()
        .retryOnConnectionFailure(false)
        .followRedirects(false)
        .followSslRedirects(false)
        .authenticator(Authenticator.NONE)
        .proxyAuthenticator(Authenticator.NONE)
        .callTimeout(settings.synthesisTimeoutMs, TimeUnit.MILLISECONDS)
        .connectTimeout(minOf(3_000L, settings.synthesisTimeoutMs), TimeUnit.MILLISECONDS)
        .build()

    /** 在途合成请求；[stop] 直接 cancel，让挂起的 speak 立刻返回。 */
    @Volatile private var activeCall: Call? = null

    /** 每次 [stop] 自增；speak 在每个阶段核对，跨过 STOP 的旧结果不再播、也不再回落。 */
    @Volatile private var generation = 0L

    override suspend fun speak(text: String): Boolean {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return false
        val token = generation
        // 新一句先停掉上一条云端音频（与 AndroidSpeechOutput 的 stop-first 语义一致）。
        player.cancel()

        val now = clock()
        if (!endpointAllowed) {
            journal.record("voice", "TtsGeminiSkipped", state = "endpoint_not_allowed", result = "SYSTEM_TTS")
            return playFallback(trimmed, token)
        }
        if (!cooldown.allows(now)) {
            journal.record("voice", "TtsGeminiSkipped", state = "cooldown", result = "SYSTEM_TTS",
                latencyMs = cooldown.remainingMs(now))
            return playFallback(trimmed, token)
        }
        val key = readKey()
        if (key == null) {
            journal.record("voice", "TtsGeminiSkipped", state = "no_key", result = "SYSTEM_TTS")
            return playFallback(trimmed, token)
        }

        val beganAt = clock()
        val reply = try {
            // 外层再兜一道超时：OkHttp 的 callTimeout 之外，避免任何实现细节把队列拖住。
            withTimeoutOrNull(settings.synthesisTimeoutMs + 500L) { synthesize(trimmed, key) }
                ?: GeminiTtsReply.Failed(GeminiTtsFailure.TIMEOUT, "TIMEOUT")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            GeminiTtsReply.Failed(GeminiTtsFailure.NETWORK, "CLIENT_ERROR")
        }
        if (token != generation) return false

        return when (reply) {
            is GeminiTtsReply.Audio -> {
                when (player.play(reply.pcm, reply.sampleRate)) {
                    GeminiPcmPlayback.PLAYED -> {
                        if (token != generation) return false
                        cooldown.reset()
                        status.value = "gemini:${settings.voiceName}"
                        journal.record("voice", "TtsGeminiCompleted", state = settings.voiceName,
                            latencyMs = clock() - beganAt, result = "SUCCESS")
                        true
                    }
                    // 被 STOP / 新一句打断：不再重播，也不换成系统 TTS 抢话。
                    GeminiPcmPlayback.CANCELLED -> false
                    GeminiPcmPlayback.FAILED -> {
                        if (token != generation) return false
                        journal.record("voice", "TtsGeminiPlaybackFailed", result = "SYSTEM_TTS",
                            latencyMs = clock() - beganAt)
                        playFallback(trimmed, token)
                    }
                }
            }
            is GeminiTtsReply.Failed -> {
                cooldown.recordFailure(reply.kind, clock())
                status.value = "system:${reply.kind.name.lowercase()}"
                journal.record("voice", "TtsGeminiFallback", state = reply.kind.name,
                    result = reply.detail, latencyMs = clock() - beganAt)
                playFallback(trimmed, token)
            }
        }
    }

    override fun stop() {
        generation++
        player.cancel()
        val call = activeCall
        activeCall = null
        runCatching { call?.cancel() }
        runCatching { fallback.stop() }
    }

    fun close() {
        stop()
        player.release()
        runCatching { closeFallback() }
    }

    private suspend fun playFallback(text: String, token: Long): Boolean {
        // STOP 之后不允许再用系统 TTS 把这句话说出来。
        if (token != generation) return false
        return runCatching { fallback.speak(text) }.getOrDefault(false)
    }

    private fun readKey(): String? = runCatching { apiKey() }.getOrNull()
        ?.trim()
        ?.takeIf { it.length in 16..512 && it.all { ch -> ch.code in 33..126 } }

    private suspend fun synthesize(text: String, key: String): GeminiTtsReply =
        suspendCancellableCoroutine { continuation ->
            val request = Request.Builder()
                .url(settings.endpoint)
                // 密钥只走请求头：不进 URL、不进日志。
                .header("x-goog-api-key", key)
                .post(GeminiTtsRequest.json(text, settings.voiceName).toRequestBody(JSON_MEDIA_TYPE))
                .build()
            val call = client.newCall(request)
            activeCall = call
            continuation.invokeOnCancellation {
                if (activeCall === call) activeCall = null
                runCatching { call.cancel() }
            }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (activeCall === call) activeCall = null
                    if (!continuation.isActive) return
                    val timeout = e is java.io.InterruptedIOException
                    continuation.resume(
                        GeminiTtsReply.Failed(
                            if (timeout) GeminiTtsFailure.TIMEOUT else GeminiTtsFailure.NETWORK,
                            if (timeout) "TIMEOUT" else "NETWORK",
                        ),
                    )
                }

                override fun onResponse(call: Call, response: Response) {
                    if (activeCall === call) activeCall = null
                    if (!continuation.isActive) {
                        response.close()
                        return
                    }
                    continuation.resume(readResponse(response))
                }
            })
        }

    private fun readResponse(response: Response): GeminiTtsReply = response.use { body ->
        val code = body.code
        if (code != 200) {
            val errorStatus = runCatching { GeminiTtsResponse.errorStatus(readSmallBody(body)) }.getOrNull()
            GeminiTtsReply.Failed(GeminiTtsPolicy.classifyHttp(code, errorStatus), "HTTP_$code")
        } else {
            val payload = readCappedBody(body, settings.maxResponseBytes)
            if (payload == null) {
                GeminiTtsReply.Failed(GeminiTtsFailure.INVALID_RESPONSE, "RESPONSE_TOO_LARGE_OR_EMPTY")
            } else {
                runCatching { GeminiTtsResponse.parse(payload, settings.maxAudioBytes) }.getOrNull()
                    ?: GeminiTtsReply.Failed(GeminiTtsFailure.INVALID_RESPONSE, "INVALID_JSON")
            }
        }
    }

    private fun readSmallBody(response: Response): String {
        val source = response.body?.source() ?: return ""
        val buffer = java.io.ByteArrayOutputStream()
        val chunk = ByteArray(1024)
        var total = 0
        while (total < 4_096) {
            val read = source.read(chunk)
            if (read < 0) break
            buffer.write(chunk, 0, read)
            total += read
        }
        return buffer.toByteArray().toString(Charsets.UTF_8)
    }

    private fun readCappedBody(response: Response, cap: Int): ByteArray? {
        val source = response.body?.source() ?: return null
        val buffer = java.io.ByteArrayOutputStream()
        val chunk = ByteArray(16_384)
        while (true) {
            val read = source.read(chunk)
            if (read < 0) break
            if (buffer.size() + read > cap) return null
            buffer.write(chunk, 0, read)
        }
        return buffer.toByteArray().takeIf { it.isNotEmpty() }
    }

    private companion object {
        val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
    }
}

/**
 * Gemini TTS 的集中参数。**音色只在这里定义一次**（默认 Gacrux，成熟女声），
 * 换音色只改 [voiceName]，不在调用方散落字符串。
 *
 * 接口形态参照官方 `models/{model}:generateContent` + `generationConfig.responseModalities=["AUDIO"]`
 * + `speechConfig.voiceConfig.prebuiltVoiceConfig.voiceName`；响应音频在
 * `candidates[0].content.parts[].inlineData.data`（base64 原始 PCM）。
 */
open class GeminiTtsSettings(
    /** 音色名（Gemini TTS 预置音色）；默认 Gacrux。 */
    val voiceName: String = VOICE_NAME,
    val model: String = MODEL,
    val apiBase: String = API_BASE,
    /** 单次合成超时；超时即回落系统 TTS，不让播报队列等云端。 */
    val synthesisTimeoutMs: Long = 6_000L,
    /** 单次响应体积上限（base64 文本约 4/3 倍于音频字节）。 */
    val maxResponseBytes: Int = 6 * 1024 * 1024,
    val maxAudioBytes: Int = 4 * 1024 * 1024,
) {
    val endpoint: String get() = "$apiBase/models/$model:generateContent"

    companion object {
        /** 唯一音色定义：Gacrux（女声，用户 2026-11-28 选定）。 */
        const val VOICE_NAME = "Gacrux"
        const val MODEL = "gemini-2.5-flash-preview-tts"
        const val API_BASE = "https://generativelanguage.googleapis.com/v1beta"
    }
}

internal enum class GeminiTtsFailure {
    NO_KEY,
    TIMEOUT,
    NETWORK,
    AUTH,
    QUOTA,
    SERVER,
    INVALID_REQUEST,
    HTTP_ERROR,
    INVALID_RESPONSE,
}

/**
 * 云端失败后的冷却窗口：失败一次就不再每条播报都付一次超时，
 * 冷却期内直接走系统 TTS（回落不阻塞队列）。
 */
internal class GeminiTtsCooldown(
    private val transientCooldownMs: Long = 60_000L,
    private val quotaCooldownMs: Long = 180_000L,
    private val authCooldownMs: Long = 900_000L,
    private val invalidCooldownMs: Long = 300_000L,
) {
    private var blockedUntilMs = 0L

    @Synchronized fun allows(nowMs: Long): Boolean = nowMs >= blockedUntilMs

    @Synchronized fun remainingMs(nowMs: Long): Long = (blockedUntilMs - nowMs).coerceAtLeast(0L)

    @Synchronized fun recordFailure(kind: GeminiTtsFailure, nowMs: Long): Long {
        val window = when (kind) {
            GeminiTtsFailure.QUOTA -> quotaCooldownMs
            GeminiTtsFailure.AUTH -> authCooldownMs
            GeminiTtsFailure.INVALID_RESPONSE, GeminiTtsFailure.INVALID_REQUEST,
            GeminiTtsFailure.HTTP_ERROR -> invalidCooldownMs
            GeminiTtsFailure.TIMEOUT, GeminiTtsFailure.NETWORK, GeminiTtsFailure.SERVER -> transientCooldownMs
            GeminiTtsFailure.NO_KEY -> 0L
        }
        if (window > 0L) blockedUntilMs = maxOf(blockedUntilMs, nowMs + window)
        return window
    }

    @Synchronized fun reset() {
        blockedUntilMs = 0L
    }
}

internal object GeminiTtsPolicy {
    /** HTTP 状态 → 内部失败类别；429 与 RESOURCE_EXHAUSTED 都算额度问题。 */
    fun classifyHttp(code: Int, errorStatus: String?): GeminiTtsFailure {
        val status = errorStatus?.trim()?.uppercase().orEmpty()
        return when {
            code == 429 || status == "RESOURCE_EXHAUSTED" -> GeminiTtsFailure.QUOTA
            code == 401 || code == 403 || status == "UNAUTHENTICATED" || status == "PERMISSION_DENIED" ->
                GeminiTtsFailure.AUTH
            code == 400 || code == 404 || status == "INVALID_ARGUMENT" || status == "NOT_FOUND" ->
                GeminiTtsFailure.INVALID_REQUEST
            code in 500..599 || status == "UNAVAILABLE" || status == "INTERNAL" || status == "DEADLINE_EXCEEDED" ->
                GeminiTtsFailure.SERVER
            else -> GeminiTtsFailure.HTTP_ERROR
        }
    }
}

internal object GeminiTtsRequest {
    /** 请求体：纯文本 + 固定音色 + 只要求音频输出。 */
    fun json(text: String, voiceName: String): String = JSONObject().apply {
        put("contents", JSONArray().put(JSONObject().put("parts", JSONArray().put(JSONObject().put("text", text)))))
        put("generationConfig", JSONObject().apply {
            put("responseModalities", JSONArray().put("AUDIO"))
            put("speechConfig", JSONObject().put(
                "voiceConfig",
                JSONObject().put("prebuiltVoiceConfig", JSONObject().put("voiceName", voiceName)),
            ))
        })
    }.toString()
}

/** 响应解析：只认 base64 原始 PCM；其余格式（含无音频）一律按无效响应回落。 */
internal object GeminiTtsResponse {
    fun errorStatus(body: String): String? = runCatching {
        JSONObject(body).optJSONObject("error")?.optString("status")?.takeIf { it.isNotBlank() }
    }.getOrNull()

    fun parse(body: ByteArray, maxAudioBytes: Int): GeminiTtsReply {
        val root = JSONObject(body.toString(Charsets.UTF_8))
        val candidates = root.optJSONArray("candidates") ?: return invalid("NO_CANDIDATES")
        if (candidates.length() < 1) return invalid("NO_CANDIDATES")
        val parts = candidates.getJSONObject(0).optJSONObject("content")?.optJSONArray("parts")
            ?: return invalid("NO_PARTS")
        for (index in 0 until parts.length()) {
            val inline = parts.optJSONObject(index)?.optJSONObject("inlineData")
                ?: parts.optJSONObject(index)?.optJSONObject("inline_data")
                ?: continue
            val mime = inline.optString("mimeType").ifBlank { inline.optString("mime_type") }
            if (!GeminiTtsPcm.isSupportedMime(mime)) continue
            val encoded = inline.optString("data")
            if (encoded.isEmpty()) continue
            // 先按 base64 长度拦截，避免解码前分配超大数组。
            if (encoded.length / 4 * 3 > maxAudioBytes) return invalid("AUDIO_TOO_LARGE")
            val pcm = runCatching { Base64.decode(encoded, Base64.DEFAULT) }.getOrNull()
                ?: return invalid("BASE64_INVALID")
            if (pcm.size < 2 || pcm.size % 2 != 0) return invalid("AUDIO_INVALID")
            return GeminiTtsReply.Audio(pcm, GeminiTtsPcm.sampleRate(mime))
        }
        return invalid("NO_AUDIO")
    }

    private fun invalid(detail: String) = GeminiTtsReply.Failed(GeminiTtsFailure.INVALID_RESPONSE, detail)
}

internal object GeminiTtsPcm {
    const val DEFAULT_SAMPLE_RATE = 24_000
    private val RATE = Regex("rate=(\\d{4,6})")

    /** 只接受原始 PCM（`audio/L16;codec=pcm;rate=24000` 这类）。WAV/MP3 不在这里解码。 */
    fun isSupportedMime(mime: String?): Boolean {
        val value = mime?.lowercase()?.trim().orEmpty()
        if (value.isEmpty()) return false
        return value.startsWith("audio/l16") || value.startsWith("audio/pcm") ||
            value.startsWith("audio/raw") || value.contains("codec=pcm")
    }

    fun sampleRate(mime: String?): Int =
        RATE.find(mime.orEmpty())?.groupValues?.getOrNull(1)?.toIntOrNull()
            ?.takeIf { it in 8_000..48_000 } ?: DEFAULT_SAMPLE_RATE
}

internal sealed interface GeminiTtsReply {
    data class Audio(val pcm: ByteArray, val sampleRate: Int) : GeminiTtsReply
    data class Failed(val kind: GeminiTtsFailure, val detail: String) : GeminiTtsReply
}

internal enum class GeminiPcmPlayback { PLAYED, CANCELLED, FAILED }

/**
 * 原始 PCM 播放器：写完数据后按播放头等它真正播完，`cancel()` 立即停。
 * 与系统 TTS 的 `speak()` 语义一致——一次只播一句，播完才返回。
 */
internal class GeminiPcmPlayer(private val clock: () -> Long) {
    @Volatile private var track: AudioTrack? = null
    @Volatile private var token = 0L

    fun currentToken(): Long = token

    fun cancel() {
        token++
        releaseTrack()
    }

    fun release() {
        token++
        releaseTrack()
    }

    suspend fun play(pcm: ByteArray, sampleRate: Int): GeminiPcmPlayback = withContext(Dispatchers.IO) {
        if (pcm.size < 2) return@withContext GeminiPcmPlayback.FAILED
        val frames = pcm.size / 2
        val minBuffer = AudioTrack.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        if (minBuffer <= 0) return@withContext GeminiPcmPlayback.FAILED
        val bufferSize = maxOf(minBuffer, minOf(pcm.size, minBuffer * 4))
        val audio = try {
            AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build(),
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(sampleRate)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build(),
                )
                .setBufferSizeInBytes(bufferSize)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
        } catch (e: Exception) {
            null
        } ?: return@withContext GeminiPcmPlayback.FAILED
        if (audio.state != AudioTrack.STATE_INITIALIZED) {
            runCatching { audio.release() }
            return@withContext GeminiPcmPlayback.FAILED
        }
        val mine = currentToken()
        track = audio
        try {
            audio.play()
            var offset = 0
            while (offset < pcm.size) {
                if (mine != token) return@withContext GeminiPcmPlayback.CANCELLED
                val written = audio.write(pcm, offset, minOf(bufferSize, pcm.size - offset))
                if (written <= 0) return@withContext GeminiPcmPlayback.FAILED
                offset += written
            }
            val deadline = clock() + frames * 1_000L / sampleRate + 2_000L
            while (clock() < deadline) {
                if (mine != token) return@withContext GeminiPcmPlayback.CANCELLED
                if (audio.playbackHeadPosition >= frames) break
                delay(20L)
            }
            if (mine == token) GeminiPcmPlayback.PLAYED else GeminiPcmPlayback.CANCELLED
        } catch (e: Exception) {
            GeminiPcmPlayback.FAILED
        } finally {
            if (track === audio) track = null
            runCatching { audio.pause() }
            runCatching { audio.flush() }
            runCatching { audio.release() }
        }
    }

    private fun releaseTrack() {
        val audio = track ?: return
        track = null
        runCatching { audio.pause() }
        runCatching { audio.flush() }
        runCatching { audio.release() }
    }
}
