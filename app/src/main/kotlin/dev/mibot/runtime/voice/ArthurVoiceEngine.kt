package dev.mibot.runtime.voice

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import android.os.SystemClock
import androidx.core.content.ContextCompat
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineParaformerModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.SileroVadModelConfig
import com.k2fsa.sherpa.onnx.Vad
import com.k2fsa.sherpa.onnx.VadModelConfig
import dev.mibot.core.events.EventJournal
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.sqrt

/**
 * 阿瑟全本地语音引擎（基于 sherpa-onnx：Silero VAD + Paraformer-zh-small 离线中文识别 + 硬件 AEC）：
 * 1. 喊名字「阿瑟」（含常见近音容错）立刻回应并进入连续对话态；
 * 2. 连续对话：每轮播报结束后维持 20 秒免唤醒跟听窗口；
 * 3. 自然打断（Barge-in）：硬件 AEC 滤除自身 TTS 回声，播报/思考期间检测到人声持续 >320ms 立即打断并接收插话；
 * 4. 无唤醒词自然插话（Ambient Chime-in）：待机旁听宿舍对话，按节流策略送入 AMBIENT_OVERHEAR，由阿瑟自行决定是否接一句有趣的梗。
 */
class ArthurVoiceEngine(
    private val context: Context,
    private val scope: CoroutineScope,
    private val journal: EventJournal,
    private val isBotSpeaking: () -> Boolean,
    private val isQuietHours: () -> Boolean,
    private val onWakeAck: suspend (String) -> Unit,
    private val onUserSpeech: (String) -> Unit,
    private val onUserSpeechWithSpeaker: ((String, String) -> Unit)? = null,
    private val onRoommateVoiceEnrolled: ((String) -> Unit)? = null,
    private val onBargeIn: () -> Unit,
    private val onEmergencyStop: () -> Unit,
    private val onAmbientOverhear: (String, () -> Unit) -> Unit,
) {
    val speakerVerifier = SpeakerVerifier(context)
    data class Status(
        val ready: Boolean = false,
        val listening: Boolean = false,
        val inConversation: Boolean = false,
        val aecAttached: Boolean = false,
        val detail: String = "未启动",
        val lastHeard: String? = null,
    )

    companion object {
        private const val SAMPLE_RATE = 16000
        private const val WINDOW_SAMPLES = 512 // 32ms @ 16kHz
        private const val CONVERSATION_WINDOW_MS = 20_000L
        private const val AMBIENT_CHIME_COOLDOWN_MS = 45_000L
        private const val BARGE_IN_FRAMES = 10 // ~320ms continuous human speech
        private const val BARGE_IN_RMS_FLOOR = 0.028f

        private val WAKE_ALIASES = listOf("阿瑟", "阿色", "啊瑟", "阿塞", "阿社", "arthur")
        private val QUICK_WAKE_REPLIES = listOf("我在！", "嗯？叫我啦？", "来啦，咋了？", "在呢，说吧！")
        private val STOP_WORDS = setOf("停", "停止", "别动", "停下", "急停", "紧急停止")
        private val EXIT_WORDS = listOf("退下吧", "先聊到这", "拜拜", "再见", "安静会", "闭嘴", "别说话了")
    }

    private val _status = MutableStateFlow(Status())
    val status: StateFlow<Status> = _status.asStateFlow()

    private val started = AtomicBoolean(false)
    @Volatile private var loopJob: Job? = null
    @Volatile private var conversationUntilMs: Long = 0L
    @Volatile private var lastBotSpokeAtMs: Long = 0L
    @Volatile private var lastAmbientChimeAtMs: Long = 0L
    @Volatile private var wakeReplyCursor: Int = 0

    private val ambientBuffer = ArrayDeque<Pair<Long, String>>()

    fun start() {
        if (!started.compareAndSet(false, true)) return
        launchEngineLoop()
    }

    /** 模型经远程 OTA 上传完成后热重载，无需重启 App。 */
    fun reloadIfReady() {
        if (!started.get()) {
            start()
            return
        }
        if (!_status.value.ready) {
            loopJob?.cancel()
            launchEngineLoop()
        }
    }

    /** 通知语音引擎机器人刚结束说话，刷新 20s 连续对话窗口并给 AEC 留出尾音消散时间。 */
    fun noteBotFinishedSpeaking() {
        val now = SystemClock.elapsedRealtime()
        lastBotSpokeAtMs = now
        if (now < conversationUntilMs) {
            conversationUntilMs = now + CONVERSATION_WINDOW_MS
        }
    }

    fun close() {
        started.set(false)
        loopJob?.cancel()
        loopJob = null
        _status.value = Status(detail = "已关闭")
    }

    private fun resolveModelFiles(): Triple<File, File, File>? {
        val candidates = listOf(
            File(context.filesDir, "voice_models"),
            File("/data/local/tmp/mibot-voice-models"),
        )
        for (dir in candidates) {
            val vad = File(dir, "silero_vad.onnx")
            val asr = File(dir, "model.int8.onnx")
            val tokens = File(dir, "tokens.txt")
            if (vad.isFile && vad.length() > 10_000 &&
                asr.isFile && asr.length() > 1_000_000 &&
                tokens.isFile && tokens.length() > 1_000
            ) {
                return Triple(vad, asr, tokens)
            }
        }
        return null
    }

    @SuppressLint("MissingPermission")
    private fun launchEngineLoop() {
        loopJob = scope.launch(Dispatchers.IO) {
            while (isActive && started.get()) {
                val hasPerm = ContextCompat.checkSelfPermission(
                    context, Manifest.permission.RECORD_AUDIO,
                ) == PackageManager.PERMISSION_GRANTED
                if (!hasPerm) {
                    _status.value = Status(ready = false, detail = "缺少麦克风录音权限")
                    delay(5_000L)
                    continue
                }
                val files = resolveModelFiles()
                if (files == null) {
                    _status.value = Status(ready = false, detail = "等待语音模型就绪（voice_models）")
                    delay(5_000L)
                    continue
                }
                val (vadFile, asrFile, tokensFile) = files
                var vad: Vad? = null
                var recognizer: OfflineRecognizer? = null
                var audioRecord: AudioRecord? = null
                var aec: AcousticEchoCanceler? = null
                var ns: NoiseSuppressor? = null
                var agc: AutomaticGainControl? = null
                try {
                    _status.value = Status(ready = false, detail = "正在加载本地语音模型…")
                    vad = Vad(
                        assetManager = null,
                        config = VadModelConfig(
                            sileroVadModelConfig = SileroVadModelConfig(
                                model = vadFile.absolutePath,
                                threshold = 0.50f,
                                minSilenceDuration = 0.55f,
                                minSpeechDuration = 0.25f,
                                windowSize = WINDOW_SAMPLES,
                                maxSpeechDuration = 12.0f,
                            ),
                            sampleRate = SAMPLE_RATE,
                            numThreads = 1,
                            provider = "cpu",
                        ),
                    )
                    recognizer = OfflineRecognizer(
                        assetManager = null,
                        config = OfflineRecognizerConfig(
                            modelConfig = OfflineModelConfig(
                                paraformer = OfflineParaformerModelConfig(model = asrFile.absolutePath),
                                tokens = tokensFile.absolutePath,
                                numThreads = 2,
                                provider = "cpu",
                            ),
                        ),
                    )
                    val minBuf = AudioRecord.getMinBufferSize(
                        SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
                    ).coerceAtLeast(WINDOW_SAMPLES * 4)
                    audioRecord = AudioRecord(
                        MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                        SAMPLE_RATE,
                        AudioFormat.CHANNEL_IN_MONO,
                        AudioFormat.ENCODING_PCM_16BIT,
                        minBuf * 2,
                    )
                    if (audioRecord.state != AudioRecord.STATE_INITIALIZED) {
                        throw IllegalStateException("AudioRecord init failed")
                    }
                    val sid = audioRecord.audioSessionId
                    var aecOk = false
                    if (AcousticEchoCanceler.isAvailable()) {
                        runCatching {
                            aec = AcousticEchoCanceler.create(sid)?.apply { enabled = true }
                            aecOk = aec?.enabled == true
                        }
                    }
                    if (NoiseSuppressor.isAvailable()) {
                        runCatching { ns = NoiseSuppressor.create(sid)?.apply { enabled = true } }
                    }
                    if (AutomaticGainControl.isAvailable()) {
                        runCatching { agc = AutomaticGainControl.create(sid)?.apply { enabled = true } }
                    }
                    audioRecord.startRecording()
                    journal.record("voice", "ArthurVoiceReady", state = "aec=$aecOk model=${asrFile.name}")
                    _status.value = Status(
                        ready = true,
                        listening = true,
                        inConversation = false,
                        aecAttached = aecOk,
                        detail = if (aecOk) "常驻聆听中（硬件 AEC 已开）" else "常驻聆听中",
                    )

                    val shortBuf = ShortArray(WINDOW_SAMPLES)
                    val floatBuf = FloatArray(WINDOW_SAMPLES)
                    var bargeInStreak = 0
                    var bargeInFiredThisUtterance = false

                    while (isActive && started.get()) {
                        val read = audioRecord.read(shortBuf, 0, WINDOW_SAMPLES)
                        if (read <= 0) {
                            delay(20L)
                            continue
                        }
                        var sumSq = 0.0
                        for (i in 0 until read) {
                            val v = shortBuf[i] / 32768.0f
                            floatBuf[i] = v
                            sumSq += v * v
                        }
                        val rms = sqrt(sumSq / read).toFloat()
                        val samples = if (read == WINDOW_SAMPLES) floatBuf else floatBuf.copyOf(read)
                        vad.acceptWaveform(samples)

                        val now = SystemClock.elapsedRealtime()
                        val speakingNow = isBotSpeaking()
                        val inConv = now < conversationUntilMs
                        if (_status.value.inConversation != inConv) {
                            _status.value = _status.value.copy(inConversation = inConv)
                        }

                        // 自然打断（Barge-in）：机器人正在说话时，AEC 过滤后若仍检测到清晰人声持续 >320ms，立刻打断！
                        if (speakingNow) {
                            lastBotSpokeAtMs = now
                            if (vad.isSpeechDetected() && rms >= BARGE_IN_RMS_FLOOR) {
                                bargeInStreak++
                                if (!bargeInFiredThisUtterance && bargeInStreak >= BARGE_IN_FRAMES) {
                                    bargeInFiredThisUtterance = true
                                    conversationUntilMs = now + CONVERSATION_WINDOW_MS
                                    journal.record("voice", "BargeInTriggered", state = "rms=${"%.3f".format(rms)}")
                                    runCatching { onBargeIn() }
                                }
                            } else {
                                bargeInStreak = 0
                            }
                        } else {
                            bargeInStreak = 0
                            bargeInFiredThisUtterance = false
                        }

                        while (!vad.empty()) {
                            val seg = vad.front()
                            vad.pop()
                            val segSamples = seg.samples
                            if (segSamples.size < SAMPLE_RATE / 4) continue // <250ms 杂音丢弃
                            // 若刚说完话 <350ms 且未触发打断，忽略可能残留的尾音回声
                            if (!bargeInFiredThisUtterance && now - lastBotSpokeAtMs < 350L) continue
                            val text = decodeOffline(recognizer, segSamples)
                            if (text.isBlank()) continue
                            handleRecognizedText(text, segSamples, SystemClock.elapsedRealtime())
                        }
                    }
                } catch (e: Exception) {
                    journal.record("voice", "ArthurVoiceError", error = e.message ?: e.javaClass.simpleName)
                    _status.value = Status(ready = false, detail = "语音引擎异常：${e.message?.take(60) ?: e.javaClass.simpleName}")
                    delay(5_000L)
                } finally {
                    runCatching { audioRecord?.stop() }
                    runCatching { audioRecord?.release() }
                    runCatching { aec?.release() }
                    runCatching { ns?.release() }
                    runCatching { agc?.release() }
                    runCatching { vad?.release() }
                    runCatching { recognizer?.release() }
                }
            }
        }
    }

    private fun decodeOffline(recognizer: OfflineRecognizer, samples: FloatArray): String {
        val stream = recognizer.createStream()
        return try {
            stream.acceptWaveform(samples, SAMPLE_RATE)
            recognizer.decode(stream)
            recognizer.getResult(stream).text.trim()
        } catch (_: Exception) {
            ""
        } finally {
            runCatching { stream.release() }
        }
    }

    private suspend fun handleRecognizedText(raw: String, segSamples: FloatArray, now: Long) {
        val text = raw.replace(" ", "").trim()
        if (text.isEmpty()) return
        _status.value = _status.value.copy(lastHeard = text)
        journal.record("voice", "ArthurHeard", state = text)

        // 1. 最高优先级安全停机口令
        if (STOP_WORDS.any { text == it || text.startsWith("阿瑟$it") }) {
            onEmergencyStop()
            return
        }

        // 声纹认主：支持口头“记住我的声音”显式注册
        if (text.contains("记住我的声音") || text.contains("录一下我的声音") || text.contains("声纹注册")) {
            val ok = speakerVerifier.enrollOwner(segSamples)
            journal.record("voice", "OwnerVoiceprintEnroll", state = "ok=$ok count=${speakerVerifier.enrollCount()}")
            runCatching { onWakeAck(if (ok) "好嘞，记住你的声音啦！" else "刚才声音有点短，再多说几个字让我记牢呀！") }
            return
        }

        // 舍友声纹注册：如“阿瑟记住我是老王” / “记住舍友阿杰的声音”
        val rmEnrollMatch = Regex("(?:记住我是|我是舍友|记住舍友)([\\u4e00-\\u9fa5A-Za-z0-9]{1,8})").find(text)
        if (rmEnrollMatch != null) {
            val rmName = rmEnrollMatch.groupValues[1].trim()
            if (rmName.isNotBlank() && rmName != "主人") {
                val ok = speakerVerifier.enrollRoommate(rmName, segSamples)
                journal.record("voice", "RoommateVoiceprintEnroll", state = "name=$rmName ok=$ok")
                if (ok) runCatching { onRoommateVoiceEnrolled?.invoke(rmName) }
                runCatching {
                    onWakeAck(if (ok) "你好呀$rmName！我已经记住你的声音啦，以后喊我直接叫你名字！" else "刚才声音有点短，$rmName 再多说几个字让我记牢呀！")
                }
                return
            }
        }

        val wakeMatch = matchWakeWord(text)
        val inConv = now < conversationUntilMs
        val speakerId = speakerVerifier.identify(segSamples)

        // 2. 喊名字「阿瑟」：立刻回应并开启连续对话
        if (wakeMatch != null) {
            if (speakerVerifier.enrollCount() < 3 && segSamples.size >= SAMPLE_RATE && speakerId == "unknown") {
                runCatching { speakerVerifier.enrollOwner(segSamples) }
            }
            conversationUntilMs = now + CONVERSATION_WINDOW_MS
            _status.value = _status.value.copy(inConversation = true)
            val remainder = wakeMatch.trim('，', ',', '。', '！', '!', '？', '?', '、', ' ')
            if (remainder.length < 2) {
                val reply = if (speakerId.startsWith("roommate:")) {
                    val rmName = speakerId.removePrefix("roommate:")
                    "嗨，$rmName，找我有事呀？"
                } else {
                    QUICK_WAKE_REPLIES[(wakeReplyCursor++) % QUICK_WAKE_REPLIES.size]
                }
                journal.record("voice", "WakeWordHit", state = "ack=$reply speaker=$speakerId")
                runCatching { onWakeAck(reply) }
            } else {
                journal.record("voice", "WakeWordCommand", state = "$remainder speaker=$speakerId")
                onUserSpeechWithSpeaker?.invoke(text, speakerId) ?: onUserSpeech(text)
            }
            return
        }

        // 3. 连续对话窗口内：无需再喊名字，直接续聊
        if (inConv) {
            if (EXIT_WORDS.any { text.contains(it) }) {
                conversationUntilMs = 0L
                _status.value = _status.value.copy(inConversation = false)
                journal.record("voice", "ConversationEnded", state = text)
                return
            }
            if (text.length < 2) return
            conversationUntilMs = now + CONVERSATION_WINDOW_MS
            onUserSpeechWithSpeaker?.invoke(text, speakerId) ?: onUserSpeech(text)
            return
        }

        // 4. 待机旁听模式：缓冲近期宿舍对话，按节流时机让阿瑟决定要不要自然插一句嘴
        ambientBuffer.addLast(now to text)
        while (ambientBuffer.size > 3 || (ambientBuffer.isNotEmpty() && now - ambientBuffer.first().first > 60_000L)) {
            ambientBuffer.removeFirst()
        }
        if (text.length >= 6 && !isQuietHours() && now - lastAmbientChimeAtMs >= AMBIENT_CHIME_COOLDOWN_MS) {
            lastAmbientChimeAtMs = now
            val snippet = ambientBuffer.joinToString(" / ") { it.second }
            journal.record("voice", "AmbientOverhearSent", state = snippet.take(80))
            onAmbientOverhear(snippet) {
                // 如果阿瑟决定插话，自动开启 15 秒连续对话窗口方便主人顺势接话
                val t = SystemClock.elapsedRealtime()
                conversationUntilMs = maxOf(conversationUntilMs, t + 15_000L)
                _status.value = _status.value.copy(inConversation = true)
            }
        }
    }

    /** 匹配唤醒词「阿瑟」及近音词，命中时返回去掉唤醒词后的剩余内容，未命中返回 null。 */
    private fun matchWakeWord(text: String): String? {
        val lower = text.lowercase()
        for (alias in WAKE_ALIASES) {
            val idx = lower.indexOf(alias)
            if (idx >= 0) {
                val before = text.substring(0, idx)
                val after = text.substring(idx + alias.length)
                return (before + after).trim()
            }
        }
        return null
    }
}
