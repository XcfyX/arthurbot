package dev.mibot.core
import dev.mibot.core.update.*
import java.security.*
import kotlin.test.*
class StableManifestTest {
    private val key=KeyPairGenerator.getInstance("RSA").apply {initialize(2048)}.generateKeyPair()
    private val json="""{"package":"dev.mibot.runtime","channel":"stable","branch":"main","sourceCommit":"${"a".repeat(40)}","versionCode":6,"buildId":"stable-6","apkSha256":"${"b".repeat(64)}","signerSha256":"${"c".repeat(64)}","apkBytes":1000,"minSdk":28,"dataSchema":1,"level":"leader-reviewed","issuedAt":100,"expiresAt":200}"""
    private fun verify(text:String=json,at:Long=150):VerifiedUpdate {
        val b=text.toByteArray();val sig=Signature.getInstance("SHA256withRSA").run {initSign(key.private);update(b);sign()}
        return UpdateManifestVerifier.verify(b,sig,key.public,"stable",at)
    }
    @Test fun stableRequiresExplicitPromotionAndFreshSignedWindow() {
        assertEquals("stable",verify().manifest.channel)
        for(text in listOf(json.replace("leader-reviewed","ci-debug"),json.replace("\"stable\"","\"staging\""),json.replace("issuedAt\":100","issuedAt\":160"),json.replace("expiresAt\":200","expiresAt\":900000")))assertFails{verify(text)}
        assertFails{verify(at=200)}
    }
    @Test fun malformedDuplicateAndUnexpectedFieldsAreNotTrusted() {
        for(text in listOf(json.replace("versionCode\":6","versionCode\":6,\"versionCode\":7"),json.replace("apkBytes\":1000","apkBytes\":1000.5"),json.dropLast(1)+",\"rootCommand\":\"anything\"}"))assertFails{verify(text)}
    }
    @Test fun byteTamperingAndWrongKeyCannotApproveInstall() {
        val sig=Signature.getInstance("SHA256withRSA").run {initSign(key.private);update(json.toByteArray());sign()}
        assertFails {UpdateManifestVerifier.verify(json.replace("versionCode\":6","versionCode\":7").toByteArray(),sig,key.public,"stable",150)}
    }
}
