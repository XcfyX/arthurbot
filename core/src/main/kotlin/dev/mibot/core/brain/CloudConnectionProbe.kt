package dev.mibot.core.brain

import java.io.IOException
import java.net.ConnectException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.net.UnknownHostException
import kotlin.math.min
import kotlin.math.roundToInt

/** 一次连通性探测的结果；[message] 永远是固定中文说明，绝不含密钥。 */
data class CloudTestResult(val ok: Boolean, val statusCode: Int?, val latencyMs: Int, val message: String)

/**
 * 「测试云端连通性」的共享实现：App 设置页和 Web 配置中心都调这一个。
 *
 * 设计约束：
 * - 只用 `java.net.HttpURLConnection`（Android 与纯 JVM 单测都可跑，且不依赖 :app 的 OkHttp）。
 * - 只发一条极短 messages、`max_tokens=1` 的请求，不解析正文，不落任何密钥或响应到日志。
 * - 全程在调用方线程绑定 IO（App 侧用 `Dispatchers.IO`，Web 侧在服务线程上），不阻塞主线程。
 * - 错误只给可读说明：401/404/超时/连不上四类都映射成中文，不把 provider 正文透出来。
 */
object CloudConnectionProbe {
    /** 归一化得到的 chat URL；地址非法时返回 null。 */
    fun chatUrlFor(baseUrl: String?): String? =
        (CloudEndpoint.normalize(baseUrl) as? CloudEndpoint.Normalized.Ok)?.chatUrl

    fun describe(statusCode: Int?): String = when (statusCode) {
        401, 403 -> "认证失败（HTTP $statusCode）：API Key 无效或无权限"
        404 -> "接口不存在（HTTP 404）：请检查 Base URL 是否包含正确路径"
        429 -> "请求过于频繁（HTTP 429）：稍后重试"
        null -> "连接失败"
        in 200..299 -> "连接成功（HTTP $statusCode）"
        else -> "云端返回异常（HTTP $statusCode）"
    }

    fun probe(baseUrl: String?, model: String?, apiKey: String?, timeoutMs: Int = 8_000): CloudTestResult {
        val url = chatUrlFor(baseUrl)
            ?: return CloudTestResult(false, null, 0, "地址无效：只接受 http/https 的 Base URL")
        if (!CloudEndpoint.isValidModel(model)) {
            return CloudTestResult(false, null, 0, "模型 ID 为空或非法")
        }
        val payload = buildString {
            append("{\"model\":\"").append(escape(model!!.trim())).append("\",")
            append("\"messages\":[{\"role\":\"user\",\"content\":\"ping\"}],")
            append("\"max_tokens\":1,\"stream\":false}")
        }
        val timeout = timeoutMs.coerceIn(1_000, 60_000)
        val key = apiKey?.trim().orEmpty()
        if (key.isNotEmpty() && !dev.mibot.core.security.HttpBearerPolicy.allowsCloudApiKey(url)) {
            return CloudTestResult(false, null, 0,
                "未发送密钥：明文 HTTP 只允许本机回环地址，云端 Key 需走 https")
        }
        val start = System.nanoTime()
        var connection: HttpURLConnection? = null
        return try {
            connection = URL(url).openConnection() as HttpURLConnection
            connection.requestMethod = "POST"
            connection.instanceFollowRedirects = false
            connection.connectTimeout = min(timeout, 5_000)
            connection.readTimeout = timeout
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            if (key.isNotEmpty()) connection.setRequestProperty("Authorization", "Bearer $key")
            connection.outputStream.use { it.write(payload.toByteArray(Charsets.UTF_8)) }
            val code = connection.responseCode
            val latency = elapsedMs(start)
            val (ok, message) = if (code in 200..299) true to "连接成功（HTTP $code）" else false to describe(code)
            CloudTestResult(ok, code, latency, message)
        } catch (_: SocketTimeoutException) {
            CloudTestResult(false, null, elapsedMs(start), "请求超时：云端未在 ${timeout}ms 内响应")
        } catch (_: ConnectException) {
            CloudTestResult(false, null, elapsedMs(start), "无法连接：请检查地址、端口与网络")
        } catch (_: UnknownHostException) {
            CloudTestResult(false, null, elapsedMs(start), "域名无法解析：请检查 Base URL")
        } catch (_: IOException) {
            CloudTestResult(false, null, elapsedMs(start), "网络错误：请检查网络后重试")
        } catch (e: Exception) {
            CloudTestResult(false, null, elapsedMs(start), "探测失败：${e.javaClass.simpleName}")
        } finally {
            runCatching { connection?.disconnect() }
        }
    }

    private fun elapsedMs(startNanos: Long): Int =
        ((System.nanoTime() - startNanos) / 1_000_000.0).roundToInt().coerceAtLeast(0)

    private fun escape(value: String): String = buildString {
        for (c in value) when (c) {
            '"' -> append("\\\"")
            '\\' -> append("\\\\")
            '\n' -> append("\\n")
            '\r' -> append("\\r")
            '\t' -> append("\\t")
            else -> append(c)
        }
    }
}
