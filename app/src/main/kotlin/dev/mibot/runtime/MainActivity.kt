package dev.mibot.runtime

import android.os.Bundle
import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import dev.mibot.runtime.ui.MiBotScreen

class MainActivity : ComponentActivity() {
    private var modelRef: RobotViewModel? = null
    /** Compatibility surface for existing instrumentation tests and update health readers. */
    val model: RobotViewModel get() = checkNotNull(modelRef) { "Robot runtime service is not connected" }
    private var bound = false
    private var contentInstalled = false
    private var cameraPermissionRequested = false
    private val cameraPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        val current = modelRef
        if (granted && current != null && lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)) current.startPerception(this)
        else if (!granted) {
            modelRef?.let {
                it.perception.permissionDenied()
                it.notice.value = "相机权限未授予：视觉状态未知，仍可交互。"
            }
        }
    }
    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: android.os.IBinder) {
            val service = (binder as RobotRuntimeService.LocalBinder).service
            val current = service.robotModel()
            modelRef = current
            current.attachRuntimeService(service)
            dev.mibot.runtime.update.UpdateHealthProvider.model = java.lang.ref.WeakReference(current)
            if (!contentInstalled) {
                setContent { MiBotScreen(current) }
                contentInstalled = true
            }
            if (lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)) syncForegroundState(true)
        }
        override fun onServiceDisconnected(name: ComponentName) { modelRef = null; bound = false }
    }
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.decorView.viewTreeObserver.addOnDrawListener {
            if(window.decorView.hasWindowFocus()) dev.mibot.runtime.update.UpdateHealthProvider.renderReady = true
        }
        cameraPermissionRequested = savedInstanceState?.getBoolean("cameraPermissionRequested") ?: false
        if (!BuildConfig.CONSOLE_ONLY) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowCompat.getInsetsController(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
        androidx.core.content.ContextCompat.startForegroundService(this, Intent(this, RobotRuntimeService::class.java))
        bound = bindService(Intent(this, RobotRuntimeService::class.java), serviceConnection, Context.BIND_AUTO_CREATE)
    }
    override fun onStart() {
        super.onStart()
        sendBroadcast(android.content.Intent("dev.mibot.updater.CHECK").setPackage("dev.mibot.updater"))
        syncForegroundState(true)
    }
    private fun syncForegroundState(active: Boolean) {
        val current = modelRef ?: return
        current.foreground(active)
        if (BuildConfig.CONSOLE_ONLY || !active || !current.cameraRequested.value) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) current.startPerception(this)
        else if (!cameraPermissionRequested) {
            cameraPermissionRequested = true
            current.perception.permissionDenied()
            cameraPermission.launch(Manifest.permission.CAMERA)
        } else current.perception.permissionDenied()
    }
    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean("cameraPermissionRequested", cameraPermissionRequested)
        super.onSaveInstanceState(outState)
    }
    override fun onStop() { dev.mibot.runtime.update.UpdateHealthProvider.renderReady = false; syncForegroundState(false); super.onStop() }
    override fun onDestroy() { if (bound) unbindService(serviceConnection); bound = false; super.onDestroy() }
}
