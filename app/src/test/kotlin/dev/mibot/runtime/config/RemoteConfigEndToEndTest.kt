package dev.mibot.runtime.config

import com.google.gson.JsonParser
import dev.mibot.host.HostBridge
import dev.mibot.host.HostIdentity
import dev.mibot.host.HostServer
import dev.mibot.host.PairingStore
import dev.mibot.host.protocol.AckStatus
import dev.mibot.host.protocol.CommandOutcome
import dev.mibot.host.protocol.DriverTelemetry
import dev.mibot.host.protocol.HostCommand
import dev.mibot.host.protocol.HostEventView
import dev.mibot.host.protocol.TelemetryFrame
import dev.mibot.host.remoteconfig.CloudProbeJson
import dev.mibot.host.remoteconfig.ConfigGroup
import dev.mibot.host.remoteconfig.ConfigUpdateResult
import dev.mibot.host.remoteconfig.GimbalJson
import dev.mibot.host.remoteconfig.NetworkFace
import dev.mibot.host.remoteconfig.RemoteConfigApi
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * 真实服务 + 真实页面资产 + 真实设置清单的端到端契约测试。
 *
 * 这里用的是 [SettingsCatalog] 的真实四组描述符、仓库里由运营配网页同事提供的
 * `assets/remote-config/index.html`，以及真正绑定端口的 [HostServer]（配置页与控制面同一监听）；
 * 因此"页面能不能渲染、保存后能不能读回"不是靠手工断言描述符，而是走完整 HTTP 往返。
 */
class RemoteConfigEndToEndTest {

    /** 这些用例只关心配置路由；控制面桥接不存在机器人时给出一份空的未知遥测。 */
    private class TestBridge : HostBridge {
        override fun nowMs(): Long = 1_000
        override fun identity(): HostIdentity = HostIdentity("test", "UNKNOWN", 1_000)
        override fun telemetry(): TelemetryFrame =
            TelemetryFrame.unknown(0, DriverTelemetry(false, null, null, 0, 120, 600, 300))
        override fun recentEvents(limit: Int): List<HostEventView> = emptyList()
        override fun execute(command: HostCommand, respond: (CommandOutcome) -> Unit) {
            respond(CommandOutcome(AckStatus.DONE, "test"))
        }
    }

    /** 设置层替身：与 App 一样先校验再写快照，因此"改完立刻可读"在测试里是真的。 */
    private class CatalogApi(var snapshot: SettingsSnapshot) : RemoteConfigApi {
        var html: String? = null
        var secret: String? = "sk-e2e-plaintext-0123456789"
        var recenters = 0
        var zeros = 0
        var lastErrors: List<String> = emptyList()

        override fun readConfig(): List<ConfigGroup> = SettingsCatalog.groups(
            snapshot.copy(
                cloudKeyMasked = secret?.let { dev.mibot.core.brain.CloudEndpoint.maskKey(it) },
                cloudKeyPresent = secret != null,
            )
        )

        override fun applyUpdates(updates: Map<String, String>): ConfigUpdateResult {
            val applied = mutableListOf<String>()
            updates.forEach { (key, value) ->
                if (key in SettingsCatalog.SECRET_KEYS) {
                    if (value.isNotBlank()) { secret = value; applied += key }
                } else {
                    val one = SettingsCatalog.apply(snapshot, mapOf(key to value))
                    lastErrors = lastErrors + one.errors
                    if (one.changed.isNotEmpty()) { snapshot = one.snapshot; applied += key }
                }
            }
            return ConfigUpdateResult(ok = lastErrors.isEmpty(), changed = applied)
        }

        override fun testCloud(): CloudProbeJson = CloudProbeJson(true, 200, 9, "连接成功（HTTP 200）")
        override fun gimbalRecenter(): GimbalJson { recenters++; return GimbalJson(true, 0.0, "已回中") }
        override fun gimbalZero(): GimbalJson { zeros++; return GimbalJson(true, 0.0, "已设为零点") }
        override fun html(): String? = html
        override fun networkFaces(): List<NetworkFace> = emptyList()
    }

    private lateinit var server: HostServer

    @After
    fun tearDown() {
        if (::server.isInitialized) server.close()
    }

    private fun start(api: RemoteConfigApi): Pair<HostServer, Int> {
        // Port 0 lets the OS pick a free port; the merged listener serves both route families.
        server = HostServer(
            TestBridge(), PairingStore(now = { 1_000 }),
            port = 0, bindAddress = "127.0.0.1", configApi = api,
        )
        server.start()
        requireNotNull(server.openConfigPage()) { "配置页会话必须能在合并后的监听上开启" }
        return server to server.boundPort
    }

    private fun call(port: Int, method: String, path: String, token: String?, body: String? = null): Pair<Int, String> {
        val conn = (URL("http://127.0.0.1:$port$path").openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 3_000
            readTimeout = 10_000
            if (token != null) setRequestProperty("X-Token", token)
            if (body != null) {
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
            }
        }
        if (body != null) conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
        val code = conn.responseCode
        val stream = if (code in 200..299) conn.inputStream else conn.errorStream
        val text = stream?.use { it.readBytes().toString(Charsets.UTF_8) }.orEmpty()
        conn.disconnect()
        return code to text
    }

    private fun pageAsset(): File {
        var dir: File? = File(System.getProperty("user.dir"))
        while (dir != null && !File(dir, "settings.gradle.kts").isFile) dir = dir.parentFile
        val root = dir ?: error("找不到仓库根目录（settings.gradle.kts）")
        return File(root, "app/src/main/assets/remote-config/index.html").also {
            assertTrue("配网页资产缺失：$it", it.isFile)
        }
    }

    @Test
    fun `the page served over http is the real asset, not a placeholder`() {
        val asset = pageAsset()
        val api = CatalogApi(SettingsSnapshot()).apply { html = asset.readText(Charsets.UTF_8) }
        val (s, port) = start(api)
        val (code, body) = call(port, "GET", "/", s.configToken())
        assertEquals(200, code)
        assertEquals(asset.readText(Charsets.UTF_8), body)
        assertTrue(body.length > 30_000)
        assertTrue("页面必须有保存按钮文案", body.contains("保存并生效"))
        assertTrue("页面必须有令牌失效文案", body.contains("令牌失效"))
        assertFalse("配网页必须是离线单文件，不能有外链", body.contains("https://"))
    }

    @Test
    fun `GET api config over http returns the four real groups with all seven field types`() {
        val api = CatalogApi(SettingsSnapshot()).apply { html = pageAsset().readText(Charsets.UTF_8) }
        val (s, port) = start(api)
        val (code, body) = call(port, "GET", "/api/config", s.configToken())
        assertEquals(200, code)
        val root = JsonParser.parseString(body).asJsonObject
        val groups = root.getAsJsonArray("groups").map { it.asJsonObject }
        val titles = groups.map { it.get("title").asString }
        assertEquals(
            listOf("大脑与云端模型", "本地模型参数", "飞利浦 BLE 云台", "自主调度与调试"),
            titles.take(4),
        )
        val fields = groups.flatMap { it.getAsJsonArray("fields").map { f -> f.asJsonObject } }
        assertEquals(
            "七种字段类型必须齐全",
            setOf("text", "password", "number", "select", "toggle", "readonly", "action"),
            fields.map { it.get("type").asString }.toSet(),
        )
        // 秘密字段只给指纹：value 为空，明文不出现在任何应答里。
        val key = fields.first { it.get("key").asString == SettingsCatalog.KEY_CLOUD_API_KEY }
        assertEquals("", key.get("value").asString)
        assertTrue(key.get("secret").asBoolean)
        assertEquals("sk-***6789", key.get("maskedValue").asString)
        assertFalse(body.contains("sk-e2e-plaintext-0123456789"))
        // 开关是 JSON 布尔，不是字符串 "false"（页面按 Boolean(value) 渲染）。
        val toggle = fields.first { it.get("key").asString == SettingsCatalog.KEY_CLOUD_FALLBACK }
        assertTrue(toggle.get("value").isJsonPrimitive && toggle.get("value").asJsonPrimitive.isBoolean)
        // 数字是 JSON number。
        val timeout = fields.first { it.get("key").asString == SettingsCatalog.KEY_CLOUD_TIMEOUT }
        assertTrue(timeout.get("value").asJsonPrimitive.isNumber)
        // action 条目带端点，页面据此渲染云台两个按钮。
        val recenter = fields.first { it.get("key").asString == "gimbal.recenter" }
        val actions = recenter.getAsJsonArray("actions").map { it.asJsonObject }
        assertEquals("/api/gimbal/recenter", actions.single().get("endpoint").asString)
        assertEquals("POST", actions.single().get("method").asString)
    }

    @Test
    fun `missing and wrong tokens are both 401 over http, on GET and POST`() {
        val (s, port) = start(CatalogApi(SettingsSnapshot()))
        assertEquals(401, call(port, "GET", "/api/config", null).first)
        assertEquals(401, call(port, "GET", "/api/config", "wrong-token").first)
        assertEquals(401, call(port, "POST", "/api/config", null, """{"updates":{}}""").first)
        assertEquals(401, call(port, "POST", "/api/config", "wrong-token", """{"updates":{}}""").first)
        // 无 Token 连页面都拿不到，避免页面裸奔。
        assertEquals(401, call(port, "POST", "/api/test-cloud", null).first)
        assertTrue(s.configToken()!!.length in 16..24)
    }

    @Test
    fun `a saved value is readable on the next GET without any restart`() {
        val api = CatalogApi(SettingsSnapshot())
        val (s, port) = start(api)
        // 页面只提交脏字段；这里同时提交数字、布尔和文本三类，模拟真实改动。
        val save = call(
            port, "POST", "/api/config", s.configToken(),
            """{"updates":{"cloud.model":"gpt-6-terra","cloud.timeoutSeconds":30,"cloud.fallback":false,"gimbal.channel":"MEDIUM"}}""",
        )
        assertEquals(200, save.first)
        val ack = JsonParser.parseString(save.second).asJsonObject
        assertTrue(ack.get("ok").asBoolean)
        assertEquals(
            listOf("cloud.model", "cloud.timeoutSeconds", "cloud.fallback", "gimbal.channel"),
            ack.getAsJsonArray("changed").map { it.asString },
        )

        val reread = JsonParser.parseString(call(port, "GET", "/api/config", s.configToken()).second).asJsonObject
        val fields = reread.getAsJsonArray("groups").flatMap {
            it.asJsonObject.getAsJsonArray("fields").map { f -> f.asJsonObject }
        }.associateBy { it.get("key").asString }
        assertEquals("gpt-6-terra", fields.getValue("cloud.model").get("value").asString)
        assertEquals(30.0, fields.getValue("cloud.timeoutSeconds").get("value").asDouble, 0.0)
        assertFalse(fields.getValue("cloud.fallback").get("value").asBoolean)
        assertEquals("MEDIUM", fields.getValue("gimbal.channel").get("value").asString)
        // 保存的就是内存里那份运行时快照：没有重启、没有第二份状态。
        assertEquals("gpt-6-terra", api.snapshot.cloudModel)
        assertEquals(30, api.snapshot.cloudTimeoutSeconds)
        assertEquals(false, api.snapshot.cloudFallback)
        assertEquals("MEDIUM", api.snapshot.gimbalChannel)
    }

    @Test
    fun `a secret posted over http is stored and only the new fingerprint comes back`() {
        val api = CatalogApi(SettingsSnapshot())
        val (s, port) = start(api)
        val save = call(port, "POST", "/api/config", s.configToken(),
            """{"updates":{"cloud.apiKey":"sk-brand-new-key-9999"}}""")
        assertEquals(200, save.first)
        assertFalse("应答里不能出现新密钥明文", save.second.contains("sk-brand-new-key-9999"))
        val reread = call(port, "GET", "/api/config", s.configToken()).second
        val key = JsonParser.parseString(reread).asJsonObject.getAsJsonArray("groups")
            .flatMap { it.asJsonObject.getAsJsonArray("fields").map { f -> f.asJsonObject } }
            .first { it.get("key").asString == SettingsCatalog.KEY_CLOUD_API_KEY }
        assertEquals("sk-***9999", key.get("maskedValue").asString)
        assertFalse(reread.contains("sk-brand-new-key-9999"))
        // 空值不覆盖：保持上一把钥匙。
        call(port, "POST", "/api/config", s.configToken(), """{"updates":{"cloud.apiKey":""}}""")
        assertEquals("sk-brand-new-key-9999", api.secret)
    }

    @Test
    fun `the gimbal action endpoints are routed through the api, not the config writer`() {
        val api = CatalogApi(SettingsSnapshot())
        val (s, port) = start(api)
        val recenter = JsonParser.parseString(call(port, "POST", "/api/gimbal/recenter", s.configToken()).second).asJsonObject
        val zero = JsonParser.parseString(call(port, "POST", "/api/gimbal/zero", s.configToken()).second).asJsonObject
        assertEquals(1, api.recenters)
        assertEquals(1, api.zeros)
        assertTrue(recenter.get("ok").asBoolean)
        assertEquals(0.0, zero.get("yawDeg").asDouble, 0.0)
        assertEquals(SettingsSnapshot(), api.snapshot) // 快捷动作绝不写设置
    }
}
