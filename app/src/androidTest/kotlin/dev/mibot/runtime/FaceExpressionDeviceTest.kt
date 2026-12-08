package dev.mibot.runtime

import android.graphics.Bitmap
import android.graphics.Color
import android.util.Log
import androidx.compose.ui.test.*
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.mibot.core.behavior.FaceEngine
import dev.mibot.core.state.*
import org.junit.*
import org.junit.runner.RunWith
import java.io.File

/** Injected WorldState exercises the actual renderer; it is not live perception or Brain evidence. */
@RunWith(AndroidJUnit4::class)
class FaceExpressionDeviceTest : MiBotDeviceHarness() {
    @Test fun actualCanvasHasProminentGazeAndRendersGroundedCombinations() {
        compose.waitUntil(15_000) { model.world.value.system.runtimeState != SystemState.BOOT }
        activity.runOnUiThread { model.perception.stop(); model.world.update { it.copy(living = it.living.copy(enabled = false)) } }
        Thread.sleep(200)
        val now = 50_000L
        val base = WorldState(system = SystemInfo(SystemState.READY), body = model.world.value.body,
            living = LivingInfo(attention = AttentionInfo(AttentionType.PERSON, "SYNTHETIC_PERSON", strength = .9, sinceMs = now - 2000), behavior = BehaviorInfo(BehaviorKind.TRACK_PERSON)))
        fun render(name: String, input: WorldState): Bitmap {
            val face = FaceEngine.update(input, input.living, now)
            activity.runOnUiThread { model.world.update { input.copy(living = input.living.copy(enabled = false, face = face, lastTickAtMs = now + 300)) } }
            Thread.sleep(850)
            compose.onNodeWithTag("robot-face", useUnmergedTree = true).assertExists()
            val bitmap = InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot()
            File(activity.filesDir, "face-synthetic-$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
            Log.i("MiBotAcceptance", "SYNTHETIC_FACE $name expression=${face.expression} gaze=${face.gazeX},${face.gazeY} symbol=${face.symbol.type} reason=${face.reason}")
            return bitmap
        }
        fun pupilCentroid(bitmap: Bitmap): Double {
            var sum = 0L; var count = 0
            for (y in (bitmap.height * .25).toInt()..(bitmap.height * .65).toInt())
                for (x in (bitmap.width * .2).toInt()..(bitmap.width * .48).toInt()) {
                    val c = bitmap.getPixel(x, y)
                    if (c == Color.WHITE) { sum += x; count++ }
                }
            Assert.assertTrue("Visible white focal-dot pixels", count > 100)
            return sum.toDouble() / count
        }
        val gaze = mutableListOf<Double>()
        var width = 0
        for ((name, x) in listOf("left" to -.8, "contact" to 0.0, "right" to .8)) {
            val bitmap = render(name, base.copy(living = base.living.copy(attention = base.living.attention.copy(gazeX = x))))
            width = bitmap.width; gaze += pupilCentroid(bitmap); bitmap.recycle()
        }
        Assert.assertTrue(gaze[0] < gaze[1] - width * .02)
        Assert.assertTrue(gaze[2] > gaze[1] + width * .02)
        render("idle", base.copy(living = LivingInfo())).recycle()
        render("attentive", base.copy(living = base.living.copy(attention = base.living.attention.copy(sinceMs = now - 300)))).recycle()
        val curious = base.copy(living = base.living.copy(attention = base.living.attention.copy(type = AttentionType.OBJECT, targetId = "SYNTHETIC_CUP", gazeX = -.6), behavior = BehaviorInfo(BehaviorKind.INSPECT_OBJECT, reason = "SYNTHETIC_NEW_OBJECT")))
        render("curious", curious).recycle()
        render("thinking", base.copy(interaction = InteractionInfo(InteractionState.THINKING), living = LivingInfo())).recycle()
        render("waiting", base.copy(task = TaskInfo(currentTask = "synthetic wait", currentSkill = "wait"), living = LivingInfo())).recycle()
        render("discovery", base.copy(task = TaskInfo(lastAction = "inspect", lastActionResult = ActionResult.SUCCESS), living = base.living.copy(lastResultFeedbackAtMs = now - 100))).recycle()
        render("confused", base.copy(task = TaskInfo(lastActionResult = ActionResult.BLOCKED), living = LivingInfo(lastResultFeedbackAtMs = now - 100))).recycle()
        render("searching", base.copy(living = base.living.copy(behavior = BehaviorInfo(BehaviorKind.SEARCH), attention = base.living.attention.copy(gazeX = .7)))).recycle()
        render("alert", base.copy(system = SystemInfo(SystemState.FAULT))).recycle()
        Log.i("MiBotAcceptance", "SYNTHETIC_GAZE pupilCentroidPx=$gaze widthPx=$width")
    }
}

@RunWith(AndroidJUnit4::class)
class FaceVisualDemoTest : MiBotActivityHarness() {
    /** Opt-in real-clock montage; inputs are synthetic, actual Canvas/blinks/fades are recorded. */
    @Test fun recordedVisualTransitions() {
        Assume.assumeTrue(InstrumentationRegistry.getArguments().getString("mibotFaceDemoAllowed") == "true")
        waitForState(15_000) { model.world.value.system.runtimeState != SystemState.BOOT }
        activity.runOnUiThread { model.perception.stop(); model.world.update { it.copy(living = it.living.copy(enabled = false)) } }
        // The host starts its independent ADB recorder after this marker. No Compose test clock in this harness.
        Log.i("MiBotAcceptance", "SYNTHETIC_FACE_DEMO_BEGIN cameraPublicationStopped=true")
        File(activity.filesDir, "face-demo-ready.txt").writeText(InstrumentationRegistry.getArguments().getString("mibotFaceDemoToken") ?: "manual")
        Thread.sleep(1500) // Bounded host setup; recorder finishes before the Activity is closed.
        var previous = FaceParameters()
        val scenes = listOf("idle", "attentive", "left", "right", "curious", "thinking", "discovery", "confused", "searching", "alert", "idle")
        for (scene in scenes) {
            val start = android.os.SystemClock.elapsedRealtime()
            var captured = false
            while (android.os.SystemClock.elapsedRealtime() - start < 3200) {
                val now = android.os.SystemClock.elapsedRealtime()
                val person = AttentionInfo(AttentionType.PERSON, "SYNTHETIC_PERSON", strength = .9, sinceMs = start,
                    gazeX = when (scene) { "left" -> -.8; "right" -> .8; else -> 0.0 })
                val attention = when (scene) {
                    "attentive", "left", "right", "discovery" -> person
                    "curious" -> person.copy(type = AttentionType.OBJECT, targetId = "SYNTHETIC_CUP", gazeX = -.6)
                    "searching" -> person.copy(gazeX = kotlin.math.sin((now - start) / 500.0) * .75)
                    else -> AttentionInfo()
                }
                val living = LivingInfo(attention = attention, face = previous, lastResultFeedbackAtMs = if (scene == "discovery" || scene == "confused") start else 0,
                    behavior = BehaviorInfo(when (scene) { "curious" -> BehaviorKind.INSPECT_OBJECT; "searching" -> BehaviorKind.SEARCH; else -> BehaviorKind.IDLE }, reason = "SYNTHETIC_DEMO_$scene"))
                val input = WorldState(system = SystemInfo(if (scene == "alert") SystemState.FAULT else SystemState.READY),
                    body = model.world.value.body, living = living,
                    interaction = InteractionInfo(if (scene == "thinking") InteractionState.THINKING else InteractionState.IDLE),
                    task = when (scene) {
                        "discovery" -> TaskInfo(lastAction = "inspect", lastActionResult = ActionResult.SUCCESS)
                        "confused" -> TaskInfo(lastActionResult = ActionResult.BLOCKED)
                        else -> TaskInfo()
                    })
                previous = FaceEngine.update(input, living, now)
                activity.runOnUiThread { model.world.update { input.copy(living = living.copy(enabled = false, face = previous, lastTickAtMs = now)) } }
                Thread.sleep(100)
                if (!captured && now - start >= 850) {
                    val bitmap = InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot()
                    File(activity.filesDir, "face-demo-$scene.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
                    bitmap.recycle(); captured = true
                }
            }
            Log.i("MiBotAcceptance", "SYNTHETIC_FACE_DEMO scene=$scene actualClock=true")
        }
    }
}
