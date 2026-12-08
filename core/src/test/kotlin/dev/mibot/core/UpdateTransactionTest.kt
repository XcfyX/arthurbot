package dev.mibot.core
import dev.mibot.core.update.*
import kotlin.test.*

class UpdateTransactionTest {
    @Test fun pausedPreflightDoesNotFailOrConsumeVersion() {
        val device=object:UpdateDevice {
            override fun install(recovery:Boolean):Boolean=throw InstallPaused()
            override fun startAndCheck(version:Long)=error("No recovery before installation")
        }
        val before=UpdateCheckpoint(lastGoodVersion=4,highestVersion=4)
        val result=UpdateTransaction(device,{}).run(update(),before)
        assertEquals(UpdatePhase.VERIFIED,result.phase);assertEquals(4L,result.highestVersion)
        assertTrue(result.failedVersions.isEmpty())
    }
    @Test fun unknownInstallOutcomeFreezesWithoutRacingRecovery() {
        var calls=0
        val device=object:UpdateDevice {override fun install(recovery:Boolean):Boolean {calls++;throw InstallOutcomeUnknown()};override fun startAndCheck(version:Long)=error("Do not race uncertain installation")}
        val result=UpdateTransaction(device,{}).run(update(),UpdateCheckpoint(lastGoodVersion=4))
        assertEquals(1,calls);assertEquals("INSTALL_OUTCOME_UNKNOWN_NO_RETRY",result.reason);assertEquals(UpdatePhase.FROZEN,result.phase)
    }
    private fun update()=VerifiedUpdate(UpdateManifest("a".repeat(40),5,"release5","b".repeat(64),"c".repeat(64),100,28,1,"stable"))
    @Test fun healthyInstallPersistsBeforeCommandsAndRequiresHealth() {
        val writes=mutableListOf<UpdateCheckpoint>();var installs=0
        val device=object:UpdateDevice {
            override fun install(recovery:Boolean):Boolean { assertEquals(UpdatePhase.INSTALLING,writes.last().phase);installs++;return true }
            override fun startAndCheck(version:Long)=version==5L
        }
        val result=UpdateTransaction(device,writes::add).run(update(),UpdateCheckpoint(lastGoodVersion=4))
        assertEquals(UpdatePhase.HEALTHY,result.phase);assertEquals(1,installs);assertEquals(5L,result.lastGoodVersion)
    }
    @Test fun failedInstallCanRetainOldHealthyVersionButAlwaysFreezes() {
        var installs=0
        val device=object:UpdateDevice {override fun install(recovery:Boolean):Boolean {installs++;return false};override fun startAndCheck(version:Long)=version==4L}
        val result=UpdateTransaction(device,{}).run(update(),UpdateCheckpoint(lastGoodVersion=4))
        assertEquals("LAST_GOOD_RESTORED",result.reason);assertEquals(setOf(5L),result.failedVersions);assertEquals(1,installs)
    }
    @Test fun failedHealthRequiresRecoveryInstallAndCanNeverInventSuccess() {
        val commands=mutableListOf<Boolean>()
        val device=object:UpdateDevice {override fun install(recovery:Boolean):Boolean {commands+=recovery;return !recovery};override fun startAndCheck(version:Long)=false}
        val result=UpdateTransaction(device,{}).run(update(),UpdateCheckpoint(lastGoodVersion=4))
        assertEquals(listOf(false,true),commands);assertEquals(UpdatePhase.FROZEN,result.phase);assertEquals("RECOVERY_UNVERIFIED_PRESERVE_DATA",result.reason)
    }
    @Test fun crashDuringInstallFreezesWithoutAnyPossiblyRacingInstall() {
        val calls=mutableListOf<Boolean>()
        val d=object:UpdateDevice {override fun install(recovery:Boolean):Boolean{calls+=recovery;return true};override fun startAndCheck(version:Long)=false}
        val result=UpdateTransaction(d,{}).restart(UpdateCheckpoint(UpdatePhase.INSTALLING,5,5,4))
        assertTrue(calls.isEmpty());assertEquals(UpdatePhase.FROZEN,result.phase)
        assertEquals("INTERRUPTED_INSTALL_NO_RETRY",result.reason)
    }
    @Test fun frozenAndReplayedVersionsCannotExecute() {
        val d=object:UpdateDevice {override fun install(recovery:Boolean)=error("Must not execute");override fun startAndCheck(version:Long)=false}
        assertFails { UpdateTransaction(d,{}).run(update(),UpdateCheckpoint(UpdatePhase.FROZEN)) }
        assertFails { UpdateTransaction(d,{}).run(update(),UpdateCheckpoint(highestVersion=5)) }
    }
}
