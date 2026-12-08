package dev.mibot.runtime

import android.os.SystemClock
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.mibot.core.usb.*
import kotlinx.coroutines.runBlocking
import org.junit.*
import org.junit.runner.RunWith
import java.io.File

/** Real UsbManager/CH343P/firmware, explicitly opted in; never substitutes fake evidence. */
@RunWith(AndroidJUnit4::class)
class UsbDiagnosticDeviceTest : MiBotActivityHarness() {
    private val args get() = InstrumentationRegistry.getArguments()
    private fun optIn() { Assume.assumeTrue(args.getString("mibotUsbAllowed") == "true") }
    @Test fun realFirmwareCommunicationAndThreeMinuteRun() {
        optIn()
        Assume.assumeTrue(args.getString("mibotUsbPhase", "connected") == "connected")
        val usb = model.usb
        Assert.assertNotNull("CH343P must be physically attached", usb.state.value.device)
        activity.runOnUiThread { model.connectUsb() }
        waitForState(25_000) { usb.state.value.status == LinkStatus.CONNECTED || usb.state.value.status == LinkStatus.ERROR }
        Assert.assertEquals(usb.state.value.lastError, LinkStatus.CONNECTED, usb.state.value.status)
        Assert.assertTrue(usb.state.value.permission)
        Assert.assertTrue(usb.state.value.portOpen)
        Assert.assertFalse(usb.state.value.healthy)
        runBlocking {
            Assert.assertTrue(usb.request(DiagnosticCommand.PING))
            Assert.assertTrue(usb.request(DiagnosticCommand.STATUS))
        }
        val evidence = File(activity.filesDir, "usb-diagnostic-run.csv")
        val longRun = args.getString("mibotUsbThreeMinute") == "true"
        val count = if (longRun) 181 else 100
        val period = if (longRun) 1000L else 50L
        val start = SystemClock.elapsedRealtime()
        evidence.bufferedWriter().use { writer ->
            writer.write("index,scheduledElapsedMs,sendElapsedMs,completeElapsedMs,response,rttMs,success\n")
            repeat(count) { index ->
                val scheduled = start + index * period
                val wait = scheduled - SystemClock.elapsedRealtime()
                if (wait > 0) Thread.sleep(wait)
                val sent = SystemClock.elapsedRealtime()
                // Do not hide missed one-second cadence behind catch-up bursts.
                Assert.assertTrue("Late scheduled PING $index", sent - scheduled < 250)
                val ok = runBlocking { usb.request(DiagnosticCommand.PING) }
                val end = SystemClock.elapsedRealtime()
                val state = usb.state.value
                writer.write("$index,${scheduled - start},${sent - start},${end - start},${state.lastResponse},${state.roundTripMs},$ok\n")
                writer.flush()
                Assert.assertTrue("PING $index: ${state.lastError}", ok)
                if (index % 30 == 0) Log.i("MiBotUsb", "PING progress $index/$count elapsed=${end - start}")
            }
        }
        if (longRun) Assert.assertTrue(SystemClock.elapsedRealtime() - start >= 180_000)
        repeat(100) { Assert.assertTrue(runBlocking { usb.request(DiagnosticCommand.STATUS) }) }
        val firstGeneration = usb.state.value.generation
        usb.disconnect("Device-test logical reconnect")
        Assert.assertEquals(LinkStatus.DISCONNECTED, usb.state.value.status)
        Assert.assertTrue(runBlocking { usb.connect() })
        Assert.assertTrue(usb.state.value.generation > firstGeneration)
        Assert.assertTrue(runBlocking { usb.request(DiagnosticCommand.PING) })
        Assert.assertTrue(model.world.value.body.pose.simulated)
        Assert.assertEquals(dev.mibot.core.state.BodyType.MOCK, model.world.value.body.bodyType)
        pressHomeAndWaitForBackground()
        Assert.assertEquals(LinkStatus.DISCONNECTED, usb.state.value.status)
        Log.i("MiBotUsb", "REAL USB PASS pings=$count statuses=100 elapsedMs=${SystemClock.elapsedRealtime() - start}; physical unplug NOT tested")
    }
    @Test fun physicalDetachAndReattach() {
        optIn()
        Assume.assumeTrue(args.getString("mibotUsbPhase") == "detach")
        activity.runOnUiThread { model.connectUsb() }
        waitForState(25_000) { model.usb.state.value.portOpen }
        Assert.assertTrue(runBlocking { model.usb.request(DiagnosticCommand.PING) })
        Log.i("MiBotUsb", "READY FOR PHYSICAL UNPLUG")
        waitForState(90_000) { model.usb.state.value.device == null && !model.usb.state.value.portOpen }
        Assert.assertEquals(LinkStatus.DISCONNECTED, model.usb.state.value.status)
        Log.i("MiBotUsb", "DETACH OBSERVED; RECONNECT CABLE")
        waitForState(90_000) { model.usb.state.value.device != null }
        activity.runOnUiThread { model.connectUsb() }
        waitForState(25_000) { model.usb.state.value.portOpen }
        Assert.assertTrue(runBlocking { model.usb.request(DiagnosticCommand.PING) })
        Assert.assertTrue(runBlocking { model.usb.request(DiagnosticCommand.STATUS) })
        Log.i("MiBotUsb", "PHYSICAL UNPLUG/REPLUG PASS")
    }
    @Test fun noDeviceStartup() {
        optIn()
        Assume.assumeTrue(args.getString("mibotUsbPhase") == "absent")
        Assert.assertNull(model.usb.state.value.device)
        Assert.assertEquals(LinkStatus.DISCONNECTED, model.usb.state.value.status)
        Assert.assertTrue(hasTag("robot-face"))
        Assert.assertFalse(runBlocking { model.usb.connect() })
        Assert.assertNotNull(model.usb.state.value.lastError)
        Assert.assertTrue(model.world.value.body.pose.simulated)
        Assert.assertFalse(hasTag("usb-diagnostics-open"))
        Assert.assertFalse(model.motors.state.value.armed)
        Assert.assertFalse(BuildConfig.MOTOR_BENCH_APPROVED)
        clickTag("motor-stop")
        val typedStop = runBlocking { model.runtime.actions.dispatch(dev.mibot.core.control.RobotAction.Stop) }
        Assert.assertEquals(dev.mibot.core.control.ControlStatus.SUCCESS, typedStop.status)
        Assert.assertTrue(typedStop.simulated)
        Assert.assertFalse(model.motors.state.value.armed)
        val screenshot = InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot()
        File(activity.filesDir, "motor-no-device.png").outputStream().use { screenshot.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
        screenshot.recycle()
        listOf("motor-left_forward", "motor-right_back", "motor-forward", "motor-turn_right").forEach { tag ->
            waitForState(5000) { if (hasTag(tag)) true else { swipeMotorContent(); Thread.sleep(200); false } }
        }
        Assert.assertTrue(hasTag("motor-stop"))
        val controls = InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot()
        File(activity.filesDir, "motor-controls.png").outputStream().use { controls.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
        controls.recycle()
        clickTag("usb-diagnostics-close")
        pressHomeAndWaitForBackground()
        Assert.assertFalse(model.usb.state.value.portOpen)
        Log.i("MiBotUsb", "REAL NO ESP STARTUP / HARDWARE UI / STOP PASS; physical unplug NOT tested")
    }
}
