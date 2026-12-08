package dev.mibot.host.remoteconfig

import java.security.SecureRandom

/**
 * 远程配置中心的协议与纯策略。
 *
 * 这一层完全不引用 Android：JSON 契约、地址筛选、端口顺延、Token 生成都能在 JVM 单测里复核。
 * App 侧只负责实现 [RemoteConfigApi]，把设置读写与云台/云端动作接到真实状态流。
 */

/**
 * `type=action` 字段里的一个按钮，形状与配网页约定的一致：
 * `[{"key","label","endpoint","method"}]`，点击后按 [method] 请求 [endpoint]。
 */
data class ConfigAction(
    val key: String,
    val label: String,
    val endpoint: String,
    val method: String = "POST",
)

/** 配置页的一个字段；字段顺序就是页面顺序。 */
data class ConfigField(
    val key: String,
    val label: String,
    /** text | password | number | select | toggle | readonly | action —— 与配网页的渲染类型一一对应 */
    val type: String,
    val value: String,
    val options: List<String>? = null,
    val placeholder: String? = null,
    val help: String? = null,
    val secret: Boolean = false,
    val maskedValue: String? = null,
    val hasValue: Boolean = false,
    /** 仅 `type=action` 使用；缺省时页面按 key 里的 recenter/zero 推断端点。 */
    val actions: List<ConfigAction>? = null,
)

data class ConfigGroup(val id: String, val title: String, val fields: List<ConfigField>)

data class ConfigUpdateResult(val ok: Boolean, val changed: List<String>)

/** `POST /api/test-cloud` 的应答；statusCode 可以为 null（连不上/超时）。 */
data class CloudProbeJson(val ok: Boolean, val statusCode: Int?, val latencyMs: Int, val message: String)

/** 云台 recenter/zero 的应答。 */
data class GimbalJson(val ok: Boolean, val yawDeg: Double, val message: String)

data class NetworkFace(val name: String, val ipv4Addresses: List<String>)

/**
 * 一条可访问地址；[label] 是页面展示的 `[Tailscale]` / `[局域网]`，[isTailscale] 用于排序与主地址选择。
 */
data class ServerAddress(val label: String, val host: String, val isTailscale: Boolean)

interface RemoteConfigApi {
    fun readConfig(): List<ConfigGroup>
    fun applyUpdates(updates: Map<String, String>): ConfigUpdateResult
    fun testCloud(): CloudProbeJson
    fun gimbalRecenter(): GimbalJson
    fun gimbalZero(): GimbalJson
    /** 读取 `assets/remote-config/index.html`；缺失时返回 null，由服务器给内置报错页。 */
    fun html(): String?
    /** 当前机器上的 IPv4 网卡快照；测试可注入假列表。 */
    fun networkFaces(): List<NetworkFace>
}

/**
 * 地址筛选：
 * - IPv4 落在 100.64.0.0/10 且网卡名带 `tun`/`tailscale` → `[Tailscale]`；
 * - 其余非回环 IPv4 → `[局域网]`；
 * - 两者都在时先 Tailscale、后局域网（[ordered] 给出主地址与备选）。
 */
object IpSelection {
    fun isLoopback(ip: String): Boolean = ip.startsWith("127.") || ip == "0.0.0.0"

    /** 100.64.0.0/10 = 100.64.0.0 – 100.127.255.255。 */
    fun isTailscaleCgnat(ip: String): Boolean {
        val parts = ip.split('.')
        if (parts.size != 4) return false
        val a = parts[0].toIntOrNull() ?: return false
        val b = parts[1].toIntOrNull() ?: return false
        return a == 100 && b in 64..127
    }

    fun isTailscaleInterface(name: String): Boolean =
        name.contains("tun", ignoreCase = true) || name.contains("tailscale", ignoreCase = true)

    fun select(faces: List<NetworkFace>): List<ServerAddress> {
        val tailscale = mutableListOf<ServerAddress>()
        val lan = mutableListOf<ServerAddress>()
        for (face in faces) {
            for (ip in face.ipv4Addresses) {
                when {
                    isLoopback(ip) -> Unit
                    isTailscaleCgnat(ip) && isTailscaleInterface(face.name) ->
                        tailscale += ServerAddress("[Tailscale]", ip, true)
                    isTailscaleCgnat(ip) -> Unit // CGNAT on a non-tunnel interface is never a LAN address.
                    else -> lan += ServerAddress("[局域网]", ip, false)
                }
            }
        }
        return tailscale + lan
    }

    /** 主地址优先 Tailscale；没有 Tailscale 时用第一条局域网。都没有则为 null。 */
    fun primary(addresses: List<ServerAddress>): ServerAddress? =
        addresses.firstOrNull { it.isTailscale } ?: addresses.firstOrNull()

    /** [primary] 之外的备选（例如 Tailscale 在线时的局域网地址）。 */
    fun alternates(addresses: List<ServerAddress>): List<ServerAddress> =
        primary(addresses)?.let { p -> addresses.filter { it != p } } ?: emptyList()
}

/** 每次开启生成 16–24 位的会话 Token；字符集去掉易混淆字符。 */
object SessionToken {
    private const val ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz23456789"

    fun generate(random: SecureRandom, length: Int = 20): String {
        require(length in 16..24) { "token length must be 16..24" }
        val builder = StringBuilder(length)
        repeat(length) { builder.append(ALPHABET[random.nextInt(ALPHABET.length)]) }
        return builder.toString()
    }
}
