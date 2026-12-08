package dev.mibot.runtime

import android.graphics.Bitmap
import android.graphics.Color
import android.os.SystemClock
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.mibot.core.behavior.BlinkController
import dev.mibot.core.state.*
import org.junit.*
import org.junit.runner.RunWith
import java.io.File

/** Actual-clock open-eye identity preview. Synthetic inputs, actual existing blink controller and Canvas. */
@RunWith(AndroidJUnit4::class)
class IdleIdentityDeviceTest : MiBotActivityHarness() {
    @Test fun geometryBlinkSafetyAndRecordedIdle() {
        val args = InstrumentationRegistry.getArguments()
        Assume.assumeTrue(args.getString("mibotFaceDemoAllowed") == "true")
        val prototype = args.getString("mibotFaceDemoVariant") != "before"
        waitForState(15_000) { model.world.value.system.runtimeState != SystemState.BOOT }
        val base = model.world.value.copy(system = SystemInfo(SystemState.READY), interaction = InteractionInfo(),
            task = TaskInfo(), brain = BrainInfo(), perception = PerceptionInfo(), living = LivingInfo(enabled = false))
        fun publish(face: FaceParameters = FaceParameters(), fault: Boolean = false) {
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                model.world.update { base.copy(system = SystemInfo(if (fault) SystemState.FAULT else SystemState.READY),
                    living = base.living.copy(face = face, lastTickAtMs = SystemClock.elapsedRealtime())) }
            }
        }
        fun capture(scene: String): Bitmap {
            val bitmap = InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot()
            File(activity.filesDir, "face-demo-$scene.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
            return bitmap
        }
        fun brightBounds(bitmap: Bitmap): android.graphics.Rect {
            var left = bitmap.width; var right = 0; var top = bitmap.height; var bottom = 0
            for (y in 0 until (bitmap.height * .55).toInt()) for (x in 0 until bitmap.width) {
                val c = bitmap.getPixel(x, y)
                if (Color.red(c) > 190 && Color.green(c) > 190 && Color.blue(c) > 190) {
                    left = minOf(left, x); right = maxOf(right, x); top = minOf(top, y); bottom = maxOf(bottom, y)
                }
            }
            Assert.assertTrue("Visible eyes", right > left && bottom > top)
            return android.graphics.Rect(left, top, right, bottom)
        }
        InstrumentationRegistry.getInstrumentation().runOnMainSync { model.perception.stop() }
        publish()
        if (!prototype) clickTag("idle-prototype")
        clickTag("esp-exit")
        if (prototype) waitForState(5000) { hasFaceDescription("MiBot face IDLE prototype") }
        Thread.sleep(900)
        if (prototype) {
            val open = capture("idle")
            Assert.assertTrue("Preview description=${faceDescription()} expression=${model.world.value.living.face.expression} body=${model.world.value.body.motionState}", hasFaceDescription("MiBot face IDLE prototype"))
            val bounds = brightBounds(open)
            Assert.assertTrue("Large eye group from confirmed spec", bounds.width() in (open.width * .49).toInt()..(open.width * .52).toInt())
            Assert.assertTrue("Large open-eye top", bounds.top in (open.height * .21).toInt()..(open.height * .25).toInt())
            Assert.assertTrue("Short neutral mouth", Color.red(open.getPixel(open.width / 2, (open.height * .605).toInt())) > 170)
            Assert.assertEquals("Focal dot integrated inside open eye", Color.WHITE, open.getPixel((open.width * .345).toInt(), (open.height * .40).toInt()))
            publish(FaceParameters(blink = BlinkInfo(BlinkState.CLOSED, .04)))
            Thread.sleep(250)
            val closed = capture("blink")
            Assert.assertTrue("Existing blink parameter closes the open eye", brightBounds(closed).height() < bounds.height() * .3)
            closed.recycle(); open.recycle()
            // No domain/safety changes: the common visual yields to faults while preserving open-eye attention.
            publish(FaceParameters(expression = FaceExpression.ALERT), fault = true)
            waitForState(3000) { hasFaceDescription("MiBot face FAULT") }
            capture("fault").recycle()
            publish(FaceParameters(expression = FaceExpression.ATTENTIVE))
            waitForState(3000) { hasFaceDescription("MiBot face IDLE prototype") }
            publish(FaceParameters(gazeX = Double.NaN, gazeY = Double.POSITIVE_INFINITY, openness = Double.NaN, scale = Double.NaN))
            Thread.sleep(900)
            capture("bounded").recycle()
        }
        publish()
        Thread.sleep(1000)
        val metricsThread = android.os.HandlerThread("MiBotIdleMetrics").apply { start() }
        val frames = java.util.Collections.synchronizedList(mutableListOf<Long>())
        val dropped = java.util.concurrent.atomic.AtomicLong()
        val listener = android.view.Window.OnFrameMetricsAvailableListener { _, metrics, lost ->
            val duration = metrics.getMetric(android.view.FrameMetrics.TOTAL_DURATION)
            if (duration > 0) synchronized(frames) { if (frames.size < 5000) frames.add(duration) }
            dropped.addAndGet(lost.toLong())
        }
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            activity.window.addOnFrameMetricsAvailableListener(listener, android.os.Handler(metricsThread.looper))
        }
        // Host recorder waits for this exact token; production frame clock remains live.
        File(activity.filesDir, "face-demo-ready.txt").writeText(args.getString("mibotFaceDemoToken") ?: "manual")
        Thread.sleep(1500)
        synchronized(frames) { frames.clear() }; dropped.set(0)
        val started = SystemClock.elapsedRealtime(); val cpu = android.os.Process.getElapsedCpuTime()
        var blink = BlinkInfo()
        val captured = mutableSetOf<String>()
        try {
            while (SystemClock.elapsedRealtime() - started < 33_000) {
                val now = SystemClock.elapsedRealtime(); val age = now - started
                val scene = when (age) {
                    in 5000..9999 -> "left"; in 10_000..14_999 -> "right"
                    in 15_000..19_999 -> "curious"; in 20_000..24_999 -> "thinking"
                    in 25_000..29_999 -> "happy"; else -> "idle"
                }
                val x = when (scene) { "left", "curious" -> -.8; "right" -> .8; "thinking" -> .25; else -> 0.0 }
                val expression = when (scene) { "curious" -> FaceExpression.CURIOUS; "thinking" -> FaceExpression.THINKING; "happy" -> FaceExpression.HAPPY; else -> FaceExpression.IDLE }
                val sceneStart = started + when (scene) { "curious" -> 15_000; "thinking" -> 20_000; else -> 0 }
                val symbol = when (scene) {
                    "curious" -> SymbolExpression(SymbolType.QUESTION, intensity = .7, durationMs = 1600, startedAtMs = sceneStart, reason = "SYNTHETIC_NEW_OBJECT")
                    "thinking" -> SymbolExpression(SymbolType.THINKING_SPINNER, intensity = .7, durationMs = 2400, startedAtMs = sceneStart, animation = SymbolAnimation.ROTATE, reason = "SYNTHETIC_THINKING")
                    else -> SymbolExpression()
                }
                blink = BlinkController.update(blink, now, 5800, 140)
                publish(FaceParameters(expression = expression, gazeX = x, gazeY = if (scene == "thinking") -.28 else 0.0, symbol = symbol, microMotion = .24, headRollDegrees = kotlin.math.sin(now / 6500.0) * .35,
                    blink = blink, reason = "SYNTHETIC_OPEN_IDENTITY"))
                if (age % 5000 in 850..1199 && captured.add(scene)) capture(scene).recycle()
                Thread.sleep(100)
            }
            val durations = synchronized(frames) { frames.toList().sorted() }
            Assert.assertTrue("Actual frame callbacks", durations.size >= 30)
            Assert.assertEquals(setOf("idle", "left", "right", "curious", "thinking", "happy"), captured)
            Assert.assertEquals(BodyState.STOPPED, model.world.value.body.motionState)
            Assert.assertNull(model.world.value.task.currentTask)
            Log.i("MiBotAcceptance", "SYNTHETIC_OPEN_IDENTITY variant=${if (prototype) "after" else "before"} actualClock=true seconds=${(SystemClock.elapsedRealtime()-started)/1000.0} frames=${durations.size} p95Ms=${durations[(durations.size*.95).toInt().coerceAtMost(durations.lastIndex)]/1e6} cpuSingleCorePercent=${(android.os.Process.getElapsedCpuTime()-cpu)*100.0/(SystemClock.elapsedRealtime()-started)} pssMiB=${android.os.Debug.getPss()/1024.0} droppedMetricCallbacks=${dropped.get()} blinkSequence=${blink.sequence}")
        } finally {
            InstrumentationRegistry.getInstrumentation().runOnMainSync { activity.window.removeOnFrameMetricsAvailableListener(listener) }
            metricsThread.quitSafely()
        }
    }
}
