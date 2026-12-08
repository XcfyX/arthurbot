package dev.mibot.runtime

import android.graphics.Bitmap
import android.graphics.Color
import android.os.SystemClock
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.mibot.core.behavior.BlinkController
import dev.mibot.core.state.*
import dev.mibot.runtime.ui.EyeRigSpec
import org.junit.*
import org.junit.runner.RunWith
import java.io.File

/** Synthetic controller trigger, real 10Hz samples and real frame-time rendering. */
@RunWith(AndroidJUnit4::class)
class BlinkDeviceTest : MiBotActivityHarness() {
    @Test fun singleDoubleAndMovingGazeUseSameRig() {
        val args = InstrumentationRegistry.getArguments()
        Assume.assumeTrue(args.getString("mibotBlinkAllowed") == "true")
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        waitForState(15_000) { model.world.value.system.runtimeState != SystemState.BOOT }
        fun publish(blink: BlinkInfo = BlinkInfo(), x: Double = 0.0, y: Double = 0.0,
            expression: FaceExpression = FaceExpression.IDLE) {
            instrumentation.runOnMainSync {
                model.perception.stop()
                model.world.update { WorldState(system = SystemInfo(SystemState.READY), body = it.body,
                    living = LivingInfo(enabled = false, face = FaceParameters(gazeX = x, gazeY = y, expression = expression, openness = .8485,
                        microMotion = 0.0, blink = blink), lastTickAtMs = SystemClock.elapsedRealtime())) }
            }
        }
        fun capture(name: String): Bitmap {
            val bitmap = instrumentation.uiAutomation.takeScreenshot()
            File(activity.filesDir, "blink-$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
            return bitmap
        }
        val spec = EyeRigSpec()
        fun assertClosed(bitmap: Bitmap) {
            val radius = bitmap.height * spec.faceScale * spec.eyeWidth / 2
            for (eye in listOf(spec.leftEyeX, spec.rightEyeX)) {
                val cx = bitmap.width * (.5 + (eye - .5) * spec.faceScale)
                val cy = bitmap.height * spec.eyeY
                for (y in (cy - radius).toInt()..(cy + radius).toInt())
                    for (x in (cx - radius).toInt()..(cx + radius).toInt())
                        Assert.assertEquals("No sclera, pupil or highlight residue in closed eye", Color.BLACK, bitmap.getPixel(x, y))
            }
        }
        val directions = listOf("center" to (0.0 to 0.0), "left" to (-1.0 to 0.0), "right" to (1.0 to 0.0),
            "up" to (0.0 to -1.0), "down" to (0.0 to 1.0))
        publish(); waitForState(5000) { hasFaceDescription("MiBot face IDLE v2") }; Thread.sleep(2200)
        // Exact full-closure checks are separate from the real-time recording, so screenshots cannot hide short phases.
        for ((name, gaze) in directions) {
            publish(x = gaze.first, y = gaze.second); Thread.sleep(650)
            val open = capture("$name-before")
            publish(BlinkInfo(BlinkState.CLOSED, 0.0), gaze.first, gaze.second); Thread.sleep(200)
            capture("$name-closed").also { assertClosed(it); it.recycle() }
            publish(x = gaze.first, y = gaze.second); Thread.sleep(650)
            capture("$name-after").also { Assert.assertTrue("$name restores pre-blink Gaze/highlight/geometry", open.sameAs(it)); it.recycle() }
            open.recycle()
        }
        // Existing expression offsets must not leak an eye strip through a fully closed blink.
        publish(expression = FaceExpression.HAPPY); Thread.sleep(700)
        publish(BlinkInfo(BlinkState.CLOSED, 0.0), expression = FaceExpression.HAPPY); Thread.sleep(350)
        capture("closed-offset-regression").also { assertClosed(it); it.recycle() }
        publish(); Thread.sleep(1000)
        val token = args.getString("mibotBlinkRecordToken").orEmpty()
        if (token.isNotBlank()) {
            File(activity.filesDir, "blink-ready-$token").writeText("READY")
            waitForState(20_000) { File(activity.filesDir, "blink-recording-$token").exists() }
        }
        val demoStart = SystemClock.elapsedRealtime()
        val events = mutableListOf("scene,startElapsedMs,blinkStartElapsedMs,gazeX,gazeY")
        fun play(name: String, double: Boolean, x: Double = 0.0, y: Double = 0.0, moving: Boolean = false) {
            publish(x = if (moving) -1.0 else x, y = if (moving) -1.0 else y); Thread.sleep(650)
            val start = SystemClock.elapsedRealtime()
            val sequence = (0L..100L).first { BlinkController.update(
                BlinkInfo(startedAtMs = start - 340, sequence = it), start, 5000, 140).doublePending == double }
            var blink = BlinkInfo(nextAtMs = start, sequence = sequence)
            val starts = mutableSetOf<Long>()
            while (SystemClock.elapsedRealtime() - start < if (double) 1400 else 1000) {
                val now = SystemClock.elapsedRealtime()
                blink = BlinkController.update(blink, now, 5000, 140)
                blink.startedAtMs?.let { if (starts.add(it)) events += "$name,${start-demoStart},${it-demoStart},$x,$y" }
                val change = moving && now - start >= 100
                publish(blink, if (moving) if (change) 1.0 else -1.0 else x,
                    if (moving) if (change) 1.0 else -1.0 else y); Thread.sleep(100)
            }
            Assert.assertEquals(if (double) 2 else 1, starts.size)
            Log.i("MiBotAcceptance", "NATIVE_BLINK scene=$name double=$double moving=$moving starts=$starts close=130 hold=50 open=160 gaze=${model.world.value.living.face.gazeX},${model.world.value.living.face.gazeY}")
        }
        for ((name, gaze) in directions) play(name, false, gaze.first, gaze.second)
        play("double", true)
        play("target-change", false, moving = true)
        Thread.sleep(500); capture("gaze-after").recycle()
        Assert.assertEquals(1.0, model.world.value.living.face.gazeX, .00001)
        Assert.assertEquals(1.0, model.world.value.living.face.gazeY, .00001)
        File(activity.filesDir, "blink-scenes.csv").writeText(events.joinToString("\n"))
        publish(); Thread.sleep(700); capture("center-return").recycle()
        Assert.assertEquals(BodyState.STOPPED, model.world.value.body.motionState)
        if (token.isNotBlank()) Thread.sleep((24_500 - (SystemClock.elapsedRealtime() - demoStart)).coerceAtLeast(0))
    }
}
