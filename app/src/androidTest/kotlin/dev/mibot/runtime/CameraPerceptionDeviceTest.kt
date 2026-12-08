package dev.mibot.runtime

import android.os.SystemClock
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.mibot.core.perception.*
import dev.mibot.core.state.*
import org.junit.*
import org.junit.runner.RunWith

/** Opt-in real camera/Face profile; no model-server request, USB drive or motor calls. */
@RunWith(AndroidJUnit4::class)
class CameraPerceptionDeviceTest : MiBotActivityHarness() {
    private var previousCameraRequested: Boolean? = null

    @Before fun enableCameraForOptInRun() {
        Assume.assumeTrue(InstrumentationRegistry.getArguments().getString("mibotCameraPerceptionAllowed") == "true")
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            previousCameraRequested = model.cameraRequested.value
            model.setCameraEnabled(true, activity)
        }
    }

    @After fun restoreCameraPreference() {
        previousCameraRequested?.let { enabled ->
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                model.setCameraEnabled(enabled, activity)
            }
        }
    }

    /** Real camera/native detector, no assertion that an unattended scene contains a person. */
    @Test fun nativeFramesBackgroundAndRecoveryWithoutPerson() {
        Assume.assumeTrue(InstrumentationRegistry.getArguments().getString("mibotCameraPerceptionAllowed") == "true")
        val rows = mutableListOf<String>()
        fun sample(stage: String) {
            val p = model.world.value.perception
            val snapshot = model.world.value.perceptionSnapshot(SystemClock.elapsedRealtime())
            Assert.assertTrue(snapshot.visualRisk.zones.none { it.state == VisualRiskState.FREE })
            Assert.assertEquals(BodyType.MOCK, model.world.value.body.bodyType)
            Assert.assertEquals(BodyState.STOPPED, model.world.value.body.motionState)
            rows.add("$stage running=${p.cameraRunning} healthy=${p.cameraHealthy} error=${p.error} provider=${p.provider} cameraFps=${p.cameraFps} inferenceFps=${p.inferenceFps} latencyMs=${p.meanInferenceLatencyMs} tempC=${model.world.value.phone.batteryTemperatureC}")
        }
        try {
            waitForState(30_000) { model.world.value.perception.cameraFps > 0 && model.world.value.perception.frontCamera == true }
            sample("NATIVE_FRAMES")
            repeat(2) {
                pressHomeAndWaitForBackground()
                Assert.assertEquals(PerceptionHealth.STOPPED, model.world.value.perceptionSnapshot(SystemClock.elapsedRealtime()).camera.health)
                Assert.assertNull(model.world.value.perception.primaryPerson)
                sample("BACKGROUND_$it")
                openActualActivity(clearTask = false)
                waitForState(30_000) { model.world.value.perception.cameraFps > 0 && model.world.value.perception.frontCamera == true }
                sample("RECOVER_$it")
            }
        } finally {
            java.io.File(activity.filesDir, "camera-native-lifecycle.txt").writeText(rows.joinToString("\n"))
        }
    }

    @Test fun snapshotLifecycleAndThreeMinuteProfile() {
        Assume.assumeTrue(InstrumentationRegistry.getArguments().getString("mibotCameraPerceptionAllowed") == "true")
        val runId = InstrumentationRegistry.getArguments().getString("mibotCameraRunId") ?: System.currentTimeMillis().toString()
        require(runId.matches(Regex("[A-Za-z0-9_-]{1,80}")))
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val files = java.io.File(context.filesDir, "camera-v1-$runId").apply { check(mkdirs() || isDirectory) }
        java.io.File(context.filesDir, "camera-v1-profile-run.txt").writeText(runId)
        java.io.File(files, "camera-perception-summary.txt").writeText("RUNNING runId=$runId")
        val minutes = InstrumentationRegistry.getArguments().getString("mibotCameraSoakMinutes")?.toInt() ?: 3
        require(minutes in 3..30)
        val durationMs = minutes * 60_000L
        waitForState(30_000) { model.world.value.perception.cameraHealthy == true }
        waitForState(15_000) { model.world.value.phone.batteryTemperatureC != null && model.world.value.phone.thermalStatus != null }
        Assert.assertTrue("Cool/released device required", model.world.value.phone.batteryTemperatureC!! < 42)
        val initial = model.world.value.perceptionSnapshot(SystemClock.elapsedRealtime())
        Assert.assertEquals(true, initial.camera.frontCamera)
        Assert.assertTrue(initial.camera.mirrored)
        Assert.assertTrue(initial.camera.rotationDegrees in listOf(0, 90, 180, 270))
        Assert.assertTrue(activity.resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE)
        val metricsThread = android.os.HandlerThread("VisionFrameMetrics").apply { start() }
        val durations = java.util.Collections.synchronizedList(mutableListOf<Long>())
        val listener = android.view.Window.OnFrameMetricsAvailableListener { _, metric, _ ->
            val ns = metric.getMetric(android.view.FrameMetrics.TOTAL_DURATION)
            synchronized(durations) { if (ns > 0 && durations.size < 120_000) durations.add(ns) }
        }
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            activity.window.addOnFrameMetricsAvailableListener(listener, android.os.Handler(metricsThread.looper))
        }
        val rows = mutableListOf("elapsedMs,frameId,cameraFps,inferenceFps,latencyMs,pssMb,cpuPercent,tempC,health,person,centerRisk,batteryPercent,charging,chargeCounterUah,currentUa")
        val battery = InstrumentationRegistry.getInstrumentation().targetContext.getSystemService(android.os.BatteryManager::class.java)
        fun batteryValue(property: Int) = battery.getIntProperty(property).takeUnless { it == Int.MIN_VALUE }
        val start = SystemClock.elapsedRealtime()
        var previousFrame = -1L
        val latencies = mutableListOf<Long>()
        val writer = java.io.File(files, "camera-perception-benchmark.csv").bufferedWriter()
        writer.append(rows.first()).append('\n'); writer.flush()
        try {
            while (SystemClock.elapsedRealtime() - start < durationMs) {
                Thread.sleep(200)
                val w = model.world.value
                val s = w.perceptionSnapshot(SystemClock.elapsedRealtime())
                Assert.assertTrue(w.perception.cameraRunning)
                Assert.assertNull(w.task.currentTask)
                Assert.assertEquals(BrainStatus.IDLE, w.brain.status)
                Assert.assertEquals(BodyState.STOPPED, w.body.motionState)
                Assert.assertNotEquals(ObservationValidity.STALE, s.camera.validity)
                Assert.assertTrue("Thermal abort: battery >=45C", (w.phone.batteryTemperatureC ?: 45.0) < 45)
                Assert.assertTrue("Thermal abort: severe/unknown public status", (w.phone.thermalStatus ?: android.os.PowerManager.THERMAL_STATUS_SEVERE) < android.os.PowerManager.THERMAL_STATUS_SEVERE)
                Assert.assertTrue(s.visualRisk.zones.none { it.state == VisualRiskState.FREE })
                if (previousFrame != s.camera.frameId) {
                    previousFrame = s.camera.frameId
                    s.diagnostics.latencyMs?.let { latencies.add(it) }
                    rows.add("${SystemClock.elapsedRealtime()-start},${s.camera.frameId},${s.diagnostics.cameraFps},${s.diagnostics.inferenceFps},${s.diagnostics.latencyMs},${s.diagnostics.pssMb},${s.diagnostics.cpuPercent},${s.diagnostics.batteryTemperatureC},${s.camera.health},${s.primaryPerson != null},${s.visualRisk[Direction.CENTER].riskScore},${w.phone.batteryPercent},${w.phone.charging},${batteryValue(android.os.BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER)},${batteryValue(android.os.BatteryManager.BATTERY_PROPERTY_CURRENT_NOW)}")
                    writer.append(rows.last()).append('\n'); writer.flush()
                }
            }
            val sorted = latencies.sorted()
            val frameTimes = synchronized(durations) { durations.toList().sorted() }
            Assert.assertTrue(sorted.size >= durationMs / 2000)
            Assert.assertTrue(frameTimes.size >= durationMs / 1000)
            val summary = "PERFORMANCE_COMPLETE runId=$runId VISION_${durationMs/1000}S samples=${sorted.size} meanLatencyMs=${sorted.average()} p95LatencyMs=${sorted[(sorted.size*.95).toInt().coerceAtMost(sorted.lastIndex)]} faceFrames=${frameTimes.size} faceP95Ms=${frameTimes[(frameTimes.size*.95).toInt().coerceAtMost(frameTimes.lastIndex)]/1e6} USB_NOT_CONNECTED_NOT_VERIFIED BATTERY_VALUES_ARE_NET_DEVICE_NOT_CAMERA_ENERGY"
            Log.i("MiBotAcceptance", summary)
            java.io.File(files, "camera-perception-summary.txt").writeText(summary)
        } finally {
            writer.close() // Flushed per sample: failed/aborted runs retain partial evidence.
            InstrumentationRegistry.getInstrumentation().runOnMainSync { activity.window.removeOnFrameMetricsAvailableListener(listener) }
            metricsThread.quitSafely()
        }
        repeat(5) {
            pressHomeAndWaitForBackground()
            Assert.assertEquals(PerceptionHealth.STOPPED, model.world.value.perceptionSnapshot(SystemClock.elapsedRealtime()).camera.health)
            Assert.assertTrue(model.world.value.perceptionSnapshot(SystemClock.elapsedRealtime()).visualRisk.zones.all { it.riskScore == null })
            openActualActivity(clearTask = false)
            waitForState(30_000) { model.world.value.perception.cameraHealthy == true }
        }
        InstrumentationRegistry.getInstrumentation().runOnMainSync { model.perception.permissionDenied() }
        Assert.assertEquals(PerceptionHealth.PERMISSION_DENIED, model.world.value.perceptionSnapshot(SystemClock.elapsedRealtime()).camera.health)
        Assert.assertNull(model.world.value.perceptionSnapshot(SystemClock.elapsedRealtime()).attentionTarget)
        InstrumentationRegistry.getInstrumentation().runOnMainSync { model.perception.start(activity) }
        waitForState(30_000) { model.world.value.perception.cameraHealthy == true }
    }
}
