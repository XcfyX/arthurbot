package dev.mibot.core.usb

/** Only the independently tested diagnostic firmware commands; never motion. */
enum class DiagnosticCommand(val response: String) {
    PING("PONG"), STATUS("STATUS:OK");
    fun encode(): ByteArray = "$name\n".toByteArray(Charsets.US_ASCII)
}

/** Bounded ASCII line parser. Accept LF and CRLF, reject malformed/extra responses. */
class DiagnosticLineParser {
    private val line = StringBuilder()
    fun feed(bytes: ByteArray, count: Int = bytes.size): List<String> {
        require(count in 0..bytes.size)
        val result = mutableListOf<String>()
        for (i in 0 until count) {
            val c = bytes[i].toInt() and 255
            if (c == 10) {
                val text = line.toString().removeSuffix("\r")
                require(!text.contains('\r')) { "Invalid CR in response" }
                line.setLength(0)
                if (text.isNotEmpty()) result += text
            } else {
                require(c == 13 || c in 32..126) { "Non-ASCII response" }
                require(line.length < 128) { "Response exceeds 128 bytes" }
                line.append(c.toChar())
            }
        }
        return result
    }
    val hasPartial: Boolean get() = line.isNotEmpty()
}
