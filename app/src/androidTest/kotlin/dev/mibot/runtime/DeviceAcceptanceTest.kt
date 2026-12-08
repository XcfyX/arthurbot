package dev.mibot.runtime

import android.content.pm.ActivityInfo
import android.content.res.Configuration
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.mibot.core.state.*
import org.junit.*
import org.junit.runner.RunWith

/** Runs actual Compose + Runtime + Android telemetry/TTS on the phone; all chassis motion is simulated. */
@RunWith(AndroidJUnit4::class)
class DeviceAcceptanceTest : MiBotActivityHarness() {
    @Test fun faceLandscapeHiddenDeveloperBatteryMoveStopAndCapabilities() {
        waitForState(15_000) { model.world.value.system.runtimeState != SystemState.BOOT && model.world.value.phone.batteryPercent != null }
        Assert.assertEquals(ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE, activity.requestedOrientation)
        Assert.assertEquals(Configuration.ORIENTATION_LANDSCAPE, activity.resources.configuration.orientation)
        android.util.Log.i("MiBotAcceptance", "ASR service=${model.speechInput.available}, onDevice=${model.speechInput.onDeviceAvailable}")
        Assert.assertTrue(hasTag("robot-face"))
        saveScreenshot("device-face")
        Assert.assertTrue(hasTag("mibot-home-v2"))
        Assert.assertTrue(hasTag("mibot-nav-home"))
        clickTag("mibot-nav-intelligence")
        enterCommand("你还有多少电？")
        waitForState(20_000) { model.world.value.task.currentTask == null && model.world.value.interaction.lastRobotText.contains("${model.world.value.phone.batteryPercent}%") }
        Assert.assertTrue(model.journal.events.value.any { it.module == "rules" && it.state == "observed_phone_battery" })
        enterCommand("往前走30厘米。")
        waitForState(6000) { model.world.value.body.motionState == BodyState.MOVING }
        waitForState(20_000) { model.world.value.task.currentTask == null }
        Assert.assertEquals(ActionResult.SUCCESS, model.world.value.task.lastActionResult)
        Assert.assertEquals(.3, model.world.value.body.pose.xM, .0001)
        Assert.assertTrue(model.world.value.body.pose.simulated)
        activity.runOnUiThread { model.submit("前进一米") }
        waitForState(4000) { model.world.value.body.motionState == BodyState.MOVING }
        clickTag("mibot-nav-drive")
        val start = clickDescription("紧急停止") // Measure action dispatch, excluding accessibility-tree discovery.
        waitForState(1000) { model.world.value.body.motionState == BodyState.STOPPED }
        Assert.assertTrue(android.os.SystemClock.elapsedRealtime() - start < 1000)
        android.util.Log.i("MiBotAcceptance", "STOP UI round-trip ms=${android.os.SystemClock.elapsedRealtime() - start}")
        Assert.assertEquals(ActionResult.CANCELLED, model.world.value.task.lastActionResult)
        activity.runOnUiThread { model.submit("帮我拿一下桌上的杯子。") }
        waitForState(20_000) { model.world.value.task.currentTask == null && model.world.value.interaction.lastRobotText.contains("没有机械臂") }
        Assert.assertEquals(BodyState.STOPPED, model.world.value.body.motionState)
        clickTag("mibot-nav-device")
        Assert.assertTrue(hasTag("device-export-logs"))
        saveScreenshot("device")
        clickTag("device-export-logs")
    }
    private fun clickDescription(description: String): Long {
        var dispatchedAt = 0L
        fun find(node: android.view.accessibility.AccessibilityNodeInfo): android.view.accessibility.AccessibilityNodeInfo? {
            if (node.contentDescription?.toString() == description && node.isVisibleToUser && node.isEnabled) return node
            for (index in 0 until node.childCount) node.getChild(index)?.let { child -> find(child)?.let { return it } }
            return null
        }
        waitForState(5000) {
            val control = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().uiAutomation.rootInActiveWindow?.let(::find)
            if (control == null) false else control.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK).also {
                if (it) dispatchedAt = android.os.SystemClock.elapsedRealtime()
            }
        }
        return dispatchedAt
    }
    private fun saveScreenshot(name: String) {
        val bitmap = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot()
        java.io.File(activity.filesDir, "$name.png").outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
        bitmap.recycle()
    }
    /** Injected state verifies rendering only; this does not establish microphone recognition. */
    @Test fun syntheticListeningThinkingSpeakingIdleStatesRenderIndependentlyOfMotion() {
        waitForState(15_000) { model.world.value.system.runtimeState != SystemState.BOOT }
        activity.runOnUiThread { model.runtime.listening(true) }
        waitForState(1000) { model.world.value.interaction.interactionState == InteractionState.LISTENING }
        waitForState(3000) { hasFaceDescription("MiBot face LISTENING v2") }
        activity.runOnUiThread {
            model.world.update { it.copy(interaction = it.interaction.copy(interactionState = InteractionState.THINKING)) }
        }
        waitForState(3000) { (hasFaceDescription("MiBot face THINKING") || hasFaceDescription("MiBot face THINKING prototype") || hasFaceDescription("MiBot face THINKING v2")) }
        activity.runOnUiThread {
            model.world.update { it.copy(interaction = it.interaction.copy(interactionState = InteractionState.SPEAKING), body = it.body.copy(motionState = BodyState.MOVING)) }
        }
        waitForState(3000) { hasFaceDescription("MiBot face SPEAKING v2") }
        activity.runOnUiThread { model.stop() }
        waitForState(1000) { model.world.value.interaction.interactionState == InteractionState.IDLE }
    }
    @Test fun actualActivityBackgroundStopsMotionAndRejectsLateInput() {
        waitForState(15_000) { model.world.value.system.runtimeState != SystemState.BOOT }
        activity.runOnUiThread { model.submit("前进一米") }
        waitForState(4000) { model.world.value.body.motionState == BodyState.MOVING }
        pressHomeAndWaitForMotionStop()
        Assert.assertTrue(model.journal.events.value.any { it.event == "AppBackgrounded" })
        Assert.assertEquals(BodyState.STOPPED, model.world.value.body.motionState)
        Assert.assertEquals(ActionResult.CANCELLED, model.world.value.task.lastActionResult)
        val stoppedPose = model.world.value.body.pose
        androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().runOnMainSync {
            Assert.assertFalse(model.world.value.living.enabled)
            Assert.assertNull(model.submit("前进一米"))
            Assert.assertTrue(model.journal.events.value.any { it.event == "InputBlocked" })
        }
        Assert.assertNull(model.world.value.task.currentTask)
        Assert.assertEquals(BodyState.STOPPED, model.world.value.body.motionState)
        Assert.assertEquals(stoppedPose, model.world.value.body.pose)
    }
}
