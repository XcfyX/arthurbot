package dev.mibot.runtime.navigation

import dev.mibot.core.navigation.mapping.InvalidMapFileException
import dev.mibot.core.navigation.mapping.LoadedMap
import dev.mibot.core.navigation.mapping.MapFileCodec
import dev.mibot.core.navigation.mapping.UnsupportedMapVersionException
import dev.mibot.core.security.HttpBearerPolicy
import com.google.gson.JsonParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * NAV-HTTP/1 的 HTTP 传输层（docs/contracts/system-contract.md §16）。
 *
 * 只走**只读/写地图与导航建议**接口，**不碰**任何运动、STOP、ARM、租约路径：`path` 永远是
 * 建议而非驾驶许可（`navigationAuthority=false`）。请求基址来自 ESP 连接端点；写请求（PUT/POST）
 * 带 `Authorization: Bearer <admin token>`，令牌由调用方以 provider 传入，**本类不存储、不记录
 * 令牌，也不把令牌拼进任何失败文案**。
 *
 * 传输与错误码映射严格照 §16.8：404→`HTTP_404`，401→`UNAUTHORIZED`，其它非 200→`HTTP_<码>`+响应体
 * 前 240 字符；不是 JSON 或缺 `nav`→`BAD_RESPONSE`；连接/超时→`TRANSPORT_FAILED`；地图版本/结构不符
 * →`UNSUPPORTED_MAP_VERSION` / `INVALID_MAP_FILE`。任何失败都以 [NavOutcome.Failed] / [MapResult.Failed]
 * 返回，界面必须显示，不静默吞掉。
 */
class NavHttpClient(
    private val baseUrl: () -> String,
    private val adminToken: () -> String?,
    okHttp: OkHttpClient? = null,
) {
    private val client: OkHttpClient = okHttp ?: OkHttpClient.Builder()
        .retryOnConnectionFailure(false)
        // Ruling #547 Q5: the ESP exposes only 7 lwIP sockets (measured `freeSockets=-1`
        // under App polling plus one probe script), so short-lived connections are the
        // bottleneck. Keep-Alive is required, but pooling alone reintroduces the original
        // bug this file was written around: the ESP closes idle sockets on its own, the
        // pool hands back a dead one, and the first request of a round (usually /api/odom)
        // throws IOException. The compromise is pooling *plus* a single retry for GET,
        // which is idempotent. POST is never retried — a repeated /api/motion could
        // double-execute a goal.
        .connectionPool(okhttp3.ConnectionPool(1, 5, TimeUnit.SECONDS))
        // At most 1 in-flight request per host: keeps total ESP httpd sockets <= 4/8 so
        // lru_purge_enable never evicts the control WebSocket during exploration.
        .dispatcher(okhttp3.Dispatcher().apply {
            maxRequests = 2
            maxRequestsPerHost = 1
        })
        .followRedirects(false)
        .followSslRedirects(false)
        .connectTimeout(4, TimeUnit.SECONDS)
        .readTimeout(12, TimeUnit.SECONDS)
        .callTimeout(16, TimeUnit.SECONDS)
        .build()

    /** GET /api/nav/state。 */
    suspend fun fetchState(): NavOutcome<NavSnapshot> {
        val url = navUrl("/api/nav/state")
            ?: return NavOutcome.Failed(NavFailureCodes.NOT_CONFIGURED, "尚未连接 ESP")
        if (!HttpBearerPolicy.allows(url)) return insecureEndpoint()
        return readEnvelope { Request.Builder().url(url).get().build() }
    }

    /** POST /api/nav/plan，顶层 `{x,y}`（世界坐标，米）。目标落到障碍/未知时设备必须拒绝。 */
    suspend fun plan(x: Double, y: Double): NavOutcome<NavSnapshot> {
        if (!x.isFinite() || !y.isFinite()) {
            return NavOutcome.Failed(NavFailureCodes.INVALID_REQUEST, "目标坐标不是有限数")
        }
        return postEnvelope("/api/nav/plan", NavRequestBodies.plan(x, y))
    }

    /** POST /api/nav/home，`{"action":"remember"|"plan"}`。 */
    suspend fun home(action: String): NavOutcome<NavSnapshot> =
        postEnvelope("/api/nav/home", NavRequestBodies.home(action))

    /**
     * GET /api/map/file：返回原始 MBT-MAP/1（可 gzip），用 core 的 [MapFileCodec] 严格校验后
     * 返回 [LoadedMap]。任一字段不符整文件拒绝，不部分应用。
     */
    suspend fun fetchMap(): MapResult = withContext(Dispatchers.IO) { downloadMap() }

    /** 阻塞实现：发请求与读取整包 body 都在 IO 线程上（[fetchMap] 负责调度）。 */
    private fun downloadMap(): MapResult {
        val url = navUrl("/api/map/file")
            ?: return MapResult.Failed(NavFailureCodes.NOT_CONFIGURED, "尚未连接 ESP")
        if (!HttpBearerPolicy.allows(url)) return MapResult.Failed(NavFailureCodes.INSECURE_ENDPOINT, INSECURE_DETAIL)
        val reply = bytesReply { Request.Builder().url(url).get().build() }
        if (reply.error != null) return MapResult.Failed(reply.errorCode, reply.error)
        if (reply.code == 404) return MapResult.Failed(NavFailureCodes.NOT_SERVED, "该设备不服务 /api/map/file")
        if (reply.code != 200) return MapResult.Failed(NavFailureCodes.http(reply.code),
            preview(reply.code, String(reply.bytes, Charsets.UTF_8)))
        val bytes = reply.bytes
        if (bytes.isEmpty()) return MapResult.Failed(NavFailureCodes.BAD_RESPONSE, "空响应体")
        return try {
            MapResult.Ok(MapFileCodec.decode(bytes))
        } catch (e: UnsupportedMapVersionException) {
            MapResult.Failed(NavFailureCodes.UNSUPPORTED_MAP, e.message ?: "地图版本不受支持")
        } catch (e: InvalidMapFileException) {
            MapResult.Failed(NavFailureCodes.INVALID_MAP, e.message ?: "地图文件结构无效")
        } catch (e: RuntimeException) {
            MapResult.Failed(NavFailureCodes.INVALID_MAP, "地图解码失败：${e.javaClass.simpleName}")
        }
    }

    /**
     * PUT /api/map/file：上传一份 MBT-MAP/1。需要 Bearer；成功 `MAP_STORED`。
     * 调用方应先用 [MapFileCodec.decode] 校验，避免把非法文件推到设备。
     */
    suspend fun uploadMap(bytes: ByteArray): NavOutcome<Unit> =
        withContext(Dispatchers.IO) { uploadMapBlocking(bytes) }

    /** 阻塞实现：上传与读响应体都在 IO 线程上（[uploadMap] 负责调度）。 */
    private fun uploadMapBlocking(bytes: ByteArray): NavOutcome<Unit> {
        val url = navUrl("/api/map/file")
            ?: return NavOutcome.Failed(NavFailureCodes.NOT_CONFIGURED, "尚未连接 ESP")
        if (!HttpBearerPolicy.allows(url)) return insecureEndpoint()
        val body = bytes.toRequestBody(MAP_MEDIA_TYPE)
        val reply = textReply {
            Request.Builder().url(url).put(body).also { bearer(it, url) }.build()
        }
        if (reply.error != null) return NavOutcome.Failed(reply.errorCode, reply.error)
        if (reply.code == 401) return NavOutcome.Failed(NavFailureCodes.UNAUTHORIZED, "缺少或错误的控制令牌")
        if (reply.code != 200) return NavOutcome.Failed(NavFailureCodes.http(reply.code), preview(reply.code, reply.text))
        return when (val parsed = NavJson.parseEnvelope(reply.text)) {
            is NavOutcome.Failed -> parsed
            is NavOutcome.Ok -> NavOutcome.Ok(Unit)
        }
    }

    /**
     * GET /api/lidar/map[?rev=N]：FM1828 实时栅格（LIDAR-MAP/1）。
     *
     * 带 `rev` 时设备若无新图会返回 `unchanged:true`，界面据此跳过重绘；404 表示本固件没有该
     * 接口（对应 [NavFailureCodes.NOT_SERVED]，与“设备没有地图”分开显示）。
     */
    suspend fun fetchLidarMap(rev: Long?): LidarMapResult =
        withContext(Dispatchers.IO) { downloadLidarMap(rev) }

    /** 阻塞实现：请求、读 body 与解析都在 IO 线程上（[fetchLidarMap] 负责调度）。 */
    private fun downloadLidarMap(rev: Long?): LidarMapResult {
        val base = navUrl("/api/lidar/map")
            ?: return LidarMapResult.Failed(NavFailureCodes.NOT_CONFIGURED, "尚未连接 ESP")
        if (!HttpBearerPolicy.allows(base)) {
            return LidarMapResult.Failed(NavFailureCodes.INSECURE_ENDPOINT, INSECURE_DETAIL)
        }
        val url = if (rev != null && rev >= 0) "$base?rev=$rev" else base
        val reply = textReply {
            Request.Builder().url(url).header("Cache-Control", "no-store").get().build()
        }
        if (reply.error != null) return LidarMapResult.Failed(reply.errorCode, reply.error)
        if (reply.code == 404) {
            return LidarMapResult.Failed(
                NavFailureCodes.NOT_SERVED, "该设备不服务 /api/lidar/map",
            )
        }
        if (reply.code != 200) {
            return LidarMapResult.Failed(NavFailureCodes.http(reply.code), preview(reply.code, reply.text))
        }
        if (reply.text.isEmpty()) return LidarMapResult.Failed(NavFailureCodes.BAD_RESPONSE, "空响应体")
        return LidarMapJson.parse(reply.text)
    }

    /** GET /api/lidar/map/info：只读的圈数/新鲜度摘要（WP-A2 段末等待）。 */
    suspend fun fetchLidarMapInfo(): LidarMapInfo? = withContext(Dispatchers.IO) { downloadLidarMapInfo() }

    private fun downloadLidarMapInfo(): LidarMapInfo? {
        val url = navUrl("/api/lidar/map/info") ?: return null
        if (!HttpBearerPolicy.allows(url)) return null
        val reply = textReply {
            Request.Builder().url(url).header("Cache-Control", "no-store").get().build()
        }
        if (reply.error != null || reply.code != 200 || reply.text.isEmpty()) return null
        return LidarMapInfoJson.parse(reply.text)
    }

    /** GET /api/odom：只取画机器人箭头用的位姿；读不到或字段非法就返回 null。 */
    suspend fun fetchOdomPose(): OdomPose? = withContext(Dispatchers.IO) { downloadOdomPose() }

    /** 阻塞实现：请求与读 body 都在 IO 线程上（[fetchOdomPose] 负责调度）。 */
    private fun downloadOdomPose(): OdomPose? {
        val url = navUrl("/api/odom") ?: return null
        if (!HttpBearerPolicy.allows(url)) return null
        val reply = textReply {
            Request.Builder().url(url).header("Cache-Control", "no-store").get().build()
        }
        if (reply.error != null || reply.code != 200 || reply.text.isEmpty()) return null
        return OdomPoseJson.parse(reply.text)
    }

    /**
     * POST /api/lidar/start（空 body，Bearer）：把 FM1828 UART 会话排队启动。
     *
     * 只启动传感器会话，不产生任何运动；固件自己的 `LIDAR_START_QUEUED_HTTP` /
     * `LIDAR_ALREADY_STARTED` / 拒绝 token 原样返回，界面与探索协调器不得改写成成功。
     */
    suspend fun startLidar(): LidarStartResult =
        withContext(Dispatchers.IO) { startLidarBlocking() }

    /** 阻塞实现：请求与 body 读取都在 IO 线程上（[startLidar] 负责调度）。 */
    private fun startLidarBlocking(): LidarStartResult {
        val url = navUrl("/api/lidar/start")
            ?: return LidarStartResult.Failed(NavFailureCodes.NOT_CONFIGURED, "尚未连接 ESP")
        if (!HttpBearerPolicy.allows(url)) {
            return LidarStartResult.Failed(NavFailureCodes.INSECURE_ENDPOINT, INSECURE_DETAIL)
        }
        val reply = textReply {
            Request.Builder().url(url).post(ByteArray(0).toRequestBody(null))
                .also { bearer(it, url) }.build()
        }
        if (reply.error != null) {
            return LidarStartResult.Failed(reply.errorCode, reply.error)
        }
        if (reply.code == 401) {
            return LidarStartResult.Failed(NavFailureCodes.UNAUTHORIZED, "缺少或错误的控制令牌")
        }
        if (reply.code == 404) {
            return LidarStartResult.Failed(NavFailureCodes.NOT_SERVED, "该设备不服务 /api/lidar/start")
        }
        if (reply.code != 200) {
            return LidarStartResult.Failed(NavFailureCodes.http(reply.code),
                preview(reply.code, reply.text))
        }
        if (reply.text.isEmpty()) {
            return LidarStartResult.Failed(NavFailureCodes.BAD_RESPONSE, "空响应体")
        }
        return try {
            val root = JsonParser.parseString(reply.text).asJsonObject
            val code = if (root.has("result")) root.get("result").asString else "LIDAR_START"
            if (root.get("ok")?.asBoolean == true) {
                LidarStartResult.Started(code)
            } else {
                val detail = if (root.has("detail")) root.get("detail").asString
                else if (root.has("reason")) root.get("reason").asString
                else "设备拒绝启动激光"
                LidarStartResult.Failed(code, detail)
            }
        } catch (e: RuntimeException) {
            LidarStartResult.Failed(NavFailureCodes.BAD_RESPONSE,
                "响应不是 JSON：${e.javaClass.simpleName}")
        }
    }

    /** GET /api/lidar：当前一圈原始点云（`points=[[原始角,距离mm],...]`）；每轮重新取，不缓存。 */
    suspend fun fetchLidarScan(): LidarScan? = withContext(Dispatchers.IO) { downloadLidarScan() }

    /**
     * GET /api/lidar 的原始文档，供 core 的 [dev.mibot.core.navigation.mapping.LidarSweepParser]
     * 走既有的 fresh/coverage/epoch 门限；UI 的轻量点云仍用 [fetchLidarScan]。
     */
    suspend fun fetchLidarDocument(): String? =
        withContext(Dispatchers.IO) { downloadLidarDocument() }

    /** 阻塞实现：请求与 body 读取都在 IO 线程上（[fetchLidarDocument] 负责调度）。 */
    private fun downloadLidarDocument(): String? {
        val url = navUrl("/api/lidar") ?: return null
        if (!HttpBearerPolicy.allows(url)) return null
        val reply = textReply {
            Request.Builder().url(url).header("Cache-Control", "no-store").get().build()
        }
        if (reply.error != null || reply.code != 200 || reply.text.isEmpty()) return null
        return reply.text
    }

    /** 阻塞实现：请求与读 body 都在 IO 线程上（[fetchLidarScan] 负责调度）。 */
    private fun downloadLidarScan(): LidarScan? {
        val url = navUrl("/api/lidar") ?: return null
        if (!HttpBearerPolicy.allows(url)) return null
        val reply = textReply {
            Request.Builder().url(url).header("Cache-Control", "no-store").get().build()
        }
        if (reply.error != null || reply.code != 200 || reply.text.isEmpty()) return null
        return LidarScanJson.parse(reply.text)
    }

    private suspend fun postEnvelope(path: String, json: String): NavOutcome<NavSnapshot> {
        val url = navUrl(path)
            ?: return NavOutcome.Failed(NavFailureCodes.NOT_CONFIGURED, "尚未连接 ESP")
        if (!HttpBearerPolicy.allows(url)) return insecureEndpoint()
        return readEnvelope {
            Request.Builder().url(url)
                .post(json.toRequestBody(JSON_MEDIA_TYPE))
                .also { bearer(it, url) }.build()
        }
    }

    private suspend fun readEnvelope(build: () -> Request): NavOutcome<NavSnapshot> =
        withContext(Dispatchers.IO) { readEnvelopeBlocking(build) }

    /** 阻塞实现：请求与读 body 都在 IO 线程上（[readEnvelope] 负责调度）。 */
    private fun readEnvelopeBlocking(build: () -> Request): NavOutcome<NavSnapshot> {
        val reply = textReply(build)
        if (reply.error != null) return NavOutcome.Failed(reply.errorCode, reply.error)
        if (reply.code == 401) return NavOutcome.Failed(NavFailureCodes.UNAUTHORIZED, "缺少或错误的控制令牌")
        if (reply.code == 404) return NavOutcome.Failed(NavFailureCodes.NOT_SERVED, "该设备不服务此路径")
        if (reply.code != 200) return NavOutcome.Failed(NavFailureCodes.http(reply.code), preview(reply.code, reply.text))
        if (reply.text.isEmpty()) return NavOutcome.Failed(NavFailureCodes.BAD_RESPONSE, "空响应体")
        return NavJson.parseEnvelope(reply.text)
    }

    /** 一次完整 GET/POST 交换。**调用方必须已处于 [Dispatchers.IO]**：阻塞读 socket 漏回主线程会直接 NetworkOnMainThread 崩溃。 */
    private class TextReply(val code: Int, val text: String, val error: String?,
        val errorCode: String = NavFailureCodes.TRANSPORT)

    private class BytesReply(val code: Int, val bytes: ByteArray, val error: String?,
        val errorCode: String = NavFailureCodes.TRANSPORT)

    /** Request construction (including URL parsing and the bearer provider) runs inside the try. */
    private fun textReply(build: () -> Request): TextReply {
        return try {
            executeOnce(build)
        } catch (e: IOException) {
            // A connection the ESP closed while it sat idle in the pool surfaces here as
            // IOException. GET is idempotent, so one retry on a fresh connection is safe and
            // is what makes Keep-Alive usable at all. POST is deliberately not retried: a
            // repeated /api/motion could execute the same goal twice.
            if (build().method == "GET") {
                try {
                    executeOnce(build)
                } catch (retry: IOException) {
                    TextReply(0, "", retry.javaClass.simpleName)
                }
            } else {
                TextReply(0, "", e.javaClass.simpleName)
            }
        } catch (e: NavRequestException) {
            TextReply(0, "", e.detail, e.code)
        } catch (e: IllegalArgumentException) {
            // Bad baseUrl/host/path: an illegal URL used to throw from Request.Builder().url()
            // outside this try and crash the caller. No request has been sent.
            TextReply(0, "", "请求地址无效：${e.message?.take(120) ?: e.javaClass.simpleName}",
                NavFailureCodes.INVALID_REQUEST)
        }
    }

    private fun executeOnce(build: () -> Request): TextReply =
        client.newCall(build()).execute().use { r ->
            TextReply(r.code, r.body?.string() ?: "", null)
        }

    private fun bytesReply(build: () -> Request): BytesReply {
        return try {
            client.newCall(build()).execute().use { r ->
                BytesReply(r.code, r.body?.bytes() ?: ByteArray(0), null)
            }
        } catch (e: IOException) {
            BytesReply(0, ByteArray(0), e.javaClass.simpleName)
        } catch (e: NavRequestException) {
            BytesReply(0, ByteArray(0), e.detail, e.code)
        } catch (e: IllegalArgumentException) {
            BytesReply(0, ByteArray(0),
                "请求地址无效：${e.message?.take(120) ?: e.javaClass.simpleName}",
                NavFailureCodes.INVALID_REQUEST)
        }
    }

    /** A request that could not be built for a known reason; never sent, never reported as a device 401. */
    private class NavRequestException(val code: String, val detail: String) : RuntimeException(detail)

    /** 阻塞调用。**调用方必须已处于 [Dispatchers.IO]**（LIDAR 类接口统一经 [textReply] 进入）。 */
    private fun execute(request: Request): okhttp3.Response = client.newCall(request).execute()

    /** 非 200 时给界面看的响应体摘要（最多 240 字），不包含令牌。 */
    private fun bodyPreview(response: okhttp3.Response): String =
        runCatching { response.body?.string() ?: "" }.getOrDefault("")
            .take(240)
            .ifBlank { "无响应体" }

    private fun bearer(builder: Request.Builder, url: String) {
        // A provider failure must not be swallowed into an unauthenticated request: that turns a
        // local token error into a misleading device 401. Failure is reported as its own code.
        val token = try {
            adminToken()?.trim()
        } catch (e: Exception) {
            throw NavRequestException(NavFailureCodes.TOKEN_UNAVAILABLE,
                "控制令牌读取失败：${e.javaClass.simpleName}")
        }
        if (!token.isNullOrEmpty() && HttpBearerPolicy.allows(url)) builder.header("Authorization", "Bearer $token")
    }

    /** Callers must refuse before building a request; a stripped header is not a refusal. */
    private fun insecureEndpoint() = NavOutcome.Failed(NavFailureCodes.INSECURE_ENDPOINT, INSECURE_DETAIL)

    /** 基址 + 路径；基址为空（还没连 ESP）时返回 null，调用方报 NOT_CONFIGURED 而不是拼出坏 URL。 */
    private fun navUrl(path: String): String? {
        val base = baseUrl().trim().trimEnd('/')
        if (base.isEmpty()) return null
        return (if (base.startsWith("http://") || base.startsWith("https://")) base else "http://$base") + path
    }

    /** 供界面显示当前基址；未连接返回 null。**不含令牌**。 */
    fun baseLabel(): String? {
        val base = baseUrl().trim().trimEnd('/')
        if (base.isEmpty()) return null
        return if (base.startsWith("http://") || base.startsWith("https://")) base else "http://$base"
    }

    private fun preview(code: Int, text: String): String {
        val trimmed = text.take(240)
        return if (trimmed.isNotBlank()) trimmed else "HTTP $code"
    }

    private companion object {
        val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        val MAP_MEDIA_TYPE = "application/vnd.mibot.mbtmap".toMediaType()
        const val INSECURE_DETAIL = "拒绝向非本机/局域网明文地址发送请求（Nav 只允许本机/局域网或 https）"
    }
}

/** 地图下载结果。 */
sealed interface MapResult {
    data class Ok(val map: LoadedMap) : MapResult
    data class Failed(val code: String, val detail: String) : MapResult
}
