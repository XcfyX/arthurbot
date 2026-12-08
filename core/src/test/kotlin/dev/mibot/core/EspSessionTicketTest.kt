package dev.mibot.core

import dev.mibot.core.body.EspSessionTicket
import java.io.ByteArrayInputStream
import org.junit.Assert.*
import org.junit.Test

class EspSessionTicketTest {
    @Test fun validTicketAndSplitReadsPreserveExactBytes() {
        val ticket = "0123456789abcdefABCDEF0123456789"
        val stream = object : ByteArrayInputStream(ticket.toByteArray()) {
            override fun read(bytes: ByteArray, offset: Int, length: Int): Int = super.read(bytes, offset, minOf(length, 1))
        }
        assertEquals(ticket, EspSessionTicket.read(stream))
    }
    @Test fun malformedAndOversizedRepliesFailWithOnly33BytesConsumed() {
        for (text in listOf("", "a".repeat(31), "a".repeat(33), "x".repeat(32)))
            assertTrue(runCatching { EspSessionTicket.read(ByteArrayInputStream(text.toByteArray())) }.isFailure)
        val huge = ByteArrayInputStream(ByteArray(1_000_000) { 'a'.code.toByte() })
        assertTrue(runCatching { EspSessionTicket.read(huge) }.isFailure)
        assertEquals(1_000_000 - 33, huge.available())
    }
}
