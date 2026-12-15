package dev.mibot.runtime.update

import android.content.Context
import dev.mibot.core.events.EventJournal
import dev.mibot.runtime.BuildConfig
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 轻量流式远程 OTA 服务（默认监听 18314 端口，走 Tailscale / 局域网）：
 * - `GET /ota/health`：健康与版本探针；
 * - `POST /ota/app`：鉴权后流式接收 APK（零 OOM），校验 PK 头与可选 `X-Ota-Sha256`，
 *   通过 Root `pm install -r` 静默更新并自动拉起 `MainActivity`；
 * - `POST /ota/esp`：鉴权后流式接收 ESP32-S3 固件 `.bin`，校验 `0xE9` 魔数与可选 SHA-256，
 *   转发到 `http://<espHost>:8080/ota` 完成底盘无线升级。
 */
class RemoteOtaServer(
    private val context: Context,
    private val journal: EventJournal,
    private val tokenProvider: () -> List<String>,
    private val espHostProvider: () -> String?,
    private val onVoiceModelUpdated: (() -> Unit)? = null,
    private val wechatClientProvider: () -> dev.mibot.runtime.wechat.WeixinClawBotClient? = { null },
    private val port: Int = DEFAULT_PORT,
) {
    companion object {
        const val DEFAULT_PORT = 18314
        private const val MAX_APK_BYTES = 250L * 1024L * 1024L
        private const val MAX_ESP_BYTES = 4L * 1024L * 1024L
    }

    private val running = AtomicBoolean(false)
    private val otaBusy = AtomicBoolean(false)
    @Volatile private var serverSocket: ServerSocket? = null
    private val executor = Executors.newCachedThreadPool { r ->
        Thread(r, "mibot-remote-ota").apply { isDaemon = true }
    }
    private val espHttp = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .callTimeout(90, TimeUnit.SECONDS)
        .build()

    fun start() {
        if (BuildConfig.CONSOLE_ONLY) return
        if (!running.compareAndSet(false, true)) return
        executor.execute {
            try {
                val ss = ServerSocket().apply {
                    reuseAddress = true
                    bind(InetSocketAddress("0.0.0.0", port))
                }
                serverSocket = ss
                journal.record("ota", "RemoteOtaStarted", state = "port=$port")
                while (running.get()) {
                    val sock = try {
                        ss.accept()
                    } catch (_: Exception) {
                        if (!running.get()) break else continue
                    }
                    executor.execute { handleClient(sock) }
                }
            } catch (e: Exception) {
                journal.record("ota", "RemoteOtaBindFailed", error = e.message ?: e.javaClass.simpleName)
                running.set(false)
            }
        }
    }

    fun close() {
        running.set(false)
        runCatching { serverSocket?.close() }
        serverSocket = null
        runCatching { executor.shutdownNow() }
    }

    private fun handleClient(socket: Socket) {
        socket.use { s ->
            s.soTimeout = 30_000
            val input = BufferedInputStream(s.getInputStream(), 65536)
            val output = s.getOutputStream()
            val reqLine = readAsciiLine(input) ?: return
            val parts = reqLine.split(" ")
            if (parts.size < 2) {
                sendJson(output, 400, JSONObject().put("ok", false).put("error", "BAD_REQUEST"))
                return
            }
            val method = parts[0].uppercase()
            val path = parts[1].substringBefore('?')
            val headers = LinkedHashMap<String, String>()
            while (true) {
                val line = readAsciiLine(input) ?: break
                if (line.isEmpty()) break
                val colon = line.indexOf(':')
                if (colon > 0) {
                    headers[line.substring(0, colon).trim().lowercase()] = line.substring(colon + 1).trim()
                }
            }

            if (method == "GET" && path == "/ota/health") {
                sendJson(
                    output,
                    200,
                    JSONObject()
                        .put("ok", true)
                        .put("service", "mibot-remote-ota")
                        .put("versionName", BuildConfig.VERSION_NAME)
                        .put("versionCode", BuildConfig.VERSION_CODE)
                        .put("espHost", espHostProvider() ?: JSONObject.NULL)
                        .put("busy", otaBusy.get()),
                )
                return
            }

            if (!isAuthorized(headers["authorization"])) {
                sendJson(output, 401, JSONObject().put("ok", false).put("error", "UNAUTHORIZED"))
                return
            }

            when {
                method == "POST" && path == "/ota/app" -> handleAppOta(input, output, headers)
                method == "POST" && path == "/ota/esp" -> handleEspOta(input, output, headers)
                method == "POST" && path == "/ota/voice-model" -> handleVoiceModelUpload(input, output, headers)
                method == "GET" && path == "/ota/wechat/status" -> handleWechatStatus(output)
                method == "POST" && path == "/ota/wechat/login/start" -> handleWechatLoginStart(output)
                method == "POST" && path == "/ota/wechat/credentials" -> handleWechatImportCredentials(input, output, headers)
                method == "POST" && path == "/ota/wechat/send" -> handleWechatSend(input, output, headers)
                else -> sendJson(output, 404, JSONObject().put("ok", false).put("error", "NOT_FOUND"))
            }
        }
    }

    private fun handleAppOta(input: BufferedInputStream, output: OutputStream, headers: Map<String, String>) {
        if (!otaBusy.compareAndSet(false, true)) {
            sendJson(output, 409, JSONObject().put("ok", false).put("error", "OTA_IN_PROGRESS"))
            return
        }
        var handoffStarted = false
        try {
            val contentLength = headers["content-length"]?.toLongOrNull() ?: -1L
            if (contentLength <= 1024L || contentLength > MAX_APK_BYTES) {
                sendJson(output, 400, JSONObject().put("ok", false).put("error", "INVALID_CONTENT_LENGTH"))
                return
            }
            val expectedSha = headers["x-ota-sha256"]?.trim()?.lowercase().orEmpty()
            val staging = File(context.cacheDir, "remote_ota_staging.apk")
            val (written, actualSha, headBytes) = streamToFile(input, staging, contentLength)
            if (written != contentLength) {
                staging.delete()
                sendJson(output, 400, JSONObject().put("ok", false).put("error", "TRUNCATED_UPLOAD"))
                return
            }
            val isZip = headBytes.size >= 4 &&
                headBytes[0] == 0x50.toByte() && headBytes[1] == 0x4B.toByte() &&
                headBytes[2] == 0x03.toByte() && headBytes[3] == 0x04.toByte()
            if (!isZip) {
                staging.delete()
                sendJson(output, 400, JSONObject().put("ok", false).put("error", "NOT_AN_APK"))
                return
            }
            if (expectedSha.isNotEmpty() && actualSha != expectedSha) {
                staging.delete()
                sendJson(
                    output,
                    400,
                    JSONObject().put("ok", false).put("error", "SHA256_MISMATCH")
                        .put("expected", expectedSha).put("actual", actualSha),
                )
                return
            }

            journal.record("ota", "AppOtaReceived", state = "bytes=$written sha=${actualSha.take(12)}")
            sendJson(
                output,
                200,
                JSONObject()
                    .put("ok", true)
                    .put("status", "INSTALLING")
                    .put("bytes", written)
                    .put("sha256", actualSha),
            )
            handoffStarted = true
            executor.execute {
                try {
                    Thread.sleep(300L)
                    val dst = "/data/local/tmp/mibot_remote_ota.apk"
                    val cmd = "cp '${staging.absolutePath}' '$dst' && chmod 644 '$dst' && " +
                        "pm install -r '$dst' && rm -f '$dst' && " +
                        "am start -n dev.mibot.runtime/.MainActivity"
                    val proc = ProcessBuilder("su", "-c", cmd).redirectErrorStream(true).start()
                    val out = proc.inputStream.bufferedReader().readText().take(240)
                    val code = proc.waitFor()
                    journal.record("ota", "AppOtaExec", state = "exit=$code", result = out)
                } catch (e: Exception) {
                    journal.record("ota", "AppOtaExecFailed", error = e.message ?: e.javaClass.simpleName)
                } finally {
                    staging.delete()
                    otaBusy.set(false)
                }
            }
        } catch (e: Exception) {
            sendJson(output, 500, JSONObject().put("ok", false).put("error", e.message ?: e.javaClass.simpleName))
        } finally {
            if (!handoffStarted) otaBusy.set(false)
        }
    }

    private fun handleEspOta(input: BufferedInputStream, output: OutputStream, headers: Map<String, String>) {
        if (!otaBusy.compareAndSet(false, true)) {
            sendJson(output, 409, JSONObject().put("ok", false).put("error", "OTA_IN_PROGRESS"))
            return
        }
        try {
            val contentLength = headers["content-length"]?.toLongOrNull() ?: -1L
            if (contentLength <= 4096L || contentLength > MAX_ESP_BYTES) {
                sendJson(output, 400, JSONObject().put("ok", false).put("error", "INVALID_CONTENT_LENGTH"))
                return
            }
            val espHost = espHostProvider()?.trim()?.removePrefix("http://")?.substringBefore('/')?.substringBefore(':')
            if (espHost.isNullOrBlank()) {
                sendJson(output, 503, JSONObject().put("ok", false).put("error", "ESP_ENDPOINT_UNKNOWN"))
                return
            }
            val expectedSha = headers["x-ota-sha256"]?.trim()?.lowercase().orEmpty()
            val staging = File(context.cacheDir, "remote_ota_esp.bin")
            val (written, actualSha, headBytes) = streamToFile(input, staging, contentLength)
            try {
                if (written != contentLength) {
                    sendJson(output, 400, JSONObject().put("ok", false).put("error", "TRUNCATED_UPLOAD"))
                    return
                }
                if (headBytes.isEmpty() || headBytes[0] != 0xE9.toByte()) {
                    sendJson(output, 400, JSONObject().put("ok", false).put("error", "NOT_AN_ESP_IMAGE"))
                    return
                }
                if (expectedSha.isNotEmpty() && actualSha != expectedSha) {
                    sendJson(
                        output,
                        400,
                        JSONObject().put("ok", false).put("error", "SHA256_MISMATCH")
                            .put("expected", expectedSha).put("actual", actualSha),
                    )
                    return
                }
                val url = "http://$espHost:8080/ota"
                val req = Request.Builder()
                    .url(url)
                    .header("Connection", "close")
                    .post(staging.asRequestBody("application/octet-stream".toMediaType()))
                    .build()
                espHttp.newCall(req).execute().use { resp ->
                    val body = resp.body?.string().orEmpty().take(512)
                    journal.record("ota", "EspOtaForwarded", state = "http=${resp.code} sha=${actualSha.take(12)}")
                    sendJson(
                        output,
                        if (resp.isSuccessful) 200 else 502,
                        JSONObject()
                            .put("ok", resp.isSuccessful)
                            .put("espHost", espHost)
                            .put("espCode", resp.code)
                            .put("sha256", actualSha)
                            .put("espBody", body),
                    )
                }
            } finally {
                staging.delete()
            }
        } catch (e: Exception) {
            sendJson(output, 502, JSONObject().put("ok", false).put("error", e.message ?: e.javaClass.simpleName))
        } finally {
            otaBusy.set(false)
        }
    }

    private fun handleVoiceModelUpload(input: BufferedInputStream, output: OutputStream, headers: Map<String, String>) {
        if (!otaBusy.compareAndSet(false, true)) {
            sendJson(output, 409, JSONObject().put("ok", false).put("error", "OTA_IN_PROGRESS"))
            return
        }
        try {
            val contentLength = headers["content-length"]?.toLongOrNull() ?: -1L
            if (contentLength <= 0L || contentLength > MAX_APK_BYTES) {
                sendJson(output, 400, JSONObject().put("ok", false).put("error", "INVALID_CONTENT_LENGTH"))
                return
            }
            val rawName = headers["x-ota-filename"]?.trim().orEmpty()
            val safeName = rawName.substringAfterLast('/').substringAfterLast('\\')
            if (safeName.isEmpty() || safeName.contains("..") || !safeName.matches(Regex("[A-Za-z0-9._-]+"))) {
                sendJson(output, 400, JSONObject().put("ok", false).put("error", "INVALID_FILENAME"))
                return
            }
            val expectedSha = headers["x-ota-sha256"]?.trim()?.lowercase().orEmpty()
            val modelDir = File(context.filesDir, "voice_models").apply { mkdirs() }
            val tmp = File(modelDir, "$safeName.tmp")
            val dst = File(modelDir, safeName)
            val (written, actualSha, _) = streamToFile(input, tmp, contentLength)
            if (written != contentLength) {
                tmp.delete()
                sendJson(output, 400, JSONObject().put("ok", false).put("error", "TRUNCATED_UPLOAD"))
                return
            }
            if (expectedSha.isNotEmpty() && actualSha != expectedSha) {
                tmp.delete()
                sendJson(
                    output,
                    400,
                    JSONObject().put("ok", false).put("error", "SHA256_MISMATCH")
                        .put("expected", expectedSha).put("actual", actualSha),
                )
                return
            }
            if (dst.exists()) dst.delete()
            tmp.renameTo(dst)
            journal.record("ota", "VoiceModelUploaded", state = "$safeName bytes=$written")
            runCatching { onVoiceModelUpdated?.invoke() }
            sendJson(
                output,
                200,
                JSONObject()
                    .put("ok", true)
                    .put("file", safeName)
                    .put("bytes", written)
                    .put("sha256", actualSha),
            )
        } catch (e: Exception) {
            sendJson(output, 500, JSONObject().put("ok", false).put("error", e.message ?: e.javaClass.simpleName))
        } finally {
            otaBusy.set(false)
        }
    }

    private data class StreamResult(val bytes: Long, val sha256: String, val head: ByteArray)

    private fun streamToFile(input: BufferedInputStream, target: File, contentLength: Long): StreamResult {
        val digest = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(65536)
        val head = ByteArray(4)
        var headLen = 0
        var total = 0L
        FileOutputStream(target).use { fos ->
            while (total < contentLength) {
                val want = minOf(buf.size.toLong(), contentLength - total).toInt()
                val n = input.read(buf, 0, want)
                if (n <= 0) break
                fos.write(buf, 0, n)
                digest.update(buf, 0, n)
                if (headLen < head.size) {
                    val copy = minOf(head.size - headLen, n)
                    System.arraycopy(buf, 0, head, headLen, copy)
                    headLen += copy
                }
                total += n
            }
            fos.fd.sync()
        }
        val sha = digest.digest().joinToString("") { "%02x".format(it) }
        return StreamResult(total, sha, head.copyOf(headLen))
    }

    private fun handleWechatStatus(output: OutputStream) {
        val wx = wechatClientProvider()
        if (wx == null) {
            sendJson(output, 503, JSONObject().put("ok", false).put("error", "WECHAT_CLIENT_UNAVAILABLE"))
            return
        }
        sendJson(output, 200, wx.statusJson())
    }

    private fun handleWechatLoginStart(output: OutputStream) {
        val wx = wechatClientProvider()
        if (wx == null) {
            sendJson(output, 503, JSONObject().put("ok", false).put("error", "WECHAT_CLIENT_UNAVAILABLE"))
            return
        }
        val res = kotlinx.coroutines.runBlocking { wx.startQrLogin() }
        val json = JSONObject()
            .put("ok", res.ok)
            .put("status", res.status)
            .put("qrcode", res.qrcode ?: JSONObject.NULL)
            .put("qrcode_img_content", res.qrcodeImgContent ?: JSONObject.NULL)
            .put("error", res.error ?: JSONObject.NULL)
        sendJson(output, if (res.ok) 200 else 502, json)
    }

    private fun handleWechatImportCredentials(
        input: BufferedInputStream,
        output: OutputStream,
        headers: Map<String, String>,
    ) {
        val wx = wechatClientProvider()
        if (wx == null) {
            sendJson(output, 503, JSONObject().put("ok", false).put("error", "WECHAT_CLIENT_UNAVAILABLE"))
            return
        }
        val body = readJsonBody(input, headers)
        if (body == null) {
            sendJson(output, 400, JSONObject().put("ok", false).put("error", "INVALID_JSON"))
            return
        }
        val ok = wx.importCredentials(
            token = body.optString("bot_token", body.optString("botToken", "")),
            apiBaseUrl = body.optString("baseurl", body.optString("baseUrl", "")).takeIf { it.isNotBlank() },
            ilinkBotId = body.optString("ilink_bot_id", body.optString("botId", "")).takeIf { it.isNotBlank() },
            ilinkUserId = body.optString("ilink_user_id", body.optString("userId", "")).takeIf { it.isNotBlank() },
            initialContextToken = body.optString("context_token", body.optString("contextToken", "")).takeIf { it.isNotBlank() },
        )
        sendJson(output, if (ok) 200 else 400, wx.statusJson().put("imported", ok))
    }

    private fun handleWechatSend(
        input: BufferedInputStream,
        output: OutputStream,
        headers: Map<String, String>,
    ) {
        val wx = wechatClientProvider()
        if (wx == null) {
            sendJson(output, 503, JSONObject().put("ok", false).put("error", "WECHAT_CLIENT_UNAVAILABLE"))
            return
        }
        val body = readJsonBody(input, headers)
        val text = body?.optString("text", "")?.trim().orEmpty()
        val prio = body?.optString("priority", "urgent")?.trim().orEmpty().ifBlank { "urgent" }
        if (text.isBlank()) {
            sendJson(output, 400, JSONObject().put("ok", false).put("error", "EMPTY_TEXT"))
            return
        }
        val res = kotlinx.coroutines.runBlocking { wx.sendProactiveMessage(text, priority = prio) }
        sendJson(
            output,
            if (res.ok) 200 else 502,
            JSONObject()
                .put("ok", res.ok)
                .put("detail", res.detail)
                .put("ret", res.retCode ?: JSONObject.NULL),
        )
    }

    private fun readJsonBody(input: BufferedInputStream, headers: Map<String, String>): JSONObject? {
        val len = headers["content-length"]?.toIntOrNull() ?: return null
        if (len <= 0 || len > 65536) return null
        val buf = ByteArray(len)
        var read = 0
        while (read < len) {
            val n = input.read(buf, read, len - read)
            if (n < 0) break
            read += n
        }
        if (read <= 0) return null
        return runCatching { JSONObject(String(buf, 0, read, Charsets.UTF_8)) }.getOrNull()
    }

    private fun isAuthorized(authHeader: String?): Boolean {
        val raw = authHeader?.trim() ?: return false
        if (!raw.startsWith("Bearer ", ignoreCase = true)) return false
        val provided = raw.substring(7).trim()
        if (provided.isEmpty()) return false
        val validTokens = tokenProvider().map { it.trim() }.filter { it.isNotEmpty() }
        if (validTokens.isEmpty()) return false
        return validTokens.any { MessageDigest.isEqual(provided.toByteArray(), it.toByteArray()) }
    }

    private fun readAsciiLine(input: BufferedInputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val b = input.read()
            if (b == -1) return if (sb.isEmpty()) null else sb.toString()
            if (b == '\n'.code) break
            if (b != '\r'.code) sb.append(b.toChar())
            if (sb.length > 4096) break
        }
        return sb.toString()
    }

    private fun sendJson(output: OutputStream, status: Int, json: JSONObject) {
        val body = json.toString().toByteArray(Charsets.UTF_8)
        val reason = when (status) {
            200 -> "OK"
            400 -> "Bad Request"
            401 -> "Unauthorized"
            404 -> "Not Found"
            409 -> "Conflict"
            502 -> "Bad Gateway"
            503 -> "Service Unavailable"
            504 -> "Gateway Timeout"
            else -> "Internal Server Error"
        }
        val header = "HTTP/1.1 $status $reason\r\n" +
            "Content-Type: application/json; charset=utf-8\r\n" +
            "Content-Length: ${body.size}\r\n" +
            "Connection: close\r\n\r\n"
        output.write(header.toByteArray(Charsets.US_ASCII))
        output.write(body)
        output.flush()
    }
}
