package dev.mibot.runtime

import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.mibot.core.state.BrainStatus
import org.junit.*
import org.junit.runner.RunWith

/** Explicit opt-in class; run ONLY after Benchmark V2 has released its server/device. */
@RunWith(AndroidJUnit4::class)
class LocalBrainDeviceTest : MiBotDeviceHarness() {
    @Test fun nonRuleInputUsesActualLoopbackBrainAndValidatedSpeech() {
        Assume.assumeTrue("Local inference needs a free Benchmark window", androidx.test.platform.app.InstrumentationRegistry.getArguments().getString("mibotLocalBrainAllowed") == "true")
        val model = activity.model
        val started = android.os.SystemClock.elapsedRealtime()
        try {
        activity.runOnUiThread { model.enableLocal(true) }
        compose.waitUntil(15_000) { model.localEnabled.value || model.notice.value.startsWith("本地服务不可用") }
        Assert.assertTrue(model.notice.value, model.localEnabled.value)
        activity.runOnUiThread { model.submit("你好，用不超过十个字介绍你自己。") }
        compose.waitUntil(75_000) { model.journal.events.value.any { it.event == "CanonicalFeedback" } && model.world.value.task.currentTask == null }
        Assert.assertEquals("local-llama", model.world.value.brain.provider)
        Assert.assertNotEquals(BrainStatus.UNAVAILABLE, model.world.value.brain.status)
        Assert.assertNotNull(model.world.value.interaction.brainFeedback)
        Assert.assertTrue(model.world.value.interaction.lastRobotText.isNotBlank())
        Assert.assertEquals(dev.mibot.core.state.BodyType.MOCK, model.world.value.body.bodyType)
        android.util.Log.i("MiBotAcceptance", "Actual canonical App request elapsedMs=${android.os.SystemClock.elapsedRealtime() - started}")
        } finally {
            activity.runOnUiThread { model.exportLogs(); model.enableLocal(false) }
        }
    }
    private fun actualCase(label: String, check: () -> Unit) {
        Assume.assumeTrue(androidx.test.platform.app.InstrumentationRegistry.getArguments().getString("mibotLocalBrainAllowed") == "true")
        try {
            // HTTP cancellation can finish after App STOP; never queue the next acceptance request.
            val probe = dev.mibot.runtime.brain.LocalBrainProvider(activity)
            val readyBy = android.os.SystemClock.elapsedRealtime() + 60_000
            while (!kotlinx.coroutines.runBlocking { runCatching { probe.probe() }.isSuccess }) {
                check(android.os.SystemClock.elapsedRealtime() < readyBy) { "Owned service did not become idle" }
                Thread.sleep(500)
            }
            activity.runOnUiThread { model.enableLocal(true) }
            waitForState(15_000) { model.localEnabled.value || model.notice.value.startsWith("本地服务不可用") }
            Assert.assertTrue(model.notice.value, model.localEnabled.value)
            check()
        } finally {
            androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().runOnMainSync {
                model.exportLogs().copyTo(java.io.File(activity.filesDir, "brain-device-$label.jsonl"), overwrite = true)
                model.enableLocal(false)
            }
        }
    }
    @Test fun actualModelMapsBoundedWaitSkill() = actualCase("wait") {
        activity.runOnUiThread { model.submit("请调用 wait 技能，seconds 为1。只执行，不解释。") }
        waitForState(10_000) { model.journal.events.value.any { it.event == "BrainRequestStarted" } }
        waitForState(75_000) { model.world.value.task.currentTask == null }
        Assert.assertTrue("No actual wait action; feedback=${model.world.value.interaction.brainFeedback}", model.journal.events.value.any { it.event == "SkillCompleted" && it.state == "wait" })
        Assert.assertEquals(dev.mibot.core.state.ActionResult.SUCCESS, model.world.value.task.lastActionResult)
        Assert.assertEquals(dev.mibot.core.state.BodyType.MOCK, model.world.value.body.bodyType)
        Assert.assertFalse(model.journal.events.value.any { it.event == "SkillStarted" && it.state in listOf("move", "rotate", "go_to") })
    }
    @Test fun explicitUnsupportedRequestRejectedBeforeModelOrSkill() = actualCase("unsupported") {
        activity.runOnUiThread { model.submit("请调用 detect_person；若不支持，只回复‘不支持’。") }
        waitForState(75_000) { model.world.value.interaction.brainFeedback != null && model.world.value.task.currentTask == null }
        val feedback = model.world.value.interaction.brainFeedback!!
        Assert.assertEquals(dev.mibot.core.state.BrainFeedbackMode.UNSUPPORTED, feedback.mode)
        Assert.assertTrue(feedback.text.contains("未请求模型"))
        Assert.assertTrue(model.journal.events.value.any { it.event == "BrainDecision" && it.state?.contains("deterministic_unsupported:detect_person") == true })
        Assert.assertFalse(model.journal.events.value.any { it.event == "SkillStarted" })
        Assert.assertEquals(dev.mibot.core.state.BodyState.STOPPED, model.world.value.body.motionState)
    }
    @Test fun stopCancelsActualInferenceWithoutLateMockMovement() = actualCase("stop") {
        val before = model.world.value.safety.motionEpoch
        val pose = model.world.value.body.pose
        activity.runOnUiThread { model.submit("请调用 move_forward 技能，距离十厘米。") }
        waitForState(10_000) { model.world.value.brain.status == BrainStatus.RUNNING }
        Thread.sleep(1000)
        val at = android.os.SystemClock.elapsedRealtime()
        androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().runOnMainSync { model.stop() }
        Assert.assertTrue("STOP UI dispatch took too long", android.os.SystemClock.elapsedRealtime() - at < 2000)
        waitForState(5000) { model.world.value.task.currentTask == null && model.world.value.safety.motionStopLatch }
        Thread.sleep(3000)
        Assert.assertTrue(model.world.value.safety.motionEpoch > before)
        Assert.assertEquals(pose, model.world.value.body.pose)
        Assert.assertEquals(dev.mibot.core.state.BodyState.STOPPED, model.world.value.body.motionState)
        Assert.assertFalse(model.journal.events.value.any { it.event == "SkillStarted" && it.state in listOf("move", "rotate", "go_to") })
    }

}
