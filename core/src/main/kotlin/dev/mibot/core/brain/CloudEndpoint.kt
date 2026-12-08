package dev.mibot.core.brain

/**
 * 云端大模型（OpenAI 兼容）的地址与模型校验，纯 Kotlin、不引用 Android。
 *
 * 用户在过去只能选一个写死的 `https://api.inai.top/v1/chat/completions` 和四个白名单模型。
 * 现在改成「任意 OpenAI 兼容 Base URL + 任意模型 ID」，所以这里只做两件事：
 *
 * - **地址归一化**：容忍末尾有无 `/`、是否带 `/v1`、是否直接粘了完整的 `/chat/completions`，
 *   统一得到一个唯一 base，再拼一次 `/chat/completions`。只接受 `http`/`https`。
 * - **模型 ID 校验**：非空、长度受限、不含控制字符。不再命中旧白名单。
 *
 * 归一化结果同时给出 base 和最终请求地址，调用方不需要自己拼字符串，也就不会出现
 * `.../v1/v1/chat/completions` 这种重复路径。
 */
object CloudEndpoint {
    /** 旧端点降级为默认值：内容不变，只是不再强制。 */
    const val DEFAULT_BASE_URL = "https://api.inai.top/v1"
    const val DEFAULT_MODEL = "gpt-5.6-terra"
    const val COMPLETIONS_PATH = "/chat/completions"
    const val MAX_MODEL_LENGTH = 120

    sealed interface Normalized {
        data class Ok(val baseUrl: String, val chatUrl: String, val host: String) : Normalized
        data class Invalid(val reason: String) : Normalized
    }

    /**
     * 把用户输入归一成一个 OpenAI 兼容 base。
     *
     * 规则：
     * 1. 去掉首尾空白；空串 -> EMPTY_URL。
     * 2. 必须是 http/https；host 必须非空，否则 SCHEME_NOT_HTTP / HOST_MISSING。
     * 3. 去掉末尾 `/`；若路径以 `/chat/completions` 结尾则剥掉，避免重复拼接。
     * 4. query/fragment 不参与 base（请求地址由 base + 固定路径构成）。
     */
    fun normalize(raw: String?): Normalized {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) return Normalized.Invalid("EMPTY_URL")
        val uri = try {
            java.net.URI(text)
        } catch (_: Exception) {
            return Normalized.Invalid("MALFORMED_URL")
        }
        val scheme = uri.scheme?.lowercase()
        if (scheme != "http" && scheme != "https") return Normalized.Invalid("SCHEME_NOT_HTTP")
        val host = uri.host
        if (host.isNullOrBlank()) return Normalized.Invalid("HOST_MISSING")

        var path = uri.rawPath.orEmpty().trimEnd('/')
        if (path.endsWith(COMPLETIONS_PATH)) {
            path = path.removeSuffix(COMPLETIONS_PATH).trimEnd('/')
        }
        val authority = host + if (uri.port > 0) ":${uri.port}" else ""
        val base = "$scheme://$authority$path"
        return Normalized.Ok(base, "$base$COMPLETIONS_PATH", host)
    }

    /** 模型 ID：非空、长度受限、无控制字符。旧白名单不再是准入条件。 */
    fun isValidModel(model: String?): Boolean {
        val text = model?.trim().orEmpty()
        return text.isNotEmpty() && text.length <= MAX_MODEL_LENGTH && text.none { it.code in 0..31 || it.code == 127 }
    }

    /** 只把密钥指纹用于展示，绝不返回明文。 */
    fun maskKey(value: String?): String? {
        val text = value?.trim().orEmpty()
        if (text.isEmpty()) return null
        return if (text.length <= 7) "***"
        else text.take(3) + "***" + text.takeLast(4)
    }
}
