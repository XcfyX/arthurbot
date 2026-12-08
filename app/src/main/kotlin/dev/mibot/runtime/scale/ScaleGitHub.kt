package dev.mibot.runtime.scale

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.util.Base64
import dev.mibot.core.scale.ScaleRecord
import dev.mibot.runtime.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.Dns
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit

/**
 * 记录仓库读写（GitHub Contents API）。
 *
 * 网络选择是硬要求：Mi9 必须一直挂在 ESP 的 AP 上，所以外网请求一律绑定到
 * [networkProvider] 给出的“已验证可上外网”的那条 Network（蜂窝或家里的 Wi-Fi），
 * 不切换默认网络、不断开 ESP 连接。拿不到这样的网络就判离线，记录留在本地队列。
 */
class ScaleGitHub(
    context: Context,
    private val networkProvider: () -> Network?,
    private val repo: String = BuildConfig.AFU_GITHUB_REPO,
    private val branch: String = BuildConfig.AFU_GITHUB_BRANCH,
    private val token: String = BuildConfig.AFU_GITHUB_TOKEN,
) {
    class Offline(message: String) : Exception(message)
    class UploadError(message: String) : Exception(message)

    private data class FileContent(val text: String, val sha: String)

    private val connectivity = context.getSystemService(ConnectivityManager::class.java)
    private val jsonType = "application/json; charset=utf-8".toMediaType()

    val configured: Boolean get() = repo.isNotBlank() && token.isNotBlank()

    /** 只有“已验证能上外网”的网络才允许承载上传。 */
    private fun requireEgressNetwork(): Network {
        val network = networkProvider() ?: connectivity?.activeNetwork
            ?: throw Offline("没有可用的外网（ESP 的 AP 不算）")
        val caps = connectivity?.getNetworkCapabilities(network)
            ?: throw Offline("外网能力未知")
        if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) ||
            !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        ) {
            throw Offline("当前网络未验证可上外网")
        }
        return network
    }

    private fun client(network: Network): OkHttpClient = OkHttpClient.Builder()
        .callTimeout(30, TimeUnit.SECONDS)
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .followRedirects(false)
        .followSslRedirects(false)
        .retryOnConnectionFailure(false)
        .socketFactory(network.socketFactory)
        .dns(object : Dns {
            override fun lookup(hostname: String): List<InetAddress> = network.getAllByName(hostname).toList()
        })
        .build()

    private fun request(path: String, raw: Boolean, withRef: Boolean = true): Request.Builder {
        val builder = Request.Builder()
            .url(ScaleGitHubUrls.contents(repo, path, branch, withRef))
            .header("Accept", if (raw) "application/vnd.github.raw" else "application/vnd.github+json")
            .header("X-GitHub-Api-Version", "2022-11-28")
            .header("User-Agent", "MiBot9-Scale/1.0")
        // 令牌缺失时不要把空的 `Bearer ` 头发出去；上传路径由 [configured] 提前报“未配置”。
        if (token.isNotBlank()) builder.header("Authorization", "Bearer $token")
        return builder
    }

    private inline fun <T> io(block: () -> T): T = runCatching(block).getOrElse { error ->
        when (error) {
            is Offline, is UploadError -> throw error
            is UnknownHostException -> throw Offline("域名解析失败：${error.message}")
            is SocketTimeoutException -> throw Offline("外网超时：${error.message}")
            is java.io.IOException -> throw Offline("外网不可用：${error.message}")
            else -> throw UploadError(error.message ?: error.javaClass.simpleName)
        }
    }

    suspend fun fetchProfilesJson(): String? = withContext(Dispatchers.IO) {
        io {
            val network = requireEgressNetwork()
            client(network).newCall(request("profiles.json", raw = true).get().build()).execute().use { response ->
                if (response.code == 404) return@io null
                if (response.code != 200) throw UploadError("profiles.json HTTP ${response.code}")
                response.body?.string()
            }
        }
    }

    /**
     * 首次运行时把仓库里已有的月度记录全部拉回本地，作为历史基线。
     * 只要有一个文件读不到就整体失败 —— 半份基线会把趋势算错。
     */
    suspend fun fetchAllRecords(): List<ScaleRecord> = withContext(Dispatchers.IO) {
        io {
            val network = requireEgressNetwork()
            val client = client(network)
            // The listing must come from the same branch the upload writes to; without `?ref`
            // GitHub answers for the default branch and the baseline would be wrong on any other.
            val listing = client.newCall(request("records", raw = false, withRef = true).get().build()).execute().use { response ->
                if (response.code == 404) return@io emptyList()
                if (response.code != 200) throw UploadError("records 目录 HTTP ${response.code}")
                JSONArray(response.body?.string() ?: "[]")
            }
            val out = ArrayList<ScaleRecord>(256)
            for (i in 0 until listing.length()) {
                val item = listing.optJSONObject(i) ?: continue
                val name = item.optString("name", "")
                if (!name.endsWith(".jsonl")) continue
                val text = client.newCall(request("records/$name", raw = true).get().build()).execute().use { response ->
                    if (response.code != 200) throw UploadError("$name HTTP ${response.code}")
                    response.body?.string() ?: ""
                }
                text.lineSequence().mapNotNull { ScaleRecord.fromJsonLine(it) }.forEach { out.add(it) }
            }
            out.sortedBy { it.ts }
        }
    }

    /** 追加一行到 `records/YYYY-MM.jsonl`，返回新提交的 SHA；记录已存在时返回 "already"。 */
    suspend fun appendLine(record: ScaleRecord): String = withContext(Dispatchers.IO) {
        io {
            if (!configured) throw UploadError("未配置记录仓库地址或凭据")
            val path = "records/${record.month}.jsonl"
            val line = record.toJsonLine()
            var lastError = "unknown"
            repeat(4) { attempt ->
                val network = requireEgressNetwork()
                val client = client(network)
                val current = getFile(client, path)
                val plan = ScaleSyncPolicy.plan(current?.text, record.recordId, line)
                val body = when (plan) {
                    ScaleSyncPlan.Already -> return@io "already"
                    is ScaleSyncPlan.Append -> plan.body
                    is ScaleSyncPlan.Replace -> plan.body
                }
                val payload = JSONObject()
                    .put("message", "scale: ${record.recordId} ${record.userId} ${record.weightKg}kg")
                    .put("content", Base64.encodeToString(body.toByteArray(Charsets.UTF_8), Base64.NO_WRAP))
                    .put("branch", branch)
                current?.sha?.let { payload.put("sha", it) }
                // The target branch travels in the JSON body; a `?ref` query here would only
                // confuse servers/proxies and is not part of the PUT contract.
                val put = client.newCall(
                    request(path, raw = false, withRef = false)
                        .put(payload.toString().toRequestBody(jsonType))
                        .build()
                ).execute()
                put.use { response ->
                    val text = response.body?.string() ?: ""
                    if (response.code == 200 || response.code == 201) {
                        return@io runCatching {
                            JSONObject(text).getJSONObject("commit").getString("sha")
                        }.getOrDefault("unknown")
                    }
                    lastError = "HTTP ${response.code}"
                    // 409/422 = 别人刚改过同一个文件（sha 过期），重新拉取后再试。
                    if (response.code != 409 && response.code != 422) throw UploadError("上传失败 $lastError")
                }
                delay(300L * (attempt + 1))
            }
            throw UploadError("连续冲突，稍后重试（$lastError）")
        }
    }

    private fun getFile(client: OkHttpClient, path: String): FileContent? {
        // The `sha` used for the conditional PUT must belong to the configured branch.
        client.newCall(request(path, raw = false, withRef = true).get().build()).execute().use { response ->
            if (response.code == 404) return null
            if (response.code != 200) throw UploadError("$path HTTP ${response.code}")
            val root = JSONObject(response.body?.string() ?: "{}")
            val encoded = root.optString("content", "").replace("\n", "")
            val sha = root.optString("sha", "")
            val bytes = if (encoded.isEmpty()) ByteArray(0) else Base64.decode(encoded, Base64.DEFAULT)
            return FileContent(bytes.toString(Charsets.UTF_8), sha)
        }
    }
}
