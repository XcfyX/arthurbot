package dev.mibot.runtime.remote

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import org.json.JSONObject
import java.math.BigInteger
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.SecureRandom
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.util.Base64

/** Device identity used to mint short-lived, single-use Worker grants. */
internal class RemoteDeviceIdentity(context: Context) {
    private val app = context.applicationContext

    fun publicJwk(): String {
        val key = keyPair().public as ECPublicKey
        return JSONObject().put("kty", "EC").put("crv", "P-256")
            .put("x", b64(fixed32(key.w.affineX))).put("y", b64(fixed32(key.w.affineY))).toString()
    }

    fun issueGrant(deviceId: String, now: Long = System.currentTimeMillis()): String {
        require(deviceId.matches(Regex("[A-Za-z0-9_-]{1,80}")))
        val payload = JSONObject().put("deviceId", deviceId).put("viewerId", "device")
            .put("role", "device").put("scopes", org.json.JSONArray().put("signal").put("control"))
            .put("issuedAt", now).put("expiresAt", now + DEVICE_GRANT_TTL_MS).put("nonce", nonce())
        return sign(payload)
    }

    fun issueViewerCertificate(
        deviceId: String,
        viewerId: String,
        viewerJwk: String,
        allowControl: Boolean,
        now: Long = System.currentTimeMillis(),
    ): String {
        require(deviceId.matches(ID) && viewerId.matches(ID))
        val jwk = JSONObject(viewerJwk)
        require(jwk.keys().asSequence().all { it in VIEWER_JWK_FIELDS })
        require(jwk.optString("kty") == "EC" && jwk.optString("crv") == "P-256")
        require(jwk.optString("x").matches(BASE64URL_32) && jwk.optString("y").matches(BASE64URL_32))
        require(!jwk.has("d") && !jwk.has("privateKey"))
        val keyOps = jwk.optJSONArray("key_ops")
        require(keyOps == null || (keyOps.length() == 1 && keyOps.optString(0) == "verify"))
        val scopes = org.json.JSONArray().put("signal").also { if (allowControl) it.put("control") }
        val payload = JSONObject().put("deviceId", deviceId).put("viewerId", viewerId)
            .put("role", "viewer").put("scopes", scopes).put("issuedAt", now)
            .put("expiresAt", now + VIEWER_CERTIFICATE_TTL_MS).put("nonce", nonce())
            .put("viewerJwk", JSONObject().put("kty", "EC").put("crv", "P-256")
                .put("x", jwk.getString("x")).put("y", jwk.getString("y")))
        return sign(payload)
    }

    private fun sign(payload: JSONObject): String {
        val payloadBytes = payload.toString().toByteArray(Charsets.UTF_8)
        val signer = Signature.getInstance("SHA256withECDSA")
        signer.initSign(keyPair().private)
        signer.update(payloadBytes)
        val signature = derToP1363(signer.sign())
        return b64(payloadBytes) + "." + b64(signature)
    }

    private fun nonce() = b64(ByteArray(24).also(SecureRandom()::nextBytes))

    private fun keyPair(): java.security.KeyPair {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val alias = "mibot.remote.device.identity.v1"
        val privateKey = store.getKey(alias, null) as? java.security.PrivateKey
        val publicKey = store.getCertificate(alias)?.publicKey
        if (privateKey != null && publicKey != null) return java.security.KeyPair(publicKey, privateKey)
        KeyPairGenerator.getInstance("EC", "AndroidKeyStore").apply {
            initialize(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_SIGN)
                .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
                .setDigests(KeyProperties.DIGEST_SHA256).build())
        }.generateKeyPair()
        return java.security.KeyPair(store.getCertificate(alias)!!.publicKey, store.getKey(alias, null) as java.security.PrivateKey)
    }

    private fun fixed32(value: BigInteger): ByteArray {
        val raw = value.toByteArray().let { if (it.size == 33 && it[0] == 0.toByte()) it.copyOfRange(1, it.size) else it }
        require(raw.size <= 32)
        return ByteArray(32).also { raw.copyInto(it, 32 - raw.size) }
    }

    private fun derToP1363(der: ByteArray): ByteArray {
        var i = 0
        require(der[i++].toInt() == 0x30)
        val sequenceLength = readLength(der, i).also { i = it.second }.first
        require(i + sequenceLength == der.size && der[i++].toInt() == 0x02)
        val rLength = readLength(der, i).also { i = it.second }.first
        val r = der.copyOfRange(i, i + rLength); i += rLength
        require(der[i++].toInt() == 0x02)
        val sLength = readLength(der, i).also { i = it.second }.first
        val s = der.copyOfRange(i, i + sLength); i += sLength
        require(i == der.size)
        return fixed32(BigInteger(1, r)) + fixed32(BigInteger(1, s))
    }

    private fun readLength(bytes: ByteArray, start: Int): Pair<Int, Int> {
        require(start < bytes.size)
        val first = bytes[start].toInt() and 0xff
        if (first < 0x80) return first to start + 1
        val count = first and 0x7f
        require(count in 1..2 && start + count < bytes.size)
        var length = 0
        for (offset in 1..count) length = (length shl 8) or (bytes[start + offset].toInt() and 0xff)
        require(length >= 0x80)
        return length to start + count + 1
    }

    private fun b64(value: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(value)

    private companion object {
        val ID = Regex("[A-Za-z0-9_-]{1,80}")
        val BASE64URL_32 = Regex("[A-Za-z0-9_-]{43}")
        val VIEWER_JWK_FIELDS = setOf("kty", "crv", "x", "y", "ext", "key_ops", "use", "alg")
        const val DEVICE_GRANT_TTL_MS = 5 * 60_000L
        const val VIEWER_CERTIFICATE_TTL_MS = 90L * 24 * 60 * 60_000L
    }
}
