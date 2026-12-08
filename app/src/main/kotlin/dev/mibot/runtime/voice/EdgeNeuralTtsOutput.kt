package dev.mibot.runtime.voice

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.os.SystemClock
import dev.mibot.core.events.EventJournal
import dev.mibot.core.voice.SpeechOutputService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

/**
 * 精选中文神经语音音色（微软 Edge Neural TTS，免费免密钥、自然度远超传统离线合成）。
 * 默认首选「晓伊」：活泼灵动、抑扬顿挫自然，最贴合 MiBot 9 具身小搭子性格。
 */
enum class EdgeNeuralVoice(
    val voiceId: String,
    val labelZh: String,
    val shortLabel: String,
    val defaultRate: String,
    val defaultPitch: String,
) {
    XIAOYI("zh-CN-XiaoyiNeural", "晓伊（活泼灵动）", "晓伊", "+4%", "+2Hz"),
    XIAOXIAO("zh-CN-XiaoxiaoNeural", "晓晓（温暖自然）", "晓晓", "+0%", "+0Hz"),
    YUNXI("zh-CN-YunxiNeural", "云希（阳光少年）", "云希", "+2%", "+0Hz"),
    YUNXIA("zh-CN-YunxiaNeural", "云夏（元气萌系）", "云夏", "+2%", "+2Hz"),
    ;

    companion object {
        fun fromId(raw: String?): EdgeNeuralVoice =
            entries.firstOrNull { it.voiceId == raw || it.name == raw } ?: XIAOYI
    }
}

/**
 * 微软 Edge Neural TTS 主语音输出引擎（WebSocket 实时流式合成 24kHz MP3 + MediaPlayer 播放），
 * 断网或合成异常时自动无感回落至 [fallback]（Gemini TTS → Android 系统离线 TTS）。
 */
class EdgeNeuralTtsSpeechOutput(
    private val context: Context,
    private val fallback: SpeechOutputService,
    private val journal: EventJournal,
    private val clock: () -> Long = SystemClock::elapsedRealtime,
    private val synthesisTimeoutMs: Long = 6_500L,
    private val closeFallback: () -> Unit = {},
) : SpeechOutputService {

    private val prefs = context.applicationContext.getSharedPreferences("mibot-tts-v1", 0)
    private val cacheDir = File(context.applicationContext.filesDir, "edge_tts_cache").apply { mkdirs() }

    private val _selectedVoice = MutableStateFlow(
        EdgeNeuralVoice.fromId(prefs.getString("edge_voice_id", EdgeNeuralVoice.XIAOYI.voiceId)),
    )
    val selectedVoice: StateFlow<EdgeNeuralVoice> = _selectedVoice.asStateFlow()

    private val _status = MutableStateFlow("edge:${_selectedVoice.value.shortLabel} 就绪")
    val status: StateFlow<String> = _status.asStateFlow()

    private val client = OkHttpClient.Builder()
        .retryOnConnectionFailure(false)
        .connectTimeout(3_500L, TimeUnit.MILLISECONDS)
        .readTimeout(synthesisTimeoutMs, TimeUnit.MILLISECONDS)
        .writeTimeout(3_500L, TimeUnit.MILLISECONDS)
        .build()

    @Volatile private var activeSocket: WebSocket? = null
    @Volatile private var activePlayer: MediaPlayer? = null
    @Volatile private var generation = 0L
    @Volatile private var cooldownUntilMs = 0L

    fun selectVoice(voice: EdgeNeuralVoice) {
        _selectedVoice.value = voice
        prefs.edit().putString("edge_voice_id", voice.voiceId).apply()
        cooldownUntilMs = 0L
        _status.value = "edge:${voice.shortLabel} 就绪"
    }

    override suspend fun speak(text: String): Boolean = speak(text, whisper = false)

    suspend fun speak(text: String, whisper: Boolean): Boolean {
        val cleaned = sanitizeForSpeech(text)
        if (cleaned.isEmpty()) return false
        val token = generation
        stopActivePlaybackOnly()

        val voice = _selectedVoice.value
        val beganAt = clock()

        // 优先命中本地磁盘神经语音缓存：高频短语 0ms 零延迟出声，且断网时仍保留晓伊等神经音色！
        val cachedFile = File(cacheDir, "${cacheKey(voice, whisper, cleaned)}.mp3")
        val cachedBytes = runCatching {
            if (cachedFile.isFile && cachedFile.length() >= 256L) {
                cachedFile.setLastModified(System.currentTimeMillis())
                cachedFile.readBytes()
            } else null
        }.getOrNull()
        if (cachedBytes != null) {
            val played = playMp3Bytes(cachedBytes, token)
            if (token != generation) return false
            if (played) {
                _status.value = "edge:${voice.shortLabel}（本地缓存）"
                journal.record("voice", "TtsEdgeCacheHit", state = voice.voiceId, latencyMs = clock() - beganAt, result = "SUCCESS")
                return true
            }
        }

        val now = clock()
        if (now < cooldownUntilMs) {
            journal.record("voice", "TtsEdgeSkipped", state = "cooldown", result = "FALLBACK")
            return playFallback(cleaned, token)
        }

        val mp3Bytes = try {
            withTimeoutOrNull(synthesisTimeoutMs + 500L) {
                synthesizeMp3(cleaned, voice, whisper)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
        if (token != generation) return false

        if (mp3Bytes == null || mp3Bytes.size < 256) {
            cooldownUntilMs = clock() + FAILURE_COOLDOWN_MS
            _status.value = "fallback:系统语音（Edge 暂不可达）"
            journal.record("voice", "TtsEdgeFallback", state = voice.voiceId, latencyMs = clock() - beganAt, result = "EMPTY_OR_ERR")
            return playFallback(cleaned, token)
        }

        // 短句（<= 120 字）异步落盘缓存，LRU 上限 64 条
        if (cleaned.length <= 120) {
            runCatching {
                cachedFile.writeBytes(mp3Bytes)
                pruneCache()
            }
        }

        val played = playMp3Bytes(mp3Bytes, token)
        if (token != generation) return false
        return if (played) {
            cooldownUntilMs = 0L
            _status.value = "edge:${voice.labelZh}"
            journal.record("voice", "TtsEdgeCompleted", state = voice.voiceId, latencyMs = clock() - beganAt, result = "SUCCESS")
            true
        } else {
            journal.record("voice", "TtsEdgePlayFailed", state = voice.voiceId, latencyMs = clock() - beganAt, result = "FALLBACK")
            playFallback(cleaned, token)
        }
    }

    override fun stop() {
        generation++
        stopActivePlaybackOnly()
        runCatching { fallback.stop() }
    }

    fun close() {
        stop()
        runCatching { closeFallback() }
    }

    private fun stopActivePlaybackOnly() {
        val ws = activeSocket
        activeSocket = null
        runCatching { ws?.cancel() }
        val mp = activePlayer
        activePlayer = null
        runCatching {
            if (mp?.isPlaying == true) mp.stop()
            mp?.release()
        }
    }

    private suspend fun playFallback(text: String, token: Long): Boolean {
        if (token != generation) return false
        return runCatching { fallback.speak(text) }.getOrDefault(false)
    }

    private suspend fun synthesizeMp3(
        text: String,
        voice: EdgeNeuralVoice,
        whisper: Boolean,
    ): ByteArray? = withContext(Dispatchers.IO) {
        suspendCancellableCoroutine { cont ->
            val connectionId = UUID.randomUUID().toString().replace("-", "")
            val requestId = UUID.randomUUID().toString().replace("-", "")
            val gec = generateSecMsGec(System.currentTimeMillis())
            val url = "$WSS_ENDPOINT?Ocp-Apim-Subscription-Key=$TRUSTED_CLIENT_TOKEN" +
                "&Sec-MS-GEC=$gec&Sec-MS-GEC-Version=$SEC_MS_GEC_VERSION&ConnectionId=$connectionId"

            val request = Request.Builder()
                .url(url)
                .header("Origin", EDGE_ORIGIN)
                .header("User-Agent", EDGE_USER_AGENT)
                .header("Pragma", "no-cache")
                .header("Cache-Control", "no-cache")
                .build()

            val buffer = ByteArrayOutputStream(16_384)
            var finished = false

            fun finishOnce(result: ByteArray?) {
                if (finished) return
                finished = true
                if (cont.isActive) cont.resume(result)
            }

            val ws = client.newWebSocket(
                request,
                object : WebSocketListener() {
                    override fun onOpen(webSocket: WebSocket, response: Response) {
                        val ts = formatEdgeTimestamp()
                        val configMsg = "X-Timestamp:$ts\r\n" +
                            "Content-Type:application/json; charset=utf-8\r\n" +
                            "Path:speech.config\r\n\r\n" +
                            """{"context":{"synthesis":{"audio":{"metadataoptions":{"sentenceBoundaryEnabled":"false","wordBoundaryEnabled":"false"},"outputFormat":"audio-24khz-48kbitrate-mono-mp3"}}}}"""
                        webSocket.send(configMsg)

                        val rate = if (whisper) "-10%" else voice.defaultRate
                        val pitch = if (whisper) "-2Hz" else voice.defaultPitch
                        val volume = if (whisper) "-20%" else "+35%"
                        val escaped = escapeXml(text)
                        val ssml = "<speak version='1.0' xmlns='http://www.w3.org/2001/10/synthesis' xml:lang='zh-CN'>" +
                            "<voice name='${voice.voiceId}'>" +
                            "<prosody pitch='$pitch' rate='$rate' volume='$volume'>$escaped</prosody>" +
                            "</voice></speak>"
                        val ssmlMsg = "X-RequestId:$requestId\r\n" +
                            "Content-Type:application/ssml+xml\r\n" +
                            "X-Timestamp:$ts\r\n" +
                            "Path:ssml\r\n\r\n" +
                            ssml
                        webSocket.send(ssmlMsg)
                    }

                    override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                        val raw = bytes.toByteArray()
                        if (raw.size <= 2) return
                        val headerLen = ((raw[0].toInt() and 0xFF) shl 8) or (raw[1].toInt() and 0xFF)
                        val payloadStart = 2 + headerLen
                        if (payloadStart < raw.size) {
                            val header = String(raw, 2, headerLen, Charsets.UTF_8)
                            if (header.contains("Path:audio")) {
                                buffer.write(raw, payloadStart, raw.size - payloadStart)
                            }
                        }
                    }

                    override fun onMessage(webSocket: WebSocket, text: String) {
                        if (text.contains("Path:turn.end")) {
                            val out = buffer.toByteArray()
                            webSocket.close(1000, "done")
                            finishOnce(out.takeIf { it.isNotEmpty() })
                        }
                    }

                    override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                        finishOnce(null)
                    }

                    override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                        val out = buffer.toByteArray()
                        finishOnce(out.takeIf { it.isNotEmpty() })
                    }
                },
            )
            activeSocket = ws
            cont.invokeOnCancellation {
                runCatching { ws.cancel() }
                if (activeSocket === ws) activeSocket = null
            }
        }
    }

    private suspend fun playMp3Bytes(mp3Bytes: ByteArray, token: Long): Boolean = withContext(Dispatchers.IO) {
        if (token != generation) return@withContext false
        val tempFile = File(context.cacheDir, "edge_tts_${token}_${System.nanoTime()}.mp3")
        try {
            tempFile.writeBytes(mp3Bytes)
            suspendCancellableCoroutine<Boolean> { cont ->
                val mp = MediaPlayer()
                var done = false
                var enhancer: android.media.audiofx.LoudnessEnhancer? = null
                fun finish(ok: Boolean) {
                    if (done) return
                    done = true
                    if (activePlayer === mp) activePlayer = null
                    runCatching { enhancer?.release() }
                    enhancer = null
                    runCatching { mp.release() }
                    if (cont.isActive) cont.resume(ok)
                }
                try {
                    mp.setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build(),
                    )
                    mp.setDataSource(tempFile.absolutePath)
                    mp.setOnCompletionListener { finish(true) }
                    mp.setOnErrorListener { _, _, _ -> finish(false); true }
                    mp.prepare()
                    mp.setVolume(1.0f, 1.0f)
                    runCatching {
                        enhancer = android.media.audiofx.LoudnessEnhancer(mp.audioSessionId).apply {
                            setTargetGain(650) // +6.5 dB 补齐网络 MP3 与本地小爱 TTS 响度差
                            enabled = true
                        }
                    }
                    if (token != generation) {
                        finish(false)
                        return@suspendCancellableCoroutine
                    }
                    activePlayer = mp
                    mp.start()
                    cont.invokeOnCancellation {
                        runCatching {
                            if (mp.isPlaying) mp.stop()
                            mp.release()
                        }
                        if (activePlayer === mp) activePlayer = null
                    }
                } catch (_: Exception) {
                    finish(false)
                }
            }
        } finally {
            runCatching { tempFile.delete() }
        }
    }

    private fun pruneCache() {
        val files = cacheDir.listFiles { f -> f.isFile && f.name.endsWith(".mp3") } ?: return
        if (files.size <= MAX_CACHE_ENTRIES) return
        files.sortedBy { it.lastModified() }
            .take(files.size - MAX_CACHE_ENTRIES)
            .forEach { runCatching { it.delete() } }
    }

    companion object {
        private const val MAX_CACHE_ENTRIES = 64
        private const val WSS_ENDPOINT = "wss://api.msedgeservices.com/tts/cognitiveservices/websocket/v1"
        private const val TRUSTED_CLIENT_TOKEN = "6A5AA1D4EAFF4E9FB37E23D68491D6F4"
        private const val SEC_MS_GEC_VERSION = "1-140.0.3485.14"
        private const val EDGE_ORIGIN = "chrome-extension://jdiccldimpdaibmpdkjnbmckianbfold"
        private const val EDGE_USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/140.0.0.0 Safari/537.36 Edg/140.0.0.0"
        private const val WIN_EPOCH_SECONDS = 11_644_473_600.0
        private const val FAILURE_COOLDOWN_MS = 20_000L

        internal fun cacheKey(voice: EdgeNeuralVoice, whisper: Boolean, text: String): String {
            val raw = "${voice.voiceId}|${if (whisper) "w" else "n"}|$text"
            val digest = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray(Charsets.UTF_8))
            return digest.take(16).joinToString("") { "%02x".format(it) }
        }

        internal fun generateSecMsGec(unixTimeMs: Long): String {
            var ticks = (unixTimeMs / 1000.0) + WIN_EPOCH_SECONDS
            ticks -= (ticks % 300.0)
            ticks *= 1e7
            val payload = String.format(Locale.US, "%.0f%s", ticks, TRUSTED_CLIENT_TOKEN)
            val digest = MessageDigest.getInstance("SHA-256").digest(payload.toByteArray(Charsets.US_ASCII))
            return digest.joinToString("") { "%02X".format(it) }
        }

        internal fun escapeXml(input: String): String = buildString(input.length) {
            for (ch in input) {
                when (ch) {
                    '&' -> append("&amp;")
                    '<' -> append("&lt;")
                    '>' -> append("&gt;")
                    '"' -> append("&quot;")
                    '\'' -> append("&apos;")
                    else -> append(ch)
                }
            }
        }

        private fun sanitizeForSpeech(text: String): String =
            text.replace(Regex("[\\u0000-\\u001F]"), " ")
                .replace(Regex("\\s+"), " ")
                .trim()
                .take(400)

        private fun formatEdgeTimestamp(): String {
            val sdf = SimpleDateFormat("EEE MMM dd yyyy HH:mm:ss 'GMT+0000 (Coordinated Universal Time)'", Locale.US)
            sdf.timeZone = TimeZone.getTimeZone("UTC")
            return sdf.format(Date())
        }
    }
}
