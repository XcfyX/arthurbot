package dev.mibot.runtime.update

import android.content.*
import android.database.Cursor
import android.net.Uri
import android.os.*
import dev.mibot.runtime.*
import dev.mibot.core.state.*
import java.lang.ref.WeakReference

/** Same-signer independent updater only; no arbitrary test IDs, shell, model calls or secrets. */
class UpdateHealthProvider:ContentProvider() {
    companion object { @Volatile var model:WeakReference<RobotViewModel>?=null; @Volatile var renderReady=false; @Volatile var mainPulse=0L }
    override fun onCreate()=true
    override fun call(method:String,arg:String?,extras:Bundle?):Bundle {
        require(method in setOf("health","prepare"))
        val current=model?.get()
        Handler(Looper.getMainLooper()).post { mainPulse=SystemClock.elapsedRealtime() }
        if(method=="prepare") Handler(Looper.getMainLooper()).post {
            current?.stop();current?.esp?.disconnect(preservePreference = true);current?.espBle?.disconnect();current?.motors?.disconnect()
        }
        val world=current?.world?.value
        return Bundle().apply {
            putLong("version",BuildConfig.VERSION_CODE.toLong());putInt("dataSchema",1)
            putBoolean("runtimePresent",current!=null)
            putBoolean("activityReady",current!=null && renderReady && mainPulse>0 && SystemClock.elapsedRealtime()-mainPulse in 0..2000)
            putBoolean("physicalGateClosed",!BuildConfig.MOTOR_BENCH_APPROVED && world?.body?.bodyType==BodyType.MOCK)
            putBoolean("taskActive",world==null || world.task.currentTask!=null)
            putBoolean("stopConfirmed",world?.safety?.stopConfirmed==true && world.body.motionState==BodyState.STOPPED && world.safety.motionStopLatch)
            putBoolean("leaseRevoked",current!=null && !current.esp.state.value.motionPermit && !current.motors.state.value.armed && !current.usb.state.value.portOpen && current.espBle.state.value.connection !in setOf("CONNECTING","CONNECTED"))
            putString("brain",world?.brain?.status?.name ?: "UNKNOWN")
            putString("camera",world?.perception?.cameraHealthy?.toString() ?: "UNKNOWN")
            putString("esp",current?.esp?.state?.value?.connection ?: "UNKNOWN")
            putBoolean("cloudCredentialReadable",current?.cloudConfigured?.value==true)
            putLong("at",SystemClock.elapsedRealtime())
        }
    }
    override fun query(u:Uri,p:Array<out String>?,s:String?,a:Array<out String>?,sort:String?):Cursor?=null
    override fun getType(u:Uri):String?=null
    override fun insert(u:Uri,v:ContentValues?):Uri?=null
    override fun delete(u:Uri,s:String?,a:Array<out String>?)=0
    override fun update(u:Uri,v:ContentValues?,s:String?,a:Array<out String>?)=0
}
