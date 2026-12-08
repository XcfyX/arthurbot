package dev.mibot.runtime.voice

import android.content.*
import android.os.Bundle
import android.speech.*
import dev.mibot.core.events.EventJournal
import dev.mibot.core.voice.SpeechInputService

/** Uses only on-device recognition. An installed generic recognizer does not establish offline ASR. */
class AndroidSpeechInput(private val context: Context, private val journal: EventJournal) : SpeechInputService {
    override val available get() = SpeechRecognizer.isRecognitionAvailable(context)
    override val onDeviceAvailable get() = android.os.Build.VERSION.SDK_INT >= 31 && SpeechRecognizer.isOnDeviceRecognitionAvailable(context)
    private var recognizer: SpeechRecognizer? = null
    private var generation = 0
    override fun start(onText: (String) -> Unit, onError: (String) -> Unit, onSpeaking: (Boolean) -> Unit) {
        cancel()
        if (android.os.Build.VERSION.SDK_INT < 31 || !onDeviceAvailable) { onError("当前没有可用的系统离线语音识别。请用开发模式文本输入。"); return }
        try {
        val service = SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
        val token = ++generation
        recognizer = service
        service.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) { if (token == generation) journal.record("voice", "AsrReady") }
            override fun onBeginningOfSpeech() { if (token == generation) onSpeaking(true) }
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() { if (token == generation) onSpeaking(false) }
            override fun onError(error: Int) { if (token != generation) return; journal.record("voice", "AsrError", error = "$error"); cancel(); onError("语音识别未完成，错误 $error。") }
            override fun onResults(results: Bundle?) {
                if (token != generation) return
                val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
                cancel()
                if (text.isNullOrBlank()) onError("没有识别到语音。") else { journal.record("voice", "UserSpeechReceived", state = text); onText(text) }
            }
            override fun onPartialResults(partialResults: Bundle?) {
                if (token != generation) return
                // STOP may be recognized before the final ASR result. Ignore final intent after this stop.
                val text = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty()
                if (dev.mibot.core.rules.RuleEngine().isStop(text)) { cancel(); onText("停") }
            }
            override fun onEvent(eventType: Int, params: Bundle?) {}
        })
            service.startListening(Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM).putExtra(RecognizerIntent.EXTRA_LANGUAGE, "zh-CN").putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true).putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true))
        } catch (e: Exception) { journal.record("voice", "AsrStartFailed", error = e.message); cancel(); onError("语音识别服务不可用。") }
    }
    override fun cancel() {
        generation++
        val service = recognizer
        recognizer = null
        // A broken recognition service must not keep its callbacks current or block STOP.
        runCatching { service?.cancel() }.onFailure { journal.record("voice", "AsrCancelFailed", error = it.message) }
        runCatching { service?.destroy() }.onFailure { journal.record("voice", "AsrDestroyFailed", error = it.message) }
    }
}
