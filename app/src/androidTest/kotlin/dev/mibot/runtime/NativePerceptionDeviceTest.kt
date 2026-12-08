package dev.mibot.runtime

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.os.SystemClock
import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.mibot.core.behavior.LivingReducer
import dev.mibot.core.state.*
import dev.mibot.runtime.perception.MediaPipePerceptionProvider
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Actual native inference plus explicitly translated fixture boxes; not live-person acceptance. */
@RunWith(AndroidJUnit4::class)
class NativePerceptionDeviceTest {
    @Test fun packagedCpuModelFeedsPersonAttentionFromPhotographAndEmptyFrames() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val blank = Bitmap.createBitmap(320, 320, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.BLACK) }
        val world = WorldStateStore(WorldState(system = SystemInfo(SystemState.READY), perception = PerceptionInfo(cameraRunning = true)))
        MediaPipePerceptionProvider(instrumentation.targetContext).use { detector ->
            // Infer original full-body photographs; padding/resizing the image changes the model's input distribution.
            val people = listOf("mediapipe-male-full-height.jpg", "mediapipe-pose.jpg").mapNotNull { asset ->
                val photo = instrumentation.context.assets.open(asset).use { BitmapFactory.decodeStream(it) }
                try {
                    val began = SystemClock.elapsedRealtime()
                    val detections = detector.detect(photo)
                    val person = detections.filter { it.className == "person" && it.confidence >= .4 }.maxByOrNull { it.confidence }
                    Log.i("MiBot", "NativePhotoFixture asset=$asset source=${detector.source} latencyMs=${SystemClock.elapsedRealtime() - began} detections=$detections")
                    person?.let { asset to it }
                } finally { photo.recycle() }
            }
            assertTrue("Native production detector must identify a person in an original official full-body fixture; no threshold change", people.isNotEmpty())
            val (asset, person) = people.maxByOrNull { it.second.confidence }!!
            val empty = detector.detect(blank)
            assertFalse("Actual blank-frame inference must contain no person", empty.any { it.className == "person" && it.confidence >= .4 })
            var id = 0L
            fun observe(offset: Double?, time: Long) {
                // This transforms detector OUTPUT, not pixels: deterministic fixture evidence only.
                val box = person.boundingBox
                val detections = if (offset == null) empty else listOf(person.copy(boundingBox = BoundingBox(
                    box.left * .4 + offset, box.top, box.right * .4 + offset, box.bottom)))
                world.observe(PerceptionObservation(++id, time, detections, 0, "PHOTO_FIXTURE_DERIVED/$asset/${detector.source}"))
                world.update { LivingReducer.tick(it, time) }
            }
            observe(0.0, 1000); observe(0.0, 1500)
            assertEquals(AttentionType.PERSON, world.value.living.attention.type)
            assertTrue(world.value.living.face.gazeX < 0)
            observe(.5, 2000); observe(.5, 2500)
            assertTrue(world.value.living.face.gazeX > 0)
            observe(null, 3000); assertEquals(BehaviorKind.ATTEND, world.value.living.behavior.kind)
            observe(null, 4000); assertEquals(BehaviorKind.SEARCH, world.value.living.behavior.kind)
            observe(null, 6900); assertEquals(BehaviorKind.IDLE, world.value.living.behavior.kind)
            assertEquals(0.0, world.value.body.pose.xM, 0.0)
        }
        blank.recycle()
    }
}
