package dev.mibot.core.update

/**
 * Verification required before the updater runs its downgrade recovery (`pm install -r -d`).
 *
 * Signing already proves the APK was made by the pinned signer, but the recovery copy could have
 * been replaced or truncated on disk. The expected version, SHA-256 and pinned signer fingerprint
 * are recorded when the backup is created, and this check refuses to install a copy that no longer
 * matches any of them (including a missing/blank recorded signer).
 */
object LastGoodApkVerifier {
    private val sha256 = Regex("[0-9a-f]{64}")

    fun verify(
        expectedVersion: Long,
        expectedSha256: String?,
        actualVersion: Long,
        actualSha256: String,
        actualSignerSha256: String,
        pinnedSignerSha256: String,
    ) {
        require(expectedVersion > 0) { "LAST_GOOD_VERSION_UNRECORDED" }
        require(expectedSha256 != null && expectedSha256.matches(sha256)) { "LAST_GOOD_SHA_UNRECORDED" }
        require(pinnedSignerSha256.isNotBlank() && pinnedSignerSha256.matches(sha256)) { "LAST_GOOD_SIGNER_UNRECORDED" }
        require(expectedSha256 == actualSha256) { "LAST_GOOD_SHA_MISMATCH" }
        require(actualVersion == expectedVersion) { "LAST_GOOD_VERSION_MISMATCH" }
        require(actualSignerSha256 == pinnedSignerSha256) { "LAST_GOOD_SIGNER_MISMATCH" }
    }
}
