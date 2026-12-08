package dev.mibot.core.brain

import kotlin.test.*

/**
 * OpenAI 兼容 Base URL 归一化。六条用例对应任务书里列出的输入形态：
 * `https://x/v1`、`https://x/v1/`、`https://x`、`https://x/chat/completions`、
 * `http://ip:port`、`ftp://` 拒绝。
 */
class CloudEndpointTest {

    private fun ok(raw: String): CloudEndpoint.Normalized.Ok =
        CloudEndpoint.normalize(raw) as CloudEndpoint.Normalized.Ok

    @Test fun `base with v1 keeps its path and appends completions once`() {
        val n = ok("https://api.example.com/v1")
        assertEquals("https://api.example.com/v1", n.baseUrl)
        assertEquals("https://api.example.com/v1/chat/completions", n.chatUrl)
    }

    @Test fun `trailing slash is dropped`() {
        val n = ok("https://api.example.com/v1/")
        assertEquals("https://api.example.com/v1", n.baseUrl)
        assertEquals("https://api.example.com/v1/chat/completions", n.chatUrl)
    }

    @Test fun `bare host is accepted and only gets the fixed path`() {
        val n = ok("https://api.example.com")
        assertEquals("https://api.example.com", n.baseUrl)
        assertEquals("https://api.example.com/chat/completions", n.chatUrl)
    }

    @Test fun `full completions url is folded back to its base`() {
        val n = ok("https://api.example.com/chat/completions")
        assertEquals("https://api.example.com", n.baseUrl)
        assertEquals("https://api.example.com/chat/completions", n.chatUrl)
        // 也接受带 /v1 的完整地址，不会拼成 /v1/chat/completions/chat/completions。
        assertEquals("https://api.example.com/v1/chat/completions",
            ok("https://api.example.com/v1/chat/completions/").chatUrl)
    }

    @Test fun `plain http with a port is accepted`() {
        val n = ok("http://10.0.0.5:8080")
        assertEquals("http://10.0.0.5:8080", n.baseUrl)
        assertEquals("http://10.0.0.5:8080/chat/completions", n.chatUrl)
    }

    @Test fun `non http schemes and empty hosts are refused`() {
        assertTrue(CloudEndpoint.normalize("ftp://10.0.0.5:8080") is CloudEndpoint.Normalized.Invalid)
        assertTrue(CloudEndpoint.normalize("ws://x/v1") is CloudEndpoint.Normalized.Invalid)
        assertEquals("EMPTY_URL", (CloudEndpoint.normalize("   ") as CloudEndpoint.Normalized.Invalid).reason)
        assertEquals("MALFORMED_URL", (CloudEndpoint.normalize("not a url") as CloudEndpoint.Normalized.Invalid).reason)
    }

    @Test fun `any well formed model id is accepted, bad ones refused`() {
        assertTrue(CloudEndpoint.isValidModel("vendor-x-1"))
        assertTrue(CloudEndpoint.isValidModel("gpt-5.6-terra"))
        assertFalse(CloudEndpoint.isValidModel(""))
        assertFalse(CloudEndpoint.isValidModel("bad\u0000model"))
        assertFalse(CloudEndpoint.isValidModel("x".repeat(CloudEndpoint.MAX_MODEL_LENGTH + 1)))
    }

    @Test fun `key masking never reveals the full secret`() {
        assertNull(CloudEndpoint.maskKey(null))
        assertNull(CloudEndpoint.maskKey("   "))
        assertEquals("***", CloudEndpoint.maskKey("short"))
        assertEquals("sk-***1234", CloudEndpoint.maskKey("sk-abcdefghijkl1234"))
    }
}
