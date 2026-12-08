package dev.mibot.runtime

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.Manifest
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.pm.PackageManager
import android.os.Binder
import android.os.Build
import android.os.IBinder
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner

/** Owns the single robot runtime independently of the face/console Activity lifetime. */
class RobotRuntimeService : Service(), ViewModelStoreOwner, LifecycleOwner {
    private val store = ViewModelStore()
    override val viewModelStore: ViewModelStore get() = store
    private val lifecycleRegistry = LifecycleRegistry(this)
    override val lifecycle: Lifecycle get() = lifecycleRegistry
    private val binder = LocalBinder()
    private var model: RobotViewModel? = null
    private var foreground = false
    @Volatile var cameraForeground = false
        private set

    inner class LocalBinder : Binder() {
        val service: RobotRuntimeService get() = this@RobotRuntimeService
    }

    override fun onCreate() {
        super.onCreate()
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_CREATE)
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_START)
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(CHANNEL_ID, "MiBot 运行服务", NotificationManager.IMPORTANCE_LOW).apply {
            description = "保持 ESP 与已启用远程服务连接；远程视频授权后相机可在后台工作。"
            setShowBadge(false)
        })
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        ensureForeground()
        val model = robotModel()
        if (intent?.action == ACTION_STOP) {
            if (BuildConfig.CONSOLE_ONLY) model.remoteVideo.stopRemoteRobot() else model.stop()
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder {
        ensureForeground()
        return binder
    }

    fun robotModel(): RobotViewModel {
        ensureForeground()
        return model ?: ViewModelProvider(
            this, ViewModelProvider.AndroidViewModelFactory.getInstance(application),
        )[RobotViewModel::class.java].also { model = it }
    }

    private fun ensureForeground() {
        if (foreground) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) startForeground(NOTIFICATION_ID, buildNotification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        else startForeground(NOTIFICATION_ID, buildNotification())
        foreground = true
    }

    fun setCameraForeground(enabled: Boolean) {
        ensureForeground()
        val cameraGranted = ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        val enableCameraType = enabled && cameraGranted && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
        val type = ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE or
            if (enableCameraType) ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA else 0
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) startForeground(NOTIFICATION_ID, buildNotification(), type)
        cameraForeground = enableCameraType
    }

    private fun buildNotification(): Notification {
        val stopIntent = PendingIntent.getService(
            this, 1, Intent(this, RobotRuntimeService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val openIntent = PendingIntent.getActivity(
            this, 2, Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_media_pause)
            .setContentIntent(openIntent)
            .setContentTitle(if (BuildConfig.CONSOLE_ONLY) "MiBot 遥控连接" else "MiBot 9 运行中")
            .setContentText(if (BuildConfig.CONSOLE_ONLY)
                "保持已绑定的局域网/互联网连接；后台不会继续手动驾驶"
                else "保持 ESP 与远程链路；如果系统重启后视频未恢复，点击打开 MiBot。")
            .setCategory(Notification.CATEGORY_SERVICE)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, "STOP", stopIntent).build())
            .build()
    }

    override fun onDestroy() {
        // ViewModel.onCleared performs the same unconditional safety cleanup as the previous Activity owner.
        model = null
        store.clear()
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_STOP)
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_DESTROY)
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    private companion object {
        const val CHANNEL_ID = "mibot-runtime"
        const val NOTIFICATION_ID = 9001
        const val ACTION_STOP = "dev.mibot.runtime.action.STOP"
    }
}
