package dev.mibot.core

import dev.mibot.core.update.*
import java.security.KeyPairGenerator
import java.security.Signature
import kotlin.test.*

class TrustedUpdateTest {
    private val keys = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
    private val json = """{"package":"dev.mibot.runtime","channel":"staging","branch":"main","sourceCommit":"${"a".repeat(40)}","versionCode":5,"buildId":"reviewed-001","apkSha256":"${"b".repeat(64)}","signerSha256":"${"c".repeat(64)}","apkBytes":40000000,"minSdk":28,"dataSchema":1}"""
    private fun signed(text: String = json): VerifiedUpdate {
        val bytes = text.toByteArray()
        val signature = Signature.getInstance("SHA256withRSA").run { initSign(keys.private); update(bytes); sign() }
        return UpdateManifestVerifier.verify(bytes, signature, keys.public)
    }
    private val installed = InstalledUpdateState(4, "c".repeat(64), 36, 1, 200_000_000, 80, 35.0, false, true, true)
    @Test fun tamperAndDifferentTrustAnchorCannotPromoteEvenValidJson() {
        val bytes = json.toByteArray()
        val signature = Signature.getInstance("SHA256withRSA").run { initSign(keys.private); update(bytes); sign() }
        assertFails { UpdateManifestVerifier.verify(json.replace("versionCode\":5", "versionCode\":6").toByteArray(), signature, keys.public) }
        val other = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        assertFails { UpdateManifestVerifier.verify(bytes, signature, other.public) }
    }
    @Test fun signedUnknownFieldsDuplicatesAndWrongChannelAreStillRejected() {
        for (text in listOf(json.replace("\"staging\"", "\"debug\""), json.replace("\"main\"", "\"candidate\""),
            json.replace("\"versionCode\":5", "\"versionCode\":5,\"versionCode\":6"), json.dropLast(1) + ",\"shell\":\"su\"}",
            json.replace("40000000", "40000000.5"))) assertFails { signed(text) }
    }
    @Test fun replaySignerAndDataSchemaNeverTriggerDestructiveMigration() {
        val update = signed()
        assertEquals("REPLAY_OR_DOWNGRADE", TrustedUpdatePlanner.evaluate(update, installed.copy(versionCode = 5), UpdateLedger(5), true).reason)
        assertEquals("REPLAY_OR_DOWNGRADE", TrustedUpdatePlanner.evaluate(update, installed, UpdateLedger(6), true).reason)
        assertEquals("SIGNER_MISMATCH_PRESERVE_DATA", TrustedUpdatePlanner.evaluate(update, installed.copy(signerSha256 = "d".repeat(64)), UpdateLedger(4), true).reason)
        assertEquals("INCOMPATIBLE", TrustedUpdatePlanner.evaluate(update, installed.copy(supportedDataSchema = 2), UpdateLedger(4), true).reason)
    }
    @Test fun downloadIsNotInstallationAndPowerThermalLeaseTaskAreIndependentGates() {
        val update = signed(); val ledger = UpdateLedger(4)
        assertEquals("DOWNLOAD_ALLOWED", TrustedUpdatePlanner.evaluate(update, installed, ledger, false).phase)
        for (bad in listOf(installed.copy(batteryPercent = null), installed.copy(temperatureC = Double.NaN), installed.copy(temperatureC = 42.0),
            installed.copy(stopConfirmed = false), installed.copy(leaseRevoked = false), installed.copy(foregroundTaskActive = true), installed.copy(freeBytes = 1)))
            assertEquals("PAUSED", TrustedUpdatePlanner.evaluate(update, bad, ledger, true).phase)
        assertEquals("INSTALL_ELIGIBLE_NOT_EXECUTED", TrustedUpdatePlanner.evaluate(update, installed, ledger, true).phase)
    }
    @Test fun unhealthyVersionFrozenAndLastGoodRetainedWithoutInventedRollback() {
        val ledger = TrustedUpdatePlanner.afterUnhealthyVersion(UpdateLedger(4, lastKnownGoodVersion = 4), 5)
        assertEquals(4L, ledger.lastKnownGoodVersion); assertEquals(5L, ledger.highestSeenVersion)
        assertEquals("VERSION_FROZEN", TrustedUpdatePlanner.evaluate(signed(), installed, ledger, true).reason)
    }
}
