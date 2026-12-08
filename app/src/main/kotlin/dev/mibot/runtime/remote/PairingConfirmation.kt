package dev.mibot.runtime.remote

import dev.mibot.host.protocol.HostProtocol
import java.security.MessageDigest

/**
 * The user-facing half of the pairing SAS check.
 *
 * The requesting device shows the six-digit code derived from its own key and the phone's key.
 * Tokens are written only after the operator has compared that code with the phone's approval
 * dialog.  This helper is pure so the decision can be tested without Android/NSD.
 */
internal object PairingConfirmation {
    private val SIX_DIGITS = Regex("[0-9]{6}")

    /** Accept the displayed `123 456` and the digits-only `123456`; reject anything else. */
    fun accepted(expected: String?, confirmed: String?): Boolean {
        val a = expected?.replace(" ", "")?.trim().orEmpty()
        val b = confirmed?.replace(" ", "")?.trim().orEmpty()
        if (!SIX_DIGITS.matches(a) || !SIX_DIGITS.matches(b)) return false
        return MessageDigest.isEqual(
            a.toByteArray(Charsets.UTF_8),
            b.toByteArray(Charsets.UTF_8),
        )
    }
}

/**
 * B5-16: the client stopped polling after 55 × 1.5 s ≈ 82.5 s while the Host keeps a request
 * open for [HostProtocol.PAIRING_CODE_TTL_MS] (5 min). An operator who took longer than 83 s to
 * approve saw "binding timed out" although the phone's request was still valid. Derive the
 * poll count from the protocol TTL instead of a magic number that drifted.
 */
internal object PairingPollPolicy {
    const val INTERVAL_MS = 1_500L

    fun maxAttempts(
        ttlMs: Long = HostProtocol.PAIRING_CODE_TTL_MS,
        intervalMs: Long = INTERVAL_MS,
    ): Int {
        if (ttlMs <= 0L || intervalMs <= 0L) return 1
        val attempts = (ttlMs + intervalMs - 1L) / intervalMs
        return attempts.coerceIn(1L, 400L).toInt()
    }
}
