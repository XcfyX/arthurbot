package dev.mibot.core.personality

/**
 * 流式 JSON 增量 `speech` 提取器：
 * 在 SSE 流式吐出 `{"speech":"第一句。第二句！", ...}` 时，不等整个 JSON 结束，
 * 一旦遇到句末标点（。！？!?\n）立即回调 [onSentence]，将 TTS 首字延迟压到 ~1.2s。
 */
class StreamingSpeechExtractor(
    private val onSentence: (String) -> Unit,
) {
    private val raw = StringBuilder()
    private var inSpeechValue = false
    private var speechClosed = false
    private var escaped = false
    private var scanPos = 0
    private val sentenceBuf = StringBuilder()
    private val emittedAll = StringBuilder()

    fun feed(delta: String) {
        if (speechClosed || delta.isEmpty()) return
        raw.append(delta)

        if (!inSpeechValue) {
            val idx = raw.indexOf("\"speech\"")
            if (idx < 0) return
            var pos = idx + 8
            while (pos < raw.length && raw[pos].isWhitespace()) pos++
            if (pos >= raw.length || raw[pos] != ':') return
            pos++
            while (pos < raw.length && raw[pos].isWhitespace()) pos++
            if (pos >= raw.length) return
            if (raw[pos] == 'n') {
                // "speech": null
                speechClosed = true
                return
            }
            if (raw[pos] != '"') return
            inSpeechValue = true
            scanPos = pos + 1
        }

        while (scanPos < raw.length && !speechClosed) {
            val c = raw[scanPos++]
            if (escaped) {
                val decoded = when (c) {
                    'n' -> '\n'
                    'r' -> '\r'
                    't' -> '\t'
                    '"', '\\', '/' -> c
                    else -> c
                }
                sentenceBuf.append(decoded)
                escaped = false
                if (decoded == '\n') flushIfReady(force = false)
            } else if (c == '\\') {
                escaped = true
            } else if (c == '"') {
                speechClosed = true
                flushIfReady(force = true)
            } else {
                sentenceBuf.append(c)
                if (c in SENTENCE_ENDERS && sentenceBuf.length >= 6) {
                    flushIfReady(force = false)
                }
            }
        }
    }

    fun finish() {
        if (!speechClosed && inSpeechValue) {
            flushIfReady(force = true)
        }
    }

    fun emittedText(): String = emittedAll.toString().trim()

    private fun flushIfReady(force: Boolean) {
        val text = sentenceBuf.toString().trim()
        if (text.isEmpty()) {
            sentenceBuf.setLength(0)
            return
        }
        if (force || text.length >= 6) {
            sentenceBuf.setLength(0)
            if (emittedAll.isNotEmpty()) emittedAll.append(" ")
            emittedAll.append(text)
            onSentence(text)
        }
    }

    companion object {
        private val SENTENCE_ENDERS = setOf('。', '！', '？', '!', '?', '；', ';', '\n')
    }
}
