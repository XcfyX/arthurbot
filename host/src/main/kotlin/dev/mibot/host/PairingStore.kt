package dev.mibot.host

import dev.mibot.host.protocol.HostProtocol
import java.security.MessageDigest
import java.security.SecureRandom

/** A paired console. Persisted by the app; the store itself only holds them in memory. */
data class PersistedToken(
    val token: String,
    val label: String,
    val pairedAtMs: Long,
    val lastSeenAtMs: Long = pairedAtMs,
    /** Camera-only credential issued with this pairing; revoked with the control token (B5e-15). */
    val cameraToken: String? = null,
) {
    override fun toString(): String =
        "PersistedToken(token=${dev.mibot.core.security.Redaction.mask(token)}, " +
            "cameraToken=${if (cameraToken == null) "null" else dev.mibot.core.security.Redaction.mask(cameraToken)}, " +
            "label=$label, pairedAtMs=$pairedAtMs, lastSeenAtMs=$lastSeenAtMs)"
}

sealed interface PairResult {
    data class Granted(val token: String, val label: String) : PairResult {
        override fun toString(): String =
            "Granted(token=${dev.mibot.core.security.Redaction.mask(token)}, label=$label)"
    }
    data object BadCode : PairResult
    data object PairingClosed : PairResult
    data class RateLimited(val retryAfterMs: Long) : PairResult
}

/**
 * Pairing codes and long-lived tokens.
 *
 * A pairing code is only ever handed to the local screen, so possession of it is the authorization
 * proof. Tokens are compared in constant time, may be revoked individually, and are never derived
 * from the code. Repeated wrong codes lock pairing out and invalidate the outstanding code, so a
 * six-digit space cannot be walked through.
 *
 * The clock, code generator and token generator are injected so every branch is deterministically
 * testable without sleeping or real entropy.
 */
class PairingStore(
    private val now: () -> Long,
    private val codeGenerator: () -> String = { "%06d".format(SecureRandom().nextInt(1_000_000)) },
    private val tokenGenerator: () -> String = { randomHex(32) },
    initialTokens: List<PersistedToken> = emptyList(),
    private val onChange: (List<PersistedToken>) -> Unit = {},
) {
    private var code: String? = null
    private var codeExpiresAtMs = 0L
    private var failedAttempts = 0
    private var lockedOutUntilMs = 0L
    private val tokens = LinkedHashMap<String, PersistedToken>()

    /**
     * B5e-17: snapshots are published outside the token monitor (a disk write must not delay a STOP),
     * so two mutations can reach the persister out of order. A revision fence makes an older snapshot
     * a no-op once a newer one has been published; after a restart the newest token set is what wins.
     */
    private var revision = 0L
    private var publishedRevision = 0L
    private val publishLock = Any()

    init {
        initialTokens.forEach { tokens[it.token] = it }
    }

    /**
     * The token map is read by every authenticated request thread (telemetry, WS, STOP) while the
     * pairing UI may add/revoke entries. Without this lock a concurrent `authenticate`/`sessions`
     * could throw ConcurrentModificationException; the HTTP handler then dropped the request —
     * including a STOP. Every map/code touch is serialized; the callback runs under the same lock
     * as before.
     */
    /** Opens (or reopens) the pairing window and returns the code the UI must display. */
    @Synchronized fun openWindow(): String {
        val fresh = codeGenerator()
        require(fresh.matches(Regex("[0-9]{6}"))) { "pairing code generator must produce 6 digits" }
        code = fresh
        codeExpiresAtMs = now() + HostProtocol.PAIRING_CODE_TTL_MS
        failedAttempts = 0
        lockedOutUntilMs = 0L
        return fresh
    }

    @Synchronized fun closeWindow() {
        closeWindowLocked()
    }

    private fun closeWindowLocked() {
        code = null
        codeExpiresAtMs = 0L
    }

    @Synchronized fun pairingOpen(): Boolean = code != null && now() < codeExpiresAtMs && now() >= lockedOutUntilMs

    /** The code for the on-device prompt. Never expose this over the network. */
    @Synchronized fun displayCode(): String? = if (pairingOpen()) code else null

    @Synchronized fun codeExpiresAtMs(): Long = codeExpiresAtMs

    fun pair(candidate: String, label: String, cameraToken: String? = null): PairResult {
        var published: List<PersistedToken>? = null
        var publishedAtRevision = 0L
        val result = synchronized(this) {
            val at = now()
            if (lockedOutUntilMs > at) return@synchronized PairResult.RateLimited(lockedOutUntilMs - at)
            val current = code
            if (current == null || at >= codeExpiresAtMs) {
                return@synchronized PairResult.PairingClosed
            }
            if (!constantTimeEquals(candidate, current)) {
                failedAttempts++
                if (failedAttempts >= HostProtocol.PAIRING_MAX_ATTEMPTS) {
                    // Burn the code as well as the window: a lockout must not leave a guessable secret live.
                    lockedOutUntilMs = at + HostProtocol.PAIRING_LOCKOUT_MS
                    closeWindowLocked()
                    return@synchronized PairResult.RateLimited(HostProtocol.PAIRING_LOCKOUT_MS)
                }
                return@synchronized PairResult.BadCode
            }
            val token = tokenGenerator()
            require(token.matches(Regex("[0-9a-f]{64}"))) { "token generator must produce 64 hex chars" }
            val entry = PersistedToken(token, label, at, cameraToken = cameraToken)
            tokens[token] = entry
            code = null
            codeExpiresAtMs = 0L
            failedAttempts = 0
            revision++
            publishedAtRevision = revision
            published = tokens.values.toList()
            PairResult.Granted(token, label)
        }
        // Never run the persistence callback under the token monitor: authentication of a STOP
        // must not wait for a disk/BLE write.
        published?.let { publishSnapshot(it, publishedAtRevision) }
        return result
    }

    /** Returns the session for a valid token and records the sighting; null for anything else. */
    @Synchronized fun authenticate(token: String): PersistedToken? {
        val match = tokens.entries.firstOrNull { constantTimeEquals(it.key, token) } ?: return null
        return touch(match)
    }

    /**
     * B5e-15: camera reads use the per-pairing camera credential, but authority comes from the same
     * live control token. Revoking the console removes the entry, so its camera token dies with it.
     */
    @Synchronized fun authenticateCamera(cameraToken: String): PersistedToken? {
        if (cameraToken.isEmpty()) return null
        val match = tokens.entries.firstOrNull {
            val candidate = it.value.cameraToken ?: return@firstOrNull false
            constantTimeEquals(candidate, cameraToken)
        } ?: return null
        return touch(match)
    }

    private fun touch(match: Map.Entry<String, PersistedToken>): PersistedToken {
        val touched = match.value.copy(lastSeenAtMs = now())
        tokens[match.key] = touched
        return touched
    }

    fun revoke(token: String): Boolean {
        var snapshot: List<PersistedToken>? = null
        var publishedAtRevision = 0L
        val removed = synchronized(this) {
            val wasPresent = tokens.remove(token) != null
            if (wasPresent) {
                revision++
                publishedAtRevision = revision
                snapshot = tokens.values.toList()
            }
            wasPresent
        }
        snapshot?.let { publishSnapshot(it, publishedAtRevision) }
        return removed
    }

    fun addApprovedToken(token: String, label: String, cameraToken: String? = null): PersistedToken {
        require(token.matches(Regex("[0-9a-f]{64}")))
        val entry = PersistedToken(token, label.take(HostProtocol.MAX_LABEL_CHARS), now(), cameraToken = cameraToken)
        var publishedAtRevision = 0L
        val snapshot = synchronized(this) {
            tokens[token] = entry
            revision++
            publishedAtRevision = revision
            tokens.values.toList()
        }
        publishSnapshot(snapshot, publishedAtRevision)
        return entry
    }

    /**
     * Only the newest revision reaches [onChange]. A slow mutation that publishes after a newer one
     * must not overwrite the newer persisted token set with its stale snapshot.
     */
    private fun publishSnapshot(snapshot: List<PersistedToken>, atRevision: Long) {
        synchronized(publishLock) {
            if (atRevision <= publishedRevision) return
            publishedRevision = atRevision
            onChange(snapshot)
        }
    }

    @Synchronized fun sessions(): List<PersistedToken> = tokens.values.toList()

    @Synchronized fun hasTokens(): Boolean = tokens.isNotEmpty()

    @Synchronized fun tokenCount(): Int = tokens.size

    companion object {
        /** Constant-time comparison; also equalizes length differences. */
        fun constantTimeEquals(a: String, b: String): Boolean {
            val left = a.toByteArray(Charsets.UTF_8)
            val right = b.toByteArray(Charsets.UTF_8)
            val length = maxOf(left.size, right.size, 1)
            val paddedLeft = left.copyOf(length)
            val paddedRight = right.copyOf(length)
            val equal = MessageDigest.isEqual(paddedLeft, paddedRight)
            return equal && left.size == right.size
        }

        fun randomHex(bytes: Int): String {
            val random = ByteArray(bytes)
            SecureRandom().nextBytes(random)
            return random.joinToString("") { "%02x".format(it) }
        }
    }
}
