package dev.mibot.runtime.config

/**
 * Tailscale 配置入口（**只保存字段，不做自动登录/不启 VPN**）。
 *
 * MiBot 不内嵌 Tailscale 客户端，也不替用户持有点对点身份；这里存的是“怎么找到本机/设备”的
 * 信息：设备主机名或 100.x.y.z 地址、所属 tailnet、可选的预授权密钥（供用户在系统 Tailscale
 * 客户端里手动使用）。校验全部是纯函数，可在 JVM 单测里复核，不依赖 Android。
 */
data class TailscaleConfig(
    val host: String = "",
    val tailnet: String = "",
    val authKeyPresent: Boolean = false,
) {
    val configured: Boolean get() = host.isNotBlank()
}

/** 校验结果：成功带规范化的值，失败带可直接显示的中文原因。 */
sealed interface FieldResult {
    data class Ok(val value: String) : FieldResult
    data class Invalid(val reason: String) : FieldResult
}

object TailscaleValidation {
    const val MAX_HOST = 253
    const val MAX_TAILNET = 253
    const val MIN_KEY = 16
    const val MAX_KEY = 512

    private val HOSTNAME = Regex("([A-Za-z0-9]([A-Za-z0-9-]{0,61}[A-Za-z0-9])?)(\\.[A-Za-z0-9]([A-Za-z0-9-]{0,61}[A-Za-z0-9])?)*")
    private val IPV4 = Regex("(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})")

    /** 主机名或 IP，可带 `:端口`（1–65535）。空白/超长/非法字符都拒绝，不落盘。 */
    fun validateHost(raw: String): FieldResult {
        val v = raw.trim()
        if (v.isEmpty()) return FieldResult.Invalid("主机名或 IP 不能为空")
        if (v.length > MAX_HOST) return FieldResult.Invalid("超过 $MAX_HOST 个字符")
        val hostPart = v.substringBefore(':')
        val portPart = v.substringAfter(':', "")
        if (v.contains(':')) {
            val port = portPart.toIntOrNull()
            if (port == null || port !in 1..65535) return FieldResult.Invalid("端口需为 1–65535")
        }
        if (isIpv4(hostPart)) return FieldResult.Ok(v)
        // 形如 a.b.c.d 但八位组越界：是坏 IP，不当作主机名放过去。
        if (IPV4.matches(hostPart)) return FieldResult.Invalid("IPv4 的每个八位组需在 0–255")
        if (!HOSTNAME.matches(hostPart)) return FieldResult.Invalid("不是合法的主机名或 IPv4")
        return FieldResult.Ok(v.lowercase())
    }

    /** tailnet 名称可空（留空表示用账号默认 tailnet）；非空时只接受主机名形式。 */
    fun validateTailnet(raw: String): FieldResult {
        val v = raw.trim()
        if (v.isEmpty()) return FieldResult.Ok("")
        if (v.length > MAX_TAILNET) return FieldResult.Invalid("超过 $MAX_TAILNET 个字符")
        if (!HOSTNAME.matches(v)) return FieldResult.Invalid("只能包含字母、数字、点和连字符")
        return FieldResult.Ok(v.lowercase())
    }

    /**
     * 预授权密钥可空（留空＝清空/不使用）；非空时按 [CloudKeyStore] 的安全存储约束校验：
     * 16–512 个可打印 ASCII 字符。**只在内存里做长度与字符集判断，不记录内容。**
     */
    fun validateAuthKey(raw: String): FieldResult {
        val v = raw.trim()
        if (v.isEmpty()) return FieldResult.Ok("")
        if (v.length !in MIN_KEY..MAX_KEY) return FieldResult.Invalid("密钥需为 $MIN_KEY–$MAX_KEY 个字符")
        if (v.any { it.code !in 33..126 }) return FieldResult.Invalid("密钥只能包含可打印 ASCII 字符")
        return FieldResult.Ok(v)
    }

    /** 脱敏指纹：只回“有没有 + 末 4 位”，绝不回完整密钥。 */
    fun mask(key: String?): String? {
        if (key.isNullOrBlank()) return null
        val tail = if (key.length >= 4) key.takeLast(4) else ""
        return "tskey-***$tail"
    }

    private fun isIpv4(part: String): Boolean {
        val m = IPV4.matchEntire(part) ?: return false
        return (1..4).all { i -> m.groupValues[i].toInt() in 0..255 }
    }
}
