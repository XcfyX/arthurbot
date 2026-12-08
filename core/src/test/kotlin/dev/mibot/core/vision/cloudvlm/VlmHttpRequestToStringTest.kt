package dev.mibot.core.vision.cloudvlm

import kotlin.test.*

class VlmHttpRequestToStringTest {
    @Test fun `request toString redacts url userinfo, query credentials and headers`() {
        val request = VlmHttpRequest(
            url = "https://user:url-password@vlm.example.com/v1?apikey=query-api-key&token=query-token",
            headers = mapOf(
                "Authorization" to "Bearer bearer-secret",
                "Cookie" to "session=cookie-secret-value",
            ),
            bodyJson = """{"prompt":"hello"}""",
        )
        val rendered = request.toString()
        for (secret in listOf("url-password", "query-api-key", "query-token", "bearer-secret", "cookie-secret-value")) {
            assertFalse(rendered.contains(secret), "$secret leaked: $rendered")
        }
        assertTrue(rendered.contains("[REDACTED]"), rendered)
    }
}
