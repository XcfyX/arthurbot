package dev.mibot.core.security

/**
 * Single redaction helper for logs and `toString()` output.
 *
 * A credential must never reach logcat, a crash report or a diagnostic export in full. Callers still
 * choose which fields are safe to print; this only guarantees that a bearer header, a `token=…`
 * query value, a `key=value` assignment or a provider-format key is replaced before output.
 */
object Redaction {
    private val urlSecret = Regex(
        "(?i)([?&](?:token|access_token|api[_-]?key|apikey|secret|key|code|password)=)[^&\\s\"'#]+",
    )
    private val bearer = Regex("(?i)Bearer\\s+[^\\s\"',;&]+")
    private val basicAuth = Regex("(?i)(Basic\\s+)[A-Za-z0-9+/=_-]+")
    /** URL userinfo (`scheme://user:password@host`); the host stays readable. */
    private val urlUserInfo = Regex("(?i)(://[^/?#@\\s:]+:)[^/@\\s]+@")
    /**
     * `token=…`, `token: …`, `"token":"…"` and `'token': '…'` all keep their key/quote shape while
     * the value is replaced. The optional closing quote is captured so JSON stays well-formed.
     */
    private val assignment = Regex(
        "(?i)((?:token|password|passwd|api[_-]?key|apikey|secret)\"?'?\\s*[=:]\\s*[\"']?)[^\\s\"',;&]+([\"']?)",
    )
    private val providerKey = Regex(
        "(?:gh[pousr]_[A-Za-z0-9]{20,}|github_pat_[A-Za-z0-9_]{20,}|sk-[A-Za-z0-9_-]{20,})",
    )

    /** Redacts recognizable credential shapes. The text itself is otherwise preserved. */
    fun text(value: String): String = value
        .replace(urlSecret, "$1[REDACTED]")
        .replace(bearer, "Bearer [REDACTED]")
        .replace(basicAuth, "$1[REDACTED]")
        .replace(urlUserInfo, "$1[REDACTED]@")
        .replace(assignment, "$1[REDACTED]$2")
        .replace(providerKey, "[REDACTED]")

    /** Redacted fingerprint for a secret that must be named, e.g. in a `toString()`. */
    fun mask(value: String?): String {
        val text = value.orEmpty()
        return when {
            text.isEmpty() -> ""
            // Never print the first/last characters of a token: a fragment is still credential
            // material in logs and crash reports.
            else -> "***"
        }
    }

    /** Redacts a header value according to its name. */
    fun header(name: String, value: String): String =
        if (name.equals("authorization", ignoreCase = true) ||
            name.equals("proxy-authorization", ignoreCase = true) ||
            name.equals("cookie", ignoreCase = true) ||
            name.equals("set-cookie", ignoreCase = true) ||
            name.contains("token", ignoreCase = true) ||
            name.contains("key", ignoreCase = true) ||
            name.contains("secret", ignoreCase = true)
        ) mask(value) else text(value)

    /** Redacts a whole header map for `toString()` output. */
    fun headers(headers: Map<String, String>): String =
        headers.entries.joinToString(", ") { "${it.key}=${header(it.key, it.value)}" }
}
