package dev.mibot.runtime

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeout

/** Bind the existing service so tests cannot accidentally create a second ESP controller. */
internal class EspDeviceTestRuntime : ServiceConnection {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val ready = CompletableDeferred<RobotViewModel>()
    private var wakeLock: android.os.PowerManager.WakeLock? = null
    lateinit var service: RobotRuntimeService
        private set
    suspend fun open(): RobotViewModel {
        wakeLock = context.getSystemService(android.os.PowerManager::class.java).newWakeLock(
            android.os.PowerManager.SCREEN_BRIGHT_WAKE_LOCK or android.os.PowerManager.ACQUIRE_CAUSES_WAKEUP,
            "MiBot:ble-device-test").apply { acquire(10 * 60_000L) }
        instrumentation.runOnMainSync {
            check(context.bindService(Intent(context, RobotRuntimeService::class.java), this, Context.BIND_AUTO_CREATE))
        }
        return withTimeout(45_000) { ready.await() }
    }
    override fun onServiceConnected(name: ComponentName, binder: IBinder) {
        service = (binder as RobotRuntimeService.LocalBinder).service
        ready.complete(service.robotModel())
    }
    override fun onServiceDisconnected(name: ComponentName) {}
    fun close() {
        instrumentation.runOnMainSync { context.unbindService(this) }
        wakeLock?.let { if (it.isHeld) it.release() }
    }
}
