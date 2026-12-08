package dev.mibot.runtime

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.*
import org.junit.runner.RunWith

/** Actual accessibility controls; production animations and camera keep their real clocks. */
@RunWith(AndroidJUnit4::class)
class CameraDeviceTest : MiBotActivityHarness() {
    @Test fun intelligencePageControlsSharedCameraPipeline() {
        val instrumentation = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation()
        val cameraWasRequested = model.cameraRequested.value
        try {
        waitForState(15_000) { model.world.value.perception.cameraAvailable != null }
        Assert.assertEquals(true, model.world.value.perception.cameraAvailable)
        waitForState(30_000) { model.world.value.perception.cameraHealthy == true && model.world.value.perception.frameId >= 0 }
        val firstFrame = model.world.value.perception.frameId
        clickTag("mibot-nav-intelligence")
        clickTag("console-camera-disable")
        waitForState(5000) { !model.world.value.perception.cameraRunning }
        clickTag("console-camera-retry")
        waitForState(5000) { model.world.value.perception.cameraRunning }
        waitForState(10_000) { model.world.value.perception.cameraHealthy == true }
        Assert.assertTrue(model.journal.events.value.any { it.event == "CameraOpened" })
        waitForState(15_000) { model.world.value.perception.frameId > firstFrame + 1 }
        Assert.assertTrue(model.world.value.perception.cameraRunning)
        val hiddenFrame = model.world.value.perception.frameId
        waitForState(15_000) { model.world.value.perception.frameId > hiddenFrame }
        Assert.assertEquals(true, model.world.value.perception.cameraHealthy)
        pressHomeAndWaitForBackground()
        waitForState(5000) { !model.world.value.perception.cameraRunning }
        Assert.assertNull(model.world.value.perception.personVisible)
        Assert.assertNull(model.world.value.perception.sceneBrightness)
        val stoppedFrame = model.world.value.perception.frameId
        Thread.sleep(1000) // Late native result must not mutate the invalidated camera session.
        Assert.assertEquals(stoppedFrame, model.world.value.perception.frameId)
        openActualActivity(clearTask = false) // Resume this Runtime/session owner, do not create a new frame counter.
        waitForState(30_000) { model.world.value.perception.cameraHealthy == true && model.world.value.perception.frameId > stoppedFrame }
        } finally {
            instrumentation.runOnMainSync {
                model.setCameraEnabled(cameraWasRequested, activity)
            }
        }
    }
}
