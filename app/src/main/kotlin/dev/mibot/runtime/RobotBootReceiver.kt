package dev.mibot.runtime

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.content.ContextCompat

/** Restore the robot Host/ESP runtime after boot or app update, without launching camera or motion. */
class RobotBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (BuildConfig.CONSOLE_ONLY || intent?.action !in setOf(
                Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED)) return
        // The camera foreground-service type is promoted only when the user opens the Activity.
        // This boot path starts connected-device telemetry/Host only; never auto-ARM.
        runCatching {
            ContextCompat.startForegroundService(context, Intent(context, RobotRuntimeService::class.java))
        }.onFailure { Log.w("MiBotRuntime", "Boot Host recovery blocked; foreground launch will retry", it) }
    }
}
