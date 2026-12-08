package dev.mibot.core.body

import java.io.InputStream

/** Read at most one byte beyond the 32-byte ticket; an HTTP error page cannot allocate unbounded memory. */
object EspSessionTicket {
    fun read(input: InputStream): String {
        val bytes = ByteArray(33)
        var size = 0
        while (size < bytes.size) {
            val n = input.read(bytes, size, bytes.size - size)
            if (n < 0) break
            check(n > 0) { "INVALID_TICKET" }
            size += n
        }
        val ticket = String(bytes, 0, size, Charsets.US_ASCII)
        require(ticket.matches(Regex("[0-9a-fA-F]{32}"))) { "INVALID_TICKET" }
        return ticket
    }
}
