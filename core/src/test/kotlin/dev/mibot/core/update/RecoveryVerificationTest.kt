package dev.mibot.core.update

import kotlin.test.*

/**
 * Exercises the path from a failed last-good identity check to the updater's frozen branch, using
 * the same order as `UpdateTransaction.recover`: start the recorded version, then only run the
 * downgrade install if that failed. The fake records the point where `pm install -r -d` would run.
 */
class RecoveryVerificationTest {
    private val sha = "a".repeat(64)
    private val signer = "c".repeat(64)

    private class RecordingDevice(private val verify: () -> Unit) : UpdateDevice {
        val commands = mutableListOf<String>()

        override fun install(recovery: Boolean): Boolean {
            if (recovery) {
                // Mirrors UpdateAgent.root("recover"): verification happens before ProcessBuilder.
                verify()
                commands += "pm install -r -d /data/data/dev.mibot.updater/files/last-good.apk"
                return true
            }
            commands += "pm install -r /data/data/dev.mibot.updater/files/candidate.apk"
            return true
        }

        override fun startAndCheck(version: Long): Boolean = false
    }

    @Test fun `changed last-good hash freezes recovery before any downgrade install`() {
        val device = RecordingDevice {
            LastGoodApkVerifier.verify(7, sha, 7, "b".repeat(64), signer, signer)
        }
        val result = UpdateTransaction(device, {}).recover(UpdateCheckpoint(UpdatePhase.CHECKING, version = 8, lastGoodVersion = 7))
        assertEquals(UpdatePhase.FROZEN, result.phase)
        assertEquals("RECOVERY_UNVERIFIED_PRESERVE_DATA", result.reason)
        assertTrue(device.commands.isEmpty(), device.commands.toString())
    }

    @Test fun `blank pinned signer freezes recovery before any downgrade install`() {
        val device = RecordingDevice {
            // Pre-fix this accepted an empty pinned signer because it only compared it to the
            // (empty) actual signer. It must be rejected as "unrecorded" instead.
            LastGoodApkVerifier.verify(7, sha, 7, sha, "", "")
        }
        val result = UpdateTransaction(device, {}).recover(UpdateCheckpoint(UpdatePhase.CHECKING, version = 8, lastGoodVersion = 7))
        assertEquals(UpdatePhase.FROZEN, result.phase)
        assertEquals("RECOVERY_UNVERIFIED_PRESERVE_DATA", result.reason)
        assertTrue(device.commands.isEmpty(), device.commands.toString())
    }
}
