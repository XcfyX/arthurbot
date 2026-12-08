package dev.mibot.host.remoteconfig

import dev.mibot.host.FakeBridge
import dev.mibot.host.HostServer
import dev.mibot.host.PairingStore
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * 真实套接字 + 仓库里真实的配网页资产。
 *
 * 配网页与控制面现在共用一个 [HostServer] 监听；这一条补上"浏览器真的连上来"的那一段：
 * 绑定端口、收发 HTTP、页面字节与仓库里的 index.html 完全一致，未授权请求拿到 401。
 */
class RemoteConfigAssetTest {

    private class Api(var page: String?) : RemoteConfigApi {
        override fun readConfig(): List<ConfigGroup> = listOf(
            ConfigGroup("brain", "大脑与云端模型", listOf(
                ConfigField("cloud.model", "模型 ID", "text", "gpt-6-terra"),
            ))
        )
        override fun applyUpdates(updates: Map<String, String>) = ConfigUpdateResult(true, updates.keys.toList())
        override fun testCloud() = CloudProbeJson(true, 200, 5, "ok")
        override fun gimbalRecenter() = GimbalJson(true, 0.0, "已回中")
        override fun gimbalZero() = GimbalJson(true, 0.0, "已设为零点")
        override fun html(): String? = page
        override fun networkFaces(): List<NetworkFace> = emptyList()
    }

    private fun pageAsset(): File {
        var dir: File? = File(System.getProperty("user.dir"))
        while (dir != null && !File(dir, "settings.gradle.kts").isFile) dir = dir.parentFile
        val root = dir ?: error("找不到仓库根目录（settings.gradle.kts）")
        return File(root, "app/src/main/assets/remote-config/index.html").also {
            assertTrue(it.isFile, "配网页资产缺失：$it")
        }
    }

    private fun call(port: Int, path: String, token: String?): Pair<Int, String> {
        val conn = (URL("http://127.0.0.1:$port$path").openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 3_000
            readTimeout = 10_000
            if (token != null) setRequestProperty("X-Token", token)
        }
        val code = conn.responseCode
        val stream = if (code in 200..299) conn.inputStream else conn.errorStream
        val body = stream?.use { it.readBytes().toString(Charsets.UTF_8) }.orEmpty()
        conn.disconnect()
        return code to body
    }

    private fun merged(api: RemoteConfigApi): HostServer =
        HostServer(
            FakeBridge(),
            PairingStore(now = { 1_000 }),
            port = 0,
            bindAddress = "127.0.0.1",
            configApi = api,
        )

    @Test
    fun `the shipped page is a single offline file`() {
        val text = pageAsset().readText(Charsets.UTF_8)
        assertTrue(text.length > 30_000, "页面 ${text.length} 字节，疑似不是完整版本")
        assertTrue(text.contains("保存并生效"))
        assertTrue(text.contains("令牌失效"))
        assertFalse(text.contains("?token="), "the page must not build token query URLs")
        assertFalse(text.contains("X-Token"), "the page uses the HttpOnly session cookie, not a header it must hold")
        assertTrue(text.contains("/api/session"), "the page exchanges its URL fragment for a session cookie")
        assertFalse(text.contains("https://"), "页面不得引用任何外链")
        assertFalse(text.contains("http://"), "页面不得引用任何外链")
    }

    @Test
    fun `the real asset is served byte for byte over a real socket`() {
        val asset = pageAsset().readText(Charsets.UTF_8)
        val server = merged(Api(asset))
        try {
            server.start()
            val token = assertNotNull(server.openConfigPage(), "合并后的监听上必须能开启页面会话")
            val (code, body) = call(server.boundPort, "/", token)
            assertEquals(200, code)
            assertEquals(asset, body)
        } finally {
            server.close()
        }
    }

    @Test
    fun `an unauthenticated api call over a real socket is 401`() {
        val server = merged(Api(pageAsset().readText(Charsets.UTF_8)))
        try {
            server.start()
            val token = assertNotNull(server.openConfigPage())
            assertEquals(401, call(server.boundPort, "/api/config", null).first)
            assertEquals(401, call(server.boundPort, "/api/config", "not-the-token").first)
            assertEquals(200, call(server.boundPort, "/api/config", token).first)
        } finally {
            server.close()
        }
    }
}
