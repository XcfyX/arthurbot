package dev.mibot.runtime.remote

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import org.json.JSONObject
import java.math.BigInteger
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.SecureRandom
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.util.Base64

/**
 * Remote Android viewer identity. The private EC key stays in Android Keystore, and the robot
 * signs only this public key after an approved LAN pairing. No user-entered cloud token.
 */
internal class AndroidViewerIdentity(context: Context) {
    private val preferences = context.getSharedPreferences("mibot-viewer", Context.MODE_PRIVATE)

    val viewerId: String by lazy {
        preferences.getString("viewerId", null)?.takeIf { it.matches(Regex("v_[0-9a-f]{36}")) }
            ?: ("v_" + ByteArray(18).also(SecureRandom()::nextBytes).joinToString("") { "%02x".format(it) })
                .also { preferences.edit().putString("viewerId", it).apply() }
    }

    fun publicJwk(): String {
        val point = (keyPair().public as ECPublicKey).w
        return JSONObject().put("kty", "EC").put("crv", "P-256")
            .put("x", encode(fixed32(point.affineX))).put("y", encode(fixed32(point.affineY))).toString()
    }

    fun signChallenge(challenge: String, deviceId: String): String {
        require(challenge.length in 1..256)
        val message = "mibot-viewer-auth-v1\n$challenge\n$deviceId\n$viewerId"
        val sign = Signature.getInstance("SHA256withECDSA")
        sign.initSign(keyPair().private)
        sign.update(message.toByteArray(Charsets.UTF_8))
        return encode(derToP1363(sign.sign()))
    }

    private fun keyPair(): KeyPair {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val alias = "mibot.video.viewer.identity.v1"
        val key = store.getKey(alias, null) as? java.security.PrivateKey
        val pub = store.getCertificate(alias)?.publicKey
        if (key != null && pub != null) return KeyPair(pub, key)
        KeyPairGenerator.getInstance("EC", "AndroidKeyStore").apply {
            initialize(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_SIGN)
                .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
                .setDigests(KeyProperties.DIGEST_SHA256).build())
        }.generateKeyPair()
        return KeyPair(store.getCertificate(alias)!!.publicKey, store.getKey(alias, null) as java.security.PrivateKey)
    }

    private fun fixed32(n: BigInteger): ByteArray {
        val b = n.toByteArray().let { if (it.size == 33 && it[0] == 0.toByte()) it.copyOfRange(1, 33) else it }
        require(b.size <= 32)
        return ByteArray(32).also { b.copyInto(it, 32 - b.size) }
    }
    private fun derToP1363(der: ByteArray): ByteArray {
        var p = 0
        require((der[p++].toInt() and 0xff) == 0x30)
        val (sequence, next) = length(der, p); p = next
        require(p + sequence == der.size && (der[p++].toInt() and 0xff) == 2)
        val (rLen, rPos) = length(der, p); p = rPos
        val r = der.copyOfRange(p, p + rLen); p += rLen
        require((der[p++].toInt() and 0xff) == 2)
        val (sLen, sPos) = length(der, p); p = sPos
        val s = der.copyOfRange(p, p + sLen); p += sLen
        require(p == der.size)
        return fixed32(BigInteger(1, r)) + fixed32(BigInteger(1, s))
    }
    private fun length(bytes: ByteArray, pos: Int): Pair<Int, Int> {
        val x = bytes[pos].toInt() and 0xff
        if (x < 128) return x to pos + 1
        val count = x and 0x7f
        require(count in 1..2 && pos + count < bytes.size)
        var size = 0
        for (i in 1..count) size = (size shl 8) or (bytes[pos + i].toInt() and 0xff)
        return size to (pos + count + 1)
    }
    private fun encode(bytes: ByteArray) = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
}
