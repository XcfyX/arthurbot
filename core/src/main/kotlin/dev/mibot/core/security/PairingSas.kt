package dev.mibot.core.security

import java.security.MessageDigest

/**
 * Short authentication string for the `MIBOT-PAIR/2` channel.
 *
 * The client and the phone both derive the same six-digit code from the client's EC public key
 * and the phone's EC public key.  A relay that substitutes its own server key therefore produces
 * a different code, so the operator can reject it before the sealed control token is accepted.
 *
 * The code is a visual check only: it is not a secret, is never sent over the network, and does
 * not replace the ECDH/HKDF/AES-GCM handshake.
 */
object PairingSas {
    private const val CONTEXT = "mibot-pair-sas-v1"

    fun code(clientPublicKey: String, serverPublicKey: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(
            "$CONTEXT\n$clientPublicKey\n$serverPublicKey".toByteArray(Charsets.UTF_8),
        )
        // Use the first four bytes as an unsigned value, then reduce it to six decimal digits.
        var value = 0L
        for (index in 0 until 4) {
            value = (value shl 8) or (digest[index].toLong() and 0xff)
        }
        val six = (value % 1_000_000L).toInt()
        return "%03d %03d".format(six / 1_000, six % 1_000)
    }
}
