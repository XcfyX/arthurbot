package dev.mibot.core.update

import org.junit.Assert.*
import org.junit.Test

class FrozenVersionReviewTest {
    private val manifest = UpdateManifest("a".repeat(40), 7, "stable-7", "b".repeat(64), "c".repeat(64), 100, 28, 1, "stable", Long.MAX_VALUE)
    private val frozen = UpdateCheckpoint(UpdatePhase.FROZEN, 7, 7, 6, setOf(4, 7), "RECOVERY_UNVERIFIED_PRESERVE_DATA")
    private val installed = InstalledUpdateState(7, "c".repeat(64), 36, 1, 10000, 100, 35.0, false, true, true)
    @Test fun reviewedHealthyInstalledImageRetainsEveryFailedVersionAndMonotonicBound() {
        val result = FrozenVersionReview.accept(frozen, VerifiedUpdate(manifest), installed, manifest.apkSha256, true)
        assertEquals(UpdatePhase.HEALTHY, result.phase); assertEquals(7L, result.lastGoodVersion)
        assertEquals(frozen.failedVersions, result.failedVersions); assertEquals(frozen.highestVersion, result.highestVersion)
    }
    @Test fun anotherImageOrVersionCannotUseTheHealthReceiptToUnfreeze() {
        assertTrue(runCatching { FrozenVersionReview.accept(frozen, VerifiedUpdate(manifest), installed, "d".repeat(64), true) }.isFailure)
        assertTrue(runCatching { FrozenVersionReview.accept(frozen, VerifiedUpdate(manifest.copy(versionCode = 8)), installed, manifest.apkSha256, true) }.isFailure)
    }
    @Test fun activeLeaseOrIncompleteHealthKeepsFrozen() {
        assertTrue(runCatching { FrozenVersionReview.accept(frozen, VerifiedUpdate(manifest), installed.copy(leaseRevoked = false), manifest.apkSha256, true) }.isFailure)
        assertTrue(runCatching { FrozenVersionReview.accept(frozen, VerifiedUpdate(manifest), installed, manifest.apkSha256, false) }.isFailure)
    }
    @Test fun exactRestoredLastGoodCanBeReviewedWithoutRetryingFailedCandidate() {
        val result = FrozenVersionReview.accept(frozen, VerifiedUpdate(manifest.copy(versionCode = 6)),
            installed.copy(versionCode = 6), manifest.apkSha256, true)
        assertEquals(UpdatePhase.HEALTHY, result.phase); assertEquals(6L, result.version); assertEquals(6L, result.lastGoodVersion)
        assertEquals(frozen.highestVersion, result.highestVersion); assertEquals(frozen.failedVersions, result.failedVersions)
        var calls = 0
        val device = object:UpdateDevice {
            override fun install(recovery:Boolean):Boolean { calls++; return false }
            override fun startAndCheck(version:Long):Boolean { calls++; return false }
        }
        assertTrue(runCatching { UpdateTransaction(device){}.run(VerifiedUpdate(manifest),result) }.isFailure)
        assertEquals(0,calls)
    }
    @Test fun arbitraryOlderImageOrCorruptMonotonicBoundCannotUseLocalReview() {
        assertTrue(runCatching { FrozenVersionReview.accept(frozen,VerifiedUpdate(manifest.copy(versionCode=5)),
            installed.copy(versionCode=5),manifest.apkSha256,true) }.isFailure)
        assertTrue(runCatching { FrozenVersionReview.accept(frozen.copy(highestVersion=5),VerifiedUpdate(manifest.copy(versionCode=6)),
            installed.copy(versionCode=6),manifest.apkSha256,true) }.isFailure)
    }
}
