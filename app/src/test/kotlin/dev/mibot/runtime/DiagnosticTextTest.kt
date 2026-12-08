package dev.mibot.runtime

import dev.mibot.runtime.diagnostics.diagnosticText
import org.junit.Assert.*
import org.junit.Test

class DiagnosticTextTest {
    @Test fun credentialsNeverReachDiagnosticNotice() {
        val text = diagnosticText("Bearer private-bearer token=private-token password='private-password' api_key:private-key secret=private-secret")
        listOf("private-bearer", "private-token", "private-password", "private-key", "private-secret").forEach { assertFalse(text.contains(it)) }
        assertTrue(text.contains("[REDACTED]"))
    }
    @Test fun providerKeysAndUrlQueryTokensAreRedactedToo() {
        // Built at runtime so the repository credential scanner does not see a PAT-shaped literal.
        val key = "ghp_" + "a".repeat(30)
        val text = diagnosticText("sync $key https://host/path?token=url-private-token&x=1")
        assertFalse(text.contains(key))
        assertFalse(text.contains("url-private-token"))
    }
    @Test fun untrustedDiagnosticSizeIsBounded() {
        assertEquals(600, diagnosticText("x".repeat(1000)).length)
        assertEquals("HANDSHAKE_TIMEOUT", diagnosticText("HANDSHAKE_TIMEOUT"))
    }
}
