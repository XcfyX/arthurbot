package dev.mibot.runtime

import android.graphics.Bitmap
import android.graphics.Color
import android.os.SystemClock
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.mibot.core.behavior.FaceEngine
import dev.mibot.core.state.*
import dev.mibot.runtime.ui.EyeRigSpec
import org.junit.*
import org.junit.runner.RunWith
import java.io.File

/** Synthetic attention → unchanged FaceEngine → actual app renderer/UI, on the actual phone clock. */
@RunWith(AndroidJUnit4::class)
class FaceV2DeviceTest : MiBotActivityHarness() {
    @Test fun baseRigFiveDirectionsHighlightClippingAndRollback() {
        Assume.assumeTrue(InstrumentationRegistry.getArguments().getString("mibotFaceV2Allowed") == "true")
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val spec = EyeRigSpec()
        fun eyeX(bitmap: Bitmap, right: Boolean = false) = bitmap.width * (.5 + ((if (right) spec.rightEyeX else spec.leftEyeX) - .5) * spec.faceScale)
        fun rigHeight(bitmap: Bitmap) = bitmap.height * spec.faceScale
        waitForState(15_000) { model.world.value.system.runtimeState != SystemState.BOOT }
        instrumentation.runOnMainSync { model.perception.stop() }
        val base = WorldState(system = SystemInfo(SystemState.READY), body = model.world.value.body)
        fun publish(x: Double = 0.0, y: Double = 0.0, blink: BlinkInfo = BlinkInfo(), fault: Boolean = false) {
            val now = SystemClock.elapsedRealtime()
            val living = LivingInfo(attention = AttentionInfo(AttentionType.PERSON, "SYNTHETIC_V2_GAZE", strength = .9,
                gazeX = x, gazeY = y, sinceMs = now - 2000), behavior = BehaviorInfo(BehaviorKind.TRACK_PERSON))
            val input = base.copy(system = SystemInfo(if (fault) SystemState.FAULT else SystemState.READY), living = living)
            val mapped = FaceEngine.update(input, living, now)
            Assert.assertEquals("Existing gaze X is unchanged", x, mapped.gazeX, 0.0)
            Assert.assertEquals("Existing gaze Y is unchanged", y, mapped.gazeY, 0.0)
            // Static base-rig evidence fixes aperture/head pose only; no new blink/expression implementation.
            val face = mapped.copy(openness = 1.0, headRollDegrees = 0.0, blink = blink)
            instrumentation.runOnMainSync { model.world.update { input.copy(living = living.copy(enabled = false, face = face, lastTickAtMs = now)) } }
        }
        fun capture(name: String): Bitmap {
            val bitmap = instrumentation.uiAutomation.takeScreenshot()
            File(activity.filesDir, "face-v2-$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
            return bitmap
        }
        fun toggle(tag: String) {
            clickTag(tag); clickTag("esp-exit")
            Thread.sleep(500)
        }
        fun highlightCenter(bitmap: Bitmap, rightEye: Boolean = false): Pair<Double, Double> {
            var sx = 0L; var sy = 0L; var n = 0
            val cx = eyeX(bitmap, rightEye)
            val cy = bitmap.height * spec.eyeY
            val radius = rigHeight(bitmap) * spec.eyeWidth / 2
            for (y in (cy - radius).toInt()..(cy + radius).toInt())
                for (x in (cx - radius).toInt()..(cx + radius).toInt()) if (bitmap.getPixel(x, y) == Color.WHITE) { sx += x; sy += y; n++ }
            Assert.assertTrue("Small visible pupil-owned highlight", n in 60..1800)
            return sx.toDouble() / n to sy.toDouble() / n
        }
        fun checkNoHighlight(bitmap: Bitmap) {
            var count = 0
            for (y in (bitmap.height * .35).toInt()..(bitmap.height * .65).toInt())
                for (x in (bitmap.width * .32).toInt()..(bitmap.width * .68).toInt()) if (bitmap.getPixel(x, y) == Color.WHITE) count++
            Assert.assertEquals("Highlight flag removes only the highlight layer", 0, count)
        }
        fun checkClip(bitmap: Bitmap) {
            // Sample just outside the fixed sclera; covers pupil/highlight edge intersections in every direction.
            for ((index, eye) in listOf(spec.leftEyeX, spec.rightEyeX).withIndex()) {
                val cx = eyeX(bitmap, index == 1); val cy = bitmap.height * spec.eyeY
                val rx = rigHeight(bitmap) * spec.eyeWidth / 2; val ry = rigHeight(bitmap) * spec.eyeHeight / 2
                val arcX = cx + (if (index == 0) -1 else 1) * rigHeight(bitmap) * spec.upperArcX
                val arcY = cy + rigHeight(bitmap) * spec.upperArcY
                for (y in (cy - ry - 8).toInt()..(cy + ry + 8).toInt())
                    for (x in (cx - rx - 8).toInt()..(cx + rx + 8).toInt()) {
                        // The independent accent arc is intentionally outside the sclera; exclude only its own box.
                        if (kotlin.math.abs(x - arcX) < rigHeight(bitmap) * .065f && kotlin.math.abs(y - arcY) < rigHeight(bitmap) * .045f) continue
                        val ellipse = (x - cx) * (x - cx) / (rx * rx) + (y - cy) * (y - cy) / (ry * ry)
                        if (ellipse > 1.09f) Assert.assertEquals("Eye/pupil/highlight clipped at $x,$y", Color.BLACK, bitmap.getPixel(x, y))
                    }
            }
        }
        publish(); waitForState(5000) { hasFaceDescription("MiBot face IDLE v2") }
        toggle("face-v2-highlight")
        for ((name, x) in listOf("center" to 0.0, "left" to -.8, "right" to .8)) {
            publish(x); Thread.sleep(650)
            val bitmap = capture("$name-no-highlight"); checkNoHighlight(bitmap); checkClip(bitmap); bitmap.recycle()
        }
        toggle("face-v2-highlight")
        val points = mutableMapOf<String, Pair<Double, Double>>()
        for ((name, gaze) in listOf("center" to (0.0 to 0.0), "left" to (-.8 to 0.0), "right" to (.8 to 0.0), "up" to (0.0 to -.8), "down" to (0.0 to .8))) {
            publish(gaze.first, gaze.second); Thread.sleep(650)
            val bitmap = capture("$name-highlight")
            val left = highlightCenter(bitmap); val right = highlightCenter(bitmap, true)
            points[name] = left
            val expectedDx = rigHeight(bitmap) * gaze.first * spec.pupilTravelX
            val expectedDy = rigHeight(bitmap) * gaze.second * spec.pupilTravelY
            Assert.assertEquals("Highlight moves with left pupil X", eyeX(bitmap) + rigHeight(bitmap) * (spec.neutralPupilX + spec.highlightOffsetX) + expectedDx, left.first, 2.0)
            Assert.assertEquals("Highlight moves with right pupil X", eyeX(bitmap, true) + rigHeight(bitmap) * (-spec.neutralPupilX + spec.highlightOffsetX) + expectedDx, right.first, 2.0)
            Assert.assertEquals("Highlight moves with pupil Y", bitmap.height * spec.eyeY + rigHeight(bitmap) * (spec.neutralPupilY + spec.highlightOffsetY) + expectedDy, left.second, 2.0)
            checkClip(bitmap); bitmap.recycle()
        }
        Assert.assertTrue(points.getValue("left").first < points.getValue("center").first - 40)
        Assert.assertTrue(points.getValue("right").first > points.getValue("center").first + 40)
        Assert.assertTrue(points.getValue("up").second < points.getValue("center").second - 40)
        Assert.assertTrue(points.getValue("down").second > points.getValue("center").second + 40)
        // A long renderer tween exposes intermediate gaze without changing the existing controller.
        publish(-.8); Thread.sleep(650)
        instrumentation.runOnMainSync { model.world.update { it.copy(living = it.living.copy(face = it.living.face.copy(gazeX = .8, transitionMs = 380))) } }
        Thread.sleep(90)
        val intermediate = capture("gaze-transition"); val middle = highlightCenter(intermediate)
        Assert.assertTrue("Actual-clock gaze is between endpoints", middle.first > points.getValue("left").first + 3 && middle.first < points.getValue("right").first - 3)
        intermediate.recycle()
        // Continuous synthetic target samples through existing FaceEngine, actual renderer clock.
        for (sample in 0..23) {
            val phase = sample * Math.PI / 12
            publish(kotlin.math.cos(phase) * .75, kotlin.math.sin(phase) * .55)
            Thread.sleep(100)
            if (sample % 6 == 0) {
                val frame = capture("tracking-$sample"); checkClip(frame); frame.recycle()
            }
        }
        // Full-range cardinal and diagonal inputs must retain both pupil-owned highlights.
        for ((name, gaze) in listOf("limit-left" to (-1.0 to 0.0), "limit-right" to (1.0 to 0.0),
            "limit-up" to (0.0 to -1.0), "limit-down" to (0.0 to 1.0),
            "extreme-up-left" to (-1.0 to -1.0), "extreme-up-right" to (1.0 to -1.0),
            "extreme-down-left" to (-1.0 to 1.0), "extreme-down-right" to (1.0 to 1.0))) {
            publish(gaze.first, gaze.second); Thread.sleep(650)
            val frame = capture(name)
            for (rightEye in listOf(false, true)) {
                val point = highlightCenter(frame, rightEye)
                val dx = point.first - eyeX(frame, rightEye)
                val dy = point.second - frame.height * spec.eyeY
                Assert.assertTrue("Full highlight stays inside open eye at $name",
                    kotlin.math.hypot(dx, dy) + rigHeight(frame) * spec.highlightSize <= rigHeight(frame) * spec.eyeWidth / 2 + 2)
            }
            checkClip(frame); frame.recycle()
        }
        publish(); Thread.sleep(650); capture("center-return").recycle()
        publish(blink = BlinkInfo(BlinkState.CLOSED, .04)); Thread.sleep(350)
        val closed = capture("blink-mask")
        Assert.assertEquals("Existing closed lid masks pupil highlight", Color.BLACK,
            closed.getPixel(eyeX(closed).toInt(), (closed.height * spec.eyeY + rigHeight(closed) * (spec.neutralPupilY + spec.highlightOffsetY)).toInt()))
        closed.recycle()
        publish(fault = true); waitForState(3000) { hasFaceDescription("MiBot face FAULT v2") }
        capture("fault-fallback").recycle()
        publish(); Thread.sleep(650); toggle("face-renderer-v2")
        waitForState(3000) { hasFaceDescription("MiBot face IDLE prototype") }
        capture("legacy-fallback").recycle()
        toggle("face-renderer-v2"); waitForState(3000) { hasFaceDescription("MiBot face IDLE v2") }
        Assert.assertEquals(BodyState.STOPPED, model.world.value.body.motionState)
        Assert.assertNull(model.world.value.task.currentTask)
        Log.i("MiBotAcceptance", "SYNTHETIC_FACE_V2 nativeMi9=true fiveDirections=true highlightOnOffCenterLeftRight=true pupilClipping=true highlightFollowsPupil=true smoothGaze=true existingBlinkMask=true faultFallback=true rendererFlagRollback=true points=$points")
    }
}
