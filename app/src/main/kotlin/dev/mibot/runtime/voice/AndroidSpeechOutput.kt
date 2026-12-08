package dev.mibot.runtime.voice

import android.content.Context
import android.speech.tts.*
import dev.mibot.core.events.EventJournal
import dev.mibot.core.voice.SpeechOutputService
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

class AndroidSpeechOutput(context: Context, private val journal: EventJournal) : SpeechOutputService {
    val status = MutableStateFlow("initializing")
    private val ready = CompletableDeferred<Boolean>()
    private val pending = ConcurrentHashMap<String, CompletableDeferred<Boolean>>()
    /** 已经真正开始出声的 id：有的定制引擎（本机小米 mibrain）不给 onDone，只能据此判定。 */
    private val started = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private val sequence = AtomicLong()
    private var engine: TextToSpeech? = null
    init {
        engine = TextToSpeech(context.applicationContext) { code ->
            if (code != TextToSpeech.SUCCESS) {
                status.value = "engine unavailable"; ready.complete(false); journal.record("voice", "TtsInitFailed", error = "$code")
            } else {
                // Android posts initialization callback to main after the constructor returns.
                val tts = engine
                val language = tts?.setLanguage(Locale.SIMPLIFIED_CHINESE) ?: TextToSpeech.ERROR
                // 有的引擎（本机这台就是）把中文音色全标成需要联网，原先强制“离线音色”会直接判不可用。
                // 只要有中文语言能力就放行，优先挑离线音色；播放本身有超时和错误回调兜底。
                val chinese = runCatching { tts?.voices?.filter { it.locale.language == "zh" } }.getOrNull().orEmpty()
                val offlineVoice = chinese.firstOrNull { !it.isNetworkConnectionRequired }
                val chosen = offlineVoice ?: chinese.firstOrNull()
                val selected = chosen != null && runCatching { tts?.setVoice(chosen) == TextToSpeech.SUCCESS }.getOrDefault(false)
                val available = language >= TextToSpeech.LANG_AVAILABLE
                status.value = if (available) {
                    "Chinese ready (${tts?.defaultEngine}; voice=${chosen?.name ?: "default"}; offline=${offlineVoice != null}; setVoice=$selected)"
                } else {
                    "Chinese unavailable (language=$language)"
                }
                journal.record("voice", "TtsInitialized", state = status.value, result = if (available) "SUCCESS" else "UNAVAILABLE")
                tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(id: String?) { if (id != null) started.add(id); journal.record("voice", "TtsStarted", state = id) }
                    override fun onDone(id: String?) {
                        if (id != null) { started.remove(id); pending.remove(id)?.complete(true) }
                        journal.record("voice", "TtsCompleted", state = id)
                    }
                    @Deprecated("Android legacy callback")
                    override fun onError(id: String?) {
                        if (id != null) { started.remove(id); pending.remove(id)?.complete(false) }
                        journal.record("voice", "TtsError", state = id)
                    }
                    override fun onStop(id: String?, interrupted: Boolean) {
                        if (id != null) { started.remove(id); pending.remove(id)?.complete(false) }
                    }
                })
                ready.complete(available)
            }
        }
    }
    override suspend fun speak(text: String): Boolean = withContext(Dispatchers.Main.immediate) {
        if (withTimeoutOrNull(3000) { ready.await() } != true) {
            journal.record("voice", "TtsSpeakSkipped", error = "engine not ready: ${status.value}")
            return@withContext false
        }
        stop()
        val id = "mibot-${sequence.incrementAndGet()}"
        val completion = CompletableDeferred<Boolean>(); pending[id] = completion
        try {
            // 与网络 Edge/Gemini TTS 对齐响度，避免本机小爱引擎声音突兀偏大。
            val params = android.os.Bundle().apply {
                putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, 0.72f)
            }
            if (engine?.speak(text, TextToSpeech.QUEUE_FLUSH, params, id) != TextToSpeech.SUCCESS) {
                journal.record("voice", "TtsSpeakFailed", error = "speak() != SUCCESS: ${status.value}")
                return@withContext false
            }
            val outcome = withTimeoutOrNull(20_000) { completion.await() }
            when (outcome) {
                true -> true
                false -> false
                // 超时：已经 inStart 出声就算播报成功，并且不要 stop 掐断它。
                null -> started.contains(id)
            }
        } finally {
            pending.remove(id)
            if (!started.contains(id)) engine?.stop()
            started.remove(id)
        }
    }
    override fun stop() {
        engine?.stop()
        pending.values.forEach { it.complete(false) }
        pending.clear()
        started.clear()
    }
    fun close() { stop(); engine?.shutdown(); engine = null }
}
