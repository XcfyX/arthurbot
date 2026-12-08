package dev.mibot.core.update

/** Explicit local review of an already installed image; never approves installation or clears failures. */
object FrozenVersionReview {
    fun accept(state: UpdateCheckpoint, verified: VerifiedUpdate, installed: InstalledUpdateState,
        installedHash: String, threeHealthyReceipts: Boolean): UpdateCheckpoint {
        val m = verified.manifest
        require(state.phase == UpdatePhase.FROZEN && state.version in state.failedVersions)
        require(m.channel == "stable" && m.versionCode == installed.versionCode)
        require(installed.versionCode > 0 && installed.versionCode <= state.highestVersion &&
            installed.versionCode in setOf(state.version, state.lastGoodVersion))
        require(m.apkSha256 == installedHash && m.signerSha256 == installed.signerSha256)
        require(m.dataSchema == installed.supportedDataSchema && installed.sdk >= m.minSdk)
        require(threeHealthyReceipts && installed.stopConfirmed && installed.leaseRevoked && !installed.foregroundTaskActive)
        require(installed.batteryPercent != null && installed.batteryPercent in 30..100 &&
            installed.temperatureC != null && installed.temperatureC.isFinite() && installed.temperatureC < 42)
        return state.copy(phase = UpdatePhase.HEALTHY, version = installed.versionCode, lastGoodVersion = installed.versionCode,
            reason = "LOCAL_REVIEW_HEALTHY_INSTALLED")
    }
}
