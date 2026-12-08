package dev.mibot.runtime

import android.graphics.Bitmap
import android.os.SystemClock
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.mibot.core.events.EventJournal
import dev.mibot.core.perception.*
import dev.mibot.core.state.*
import dev.mibot.runtime.perception.*
import org.json.JSONObject
import org.junit.*
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class CameraV1AcceptanceTest : MiBotActivityHarness() {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private fun allowed(name: String) = InstrumentationRegistry.getArguments().getString(name) == "true"

    /** Actual camera ownership, deliberately fake detector. Never counted as native/live-person evidence. */
    @Test fun stalledThenFailedDetectorReleasesCameraWithoutLivingLoop() {
        Assume.assumeTrue(allowed("mibotCameraPerceptionAllowed"))
        instrumentation.runOnMainSync { model.perception.stop() }
        val world = WorldStateStore(WorldState(perception = PerceptionInfo(cameraAvailable = false)))
        val closed = java.util.concurrent.atomic.AtomicBoolean()
        var attempts = 0
        var stalled = false
        val pipeline = AndroidPerception(activity, world, EventJournal()) {
            object : PerceptionProvider {
                override val source = "FAULT_INJECTION_NOT_PERSON_EVIDENCE"
                override fun detect(image: Bitmap): List<DetectedObject> {
                    attempts++
                    // Rebinding can discard an in-flight first frame; wait for publication, not attempt count.
                    if (!stalled && world.value.perception.personVisible != true)
                        return listOf(DetectedObject("person", .9, BoundingBox(.1, .1, .3, .9)))
                    if (!stalled) { stalled = true; Thread.sleep(4000); return emptyList() }
                    error("Injected detector failure")
                }
                override fun close() { closed.set(true) }
            }
        }
        try {
            instrumentation.runOnMainSync { pipeline.start(activity) }
            waitForState(20_000) { world.value.perception.personVisible == true }
            Assert.assertEquals(true, world.value.perception.cameraAvailable)
            waitForState(10_000) { world.value.perception.error == "FrameStale" }
            Assert.assertNull(world.value.perception.personVisible)
            Assert.assertNull(world.value.perceptionSnapshot(SystemClock.elapsedRealtime()).primaryPerson)
            waitForState(15_000) { !world.value.perception.cameraRunning && closed.get() }
            Assert.assertTrue(world.value.perception.error!!.startsWith("PerceptionFailed"))
            Assert.assertTrue(world.value.perceptionSnapshot(SystemClock.elapsedRealtime()).visualRisk.zones.all { it.riskScore == null })
        } finally {
            File(activity.filesDir, "camera-fault-state.txt").writeText("attempts=$attempts running=${world.value.perception.cameraRunning} error=${world.value.perception.error} fps=${world.value.perception.cameraFps}")
            instrumentation.runOnMainSync { pipeline.close(); model.perception.start(activity) }
        }
        waitForState(30_000) { model.world.value.perception.cameraHealthy == true }
        Log.i("MiBotAcceptance", "CAMERA_V1_FAULT_SEAM_PASS actualCamera=true detector=INJECTED independentOfLiving=true productionCameraRecovered=true")
    }

    /** Operator must stage a real person, not a photograph. Never writes synthetic WorldState/Face input. */
    @Test fun livePersonEntersMovesLeavesAndReturns() {
        Assume.assumeTrue(allowed("mibotLivePersonAllowed"))
        waitForState(30_000) { model.world.value.perception.cameraHealthy == true }
        Assert.assertFalse(model.world.value.living.paused)
        val runId = InstrumentationRegistry.getArguments().getString("mibotCameraRunId") ?: System.currentTimeMillis().toString()
        require(runId.matches(Regex("[A-Za-z0-9_-]{1,80}")))
        val files = File(instrumentation.targetContext.filesDir, "camera-v1-$runId").apply { check(mkdirs() || isDirectory) }
        File(instrumentation.targetContext.filesDir, "camera-v1-live-run.txt").writeText(runId)
        File(files, "camera-v1-live-result.txt").writeText("RUNNING runId=$runId")
        val trace = File(files, "camera-v1-live.jsonl").bufferedWriter()
        val prompt = android.widget.TextView(activity).apply {
            setTextColor(android.graphics.Color.WHITE); setBackgroundColor(0xCC000000.toInt())
            textSize = 16f; gravity = android.view.Gravity.CENTER
        }
        instrumentation.runOnMainSync {
            (activity.window.decorView as android.view.ViewGroup).addView(prompt,
                android.widget.FrameLayout.LayoutParams(-1, -2, android.view.Gravity.TOP))
        }
        fun record(stage: String) {
            val now = SystemClock.elapsedRealtime()
            val w = model.world.value
            val s = w.perceptionSnapshot(now)
            Assert.assertEquals(BrainStatus.IDLE, w.brain.status)
            Assert.assertEquals(BodyState.STOPPED, w.body.motionState)
            Assert.assertFalse(w.living.mockMotionEnabled)
            val row = JSONObject().put("runId", runId).put("stage", stage).put("timeMs", now).put("frame", s.camera.frameId)
                .put("frameAtMs", s.camera.timestampMs).put("expiresMs", s.camera.validUntilMs)
                .put("health", s.camera.health).put("source", w.perception.provider)
                .put("person", s.primaryPerson != null).put("confidence", s.primaryPerson?.confidence)
                .put("targetId", s.attentionTarget?.trackingId).put("x", s.attentionTarget?.normalizedX)
                .put("attention", w.living.attention.type).put("faceX", w.living.face.gazeX)
                .put("faceY", w.living.face.gazeY).put("behavior", w.living.behavior.kind)
            trace.append(row.toString()).append('\n'); trace.flush()
        }
        fun stage(name: String, instruction: String, condition: () -> Boolean) {
            File(files, "camera-v1-stage.txt").writeText(name)
            Log.i("MiBotAcceptance", "CAMERA_V1_STAGE $name $instruction")
            instrumentation.runOnMainSync { prompt.text = "Camera V1: $instruction" }
            var stableAt: Long? = null
            val deadline = SystemClock.elapsedRealtime() + 120_000
            while (true) {
                record(name)
                val now = SystemClock.elapsedRealtime()
                stableAt = if (condition()) stableAt ?: now else null
                if (stableAt != null && now - stableAt >= 700) break
                check(now < deadline) { "Live operator stage timed out: $name" }
                Thread.sleep(100)
            }
            instrumentation.uiAutomation.takeScreenshot()?.let { bitmap ->
                File(files, "camera-v1-$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
                bitmap.recycle()
            }
        }
        fun atSide(left: Boolean): Boolean {
            val w = model.world.value
            val s = w.perceptionSnapshot(SystemClock.elapsedRealtime())
            val target = s.attentionTarget ?: return false
            return s.camera.validity == ObservationValidity.VALID && target.visible &&
                w.perception.provider == MediaPipePerceptionProvider.SOURCE &&
                w.living.attention.type == AttentionType.PERSON &&
                if (left) target.normalizedX < .4 && w.living.face.gazeX < -.15
                else target.normalizedX > .6 && w.living.face.gazeX > .15
        }
        try {
            stage("EMPTY", "请离开前置摄像头画面") {
                val w = model.world.value; val s = w.perceptionSnapshot(SystemClock.elapsedRealtime())
                s.camera.validity == ObservationValidity.VALID && w.perception.personVisible == false &&
                    s.attentionTarget == null && w.living.attention.type != AttentionType.PERSON
            }
            stage("LEFT", "真人进入画面左侧（镜像坐标）") { atSide(true) }
            val firstId = model.world.value.living.attention.targetId
            stage("RIGHT", "缓慢移动到画面右侧") { atSide(false) }
            Log.i("MiBotAcceptance", "CAMERA_V1_ID_CONTINUITY left=$firstId right=${model.world.value.living.attention.targetId}")
            stage("LOST", "请完全离开画面，等待目标失效") {
                val w = model.world.value; val s = w.perceptionSnapshot(SystemClock.elapsedRealtime())
                s.camera.validity == ObservationValidity.VALID && w.perception.personVisible == false &&
                    s.attentionTarget == null && w.living.attention.type != AttentionType.PERSON
            }
            stage("RETURN", "真人重新进入画面左侧") { atSide(true) }
            instrumentation.runOnMainSync { model.perception.stop() }
            stage("CAMERA_STOP", "相机已停止：人物与Attention必须失效") {
                val w = model.world.value; val s = w.perceptionSnapshot(SystemClock.elapsedRealtime())
                s.camera.health == PerceptionHealth.STOPPED && s.primaryPerson == null &&
                    s.attentionTarget == null && w.living.attention.type != AttentionType.PERSON
            }
            instrumentation.runOnMainSync { model.perception.start(activity) }
            stage("RECOVER", "恢复相机：保持真人在左侧") { atSide(true) }
            File(files, "camera-v1-live-result.txt").writeText("PASS runId=$runId realCamera=true nativeModel=true operatorLivePersonRequired=true syntheticInput=false")
        } finally {
            trace.close()
            instrumentation.runOnMainSync { (prompt.parent as? android.view.ViewGroup)?.removeView(prompt) }
        }
    }
}

/** Run only after host pm revoke + user-fixed denial; this verifies the actual permission branch. */
@RunWith(AndroidJUnit4::class)
class CameraV1PermissionDeniedTest : MiBotActivityHarness() {
    @Test fun realDeniedPermissionKeepsPerceptionUnknown() {
        Assume.assumeTrue(InstrumentationRegistry.getArguments().getString("mibotCameraDeniedAllowed") == "true")
        Assert.assertEquals(android.content.pm.PackageManager.PERMISSION_DENIED,
            activity.checkSelfPermission(android.Manifest.permission.CAMERA))
        waitForState(5000) { model.world.value.perception.error == "PermissionDenied" }
        val snapshot = model.world.value.perceptionSnapshot(SystemClock.elapsedRealtime())
        Assert.assertEquals(PerceptionHealth.PERMISSION_DENIED, snapshot.camera.health)
        Assert.assertFalse(model.world.value.perception.cameraRunning)
        Assert.assertNull(snapshot.primaryPerson); Assert.assertNull(snapshot.attentionTarget)
        Assert.assertTrue(snapshot.visualRisk.zones.all { it.riskScore == null })
        Assert.assertNotEquals(AttentionType.PERSON, model.world.value.living.attention.type)
    }
}
