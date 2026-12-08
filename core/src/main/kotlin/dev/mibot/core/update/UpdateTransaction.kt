package dev.mibot.core.update

enum class UpdatePhase { IDLE, DOWNLOADING, VERIFIED, INSTALLING, CHECKING, HEALTHY, RECOVERING, FROZEN }
data class UpdateCheckpoint(val phase: UpdatePhase = UpdatePhase.IDLE, val version: Long = 0,
    val highestVersion: Long = 0, val lastGoodVersion: Long = 0, val failedVersions: Set<Long> = emptySet(), val reason: String = "")
interface UpdateDevice {
    fun install(recovery: Boolean): Boolean
    fun startAndCheck(version: Long): Boolean
}
class InstallOutcomeUnknown:Exception("INSTALL_OUTCOME_UNKNOWN")
/** The security gate refused an install (forward or rollback); `reason` is an allowlisted code. */
class InstallPaused(val reason:String="INSTALL_PREFLIGHT_PAUSED"):Exception(reason)

/** The durable checkpoint precedes I/O. Recovery never deletes data or bypasses a signer. */
class UpdateTransaction(private val device: UpdateDevice, private val save: (UpdateCheckpoint) -> Unit) {
    fun restart(state:UpdateCheckpoint):UpdateCheckpoint = when(state.phase) {
        UpdatePhase.INSTALLING, UpdatePhase.RECOVERING -> state.copy(phase=UpdatePhase.FROZEN,
            failedVersions=state.failedVersions+state.version,reason="INTERRUPTED_INSTALL_NO_RETRY").also(save)
        UpdatePhase.CHECKING -> recover(state)
        else -> state
    }
    fun run(update: VerifiedUpdate, before: UpdateCheckpoint): UpdateCheckpoint {
        require(update.manifest.channel == "stable")
        require(before.phase in setOf(UpdatePhase.IDLE, UpdatePhase.HEALTHY, UpdatePhase.VERIFIED))
        val v=update.manifest.versionCode
        require(v > before.highestVersion && v !in before.failedVersions)
        val installing=before.copy(phase=UpdatePhase.INSTALLING, version=v, highestVersion=v, reason="")
        save(installing)
        return try {
            check(device.install(false)) { "INSTALL_FAILED" }
            val checking=installing.copy(phase=UpdatePhase.CHECKING);save(checking)
            check(device.startAndCheck(v)) { "HEALTH_FAILED" }
            checking.copy(phase=UpdatePhase.HEALTHY,lastGoodVersion=v).also(save)
        } catch (e: InstallPaused) {
            before.copy(phase=UpdatePhase.VERIFIED,reason=e.reason).also(save)
        } catch (_: InstallOutcomeUnknown) {
            installing.copy(phase=UpdatePhase.FROZEN,failedVersions=installing.failedVersions+v,reason="INSTALL_OUTCOME_UNKNOWN_NO_RETRY").also(save)
        } catch (_: Exception) { recover(installing) }
    }
    fun recover(state: UpdateCheckpoint): UpdateCheckpoint {
        val recovering=state.copy(phase=UpdatePhase.RECOVERING,failedVersions=state.failedVersions+state.version)
        save(recovering)
        val restored=try {
            state.lastGoodVersion > 0 && (device.startAndCheck(state.lastGoodVersion) ||
                device.install(true) && device.startAndCheck(state.lastGoodVersion))
        } catch (paused: InstallPaused) {
            // A rollback is an install too: the same gate refused it, so keep the failed version
            // blocked and freeze for an explicit review instead of retrying around the operator.
            return recovering.copy(phase=UpdatePhase.FROZEN,reason=paused.reason).also(save)
        } catch (_: Exception) { false }
        // Even successful recovery freezes automatic updates until an explicit local review.
        return recovering.copy(phase=UpdatePhase.FROZEN,reason=if(restored) "LAST_GOOD_RESTORED" else "RECOVERY_UNVERIFIED_PRESERVE_DATA").also(save)
    }
}
