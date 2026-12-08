package dev.mibot.runtime

import android.graphics.Bitmap
import android.os.SystemClock
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.mibot.core.behavior.FaceEngine
import dev.mibot.core.state.*
import org.junit.*
import org.junit.runner.RunWith
import java.io.File

/** Real Activity/frame clock; synthetic grounded inputs, no model inference or body movement. */
@RunWith(AndroidJUnit4::class)
class FaceV2ExpressionDeviceTest : MiBotActivityHarness() {
    @Test fun faceOnlyIdleAndActiveProfileWithoutScreenshots() {
        Assume.assumeTrue(InstrumentationRegistry.getArguments().getString("mibotExpressionsAllowed") == "true")
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        waitForState(15_000) { model.world.value.system.runtimeState != SystemState.BOOT }
        instrumentation.runOnMainSync { model.perception.stop() }
        val frames = java.util.Collections.synchronizedList(mutableListOf<Long>())
        val thread = android.os.HandlerThread("MiBotFaceOnlyMetrics").apply { start() }
        val listener = android.view.Window.OnFrameMetricsAvailableListener { _, metrics, _ ->
            val duration = metrics.getMetric(android.view.FrameMetrics.TOTAL_DURATION)
            if (duration > 0) synchronized(frames) { frames.add(duration) }
        }
        instrumentation.runOnMainSync { activity.window.addOnFrameMetricsAvailableListener(listener, android.os.Handler(thread.looper)) }
        fun publish(active: Boolean, elapsed: Long) {
            val expression = if (!active) FaceExpression.IDLE else when ((elapsed / 2000).toInt() % 4) {
                0 -> FaceExpression.CURIOUS; 1 -> FaceExpression.THINKING; 2 -> FaceExpression.HAPPY; else -> FaceExpression.SLEEPY }
            instrumentation.runOnMainSync { model.world.update { WorldState(system = SystemInfo(SystemState.READY), body = it.body,
                living = LivingInfo(enabled = false, face = FaceParameters(expression = expression, microMotion = 0.0,
                    gazeX = if (active) kotlin.math.sin(elapsed / 700.0) * .65 else 0.0,
                    openness = when (expression) { FaceExpression.SLEEPY -> .25; FaceExpression.HAPPY -> .66; FaceExpression.THINKING -> .72; else -> .8485 }),
                    lastTickAtMs = SystemClock.elapsedRealtime())) } }
        }
        val rows = mutableListOf("phase,elapsedMs,frames,medianTotalMs,p95TotalMs,cpuSingleCorePercent,pssMb")
        try {
            for (active in listOf(false, true)) {
                publish(active, 0); Thread.sleep(1000)
                synchronized(frames) { frames.clear() }
                val start = SystemClock.elapsedRealtime(); val cpu = android.os.Process.getElapsedCpuTime()
                if (!active) Thread.sleep(10_000)
                else while (SystemClock.elapsedRealtime() - start < 10_000) { publish(true, SystemClock.elapsedRealtime()-start); Thread.sleep(100) }
                val samples = synchronized(frames) { frames.toList().sorted() }
                if (active) Assert.assertTrue("Actual animation callbacks", samples.size > 30)
                val row = "${if (active) "ACTIVE" else "IDLE"},${SystemClock.elapsedRealtime()-start},${samples.size}," +
                    "${samples.getOrNull(samples.size/2)?.div(1e6)},${samples.getOrNull((samples.size*.95).toInt())?.div(1e6)}," +
                    "${(android.os.Process.getElapsedCpuTime()-cpu)*100.0/(SystemClock.elapsedRealtime()-start)},${android.os.Debug.getPss()/1024.0}"
                rows += row; Log.i("MiBotAcceptance", "FACE_V2_NO_SCREENSHOT_PROFILE $row")
            }
            Assert.assertFalse(model.world.value.perception.cameraRunning)
            Assert.assertEquals(BrainStatus.IDLE, model.world.value.brain.status)
            Assert.assertEquals(BodyState.STOPPED, model.world.value.body.motionState)
            File(activity.filesDir, "expression-profile.csv").writeText(rows.joinToString("\n"))
            pressHomeAndWaitForBackground()
        } finally {
            instrumentation.runOnMainSync { activity.window.removeOnFrameMetricsAvailableListener(listener) }
            thread.quitSafely()
        }
    }
    @Test fun attentionThenFourExpressionsRestoreFrozenIdleAndYieldToSafety() {
        val args = InstrumentationRegistry.getArguments()
        Assume.assumeTrue(args.getString("mibotExpressionsAllowed") == "true")
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        waitForState(15_000) { model.world.value.system.runtimeState != SystemState.BOOT }
        instrumentation.runOnMainSync { model.perception.stop() }
        val frames = java.util.Collections.synchronizedList(mutableListOf<Long>())
        val dropped = java.util.concurrent.atomic.AtomicLong()
        val thread = android.os.HandlerThread("MiBotExpressionMetrics").apply { start() }
        val listener = android.view.Window.OnFrameMetricsAvailableListener { _, metrics, lost ->
            val duration = metrics.getMetric(android.view.FrameMetrics.TOTAL_DURATION)
            if (duration > 0) synchronized(frames) { if (frames.size < 5000) frames.add(duration) }
            dropped.addAndGet(lost.toLong())
        }
        instrumentation.runOnMainSync { activity.window.addOnFrameMetricsAvailableListener(listener, android.os.Handler(thread.looper)) }
        fun publish(expression: FaceExpression) {
            val now = SystemClock.elapsedRealtime()
            val old = model.world.value
            val living = LivingInfo(face = old.living.face,
                attention = when (expression) {
                    FaceExpression.ATTENTIVE -> AttentionInfo(AttentionType.PERSON, "SYNTHETIC_PERSON", strength = .9,
                        gazeX = -.65, sinceMs = if (old.living.attention.targetId == "SYNTHETIC_PERSON") old.living.attention.sinceMs else now)
                    FaceExpression.CURIOUS -> AttentionInfo(AttentionType.OBJECT, "SYNTHETIC_OBJECT", strength = .8, gazeX = .45,
                        sinceMs = if (old.living.face.expression == expression) old.living.attention.sinceMs else now)
                    else -> AttentionInfo()
                },
                behavior = BehaviorInfo(when (expression) { FaceExpression.CURIOUS -> BehaviorKind.INSPECT_OBJECT
                    FaceExpression.ATTENTIVE -> BehaviorKind.OBSERVE; else -> BehaviorKind.IDLE }),
                pet = if (expression == FaceExpression.HAPPY) PetState(confidence = .9, socialNeed = .1) else PetState())
            val input = WorldState(system = SystemInfo(if (expression == FaceExpression.SLEEPY) SystemState.SLEEP else SystemState.READY),
                body = old.body, living = living,
                brain = BrainInfo(status = if (expression == FaceExpression.THINKING) BrainStatus.RUNNING else BrainStatus.IDLE))
            val mapped = FaceEngine.update(input, living, now)
            if (expression == FaceExpression.ATTENTIVE) Assert.assertTrue("Attention naturally settles into tracking",
                mapped.expression in setOf(FaceExpression.ATTENTIVE, FaceExpression.TRACKING))
            else Assert.assertEquals("Existing grounded mapping", expression, mapped.expression)
            val face = if (expression == FaceExpression.IDLE) mapped.copy(headRollDegrees = 0.0, blink = BlinkInfo(), microMotion = 0.0) else mapped
            instrumentation.runOnMainSync { model.world.update { input.copy(living = living.copy(enabled = false, face = face, lastTickAtMs = now)) } }
        }
        fun capture(name: String): Bitmap {
            val bitmap = instrumentation.uiAutomation.takeScreenshot()
            File(activity.filesDir, "expression-$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
            return bitmap
        }
        fun amberPixels(bitmap: Bitmap): Int {
            var count = 0
            // Only the eye-side cue region; avoid millions of JNI calls distorting timing.
            val left = (bitmap.width * .62).toInt(); val top = (bitmap.height * .20).toInt()
            val width = (bitmap.width * .18).toInt(); val height = (bitmap.height * .20).toInt()
            val pixels = IntArray(width * height)
            bitmap.getPixels(pixels, 0, width, left, top, width, height)
            for (p in pixels) {
                if (android.graphics.Color.red(p) > 80 && android.graphics.Color.red(p) > android.graphics.Color.blue(p) * 1.5 &&
                    android.graphics.Color.green(p) > 40) count++
            }
            return count
        }
        fun hold(expression: FaceExpression, ms: Long) {
            val start = SystemClock.elapsedRealtime()
            while (SystemClock.elapsedRealtime() - start < ms) { publish(expression); Thread.sleep(100) }
        }
        try {
            hold(FaceExpression.IDLE, 800)
            waitForState(5000) { hasFaceDescription("MiBot face IDLE v2") }
            val before = capture("idle")
            val token = args.getString("mibotExpressionsRecordToken").orEmpty()
            if (token.isNotBlank()) {
                File(activity.filesDir, "expressions-ready-$token").writeText("READY")
                waitForState(20_000) { File(activity.filesDir, "expressions-recording-$token").exists() }
            }
            synchronized(frames) { frames.clear() }; dropped.set(0)
            val start = SystemClock.elapsedRealtime(); val cpu = android.os.Process.getElapsedCpuTime()
            val rows = mutableListOf("state,elapsedMs,gazeX,gazeY,openness")
            for (expression in listOf(FaceExpression.ATTENTIVE, FaceExpression.CURIOUS, FaceExpression.THINKING, FaceExpression.HAPPY, FaceExpression.SLEEPY)) {
                hold(expression, 500)
                capture("${expression.name.lowercase()}-transition").also {
                    if (expression == FaceExpression.ATTENTIVE) Assert.assertTrue("Transient attention strokes visible", amberPixels(it) > 15)
                    it.recycle()
                }
                hold(expression, if (expression == FaceExpression.SLEEPY) 2200 else 1000)
                val settled = capture(expression.name.lowercase())
                Assert.assertFalse("Expression uses changed parameters", before.sameAs(settled))
                Assert.assertEquals("No persistent UI cue", 0, amberPixels(settled))
                settled.recycle()
                Assert.assertTrue("Same V2 renderer", faceDescription().orEmpty().endsWith("v2"))
                val face = model.world.value.living.face
                rows += "$expression,${SystemClock.elapsedRealtime()-start},${face.gazeX},${face.gazeY},${face.openness}"
                hold(expression, 700)
            }
            hold(FaceExpression.IDLE, 2200)
            val after = capture("center-return")
            Assert.assertTrue("All expressions restore exact approved Idle pixels", before.sameAs(after))
            before.recycle(); after.recycle()
            val durations = synchronized(frames) { frames.toList().sorted() }
            Assert.assertTrue("Real frame callbacks", durations.size > 30)
            val metrics = "frames=${durations.size} medianTotalFrameMs=${durations[durations.size/2]/1e6} " +
                "p95TotalFrameMs=${durations[(durations.size*.95).toInt()]/1e6} droppedCallbacks=${dropped.get()} " +
                "cpuSingleCorePercent=${(android.os.Process.getElapsedCpuTime()-cpu)*100.0/(SystemClock.elapsedRealtime()-start)} pssMb=${android.os.Debug.getPss()/1024.0}"
            File(activity.filesDir, "expression-results.txt").writeText(rows.joinToString("\n") + "\n" + metrics)
            Log.i("MiBotAcceptance", "FACE_V2_EXPRESSIONS $metrics synthetic=true bodyMotion=false modelInference=false")
            instrumentation.runOnMainSync { model.world.update { it.copy(system = SystemInfo(SystemState.EMERGENCY)) } }
            waitForState(3000) { hasFaceDescription("MiBot face FAULT v2") }
            capture("safety-fallback").recycle()
            Assert.assertEquals(BodyState.STOPPED, model.world.value.body.motionState)
            Assert.assertNull(model.world.value.task.currentTask)
            if (token.isNotBlank()) Thread.sleep((36_500 - (SystemClock.elapsedRealtime()-start)).coerceAtLeast(0))
        } finally {
            instrumentation.runOnMainSync { activity.window.removeOnFrameMetricsAvailableListener(listener) }
            thread.quitSafely()
        }
    }
}
