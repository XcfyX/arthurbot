package dev.mibot.runtime.scale

/**
 * The LAN listener's fail-closed checks, split out so they can be unit-tested without Android
 * `Context`/`ScaleStore` (both constructors are Android stubs in JVM unit tests).
 */
internal object ScaleLanPolicy {
    const val DEFAULT_SNAPSHOT_LIMIT = 400
    /** Bound the response: `?limit=` came straight from the authenticated caller into SQLite. */
    const val MAX_SNAPSHOT_LIMIT = 1_000

    /** An unset token disables the listener; it never opens an unauthenticated socket. */
    fun listenerEnabled(token: String): Boolean = token.isNotBlank()

    /** Missing/invalid/negative/oversized values fall back or clamp; SQLite must never see them. */
    fun snapshotLimit(requested: Int?): Int =
        (requested ?: DEFAULT_SNAPSHOT_LIMIT).coerceIn(1, MAX_SNAPSHOT_LIMIT)

    /**
     * A request is authorized only when a non-blank token is configured and the caller supplied it
     * in `X-Scale-Token` (or the legacy `?token=` parameter). A blank configured token never
     * authorizes anything, even if the caller also sends a blank value.
     */
    fun requestAuthorized(expectedToken: String, givenToken: String?): Boolean =
        expectedToken.isNotBlank() && givenToken == expectedToken
}
