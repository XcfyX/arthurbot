package dev.mibot.host

import java.math.BigInteger
import java.security.AlgorithmParameters
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPublicKeySpec
import java.security.spec.ECPoint
import java.security.interfaces.ECPublicKey
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import com.google.gson.JsonObject

data class PairingRequestView(
    val requestId: String,
    val clientId: String,
    val label: String,
    val sourceAddress: String,
    val createdAtMs: Long,
    val expiresAtMs: Long,
    /** Phone public key that will be used if this request is approved; exposed for the SAS check. */
    val serverPublicKey: String? = null,
    /** Six-digit code the operator compares with the requesting device before approving. */
    val verificationCode: String? = null,
)
data class PairingStatus(val state: String, val expiresAtMs: Long? = null, val serverPublicKey: String? = null, val nonce: String? = null, val sealed: String? = null)

/** The credentials a completed pairing releases exactly once. */
data class CompletedPairing(val controlToken: String, val label: String, val cameraToken: String)

/** In-memory, single-use approval queue. Network requests can poll but cannot decide. */
class PairingV2Store(
    private val now: () -> Long,
    private val token: () -> String = { PairingStore.randomHex(32) },
    private val cameraToken: () -> String = { PairingStore.randomHex(32) },
) {
    private data class Entry(
        val view: PairingRequestView,
        val publicKey: ByteArray,
        val serverPrivateKey: java.security.PrivateKey,
        val serverPublicKey: String,
        var state: String = "pending",
        var response: PairingStatus? = null,
        var controlToken: String? = null,
        var cameraCredential: String? = null,
        var pairKey: ByteArray? = null,
    )
    private val entries = linkedMapOf<String, Entry>()
    private val consumed = linkedSetOf<Pair<String, String>>()
    private val completedTokens = linkedMapOf<Pair<String, String>, CompletedPairing>()

    @Synchronized fun request(clientId: String, requestId: String, label: String, publicKey: String, source: String): PairingRequestView? {
        if (!clientId.matches(Regex("[0-9a-f]{32}")) || !requestId.matches(Regex("[0-9a-f]{32}")) || label.isBlank() || label.length > 40) return null
        val bytes = decode(publicKey) ?: return null
        if (bytes.size != 65 || bytes[0] != 4.toByte() || !validPoint(bytes)) return null
        purge()
        entries.values.filter { it.view.clientId == clientId }.forEach(::remove)
        if (entries.size >= 16 || entries.containsKey(requestId) || requestId to clientId in consumed) return null
        // Generate the phone's key when the request arrives, not when it is approved: the operator
        // can then see the same one-time code as the requesting device *before* approving.  The key
        // still lives only in this in-memory entry and is discarded with it.
        val server = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
        val serverBytes = pointBytes((server.public as ECPublicKey).w)
        val serverText = encode(serverBytes)
        val code = dev.mibot.core.security.PairingSas.code(publicKey, serverText)
        val created = now()
        val view = PairingRequestView(
            requestId, clientId, label, source.take(128), created, created + TTL_MS,
            serverPublicKey = serverText, verificationCode = code,
        )
        entries[requestId] = Entry(view, bytes, server.private, serverText)
        return view
    }

    @Synchronized fun pending(): List<PairingRequestView> { purge(); return entries.values.filter { it.state == "pending" }.map { it.view } }

    @Synchronized fun decide(requestId: String, approve: Boolean): String? {
        purge(); val e = entries[requestId]?.takeIf { it.state == "pending" } ?: return null
        if (!approve) { e.state = "denied"; return "" }
        return runCatching {
            val clientPub = publicKey(e.publicKey)
            val serverText = e.serverPublicKey
            val serverBytes = decode(serverText)!!
            val secret = KeyAgreement.getInstance("ECDH").run { init(e.serverPrivateKey); doPhase(clientPub, true); generateSecret() }
            val salt = MessageDigest.getInstance("SHA-256").digest(e.publicKey + serverBytes)
            val key = hkdf(secret, salt, "mibot-pair-v2".toByteArray(Charsets.UTF_8), 32)
            try {
                val controlToken = token()
                // B5e-15: the camera credential is issued per pairing and revoked with the control
                // token. It is never a process-wide secret shared by every console.
                val cameraCredential = cameraToken()
                val nonce = ByteArray(12).also(SecureRandom()::nextBytes)
                val clientText = encode(e.publicKey)
                val aad = listOf(e.view.clientId, e.view.requestId, clientText, serverText).joinToString("\n")
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
                cipher.updateAAD(aad.toByteArray(Charsets.UTF_8))
                val payload = JsonObject().apply { addProperty("controlToken", controlToken); addProperty("cameraToken", cameraCredential) }.toString()
                val sealed = encode(cipher.doFinal(payload.toByteArray(Charsets.UTF_8)))
                e.state = "approved"; e.controlToken = controlToken; e.cameraCredential = cameraCredential; e.pairKey = key.copyOf()
                e.response = PairingStatus("approved", serverPublicKey = serverText, nonce = encode(nonce), sealed = sealed)
                controlToken
            } finally { key.fill(0); secret.fill(0) }
        }.getOrNull()
    }

    @Synchronized fun status(requestId: String, clientId: String): PairingStatus {
        purge(); if (requestId to clientId in consumed) return PairingStatus("expired")
        val e = entries[requestId]?.takeIf { it.view.clientId == clientId } ?: return PairingStatus("expired")
        return when (e.state) { "approved" -> e.response ?: PairingStatus("expired"); "denied" -> PairingStatus("denied"); else -> PairingStatus("pending", e.view.expiresAtMs) }
    }
    @Synchronized fun complete(requestId: String, clientId: String, proof: String): Boolean {
        purge(); val e = entries[requestId]?.takeIf { it.view.clientId == clientId && it.state == "approved" } ?: return false
        val supplied = decode(proof) ?: return false
        if (supplied.size != 32) return false
        val key = e.pairKey ?: return false
        val message = "mibot-pair-v2-complete\n$clientId\n$requestId".toByteArray(Charsets.UTF_8)
        val expected = Mac.getInstance("HmacSHA256").run { init(SecretKeySpec(key, "HmacSHA256")); doFinal(message) }
        val valid = MessageDigest.isEqual(expected, supplied)
        expected.fill(0); supplied.fill(0)
        if (!valid) return false
        val controlToken = e.controlToken ?: return false
        val cameraCredential = e.cameraCredential ?: return false
        entries.remove(requestId); consumed.add(requestId to clientId)
        completedTokens[requestId to clientId] = CompletedPairing(controlToken, e.view.label, cameraCredential)
        e.controlToken = null; e.cameraCredential = null; e.pairKey?.fill(0); e.pairKey = null
        return true
    }
    /** Returns the credentials exactly once after proof completion. */
    @Synchronized fun takeCompletedPairing(requestId: String, clientId: String): CompletedPairing? = completedTokens.remove(requestId to clientId)

    /** Legacy accessor kept for tests/tools that only need the control-token pair. */
    @Synchronized fun takeCompletedToken(requestId: String, clientId: String): Pair<String, String>? =
        takeCompletedPairing(requestId, clientId)?.let { it.controlToken to it.label }
    private fun purge() {
        val current = now()
        entries.values.filter { current >= it.view.expiresAtMs }.forEach(::remove)
    }
    private fun remove(entry: Entry) { entries.remove(entry.view.requestId); entry.publicKey.fill(0); entry.controlToken = null; entry.cameraCredential = null; entry.pairKey?.fill(0); entry.pairKey = null }
    private fun decode(s: String) = if (s.isEmpty() || s.contains('=') || !s.matches(Regex("[A-Za-z0-9_-]+"))) null else runCatching { Base64.getUrlDecoder().decode(s) }.getOrNull()
    private fun encode(b: ByteArray) = Base64.getUrlEncoder().withoutPadding().encodeToString(b)
    private fun params(): ECParameterSpec = AlgorithmParameters.getInstance("EC").run { init(ECGenParameterSpec("secp256r1")); getParameterSpec(ECParameterSpec::class.java) }
    private fun publicKey(b: ByteArray) = KeyFactory.getInstance("EC").generatePublic(ECPublicKeySpec(ECPoint(BigInteger(1,b.copyOfRange(1,33)), BigInteger(1,b.copyOfRange(33,65))), params()))
    private fun validPoint(b: ByteArray) = runCatching {
        val p = publicKey(b) as ECPublicKey
        val x = p.w.affineX; val y = p.w.affineY
        val curve = p.params.curve; val prime = (curve.field as java.security.spec.ECFieldFp).p
        x.signum() >= 0 && y.signum() >= 0 && x < prime && y < prime &&
            y.multiply(y).mod(prime) == x.multiply(x).multiply(x).add(curve.a.multiply(x)).add(curve.b).mod(prime)
    }.getOrDefault(false)
    private fun pointBytes(p: ECPoint): ByteArray = byteArrayOf(4) + p.affineX.fixed(32) + p.affineY.fixed(32)
    private fun BigInteger.fixed(n: Int): ByteArray { val b=toByteArray(); return when { b.size==n -> b; b.size==n+1 && b[0]==0.toByte() -> b.copyOfRange(1,b.size); b.size<n -> ByteArray(n-b.size)+b; else -> error("invalid point") } }
    private fun hkdf(ikm: ByteArray, salt: ByteArray, info: ByteArray, size: Int): ByteArray {
        val prk=Mac.getInstance("HmacSHA256").run { init(SecretKeySpec(salt,"HmacSHA256")); doFinal(ikm) }; val mac=Mac.getInstance("HmacSHA256"); mac.init(SecretKeySpec(prk,"HmacSHA256"))
        var prev=ByteArray(0); val out=java.io.ByteArrayOutputStream(); var i=1
        while(out.size()<size){ mac.reset(); mac.update(prev); mac.update(info); mac.update(i.toByte()); prev=mac.doFinal(); out.write(prev); i++ }; return out.toByteArray().copyOf(size)
    }
    companion object { const val TTL_MS=120_000L }
}
