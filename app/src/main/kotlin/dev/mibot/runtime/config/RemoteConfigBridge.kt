package dev.mibot.runtime.config

import android.app.Application
import dev.mibot.core.brain.CloudConnectionProbe
import dev.mibot.core.brain.CloudEndpoint
import dev.mibot.host.remoteconfig.CloudProbeJson
import dev.mibot.host.remoteconfig.ConfigGroup
import dev.mibot.host.remoteconfig.ConfigUpdateResult
import dev.mibot.host.remoteconfig.GimbalJson
import dev.mibot.host.remoteconfig.NetworkFace
import dev.mibot.host.remoteconfig.RemoteConfigApi
import dev.mibot.runtime.brain.CloudKeyStore
import java.net.Inet4Address
import java.net.NetworkInterface

/** 配网页 UI 需要的全部状态：地址、Token、二维码文本都在这里，Compose 只读不推断。 */
data class RemoteConfigUiState(
    val enabled: Boolean = false,
    val port: Int? = null,
    val token: String? = null,
    /** 主地址（优先 Tailscale）。 */
    val primaryLabel: String? = null,
    val primaryUrl: String? = null,
    /** 备选地址（Tailscale 在线时的局域网地址等）。 */
    val alternates: List<Pair<String, String>> = emptyList(),
    val message: String = "",
) {
    override fun toString(): String =
        "RemoteConfigUiState(enabled=$enabled, port=$port, token=${dev.mibot.core.security.Redaction.mask(token)}, " +
            "primaryLabel=$primaryLabel, primaryUrl=${dev.mibot.core.security.Redaction.text(primaryUrl.orEmpty())}, " +
            "alternates=${alternates.map { (label, url) -> "$label=" + dev.mibot.core.security.Redaction.text(url) }}, " +
            "message=${dev.mibot.core.security.Redaction.text(message)})"
}

/**
 * 把配置页接到 App 的真实状态：设置读写、云连通性探测、云台回中/零点、网卡枚举、页面资产。
 *
 * 这一层刻意很薄——真正的校验/持久化在 [ConfigState]/[SettingsCatalog]，协议在 :host。
 * 因此网页与手机屏幕读到的**永远是同一份状态**，不会出现"网页改了但 App 不知道"。
 */
class RemoteConfigBridge(
    private val app: Application,
    private val config: ConfigState,
    private val keys: CloudKeyStore,
    private val yawDeg: () -> Double,
) : RemoteConfigApi {

    companion object {
        const val PAGE_ASSET = "remote-config/index.html"
    }

    override fun readConfig(): List<ConfigGroup> {
        val snapshot = config.refresh().let { s ->
            // 指纹每次现读：密钥可能在手机上被删掉/覆盖，页面不能显示过期的"已保存"。
            s.copy(
                cloudKeyMasked = runCatching { CloudEndpoint.maskKey(keys.read()) }.getOrNull(),
                cloudKeyPresent = runCatching { keys.configured() }.getOrDefault(false),
                gimbalYawDeg = runCatching { yawDeg() }.getOrDefault(0.0),
            )
        }
        return SettingsCatalog.groups(snapshot)
    }

    override fun applyUpdates(updates: Map<String, String>): ConfigUpdateResult {
        val result = config.apply(updates)
        // ok 只在全部键都成功时为 true；部分成功仍把 changed 交给页面显示。
        return ConfigUpdateResult(ok = result.errors.isEmpty(), changed = result.changed)
    }

    override fun testCloud(): CloudProbeJson {
        val snapshot = config.refresh()
        val key = runCatching { keys.read() }.getOrNull()
        val result = CloudConnectionProbe.probe(
            snapshot.cloudBaseUrl, snapshot.cloudModel, key, snapshot.cloudTimeoutSeconds * 1_000,
        )
        return CloudProbeJson(result.ok, result.statusCode, result.latencyMs, result.message)
    }

    override fun gimbalRecenter(): GimbalJson = config.recenter()

    override fun gimbalZero(): GimbalJson = config.zero()

    override fun html(): String? = runCatching {
        app.assets.open(PAGE_ASSET).use { it.readBytes().toString(Charsets.UTF_8) }
    }.getOrNull()

    /**
     * IPv4 网卡快照。只读地址与网卡名，不触发连接；[dev.mibot.host.remoteconfig.IpSelection]
     * 负责区分 `[Tailscale]` 与 `[局域网]`，这里不做任何"取第一个地址"的猜测。
     */
    override fun networkFaces(): List<NetworkFace> = runCatching {
        NetworkInterface.getNetworkInterfaces()?.toList().orEmpty().map { face ->
            val v4 = face.inetAddresses.toList()
                .filter { it is Inet4Address }
                .mapNotNull { it.hostAddress?.substringBefore('%') }
                .filter { it.isNotBlank() }
            NetworkFace(face.name ?: "", v4)
        }
    }.getOrDefault(emptyList())
}
