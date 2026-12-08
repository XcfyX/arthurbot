package dev.mibot.core.security

import kotlin.test.*

class RedactionTest {
    private val secrets = listOf(
        // Built at runtime so the repository credential scanner does not see a PAT-shaped literal.
        "ghp_" + "a".repeat(30),
        "github_pat_" + "b".repeat(20) + "_" + "c".repeat(20),
        "sk-live-" + "d".repeat(24),
    )

    @Test fun `bearer header value never survives`() {
        val text = Redaction.text("GET /api Authorization: Bearer abcdef0123456789abcdef")
        assertFalse(text.contains("abcdef0123456789abcdef"), text)
        assertTrue(text.contains("Bearer [REDACTED]"), text)
    }

    @Test fun `assignment and query forms are redacted`() {
        val text = Redaction.text("token=private-token api_key:private-key password='private-password' " +
            "https://host/path?token=query-secret&x=1")
        for (secret in listOf("private-token", "private-key", "private-password", "query-secret")) {
            assertFalse(text.contains(secret), "$secret leaked: $text")
        }
    }

    @Test fun `quoted JSON assignment keys keep their shape but lose the value`() {
        val text = Redaction.text("""{"token":"abc123456","apiKey":"key-value-123456"}""")
        assertFalse(text.contains("abc123456"), text)
        assertFalse(text.contains("key-value-123456"), text)
        assertTrue(text.contains("\"token\":\"[REDACTED]\""), text)
        assertTrue(text.contains("\"apiKey\":\"[REDACTED]\""), text)
    }

    @Test fun `basic auth, URL userinfo and secret apikey queries are redacted`() {
        val text = Redaction.text(
            "Authorization: Basic dXNlcjpwYXNzd29yZA== " +
                "https://user:url-password@host/path?secret=query-secret&apikey=query-api-key&key=query-key",
        )
        for (secret in listOf("dXNlcjpwYXNzd29yZA", "url-password", "query-secret", "query-api-key", "query-key")) {
            assertFalse(text.contains(secret), "$secret leaked: $text")
        }
        assertTrue(text.contains("user:[REDACTED]@host"), text)
    }

    @Test fun `proxy authorization and cookie headers only reveal fingerprints`() {
        val rendered = Redaction.headers(
            mapOf(
                "Proxy-Authorization" to "Basic abcdefghijklmnop",
                "Cookie" to "session=abcdefghijklmnopqrstuvwxyz",
                "Set-Cookie" to "sid=abcdefghijklmnopqrstuvwxyz",
            ),
        )
        assertFalse(rendered.contains("abcdefghijklmnop"), rendered)
        assertFalse(rendered.contains("abcdefghijklmnopqrstuvwxyz"), rendered)
    }

    @Test fun `provider key formats are removed even without a label`() {
        for (secret in secrets) {
            assertFalse(Redaction.text("failure $secret while parsing").contains(secret))
        }
    }

    @Test fun `mask never contains the full secret`() {
        for (secret in secrets) {
            val masked = Redaction.mask(secret)
            assertFalse(masked.contains(secret), masked)
            assertFalse(masked.contains(secret.take(3)), "a token fragment leaked: $masked")
            assertTrue(masked.contains("***"), masked)
        }
        assertEquals("***", Redaction.mask("short"))
        assertEquals("", Redaction.mask(null))
    }

    @Test fun `headers only reveal fingerprints for credential names`() {
        val rendered = Redaction.headers(
            mapOf("Authorization" to "Bearer abcdefghijklmnop", "X-Api-Key" to "sk-the-secret", "Accept" to "application/json"),
        )
        assertFalse(rendered.contains("abcdefghijklmnop"), rendered)
        assertFalse(rendered.contains("sk-the-secret"), rendered)
        assertTrue(rendered.contains("Accept=application/json"), rendered)
    }
}
