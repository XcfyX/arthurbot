package dev.mibot.runtime

import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import dev.mibot.runtime.esp.EspControlMode
import dev.mibot.runtime.esp.EspWifiClient
import dev.mibot.runtime.esp.DualLinkController
import dev.mibot.runtime.esp.ble.EspBleClient
import dev.mibot.core.events.EventJournal
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.isActive
import org.json.JSONObject
import org.junit.Test
import java.io.File

/** Read-only A baseline. Never arms or drives. */
class EspBlePerformanceTest {
    @Test fun collectNavigationReadPerformance() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val args = InstrumentationRegistry.getArguments()
        val mode = EspControlMode.valueOf(args.getString("mode", "BLE_ONLY").uppercase())
        val scenario = args.getString("scenario", "A")
        require(scenario in listOf("A", "B", "C", "D"))
        val imuPeriodMs = args.getString("imuPeriodMs")?.toLong() ?: 1_000L
        val taskPeriodMs = args.getString("taskPeriodMs")?.toLong() ?: 400L
        val powerPeriodMs = args.getString("powerPeriodMs")?.toLong() ?: 5_000L
        val failover = args.getString("failover") == "true"
        require(imuPeriodMs in 200..5_000)
        require(taskPeriodMs in 333..1_000 && powerPeriodMs in 1_000..30_000)
        require(!failover || mode == EspControlMode.AUTO_BLE && scenario == "A")
        val warmupMs = args.getString("warmupMs")?.toLong() ?: 10_000L
        val durationMs = args.getString("durationMs")?.toLong() ?: 120_000L
        val periodMs = args.getString("periodMs")?.toLong() ?: 200L
        val app = context.applicationContext
        val address = args.getString("peer")
            ?: requireNotNull(app.getSharedPreferences("esp-ble", 0).getString("authorizedPeer", null)) { "AUTHORIZED_PEER_MISSING" }
        require(warmupMs == 10_000L && durationMs >= 120_000L && periodMs == 200L)
        require(android.bluetooth.BluetoothAdapter.checkBluetoothAddress(address))
        val espUrl = args.getString("espUrl")
        if (mode != EspControlMode.BLE_ONLY) require(espUrl?.matches(Regex("http://192\\.168\\.137\\.[0-9]{1,3}")) == true)

        val runtime = EspDeviceTestRuntime()
        val model = runtime.open()
        val wifi = model.esp
        val client = model.espBle
        val links = model.links
        val output = File(context.filesDir, "ble-perf-" + System.currentTimeMillis() + "-" + mode.name + ".jsonl")
        val start = SystemClock.elapsedRealtime()
        val unique = mutableSetOf<String>()
        var reads = 0L
        var nullReads = 0L
        var errors = 0L
        val reconnectStart = client.reconnectCount
        val previousMode = EspControlMode.valueOf(links.view.value.mode)
        val previousEndpoint = wifi.savedEndpoint()
        var imuJob: kotlinx.coroutines.Job? = null
        var taskJob: kotlinx.coroutines.Job? = null
        var backgroundJob: kotlinx.coroutines.Job? = null
        fun row(type: String) = JSONObject().put("type", type).put("mode", mode.name).put("scenario", scenario)
            .put("elapsedMs", SystemClock.elapsedRealtime() - start)
        fun write(value: JSONObject) = synchronized(output) { output.appendText(value.toString() + "\n") }
        try {
            withContext(Dispatchers.Main) {
                links.setControlMode(mode)
                if (espUrl == null) wifi.disconnect(preservePreference = true)
            }
            run {
                val adapter = context.getSystemService(android.content.Context.BLUETOOTH_SERVICE) as android.bluetooth.BluetoothManager
                check(adapter.adapter?.getRemoteDevice(address)?.bondState == android.bluetooth.BluetoothDevice.BOND_BONDED) { "SYSTEM_BOND_REQUIRED" }
                check(client.authorizedPeerAddress() == address) { "AUTHORIZED_PEER_MISMATCH" }
                instrumentation.runOnMainSync { check(client.restoreAuthorizedConnection()) { "AUTHORIZED_BLE_RESTORE_FAILED" } }
                val deadline = SystemClock.elapsedRealtime() + 45_000L
                while (client.state.value.connection != "CONNECTED" && SystemClock.elapsedRealtime() < deadline) delay(100)
                check(client.state.value.connection == "CONNECTED") { "BONDED_BLE_CONNECT_FAILED" }
            }
            if (espUrl != null) {
                withContext(Dispatchers.Main) { wifi.connect(espUrl, wifi.savedToken()) }
                val deadline = SystemClock.elapsedRealtime() + 45_000
                while (wifi.state.value.connection != "CONNECTED" && SystemClock.elapsedRealtime() < deadline) delay(100)
                check(wifi.state.value.connection == "CONNECTED") { "WIFI_CONNECT_FAILED" }
                check(wifi.state.value.boot == client.state.value.telemetry?.boot) { "ESP_BOOT_CONFLICT" }
            }
            client.readMetricObserver = { metric ->
                write(row("gatt").put("event", "requestEnd").put("kind", metric.kind)
                    .put("requestStartElapsedMs", SystemClock.elapsedRealtime() - metric.writeReadMs)
                    .put("requestEndElapsedMs", SystemClock.elapsedRealtime())
                    .put("writeReadMs", metric.writeReadMs).put("pages", metric.pages)
                    .put("boot", metric.boot ?: JSONObject.NULL).put("sampledAtMs", metric.sampledAtMs ?: JSONObject.NULL)
                    .put("at", metric.espAtMs ?: JSONObject.NULL).put("ageMs", metric.ageMs ?: JSONObject.NULL)
                    .put("originId", metric.originId ?: JSONObject.NULL).put("valid", metric.valid ?: JSONObject.NULL)
                    .put("conservativeAgeMs", metric.conservativeAgeMs ?: JSONObject.NULL).put("error", metric.error ?: JSONObject.NULL)
                    .put("pageTimingsMs", org.json.JSONArray(metric.pageTimingsMs)))
            }
            write(row("start").put("peer", address).put("mtu", client.state.value.mtu).put("warmupMs", warmupMs)
                .put("durationMs", durationMs).put("periodMs", periodMs).put("imuPeriodMs", imuPeriodMs)
                .put("taskPeriodMs", taskPeriodMs).put("powerPeriodMs", powerPeriodMs).put("trailPeriodMs", 30_000)
                .put("sourceSha", BuildConfig::class.java.getField("BUILD_SOURCE_SHA").get(null)).put("firmware", client.state.value.telemetry?.firmware)
                .put("boot", client.state.value.telemetry?.boot).put("wakeLock", true))
            val warmupEnd = SystemClock.elapsedRealtime() + warmupMs
            while (SystemClock.elapsedRealtime() < warmupEnd) {
                withContext(Dispatchers.Main) { links.readNavigationOdometry(5_000L) }
                delay(20)
            }
            var next = SystemClock.elapsedRealtime()
            val measurementStart = next
            val notifyAtStart = client.odomNotifyStats.value
            val end = next + durationMs
            var linkPhase = "WIFI_UP"
            write(row("measurementStart").put("androidAtMs", next))
            if (scenario != "A") imuJob = launch {
                val seen = mutableSetOf<String>()
                while (isActive && SystemClock.elapsedRealtime() < end) {
                    val began = SystemClock.elapsedRealtime()
                    val sample = withContext(Dispatchers.Main) { links.readNavigationImu(5_000) }
                    val finished = SystemClock.elapsedRealtime()
                    val key = sample?.let { "${it.boot}:${it.sampledAtMs}" }
                    write(row("sample").put("kind", "IMU").put("link", sample?.transport ?: JSONObject.NULL)
                        .put("requestStartElapsedMs", began).put("requestEndElapsedMs", finished).put("latencyMs", finished-began)
                        .put("boot", sample?.boot ?: JSONObject.NULL).put("sampledAtMs", sample?.sampledAtMs ?: JSONObject.NULL)
                        .put("at", sample?.espAtMs ?: JSONObject.NULL).put("ageMs", sample?.raw?.optLong("ageMs") ?: JSONObject.NULL)
                        .put("valid", sample?.raw?.optBoolean("imuValid") ?: false)
                        .put("conservativeAgeMs", sample?.conservativeAgeMs ?: JSONObject.NULL)
                        .put("fresh", sample != null && key != null && sample.conservativeAgeMs <= 450 && seen.add(key)).put("null", sample == null))
                    delay(maxOf(1, imuPeriodMs-(finished-began)))
                }
            }
            if (scenario in listOf("C", "D")) taskJob = launch {
                while (isActive && SystemClock.elapsedRealtime() < end) {
                    val began = SystemClock.elapsedRealtime()
                    val task = withContext(Dispatchers.Main) { client.readFiniteGoal() }
                    val finished = SystemClock.elapsedRealtime()
                    write(row("sample").put("kind", "TASK").put("link", "BLE")
                        .put("requestStartElapsedMs", began).put("requestEndElapsedMs", finished).put("latencyMs", finished-began)
                        .put("valid", task != null).put("fresh", task != null).put("null", task == null).put("raw", task ?: JSONObject.NULL))
                    delay(maxOf(1, taskPeriodMs-(finished-began)))
                }
            }
            if (scenario == "D") backgroundJob = launch {
                var nextTrail = SystemClock.elapsedRealtime()
                while (isActive && SystemClock.elapsedRealtime() < end) {
                    val began = SystemClock.elapsedRealtime()
                    for (kind in listOf("POWER", "TRAIL")) {
                        if (kind == "TRAIL" && began < nextTrail) continue
                        val data = withContext(Dispatchers.Main) { client.readDiagnosticSnapshot(kind) }
                        write(row("background").put("kind", kind).put("ok", data != null)
                            .put("latencyMs", SystemClock.elapsedRealtime()-began))
                        if (kind == "TRAIL") nextTrail = began + 30_000
                    }
                    delay(maxOf(1, powerPeriodMs-(SystemClock.elapsedRealtime()-began)))
                }
            }
            while (SystemClock.elapsedRealtime() < end) {
                if (failover) {
                    val elapsed = SystemClock.elapsedRealtime()-measurementStart
                    val phase = if (elapsed < 40_000) "WIFI_UP" else if (elapsed < 80_000) "WIFI_DOWN" else "WIFI_RECOVERED"
                    if (phase != linkPhase) {
                        withContext(Dispatchers.Main) {
                            if (phase == "WIFI_DOWN") wifi.disconnect(preservePreference = false)
                            else wifi.connect(requireNotNull(espUrl), wifi.savedToken())
                        }
                        linkPhase = phase
                        write(row("phase").put("phase", phase).put("androidAtMs", SystemClock.elapsedRealtime()))
                    }
                }
                val requestStart = SystemClock.elapsedRealtime()
                val sample = withContext(Dispatchers.Main) { links.readNavigationOdometry(5_000L) }
                val requestEnd = SystemClock.elapsedRealtime()
                reads++
                val sampleKey = if (sample == null) null else sample.boot.toString() + ":" + sample.originId + ":" + sample.sampledAtMs
                val fresh = sample != null && sampleKey != null && sample.raw.optBoolean("valid") && sample.conservativeAgeMs <= 450L && unique.add(sampleKey)
                write(row("sample").put("kind", "ODOM").put("link", sample?.transport ?: JSONObject.NULL)
                    .put("phase", linkPhase).put("wifiBoot", wifi.state.value.boot)
                    .put("bleBoot", client.state.value.telemetry?.boot)
                    .put("requestStartElapsedMs", requestStart).put("requestEndElapsedMs", requestEnd)
                    .put("latencyMs", requestEnd - requestStart)
                    .put("boot", sample?.boot ?: JSONObject.NULL).put("sampledAtMs", sample?.sampledAtMs ?: JSONObject.NULL)
                    .put("at", sample?.espAtMs ?: JSONObject.NULL).put("ageMs", sample?.raw?.optLong("ageMs") ?: JSONObject.NULL)
                    .put("originId", sample?.originId ?: JSONObject.NULL).put("valid", sample?.raw?.optBoolean("valid") ?: false)
                    .put("conservativeAgeMs", sample?.conservativeAgeMs ?: JSONObject.NULL).put("fresh", fresh).put("null", sample == null)
                    .put("error", if (sample == null) client.state.value.error else JSONObject.NULL))
                if (sample == null) nullReads++
                next += periodMs
                val now = SystemClock.elapsedRealtime()
                if (next > now) delay(next - now) else next = now
            }
            write(row("summary").put("reads", reads).put("nullReads", nullReads).put("errorReads", errors)
                .put("measuredDurationMs", SystemClock.elapsedRealtime()-measurementStart)
                .put("uniqueSamples", unique.size).put("reconnects", client.reconnectCount - reconnectStart)
                .put("mtu", client.state.value.mtu).put("result", "COMPLETE")
                .put("notifyReceived", client.odomNotifyStats.value.received - notifyAtStart.received)
                .put("notifyUniqueSampleTimes",
                    client.odomNotifyStats.value.uniqueSampleTimes - notifyAtStart.uniqueSampleTimes)
                .put("notifyMissedSequences",
                    client.odomNotifyStats.value.missedSequenceCount - notifyAtStart.missedSequenceCount)
                .put("notifyLastSequence", client.odomNotifyStats.value.lastSequence ?: JSONObject.NULL))
        } catch (error: Throwable) {
            errors++
            write(row("summary").put("reads", reads).put("nullReads", nullReads).put("errorReads", errors)
                .put("reconnects", client.reconnectCount - reconnectStart).put("mtu", client.state.value.mtu)
                .put("result", "ERROR").put("error", error.javaClass.simpleName + ":" + (error.message ?: "")))
            throw error
        } finally {
            imuJob?.cancelAndJoin(); taskJob?.cancelAndJoin(); backgroundJob?.cancelAndJoin()
            client.readMetricObserver = null
            withContext(Dispatchers.Main) {
                links.setControlMode(previousMode)
                if (espUrl != null && previousEndpoint.isNotBlank()) wifi.connect(previousEndpoint, wifi.savedToken())
            }
            runtime.close()
        }
    }

}
