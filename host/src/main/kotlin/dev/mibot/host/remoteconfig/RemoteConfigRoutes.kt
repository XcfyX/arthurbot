package dev.mibot.host.remoteconfig

import com.google.gson.JsonArray
import com.google.gson.JsonNull
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import dev.mibot.host.http.HttpRequest
import dev.mibot.host.http.HttpResponse
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * 配网页的路由与页面会话状态。
 *
 * 它**不是**一个服务器：没有 [java.net.ServerSocket]、没有 accept 线程，也不持有任何生命周期。
 * 监听、线程与启停都属于 [dev.mibot.host.HostServer]；这里只负责配置类路由的分区实现，以及
 * “页面是否开启 / 当前会话”这一份页面状态。合并后配置页与远程控制共用同一个端口。
 *
 * 凭据不再经过 URL：
 * - 开启页面时只生成一个一次性 bootstrap 码，放在 URL 片段里（片段不会发给服务器，也不进访问日志）；
 * - 浏览器打开后 `POST /api/session` 用它换 `HttpOnly` 会话 Cookie；
 * - 之后所有 `/api/…` 只认 `X-Token` 请求头或该 Cookie，查询参数里的 `token=` 不再被接受。
 *
 * 其余约定不变：
 * - 所有 `/api/…` 校验会话，缺失或错误一律 401，且两种情况的应答完全一致；
 * - API Key 只有一个 `secret=true` 字段 + `maskedValue` + `hasValue`，任何应答里都不出现明文；
 * - 页面 HTML 由 App 从 assets 读取后传入，这里只做转发；读不到就返回内置报错页。
 */
class RemoteConfigRoutes(
    private val api: RemoteConfigApi,
    private val random: SecureRandom = SecureRandom(),
    private val tokenLength: Int = 20,
    private val log: (String) -> Unit = {},
    private val now: () -> Long = System::currentTimeMillis,
) {

    @Volatile var port: Int? = null
        private set
    @Volatile var token: String? = null
        private set

    /** The one-time code that may appear in the QR URL fragment; never the session token itself. */
    @Volatile private var bootstrapCode: String? = null
    @Volatile private var bootstrapExpiresAtMs = 0L

    private val failureLock = Any()
    private val failures = mutableMapOf<String, Pair<Long, Int>>()
    private val lockedUntilMs = mutableMapOf<String, Long>()

    val running: Boolean get() = token != null

    /** 开启页面：换一个新 Token，并记录它当前挂在哪个端口。 */
    fun open(port: Int): String = synchronized(this) {
        val fresh = SessionToken.generate(random, tokenLength)
        this.port = port
        token = fresh
        bootstrapCode = SessionToken.generate(random, tokenLength)
        bootstrapExpiresAtMs = now() + BOOTSTRAP_TTL_MS
        // A log line may name the port, never any token fragment.
        log("remote-config page opened port=$port token=***")
        fresh
    }

    /** 关闭页面：旧地址与旧会话立即失效。监听本身由 HostServer 继续持有。 */
    fun close() = synchronized(this) {
        port = null
        token = null
        bootstrapCode = null
        bootstrapExpiresAtMs = 0L
    }

    /** 换一个新 Token；旧地址与旧 Cookie 立即失效。未运行时返回 null。 */
    fun refreshToken(): String? = synchronized(this) {
        if (!running) return null
        val fresh = SessionToken.generate(random, tokenLength)
        token = fresh
        bootstrapCode = SessionToken.generate(random, tokenLength)
        bootstrapExpiresAtMs = now() + BOOTSTRAP_TTL_MS
        log("remote-config token rotated")
        fresh
    }

    /**
     * Address to open in a browser. The session token is **not** here: only a short-lived,
     * single-use bootstrap code in the fragment is, and the page exchanges it for an HttpOnly cookie.
     */
    fun urlFor(host: String): String? = synchronized(this) {
        val p = port
        if (p == null) null else {
            val current = bootstrapCode
            val code = if (current == null || now() >= bootstrapExpiresAtMs) {
                SessionToken.generate(random, tokenLength).also {
                    bootstrapCode = it
                    bootstrapExpiresAtMs = now() + BOOTSTRAP_TTL_MS
                }
            } else current
            "http://$host:$p/#session=$code"
        }
    }

    // ------------------------------------------------------------------ http

    /**
     * 一个请求 → 一个应答。测试直接调用它，因此 Token、401、字段脱敏这些行为不依赖真实套接字。
     * [clientKey] 只用于鉴权失败的限流键（HostServer 传入来源地址）。
     */
    internal fun handle(request: HttpRequest, clientKey: String = "local"): HttpResponse {
        val path = request.path
        if (path == PATH_SESSION) {
            if (request.method != "POST") return errorJson(405, "METHOD_NOT_ALLOWED")
            return exchangeSession(request, clientKey)
        }
        if (path == "/" || path == "/index.html") {
            // 页面关闭后不再提供页面外壳；重新开启会生成新地址。
            if (!running) return errorJson(404, "NOT_FOUND")
            val html = runCatching { api.html() }.getOrNull()
            val page = if (html.isNullOrBlank()) HttpResponse(200, "text/html; charset=utf-8",
                MISSING_PAGE_HTML.toByteArray(Charsets.UTF_8))
            else HttpResponse(200, "text/html; charset=utf-8", html.toByteArray(Charsets.UTF_8))
            return page
        }
        if (!path.startsWith("/api/")) return errorJson(404, "NOT_FOUND")

        val remaining = throttleRemainingMs(clientKey)
        if (remaining > 0L) return rateLimited(remaining)
        if (!authorized(request)) {
            val locked = noteAuthFailure(clientKey)
            return if (locked > 0L) rateLimited(locked) else UNAUTHORIZED
        }
        noteAuthSuccess(clientKey)
        return route(path, request)
    }

    private fun exchangeSession(request: HttpRequest, clientKey: String): HttpResponse {
        val remaining = throttleRemainingMs(clientKey)
        if (remaining > 0L) return rateLimited(remaining)
        val provided = request.header("x-bootstrap") ?: ""
        val expected = bootstrapCode
        val valid = expected != null && now() < bootstrapExpiresAtMs &&
            MessageDigest.isEqual(provided.toByteArray(Charsets.UTF_8), expected.toByteArray(Charsets.UTF_8))
        if (!valid) {
            val locked = noteAuthFailure(clientKey)
            return if (locked > 0L) rateLimited(locked) else UNAUTHORIZED
        }
        // One use only: replaying the QR fragment after this point cannot mint another cookie.
        bootstrapCode = null
        bootstrapExpiresAtMs = 0L
        noteAuthSuccess(clientKey)
        val session = token ?: return errorJson(404, "NOT_FOUND")
        return HttpResponse(
            status = 204,
            contentType = null,
            body = ByteArray(0),
            extraHeaders = mapOf(
                "Set-Cookie" to "$COOKIE_NAME=$session; HttpOnly; SameSite=Strict; Path=/",
            ),
        )
    }

    private fun authorized(request: HttpRequest): Boolean {
        val expected = token ?: return false
        val provided = request.header("x-token") ?: sessionCookie(request) ?: return false
        return MessageDigest.isEqual(
            provided.toByteArray(Charsets.UTF_8), expected.toByteArray(Charsets.UTF_8)
        )
    }

    private fun sessionCookie(request: HttpRequest): String? {
        val header = request.header("cookie") ?: return null
        return header.split(';').asSequence()
            .map { it.trim() }
            .firstOrNull { it.startsWith("$COOKIE_NAME=") }
            ?.substringAfter('=')
            ?.takeIf { it.isNotEmpty() }
    }

    private fun throttleRemainingMs(key: String): Long = synchronized(failureLock) {
        val until = lockedUntilMs[key] ?: return@synchronized 0L
        val remaining = until - now()
        if (remaining <= 0L) {
            lockedUntilMs.remove(key)
            0L
        } else remaining
    }

    /** Records a failure. Returns the lockout duration when this failure triggered one. */
    private fun noteAuthFailure(key: String): Long = synchronized(failureLock) {
        val at = now()
        val previous = failures[key]
        val count = if (previous == null || at - previous.first >= FAILURE_WINDOW_MS) 1 else previous.second + 1
        failures[key] = at to count
        if (count >= MAX_FAILURES) {
            failures.remove(key)
            lockedUntilMs[key] = at + LOCKOUT_MS
            LOCKOUT_MS
        } else 0L
    }

    private fun noteAuthSuccess(key: String) {
        synchronized(failureLock) {
            failures.remove(key)
            lockedUntilMs.remove(key)
        }
    }

    private fun route(path: String, request: HttpRequest): HttpResponse = when {
        path == "/api/config" && request.method == "GET" ->
            HttpResponse.json(200, encodeConfig(api.readConfig()))
        path == "/api/config" && request.method == "POST" -> applyConfig(request)
        path == "/api/test-cloud" && request.method == "POST" -> {
            val r = runCatching { api.testCloud() }.getOrElse { failureAfterProbe(it) }
            HttpResponse.json(200, JsonObject().apply {
                addProperty("ok", r.ok)
                if (r.statusCode == null) add("statusCode", JsonNull.INSTANCE) else addProperty("statusCode", r.statusCode)
                addProperty("latencyMs", r.latencyMs)
                addProperty("message", r.message)
            }.toString())
        }
        path == "/api/gimbal/recenter" && request.method == "POST" -> gimbalJson(runCatching { api.gimbalRecenter() })
        path == "/api/gimbal/zero" && request.method == "POST" -> gimbalJson(runCatching { api.gimbalZero() })
        else -> errorJson(404, "NOT_FOUND")
    }

    private fun applyConfig(request: HttpRequest): HttpResponse {
        val updates = try {
            val root = JsonParser.parseString(request.body.toString(Charsets.UTF_8)).asJsonObject
            val node = root.get("updates") ?: return errorJson(400, "MISSING_UPDATES")
            if (!node.isJsonObject) return errorJson(400, "UPDATES_NOT_OBJECT")
            val map = LinkedHashMap<String, String>()
            node.asJsonObject.entrySet().forEach { entry ->
                val value = entry.value
                // 页面按字段类型提交：number 是 JSON 数字、toggle 是 JSON 布尔。
                // 这里统一归一到设置层的字符串形态（10 → "10"、true → "true"、false → "false"），
                // 绝不把布尔值包成带引号的 "true"；null 视为清空。
                map[entry.key] = when {
                    value.isJsonNull -> ""
                    value.isJsonPrimitive -> value.asString
                    else -> value.toString()
                }
            }
            map
        } catch (_: Exception) {
            return errorJson(400, "BAD_JSON")
        }
        val result = runCatching { api.applyUpdates(updates) }
            .getOrElse { return errorJson(500, "APPLY_FAILED") }
        val changed = JsonArray().apply { result.changed.forEach { add(it) } }
        return HttpResponse.json(200, JsonObject().apply {
            addProperty("ok", result.ok)
            add("changed", changed)
        }.toString())
    }

    private fun gimbalJson(result: Result<GimbalJson>): HttpResponse {
        val body = result.getOrElse { GimbalJson(false, 0.0, "云台不可用：${it.javaClass.simpleName}") }
        return HttpResponse.json(200, JsonObject().apply {
            addProperty("ok", body.ok)
            addProperty("yawDeg", body.yawDeg)
            addProperty("message", body.message)
        }.toString())
    }

    private fun failureAfterProbe(error: Throwable) = CloudProbeJson(
        ok = false, statusCode = null, latencyMs = 0,
        message = "探测失败：${error.javaClass.simpleName}",
    )

    private fun encodeConfig(groups: List<ConfigGroup>): String {
        val root = JsonObject()
        val array = JsonArray()
        groups.forEach { group ->
            array.add(JsonObject().apply {
                addProperty("id", group.id)
                addProperty("title", group.title)
                val fields = JsonArray()
                group.fields.forEach { field ->
                    fields.add(JsonObject().apply {
                        addProperty("key", field.key)
                        addProperty("label", field.label)
                        addProperty("type", field.type)
                        // 秘密字段永远只写 maskedValue：value 置空，避免任何客户端把它当明文读走。
                        // toggle / number 按页面契约输出成 JSON 布尔与数字：若把 false 写成字符串
                        // "false"，页面的 Boolean("false") 会得到 true，开关会显示反了。
                        when (field.type) {
                            "toggle" -> add("value", com.google.gson.JsonPrimitive(field.value.toBooleanStrictOrNull() ?: false))
                            "number" -> {
                                val number = field.value.toDoubleOrNull()
                                if (number == null || field.secret) addProperty("value", "")
                                else add("value", com.google.gson.JsonPrimitive(number))
                            }
                            else -> addProperty("value", if (field.secret) "" else field.value)
                        }
                        field.options?.let { list -> add("options", JsonArray().apply { list.forEach { add(it) } }) }
                        field.placeholder?.let { addProperty("placeholder", it) }
                        field.help?.let { addProperty("help", it) }
                        addProperty("secret", field.secret)
                        if (field.secret) {
                            if (field.maskedValue == null) add("maskedValue", JsonNull.INSTANCE)
                            else addProperty("maskedValue", field.maskedValue)
                            addProperty("hasValue", field.hasValue)
                        }
                        field.actions?.takeIf { it.isNotEmpty() }?.let { list ->
                            add("actions", JsonArray().apply {
                                list.forEach { action ->
                                    add(JsonObject().apply {
                                        addProperty("key", action.key)
                                        addProperty("label", action.label)
                                        addProperty("endpoint", action.endpoint)
                                        addProperty("method", action.method)
                                    })
                                }
                            })
                        }
                    })
                }
                add("fields", fields)
            })
        }
        root.add("groups", array)
        return root.toString()
    }

    companion object {
        /** 配网页提交正文的上限；控制类路由仍用 `HostProtocol.MAX_COMMAND_BODY_BYTES`。 */
        const val MAX_BODY_BYTES = 64 * 1024

        const val PATH_SESSION = "/api/session"
        const val COOKIE_NAME = "mibot_config_session"
        const val BOOTSTRAP_TTL_MS = 60_000L
        const val MAX_FAILURES = 6
        const val FAILURE_WINDOW_MS = 60_000L
        const val LOCKOUT_MS = 30_000L

        /** 缺失与错误共用一个应答对象：状态码、正文、头都相同。 */
        val UNAUTHORIZED: HttpResponse = HttpResponse.json(401, """{"ok":false,"error":"unauthorized"}""")

        fun rateLimited(retryAfterMs: Long) = HttpResponse(
            status = 429,
            contentType = "application/json; charset=utf-8",
            body = """{"ok":false,"error":"rate_limited"}""".toByteArray(Charsets.UTF_8),
            extraHeaders = mapOf("Retry-After" to ((retryAfterMs + 999L) / 1000L).toString()),
        )

        private val MISSING_PAGE_HTML = """
            <!doctype html><html lang="zh-CN"><head><meta charset="utf-8">
            <meta name="viewport" content="width=device-width,initial-scale=1">
            <title>MiBot 配置页缺失</title></head>
            <body style="font-family:system-ui;padding:24px;line-height:1.6">
            <h2>配置页资源缺失</h2>
            <p>App 内的 <code>assets/remote-config/index.html</code> 没有打包进来。</p>
            <p>请重新安装包含配网页的构建；服务器与接口仍在运行，但没有可用页面。</p>
            </body></html>
        """.trimIndent()

        fun errorJson(status: Int, code: String): HttpResponse =
            HttpResponse.json(status, """{"ok":false,"error":"$code"}""")

        /** No fragment of a session token is ever rendered. */
        fun maskToken(token: String): String = "***"
    }
}
