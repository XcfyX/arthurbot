package dev.mibot.runtime

import android.graphics.Bitmap
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.mibot.core.state.*
import org.junit.*
import org.junit.runner.RunWith
import java.io.File

/** Only the two owner-approved sizes remain; geometry is compared against approved PNGs on the host. */
@RunWith(AndroidJUnit4::class)
class CenterIdleRefinementDeviceTest : MiBotActivityHarness() {
    @Test fun bothApprovedIdleSizesRemainAvailable() {
        Assume.assumeTrue(InstrumentationRegistry.getArguments().getString("mibotCenterRefinementAllowed") == "true")
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        waitForState(15_000) { model.world.value.system.runtimeState != SystemState.BOOT }
        instrumentation.runOnMainSync {
            model.perception.stop()
            model.world.update { WorldState(system = SystemInfo(SystemState.READY), body = it.body,
                living = LivingInfo(enabled = false, face = FaceParameters(openness = .8485, microMotion = 0.0),
                    lastTickAtMs = SystemClock.elapsedRealtime())) }
        }
        waitForState(5000) { hasFaceDescription("MiBot face IDLE v2") }
        fun capture(size: String) {
            Thread.sleep(650)
            val bitmap = instrumentation.uiAutomation.takeScreenshot()
            File(activity.filesDir, "face-v2-approved-$size.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
            bitmap.recycle()
        }
        fun toggleSize() {
            clickTag("face-v2-center-variant"); clickTag("esp-exit")
        }
        // Startup can enter Sleepy; wait for its existing 1800ms expression fade before neutral evidence.
        Thread.sleep(2000)
        capture("169"); toggleSize(); capture("130"); toggleSize(); capture("169-return")
        Assert.assertEquals(0.0, model.world.value.living.face.gazeX, 0.0)
        Assert.assertEquals(.8485, model.world.value.living.face.openness, 0.0)
        Assert.assertEquals(BodyState.STOPPED, model.world.value.body.motionState)
    }
}
