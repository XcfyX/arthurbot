package dev.mibot.core.voice

interface SpeechOutputService {
    suspend fun speak(text: String): Boolean
    fun stop()
}
class SilentSpeechOutput : SpeechOutputService {
    override suspend fun speak(text: String) = false
    override fun stop() {}
}
interface SpeechInputService {
    val available: Boolean
    val onDeviceAvailable: Boolean
    fun start(onText: (String) -> Unit, onError: (String) -> Unit, onSpeaking: (Boolean) -> Unit)
    fun cancel()
}
