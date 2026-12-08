package dev.mibot.host.remoteconfig

import com.google.gson.JsonParser
import dev.mibot.host.http.HttpRequest
import java.security.SecureRandom
import kotlin.test.*

/**
 * 配网页协议：Token 鉴权、字段脱敏、配置读写、云台快捷动作路由、地址选路。
 *
 * 这些用例直接调用 [RemoteConfigRoutes.handle]，不绑定真实套接字，因此不需要网络或 Android。
 * 监听与端口属于 [dev.mibot.host.HostServer]；同一端口的合并可达性由 `HostServerTest` 覆盖。
 */
class RemoteConfigRoutesTest {

    private class FakeApi(
        var groups: List<ConfigGroup> = listOf(
            ConfigGroup("brain", "大脑与云端模型", listOf(
                ConfigField("cloud.baseUrl", "Base URL", "text", "https://api.example.com/v1"),
                ConfigField("cloud.apiKey", "API Key", "text", "",
                    secret = true, maskedValue = "sk-***1234", hasValue = true),
            ))
        ),
    ) : RemoteConfigApi {
        var applied: Map<String, String>? = null
        var changed: List<String> = emptyList()
        var recentered = 0
        var zeroed = 0
        var probeCalls = 0
        var probe = CloudProbeJson(true, 200, 12, "连接成功（HTTP 200）")
        var faces: List<NetworkFace> = emptyList()
        var page: String? = "<html><body>fake</body></html>"

        override fun readConfig(): List<ConfigGroup> = groups
        override fun applyUpdates(updates: Map<String, String>): ConfigUpdateResult {
            applied = updates
            return ConfigUpdateResult(true, changed)
        }
        override fun testCloud(): CloudProbeJson {
            probeCalls++
            return probe
        }
        override fun gimbalRecenter(): GimbalJson { recentered++; return GimbalJson(true, 0.0, "已回中") }
        override fun gimbalZero(): GimbalJson { zeroed++; return GimbalJson(true, 0.0, "已设为零点") }
        override fun html(): String? = page
        override fun networkFaces(): List<NetworkFace> = faces
    }

    /** 开启一个页面会话；端口只用于 urlFor，协议行为不依赖真实套接字。 */
    private fun routes(api: RemoteConfigApi): RemoteConfigRoutes =
        RemoteConfigRoutes(api).apply { open(PAGE_PORT) }

    private fun request(method: String, path: String, token: String?, body: String = ""): HttpRequest {
        // The page session travels in a header, never in the request URL.
        val headers: Map<String, String> = if (token == null) emptyMap() else mapOf("x-token" to token)
        return HttpRequest(method, path, path, emptyMap(), headers, body.toByteArray(Charsets.UTF_8))
    }

    /**
     * The route table alone is not the contract the console sees: HostServer's HTTP parser, header
     * extraction, route merge and response writer sit in front of it. Drive the same operations over
     * a real loopback socket so a mismatch in that layer cannot stay green.
     */
    @Test
    fun `the contract is served over the production HTTP listener`() {
        val api = FakeApi().apply { page = "<html><body>real page</body></html>" }
        val server = dev.mibot.host.HostServer(
            dev.mibot.host.FakeBridge(), dev.mibot.host.PairingStore(now = { 1_000 }),
            port = 0, bindAddress = "127.0.0.1", configApi = api,
        )
        fun call(method: String, path: String, token: String?, body: String? = null): Pair<Int, String> {
            val conn = (java.net.URL("http://127.0.0.1:${server.boundPort}$path")
                .openConnection() as java.net.HttpURLConnection).apply {
                requestMethod = method
                connectTimeout = 2_000; readTimeout = 5_000
                if (token != null) setRequestProperty("X-Token", token)
                if (body != null) {
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json; charset=utf-8")
                }
            }
            body?.let { conn.outputStream.use { out -> out.write(it.toByteArray(Charsets.UTF_8)) } }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.use { it.readBytes().toString(Charsets.UTF_8) }.orEmpty()
            conn.disconnect()
            return code to text
        }
        try {
            server.start()
            assertNotNull(server.openConfigPage(), "the page session must open on the merged listener")
            val token = requireNotNull(server.configToken())
            // Auth is enforced by the real listener, not by calling handle() with a hand-built request.
            assertEquals(401, call("GET", "/api/config", null).first)
            assertEquals(401, call("GET", "/api/config", "wrong-token").first)
            val page = call("GET", "/", token)
            assertEquals(200, page.first)
            assertEquals(api.page, page.second)
            val config = call("GET", "/api/config", token)
            assertEquals(200, config.first)
            assertTrue(config.second.contains("cloud.baseUrl"), config.second)
            val save = call("POST", "/api/config", token,
                """{"updates":{"cloud.baseUrl":"https://api.example.com/v1"}}""")
            assertEquals(200, save.first)
            assertEquals(mapOf("cloud.baseUrl" to "https://api.example.com/v1"), api.applied)
            // A token cannot be smuggled in the query string either.
            assertEquals(401, call("GET", "/api/config?x-token=$token", null).first)
        } finally { server.close() }
    }

    @Test
    fun `missing token on GET is 401 and identical to a wrong token`() {
        val api = FakeApi()
        val s = routes(api)
        val missing = s.handle(request("GET", "/api/config", null))
        val wrong = s.handle(request("GET", "/api/config", "wrong-token-value"))
        assertEquals(401, missing.status)
        assertEquals(401, wrong.status)
        // 两种失败的应答完全一致：状态码、正文、内容类型都不区分。
        assertEquals(String(missing.body), String(wrong.body))
        assertEquals(missing.contentType, wrong.contentType)
    }

    @Test
    fun `missing and wrong token on POST are 401 too`() {
        val api = FakeApi()
        val s = routes(api)
        for (candidate in listOf(null, "nope")) {
            val response = s.handle(request("POST", "/api/config", candidate, """{"updates":{"cloud.baseUrl":"x"}}"""))
            assertEquals(401, response.status)
        }
        assertNull(api.applied, "401 must never reach the settings writer")
    }

    @Test
    fun `authorized GET returns groups and never a plaintext secret`() {
        val api = FakeApi()
        val s = routes(api)
        val response = s.handle(request("GET", "/api/config", s.token))
        assertEquals(200, response.status)
        val root = JsonParser.parseString(String(response.body)).asJsonObject
        val group = root.getAsJsonArray("groups").first().asJsonObject
        assertEquals("brain", group.get("id").asString)
        val fields = group.getAsJsonArray("fields")
        val key = fields.map { it.asJsonObject }.first { it.get("key").asString == "cloud.apiKey" }
        assertEquals("", key.get("value").asString)
        assertEquals(true, key.get("secret").asBoolean)
        assertEquals("sk-***1234", key.get("maskedValue").asString)
        assertEquals(true, key.get("hasValue").asBoolean)
        assertFalse(String(response.body).contains("sk-abcdefghijkl1234"))
    }

    @Test
    fun `authorized POST passes updates through and echoes changed keys`() {
        val api = FakeApi().apply { changed = listOf("cloud.baseUrl") }
        val s = routes(api)
        val response = s.handle(request("POST", "/api/config", s.token, """{"updates":{"cloud.baseUrl":"https://x/v1"}}"""))
        assertEquals(200, response.status)
        val root = JsonParser.parseString(String(response.body)).asJsonObject
        assertTrue(root.get("ok").asBoolean)
        assertEquals("cloud.baseUrl", root.getAsJsonArray("changed").first().asString)
        assertEquals(mapOf("cloud.baseUrl" to "https://x/v1"), api.applied)
    }

    @Test
    fun `numbers and booleans posted by the page are normalized, never quoted`() {
        // 配网页对 number 字段发 JSON 数字、对 toggle 发 JSON 布尔；
        // 设置层要的是字符串，但 `true` 不能变成带引号的 "\"true\"`。
        val api = FakeApi().apply { changed = listOf("cloud.timeoutSeconds", "cloud.fallback") }
        val s = routes(api)
        val response = s.handle(request("POST", "/api/config", s.token,
            """{"updates":{"cloud.timeoutSeconds":30,"cloud.fallback":false}}""" ))
        assertEquals(200, response.status)
        assertEquals(mapOf("cloud.timeoutSeconds" to "30", "cloud.fallback" to "false"), api.applied)
    }

    @Test
    fun `toggle and number values are json primitives, action rows carry their endpoint`() {
        val groups = listOf(
            ConfigGroup("brain", "大脑与云端模型", listOf(
                ConfigField("cloud.fallback", "云端失败回退本地", "toggle", "false"),
                ConfigField("cloud.timeoutSeconds", "请求超时（秒）", "number", "10"),
            )),
            ConfigGroup("gimbal", "飞利浦 BLE 云台", listOf(
                ConfigField("gimbal.recenter", "云台回中", "action", "",
                    actions = listOf(ConfigAction("recenter", "云台回中", "/api/gimbal/recenter")),
                    help = "下发一次回到估算 0° 的动作"),
            )),
        )
        val api = FakeApi().apply { this.groups = groups }
        val s = routes(api)
        val body = String(s.handle(request("GET", "/api/config", s.token)).body)
        // 若把 false 写成字符串 "false"，页面的 Boolean("false") = true，开关会显示反了。
        assertFalse(body.contains("\"value\":\"false\""), "字符串 false 会让页面把开关显示成开启")
        assertFalse(body.contains("\"value\":\"true\""), "字符串 true 同样不合契约")
        assertTrue(body.contains("\"value\":false"), "value 必须是 JSON 布尔")
        assertTrue(body.contains("\"value\":10"), "number 必须是 JSON 数字")
        val root = JsonParser.parseString(body).asJsonObject
        val action = root.getAsJsonArray("groups").last().asJsonObject
            .getAsJsonArray("fields").first().asJsonObject
        assertEquals("action", action.get("type").asString)
        val entry = action.getAsJsonArray("actions").first().asJsonObject
        assertEquals("recenter", entry.get("key").asString)
        assertEquals("云台回中", entry.get("label").asString)
        assertEquals("/api/gimbal/recenter", entry.get("endpoint").asString)
        assertEquals("POST", entry.get("method").asString)
    }

    @Test
    fun `recenter and zero hit the gimbal api, not the config writer`() {
        val api = FakeApi()
        val s = routes(api)
        val recenter = JsonParser.parseString(String(s.handle(request("POST", "/api/gimbal/recenter", s.token)).body)).asJsonObject
        val zero = JsonParser.parseString(String(s.handle(request("POST", "/api/gimbal/zero", s.token)).body)).asJsonObject
        assertEquals(1, api.recentered)
        assertEquals(1, api.zeroed)
        assertNull(api.applied)
        assertEquals(0.0, recenter.get("yawDeg").asDouble)
        assertEquals(0.0, zero.get("yawDeg").asDouble)
    }

    @Test
    fun `test-cloud reports its status code and a probe that never connected as null`() {
        val api = FakeApi()
        val s = routes(api)
        val response = s.handle(request("POST", "/api/test-cloud", s.token))
        assertEquals(200, response.status)
        val root = JsonParser.parseString(String(response.body)).asJsonObject
        assertEquals(1, api.probeCalls)
        assertEquals(setOf("ok", "statusCode", "latencyMs", "message"), root.keySet(), String(response.body))
        assertTrue(root.get("ok").asBoolean)
        assertEquals(200, root.get("statusCode").asInt)
        assertEquals(12, root.get("latencyMs").asInt)

        // The other half of the contract the name promised: a probe that failed before any HTTP
        // response has no status code. It must be JSON null, because 0 would look like a status.
        api.probe = CloudProbeJson(false, null, 0, "连接失败（超时）")
        val failedResponse = s.handle(request("POST", "/api/test-cloud", s.token))
        assertEquals(200, failedResponse.status)
        val failed = JsonParser.parseString(String(failedResponse.body)).asJsonObject
        assertEquals(2, api.probeCalls)
        assertEquals(setOf("ok", "statusCode", "latencyMs", "message"), failed.keySet(), String(failedResponse.body))
        assertFalse(failed.get("ok").asBoolean)
        assertTrue(failed.get("statusCode").isJsonNull, "statusCode must be null, not 0, when no response arrived")
        assertEquals(0, failed.get("latencyMs").asInt, "the fake reports a failed probe as 0ms")
        assertEquals("连接失败（超时）", failed.get("message").asString)
    }

    @Test
    fun `a missing page asset returns a built-in page instead of crashing`() {
        val api = FakeApi().apply { page = null }
        val s = routes(api)
        val response = s.handle(request("GET", "/", s.token))
        assertEquals(200, response.status)
        assertEquals("text/html; charset=utf-8", response.contentType)
        assertTrue(String(response.body).contains("配置页资源缺失"))
    }

    @Test
    fun `an unknown api path is 404 once authorized`() {
        val api = FakeApi()
        val s = routes(api)
        assertEquals(404, s.handle(request("GET", "/api/nope", s.token)).status)
    }

    @Test
    fun `open generates a token, refresh rotates it and close invalidates the page`() {
        val api = FakeApi()
        val s = RemoteConfigRoutes(api)
        assertFalse(s.running)
        // 页面未开启时没有页面外壳，也没有可用 Token。
        assertEquals(404, s.handle(request("GET", "/", null)).status)
        assertNull(s.refreshToken())

        val token = s.open(PAGE_PORT)
        assertTrue(s.running)
        assertEquals(PAGE_PORT, s.port)
        assertEquals(200, s.handle(request("GET", "/", token)).status)
        val url = s.urlFor("192.168.1.23")!!
        assertTrue(url.contains("#session="), url)
        assertFalse(url.contains(token), "the URL must not contain the session token")
        assertEquals(401, s.handle(request("GET", "/api/config", null)).status)

        val rotated = s.refreshToken()
        assertNotNull(rotated)
        assertNotEquals(token, rotated)
        assertEquals(401, s.handle(request("GET", "/api/config", token)).status, "旧 Token 必须立即失效")
        assertEquals(200, s.handle(request("GET", "/api/config", rotated)).status)

        s.close()
        assertFalse(s.running)
        assertNull(s.port)
        assertEquals(404, s.handle(request("GET", "/", rotated)).status)
        assertNull(s.refreshToken())
    }

    @Test
    fun `session tokens are random, long enough and never guessable by length`() {
        val random = SecureRandom()
        val seen = HashSet<String>()
        repeat(200) {
            val token = SessionToken.generate(random, 20)
            assertEquals(20, token.length)
            assertTrue(token.all { it.isLetterOrDigit() }, token)
            assertTrue(seen.add(token), "duplicate token generated")
        }
        assertFails { SessionToken.generate(random, 12) }
        assertFails { SessionToken.generate(random, 25) }
    }

    @Test
    fun `tailscale wins when both a tunnel and a LAN address are online`() {
        val faces = listOf(
            NetworkFace("wlan0", listOf("192.168.1.23")),
            NetworkFace("tailscale0", listOf("100.87.136.10")),
        )
        val selected = IpSelection.select(faces)
        assertEquals(2, selected.size)
        assertTrue(selected[0].isTailscale)
        assertEquals("100.87.136.10", selected[0].host)
        assertEquals("192.168.1.23", selected[1].host)
        assertEquals("[Tailscale]", selected[0].label)
        assertEquals("[局域网]", selected[1].label)
        assertEquals(selected[0], IpSelection.primary(selected))
        assertEquals(listOf(selected[1]), IpSelection.alternates(selected))
    }

    @Test
    fun `a LAN-only device degrades to the local address`() {
        val faces = listOf(NetworkFace("wlan0", listOf("192.168.1.23")))
        val selected = IpSelection.select(faces)
        assertEquals(listOf("[局域网]"), selected.map { it.label })
        assertFalse(selected[0].isTailscale)
        assertEquals(selected[0], IpSelection.primary(selected))
        assertTrue(IpSelection.alternates(selected).isEmpty())
    }

    @Test
    fun `cgnat on a non tunnel interface and loopback are never offered`() {
        val faces = listOf(
            NetworkFace("rmnet0", listOf("100.64.0.9")), // CGNAT on mobile data, not Tailscale
            NetworkFace("lo", listOf("127.0.0.1")),
        )
        assertTrue(IpSelection.select(faces).isEmpty())
        assertNull(IpSelection.primary(emptyList()))
    }

    @Test
    fun `cgnat boundary values are classified by the documented range`() {
        assertTrue(IpSelection.isTailscaleCgnat("100.64.0.1"))
        assertTrue(IpSelection.isTailscaleCgnat("100.127.255.254"))
        assertFalse(IpSelection.isTailscaleCgnat("100.63.255.255"))
        assertFalse(IpSelection.isTailscaleCgnat("100.128.0.1"))
        assertFalse(IpSelection.isTailscaleCgnat("192.168.1.1"))
        assertFalse(IpSelection.isTailscaleCgnat("not.an.ip"))
    }

    @Test
    fun `a one-time bootstrap becomes an HttpOnly cookie and cannot be replayed`() {
        val api = FakeApi()
        val s = routes(api)
        val token = s.token!!
        val url = s.urlFor("192.168.1.23")!!
        val bootstrap = url.substringAfter("#session=")
        assertFalse(url.contains(token), "the URL must not carry the session token")
        assertFalse(bootstrap.contains(token), "the URL must not carry the session token")

        fun exchange(code: String) = s.handle(HttpRequest(
            method = "POST", target = RemoteConfigRoutes.PATH_SESSION,
            path = RemoteConfigRoutes.PATH_SESSION, query = emptyMap(),
            headers = mapOf("x-bootstrap" to code), body = ByteArray(0),
        ))

        val first = exchange(bootstrap)
        assertEquals(204, first.status)
        val cookie = first.extraHeaders["Set-Cookie"].orEmpty()
        assertTrue(cookie.contains("HttpOnly"), cookie)
        assertTrue(cookie.contains("SameSite=Strict"), cookie)
        assertTrue(cookie.contains(token), cookie)

        assertEquals(401, exchange(bootstrap).status, "a bootstrap code is single use")

        val withCookie = s.handle(HttpRequest(
            method = "GET", target = "/api/config", path = "/api/config", query = emptyMap(),
            headers = mapOf("cookie" to RemoteConfigRoutes.COOKIE_NAME + "=" + token),
            body = ByteArray(0),
        ))
        assertEquals(200, withCookie.status)
        // A token in a query string is no longer an authentication channel.
        val queryToken = s.handle(HttpRequest(
            method = "GET", target = "/api/config?token=$token", path = "/api/config",
            query = mapOf("token" to token), headers = emptyMap(), body = ByteArray(0),
        ))
        assertEquals(401, queryToken.status)
    }

    @Test
    fun `repeated authentication failures are rate limited`() {
        var clock = 1_000L
        val api = FakeApi()
        val s = RemoteConfigRoutes(api, now = { clock }).apply { open(PAGE_PORT) }
        repeat(5) {
            assertEquals(401, s.handle(request("GET", "/api/config", "guess-" + it)).status)
        }
        val limited = s.handle(request("GET", "/api/config", "guess-5"))
        assertEquals(429, limited.status)
        assertTrue((limited.extraHeaders["Retry-After"]?.toIntOrNull() ?: 0) > 0)
        // Even a correct token waits out the lockout; enumeration cannot probe while locked.
        assertEquals(429, s.handle(request("GET", "/api/config", s.token)).status)
        clock += RemoteConfigRoutes.LOCKOUT_MS + 1
        assertEquals(200, s.handle(request("GET", "/api/config", s.token)).status)
    }

    private companion object {
        /** Only used to make `port`/`urlFor` meaningful; no socket is bound in these tests. */
        const val PAGE_PORT = 18_765
    }
}
