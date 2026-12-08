package dev.mibot.runtime.platform

import android.content.*
import android.net.*
import android.os.BatteryManager
import android.os.Debug
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import kotlinx.coroutines.*
import dev.mibot.core.events.EventJournal
import dev.mibot.core.state.*

internal class TelemetryLifecycleGuard(
    private val registerBattery: () -> Unit,
    private val unregisterBattery: () -> Unit,
    private val registerNetwork: () -> Boolean,
    private val unregisterNetwork: () -> Unit,
    private val onStarted: () -> Unit = {},
    private val launchSampler: () -> Job,
) {
    private val lock = Any()
    private var started = false
    private var batteryRegistered = false
    private var networkRegistered = false
    private var sampler: Job? = null

    fun start(): Boolean = synchronized(lock) {
        if (started) return false
        try {
            registerBattery()
            batteryRegistered = true
            networkRegistered = registerNetwork()
            onStarted()
            sampler = launchSampler()
            started = true
            true
        } catch (error: Throwable) {
            rollbackLocked()
            throw error
        }
    }

    fun close(): Boolean = synchronized(lock) {
        if (!started && !batteryRegistered && !networkRegistered && sampler == null) return false
        rollbackLocked()
        true
    }

    val isStarted: Boolean get() = synchronized(lock) { started }

    private fun rollbackLocked() {
        started = false
        sampler?.cancel()
        sampler = null
        if (batteryRegistered) {
            batteryRegistered = false
            runCatching { unregisterBattery() }
        }
        if (networkRegistered) {
            networkRegistered = false
            runCatching { unregisterNetwork() }
        }
    }
}

class PhoneTelemetry(private val context: Context, private val world: WorldStateStore, private val journal: EventJournal, private val scope: CoroutineScope) {
    private val connectivity = context.getSystemService(ConnectivityManager::class.java)
    private val battery = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            intent ?: return
            val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
            val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
            val plugged = intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, -1)
            val temperature = intent.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)
            val previous = world.value.phone
            world.update {
                val phone = it.phone.copy(batteryPercent = if (level >= 0 && scale > 0) (level * 100 / scale).coerceIn(0, 100) else null, charging = plugged.takeIf { n -> n >= 0 }?.let { n -> n != 0 }, batteryTemperatureC = temperature.takeIf { n -> n != Int.MIN_VALUE }?.div(10.0))
                val system = it.system.runtimeState
                it.copy(phone = phone, system = it.system.copy(runtimeState = if (system in setOf(SystemState.READY, SystemState.CHARGING)) { if (phone.charging == true) SystemState.CHARGING else SystemState.READY } else system))
            }
            if (previous.batteryPercent != world.value.phone.batteryPercent) journal.record("phone", "BatteryChanged", state = world.value.phone.toString())
            if ((world.value.phone.batteryPercent ?: 100) <= 15) journal.record("phone", "BatteryLow")
        }
    }
    private val network = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) = refreshNetwork()
        override fun onLost(network: Network) = refreshNetwork()
        override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) = refreshNetwork()
    }
    private val lifecycleGuard = TelemetryLifecycleGuard(
        registerBattery = { context.registerReceiver(battery, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) },
        unregisterBattery = { context.unregisterReceiver(battery) },
        registerNetwork = {
            val manager = connectivity ?: return@TelemetryLifecycleGuard false
            manager.registerDefaultNetworkCallback(network)
            true
        },
        unregisterNetwork = { connectivity?.unregisterNetworkCallback(network) },
        onStarted = { refreshNetwork() },
        launchSampler = {
            scope.launch(Dispatchers.Default) {
                var previousAt = SystemClock.elapsedRealtime()
                var previousCpu = Process.getElapsedCpuTime()
                while (isActive) {
                    delay(5000)
                    val at = SystemClock.elapsedRealtime()
                    val cpu = Process.getElapsedCpuTime()
                    if (world.value.living.enabled) {
                        val thermal = if (android.os.Build.VERSION.SDK_INT >= 29) context.getSystemService(PowerManager::class.java)?.currentThermalStatus else null
                        val percent = ((cpu - previousCpu).coerceAtLeast(0) * 100.0 / (at - previousAt).coerceAtLeast(1))
                        val pss = Debug.getPss() / 1024.0
                        // Publish UI-observed state on Main after the background measurement.
                        // Compose's test frame interceptor otherwise resumes layout on this worker.
                        withContext(Dispatchers.Main) {
                            world.update { it.copy(phone = it.phone.copy(processPssMb = pss, processCpuPercent = percent, thermalStatus = thermal, resourceAtMs = at)) }
                        }
                        journal.record("phone", "ResourceSample", state = "pssMb=$pss cpuSingleCorePercent=$percent thermal=$thermal batteryC=${world.value.phone.batteryTemperatureC}")
                    }
                    previousAt = at; previousCpu = cpu
                }
            }
        },
    )

    private fun refreshNetwork() {
        val available = connectivity?.getNetworkCapabilities(connectivity.activeNetwork)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
        world.update { it.copy(phone = it.phone.copy(networkAvailable = available)) }
    }

    fun start() { lifecycleGuard.start() }

    fun close() { lifecycleGuard.close() }
}
