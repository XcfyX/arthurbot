package dev.mibot.host

import java.math.BigInteger
import java.security.AlgorithmParameters
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import org.junit.Assert.*
import org.junit.Test
import com.google.gson.JsonParser

class PairingV2StoreTest {
    private var now = 1_000L
    private val store = PairingV2Store({ now }, { "a".repeat(64) })
    private val client = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
    private val clientId = "1".repeat(32)
    private val requestId = "2".repeat(32)
    private val clientBytes = pointBytes((client.public as ECPublicKey).w)
    private val clientPublic = Base64.getUrlEncoder().withoutPadding().encodeToString(clientBytes)

    @Test fun requestRequiresPhoneDecisionAndSealsSeparateCredentials() {
        val req = store.request(clientId, requestId, "Office PC", clientPublic, "192.168.1.4")!!
        assertEquals(1_000L + PairingV2Store.TTL_MS, req.expiresAtMs)
        // The phone's key is generated at request time so both sides can display the same SAS
        // before the operator approves.
        assertEquals(req.verificationCode,
            dev.mibot.core.security.PairingSas.code(clientPublic, req.serverPublicKey!!))
        assertEquals("pending", store.status(requestId, clientId).state)
        assertEquals("expired", store.status(requestId, "3".repeat(32)).state)
        assertEquals(1, store.pending().size)

        val control = store.decide(requestId, true)!!
        assertNull("approval must not release a bearer before proof", store.takeCompletedToken(requestId, clientId))
        val status = store.status(requestId, clientId)
        assertEquals("approved", status.state)
        assertEquals(req.serverPublicKey, status.serverPublicKey)
        val serverBytes = Base64.getUrlDecoder().decode(status.serverPublicKey)
        val serverPub = publicKey(serverBytes)
        val secret = KeyAgreement.getInstance("ECDH").run { init(client.private); doPhase(serverPub, true); generateSecret() }
        val key = hkdf(secret, MessageDigest.getInstance("SHA-256").digest(clientBytes + serverBytes), "mibot-pair-v2".toByteArray(), 32)
        val proof = Base64.getUrlEncoder().withoutPadding().encodeToString(Mac.getInstance("HmacSHA256").run {
            init(SecretKeySpec(key, "HmacSHA256"))
            doFinal("mibot-pair-v2-complete\n$clientId\n$requestId".toByteArray(Charsets.UTF_8))
        })
        val nonce = Base64.getUrlDecoder().decode(status.nonce)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
        cipher.updateAAD(listOf(clientId, requestId, clientPublic, status.serverPublicKey).joinToString("\n").toByteArray())
        val payload = JsonParser.parseString(String(cipher.doFinal(Base64.getUrlDecoder().decode(status.sealed)))).asJsonObject
        assertEquals(control, payload.get("controlToken").asString)
        assertTrue(payload.get("cameraToken").asString.isNotBlank())
        assertTrue(payload.get("cameraToken").asString != control,
            "the camera credential is a separate, revocable pairing credential")
        assertNull(store.takeCompletedPairing(requestId, clientId))
        assertFalse(store.complete(requestId, clientId, Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32))))
        assertEquals("bad proof must not consume approval", "approved", store.status(requestId, clientId).state)
        assertTrue(store.complete(requestId, clientId, proof))
        val completed = assertNotNull(store.takeCompletedPairing(requestId, clientId))
        assertEquals(control, completed.controlToken)
        assertEquals("Office PC", completed.label)
        assertEquals(payload.get("cameraToken").asString, completed.cameraToken)
        assertNull(store.takeCompletedToken(requestId, clientId))
        assertEquals("expired", store.status(requestId, clientId).state)
        assertFalse(store.complete(requestId, clientId, proof))
    }

    @Test fun deniedExpiredMalformedAndReplacementRequestsFailClosed() {
        // A key that is not a valid P-256 point never becomes a pending request.
        assertNull(store.request(clientId, requestId, "bad", "invalid", "192.168.1.4"))
        assertTrue(store.pending().isEmpty())

        // A denial must be recorded as a decision, not merely ignored. `decide` returns "" for a denial
        // (a non-null marker), so assert that exact marker and the resulting state instead of `!= null`.
        val deniedId = "4".repeat(32)
        val deniedRequest = store.request(clientId, deniedId, "Office PC", clientPublic, "192.168.1.4")
        assertEquals(deniedId, deniedRequest?.requestId)
        assertEquals(clientId, deniedRequest?.clientId)
        assertEquals("Office PC", deniedRequest?.label)
        assertEquals("192.168.1.4", deniedRequest?.sourceAddress)
        assertEquals(now, deniedRequest?.createdAtMs)
        assertEquals(now + PairingV2Store.TTL_MS, deniedRequest?.expiresAtMs)
        assertEquals(listOf(deniedId), store.pending().map { it.requestId })
        assertEquals("", store.decide(deniedId, false))
        assertEquals("denied", store.status(deniedId, clientId).state)
        assertTrue("a denied request leaves the phone's pending list", store.pending().isEmpty())
        // Once denied it can neither be approved later nor release a token.
        assertNull(store.decide(deniedId, true))
        assertNull(store.takeCompletedToken(deniedId, clientId))

        // Now leave a request strictly pending on the same client, then submit a replacement. If
        // production stops evicting same-client requests both ids would remain pending, which is the
        // fault this test exists to catch.
        val pendingId = "2".repeat(32)
        val pendingRequest = store.request(clientId, pendingId, "Office PC", clientPublic, "192.168.1.4")
        assertEquals(pendingId, pendingRequest?.requestId)
        assertEquals(clientId, pendingRequest?.clientId)
        assertEquals(now, pendingRequest?.createdAtMs)
        assertEquals(now + PairingV2Store.TTL_MS, pendingRequest?.expiresAtMs)
        assertEquals(listOf(pendingId), store.pending().map { it.requestId })

        val replacementId = "5".repeat(32)
        val replacement = store.request(clientId, replacementId, "Office PC", clientPublic, "192.168.1.4")
        assertEquals(replacementId, replacement?.requestId)
        assertEquals(clientId, replacement?.clientId)
        assertEquals("Office PC", replacement?.label)
        assertEquals("192.168.1.4", replacement?.sourceAddress)
        assertEquals(now, replacement?.createdAtMs)
        assertEquals(now + PairingV2Store.TTL_MS, replacement?.expiresAtMs)
        assertEquals("exactly the replacement is pending", listOf(replacementId), store.pending().map { it.requestId })
        assertEquals("expired", store.status(pendingId, clientId).state)
        assertNull(store.decide(pendingId, true))
        assertNull(store.takeCompletedToken(pendingId, clientId))

        // After TTL expiry the replacement is gone too: no pending request and no way to decide it.
        now += PairingV2Store.TTL_MS
        assertTrue(store.pending().isEmpty())
        assertEquals("expired", store.status(replacementId, clientId).state)
        assertNull(store.decide(replacementId, true))
    }

    private fun publicKey(b: ByteArray) = KeyFactoryHolder.factory.generatePublic(ECPublicKeySpec(
        ECPoint(BigInteger(1,b.copyOfRange(1,33)), BigInteger(1,b.copyOfRange(33,65))),
        AlgorithmParameters.getInstance("EC").run { init(ECGenParameterSpec("secp256r1")); getParameterSpec(ECParameterSpec::class.java) }))
    private fun pointBytes(p: ECPoint) = byteArrayOf(4) + p.affineX.fixed(32) + p.affineY.fixed(32)
    private fun BigInteger.fixed(n: Int): ByteArray { val b=toByteArray(); return if (b.size==n) b else if (b.size==n+1) b.copyOfRange(1,b.size) else ByteArray(n-b.size)+b }
    private fun hkdf(ikm: ByteArray, salt: ByteArray, info: ByteArray, size: Int): ByteArray {
        val prk=Mac.getInstance("HmacSHA256").run { init(SecretKeySpec(salt,"HmacSHA256")); doFinal(ikm) }; val mac=Mac.getInstance("HmacSHA256"); mac.init(SecretKeySpec(prk,"HmacSHA256"))
        var prev=ByteArray(0); val out=java.io.ByteArrayOutputStream(); var i=1
        while(out.size()<size){ mac.reset(); mac.update(prev); mac.update(info); mac.update(i.toByte()); prev=mac.doFinal(); out.write(prev); i++ }; return out.toByteArray().copyOf(size)
    }
    private object KeyFactoryHolder { val factory = java.security.KeyFactory.getInstance("EC") }
}
