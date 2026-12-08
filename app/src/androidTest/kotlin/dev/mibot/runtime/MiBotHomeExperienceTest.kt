package dev.mibot.runtime

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.*
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.mibot.core.state.BodyState
import org.junit.Assert
import org.junit.Test
import org.junit.runner.RunWith

/** Acceptance surface for the new light four-tab shell; the old five-tab V3 is no longer the entry point. */
@RunWith(AndroidJUnit4::class)
class MiBotHomeExperienceTest : MiBotDeviceHarness() {
    @Test fun faceHomeOpensFourTabV1WithoutLegacyConsole() {
        compose.onNodeWithTag("mibot-face-v1").assertExists()
        compose.onNodeWithTag("robot-face").assertExists()
        compose.onNodeWithTag("esp-console-v3").assertDoesNotExist()

        compose.onNodeWithTag("open-console-long-press").performTouchInput { longClick() }
        compose.onNodeWithTag("mibot-console-v1").assertExists()
        compose.onNodeWithTag("v1-tab-0").assertExists()
        compose.onNodeWithTag("v1-tab-1").assertExists()
        compose.onNodeWithTag("v1-tab-2").assertExists()
        compose.onNodeWithTag("v1-tab-3").assertExists()
        compose.onNodeWithTag("v1-primary-link").assertExists()
        compose.onNodeWithTag("v1-secondary-link").assertExists()
        compose.onNodeWithTag("v1-stop").assertExists()
        // Pressing the console STOP must produce a chassis-side result, not merely close the page:
        // the runtime has to latch and the body has to report STOPPED.
        compose.onNodeWithTag("v1-stop").performClick()
        waitForState(3_000) { model.world.value.safety.motionStopLatch }
        Assert.assertTrue("the console STOP must be delivered to the runtime",
            model.journal.events.value.any { it.event == "EmergencyStop" && it.result == "STOPPED" })
        Assert.assertEquals(BodyState.STOPPED, model.world.value.body.motionState)
        Assert.assertFalse(model.motors.state.value.armed)

        compose.onNodeWithTag("v1-tab-1").performClick()
        compose.onNodeWithText("智能中心").assertExists()
        compose.onNodeWithTag("v1-tab-2").performClick()
        compose.onNodeWithText("自动连接与自动切换").assertExists()
        compose.onNodeWithTag("v1-tab-3").performClick()
        compose.onNodeWithText("浅色主题 · 与 Windows V1 保持统一").assertExists()
        compose.onNodeWithTag("v1-return-face").performClick()
        compose.onNodeWithTag("mibot-face-v1").assertExists()
    }
}
