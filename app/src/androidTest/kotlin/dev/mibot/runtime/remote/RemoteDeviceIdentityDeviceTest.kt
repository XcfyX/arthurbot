package dev.mibot.runtime.remote

import android.security.keystore.KeyGenParameterSpec
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.math.BigInteger
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECPublicKeySpec
import java.util.Base64

@RunWith(AndroidJUnit4::class)
class RemoteDeviceIdentityDeviceTest {
    @Test fun keystoreSignsViewerCertificateBoundToKeyAndScopes() {
        val identity = RemoteDeviceIdentity(InstrumentationRegistry.getInstrumentation().targetContext)
        val viewerKey = KeyPairGenerator.getInstance("EC").apply {
            initialize(ECGenParameterSpec("secp256r1"))
        }.generateKeyPair()
        val viewerPublic = viewerKey.public as ECPublicKey
        val jwk = JSONObject().put("kty", "EC").put("crv", "P-256")
            .put("x", b64(fixed32(viewerPublic.w.affineX)))
            .put("y", b64(fixed32(viewerPublic.w.affineY))).toString()

        val certificate = identity.issueViewerCertificate("mi9", "viewer-1", jwk, allowControl = true)
        val parts = certificate.split('.')
        assertEquals(2, parts.size)
        val payloadBytes = Base64.getUrlDecoder().decode(parts[0])
        val signature = Base64.getUrlDecoder().decode(parts[1])
        assertEquals(64, signature.size)
        val payload = JSONObject(payloadBytes.toString(Charsets.UTF_8))
        assertEquals("mi9", payload.getString("deviceId"))
        assertEquals("viewer-1", payload.getString("viewerId"))
        assertEquals("viewer", payload.getString("role"))
        assertEquals("signal", payload.getJSONArray("scopes").getString(0))
        assertEquals("control", payload.getJSONArray("scopes").getString(1))
        assertEquals("P-256", payload.getJSONObject("viewerJwk").getString("crv"))

        val deviceJwk = JSONObject(identity.publicJwk())
        val params = java.security.AlgorithmParameters.getInstance("EC").apply {
            init(ECGenParameterSpec("secp256r1"))
        }.getParameterSpec(java.security.spec.ECParameterSpec::class.java)
        val publicKey = KeyFactory.getInstance("EC").generatePublic(ECPublicKeySpec(
            java.security.spec.ECPoint(
                BigInteger(1, Base64.getUrlDecoder().decode(deviceJwk.getString("x"))),
                BigInteger(1, Base64.getUrlDecoder().decode(deviceJwk.getString("y"))),
            ), params,
        ))
        assertTrue(Signature.getInstance("SHA256withECDSA").run {
            initVerify(publicKey); update(payloadBytes); verify(p1363ToDer(signature))
        })

        val signalOnly = JSONObject(Base64.getUrlDecoder().decode(
            identity.issueViewerCertificate("mi9", "viewer-2", jwk, allowControl = false).substringBefore('.'),
        ).toString(Charsets.UTF_8))
        assertEquals(1, signalOnly.getJSONArray("scopes").length())
        assertFalse(signalOnly.getJSONArray("scopes").toString().contains("control"))
    }

    @Test fun viewerCertificateRejectsPrivateAndMalformedKeyMaterial() {
        val identity = RemoteDeviceIdentity(InstrumentationRegistry.getInstrumentation().targetContext)
        val bad = JSONObject().put("kty", "EC").put("crv", "P-256")
            .put("x", "A".repeat(43)).put("y", "A".repeat(43)).put("d", "private")
        runCatching { identity.issueViewerCertificate("mi9", "viewer-1", bad.toString(), false) }
            .onSuccess { throw AssertionError("private JWK must be rejected") }
        runCatching { identity.issueViewerCertificate("mi9", "viewer-1", "{}", false) }
            .onSuccess { throw AssertionError("incomplete JWK must be rejected") }
    }

    private fun fixed32(value: BigInteger): ByteArray {
        val raw = value.toByteArray().let { if (it.size == 33 && it[0] == 0.toByte()) it.copyOfRange(1, it.size) else it }
        return ByteArray(32).also { raw.copyInto(it, 32 - raw.size) }
    }

    private fun b64(bytes: ByteArray) = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

    private fun p1363ToDer(signature: ByteArray): ByteArray {
        require(signature.size == 64)
        fun integer(bytes: ByteArray): ByteArray {
            val raw = bytes.dropWhile { it == 0.toByte() }.toByteArray().let {
                if (it[0].toInt() and 0x80 != 0) byteArrayOf(0) + it else it
            }
            return byteArrayOf(0x02, raw.size.toByte()) + raw
        }
        val body = integer(signature.copyOfRange(0, 32)) + integer(signature.copyOfRange(32, 64))
        return byteArrayOf(0x30, body.size.toByte()) + body
    }
}
