package dev.mibot.runtime

import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.mibot.core.state.*
import dev.mibot.runtime.brain.LocalBrainProvider
import org.junit.*
import org.junit.runner.RunWith

/** Run after the operator has stopped the temporary server, inside the same free device window. */
@RunWith(AndroidJUnit4::class)
class LocalBrainUnavailableDeviceTest : MiBotDeviceHarness() {
    @Test fun absentRealServerStillAllowsBatteryRulesAndTextStop() {
        Assume.assumeTrue(androidx.test.platform.app.InstrumentationRegistry.getArguments()
            .getString("mibotBrainUnavailableAllowed") == "true")
        compose.waitUntil(15_000) { model.world.value.phone.batteryPercent != null }
        activity.runOnUiThread {
            model.runtime.router.local = LocalBrainProvider(activity)
            model.submit("你好，介绍一下你自己。")
        }
        compose.waitUntil(35_000) { model.world.value.brain.status == BrainStatus.UNAVAILABLE && model.world.value.task.currentTask == null }
        Assert.assertEquals(BodyState.STOPPED, model.world.value.body.motionState)
        activity.runOnUiThread { model.submit("你还有多少电？") }
        compose.waitUntil(20_000) { model.world.value.task.currentTask == null && model.world.value.interaction.lastRobotText.contains("${model.world.value.phone.batteryPercent}%") }
        Assert.assertTrue(model.journal.events.value.any { it.event == "RuleMatched" && it.state == "observed_phone_battery" })
        activity.runOnUiThread { model.submit("前进一米") }
        compose.waitUntil(4000) { model.world.value.body.motionState == BodyState.MOVING }
        val started = android.os.SystemClock.elapsedRealtime()
        activity.runOnUiThread { model.submit("停。") }
        compose.waitUntil(1000) { model.world.value.body.motionState == BodyState.STOPPED }
        Assert.assertEquals(ActionResult.CANCELLED, model.world.value.task.lastActionResult)
        android.util.Log.i("MiBotAcceptance", "Brain unavailable text STOP ms=${android.os.SystemClock.elapsedRealtime() - started}")
        activity.runOnUiThread { model.exportLogs() }
    }
}
