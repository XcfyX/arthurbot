package dev.mibot.runtime

import android.os.SystemClock
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.mibot.core.perception.ObservationValidity
import dev.mibot.core.vision.VisionFactJson
import dev.mibot.core.vision.VisionFacts
import dev.mibot.core.vision.VisionSource
import dev.mibot.core.vision.visionFacts
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * Real front camera -> existing MediaPipe detector -> [visionFacts] -> log/JSON.
 *
 * This exercise is a live-camera structural check, not an accuracy claim and not a person/object
 * acceptance run: what the camera happens to see is recorded verbatim, and "valid frame with zero
 * detections" is a legitimate result. No motion, no ESP I/O.
 */
@RunWith(AndroidJUnit4::class)
class VisionFactsDeviceTest : MiBotActivityHarness() {
    private fun sample(): VisionFacts = model.world.value.visionFacts(SystemClock.elapsedRealtime(), VisionSource.PHYSICAL)

    @Test fun liveCameraProducesTimestampedFactsOrAnExplicitUnknown() {
        InstrumentationRegistry.getInstrumentation().runOnMainSync { model.perception.start(activity) }
        waitForState(30_000) {
            val f = sample()
            f.validity == ObservationValidity.VALID && f.frameId != null
        }
        val first = sample()
        assertTrue("valid frame must yield a fact list, possibly empty", first.known)
        assertTrue("frame time must be in the past", first.frameTimestampMs!! <= SystemClock.elapsedRealtime())
        val firstId = first.frameId!!

        // Newer frames must be observed, otherwise the chain is frozen on one capture.
        waitForState(20_000) { sample().frameId != null && sample().frameId!! > firstId }

        // Sample continuously for a bounded window and keep the first sample that actually contains a
        // detection. Nothing is synthesized: if every frame is empty, the saved evidence says empty.
        var live = sample()
        val seen = mutableListOf<String>()
        val until = SystemClock.elapsedRealtime() + 25_000
        while (SystemClock.elapsedRealtime() < until) {
            val s = sample()
            if (s.frameId != null && s.frameId != live.frameId) {
                val line = "frame=${s.frameId} ageMs=${s.facts?.firstOrNull()?.ageMs} " +
                    "brightness=${model.world.value.perception.sceneBrightness} " +
                    "objects=${s.facts?.size} labels=[" +
                    s.facts.orEmpty().joinToString(",") { "${it.label}@%.2f".format(it.confidence) } + "]"
                if (seen.size < 12) seen.add(line)
                if (s.facts.orEmpty().isNotEmpty()) { live = s; break }
                live = s
            }
            Thread.sleep(250)
        }
        seen.forEach { Log.i("MiBotVision", "VISION_SAMPLE $it") }

        val json = VisionFactJson.encode(live)
        val observed = live.facts.orEmpty()
        val labels = observed.joinToString(",") { "${it.label}@%.2f".format(it.confidence) }
        Log.i("MiBotVision", "VISION_FACTS_LIVE json=$json")
        Log.i("MiBotVision", "VISION_FACTS_LIVE frame=${live.frameId} ageMs=${observed.firstOrNull()?.ageMs} " +
            "objects=${observed.size} labels=[$labels] provider=${live.provider}")

        // Every reported fact must carry a believable age and the declared source.
        for (fact in observed) {
            assertTrue("age must be non-negative", fact.ageMs >= 0)
            assertTrue("freshness must follow the existing 2.2 s window", fact.fresh == (fact.ageMs <= 2200))
            assertTrue(fact.source == VisionSource.PHYSICAL)
            assertTrue(fact.confidence in 0.35..1.0)
            assertTrue(fact.centerX in 0.0..1.0 && fact.centerY in 0.0..1.0)
        }

        // Truth must not outlive its window: read the same world state well past staleness.
        val stale = model.world.value.visionFacts((live.frameTimestampMs ?: 0) + 4000, VisionSource.PHYSICAL)
        assertFalse("stale reads must not return facts", stale.known)
        assertNull(stale.facts)
        Log.i("MiBotVision", "VISION_FACTS_STALE json=${VisionFactJson.encode(stale)}")

        File(activity.filesDir, "vision-facts.txt").writeText(
            "VISION_FACTS_LIVE\n$json\n\nVISION_FACTS_STALE\n${VisionFactJson.encode(stale)}\n")
        InstrumentationRegistry.getInstrumentation().runOnMainSync { model.perception.stop() }
    }

    /**
     * A populated fact list, from the real packaged model, on an official photograph. This proves the
     * detector -> facts hand-off carries real labels and confidences; it is explicitly **not** live
     * camera evidence, so the source is SOFTWARE_SIM and the provider string keeps the asset name.
     */
    @Test fun realDetectorFillsFactsWithLabelsAndConfidences() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val world = dev.mibot.core.state.WorldStateStore(dev.mibot.core.state.WorldState(
            system = dev.mibot.core.state.SystemInfo(dev.mibot.core.state.SystemState.READY),
            perception = dev.mibot.core.state.PerceptionInfo(cameraRunning = true, cameraAvailable = true)))
        dev.mibot.runtime.perception.MediaPipePerceptionProvider(instrumentation.targetContext).use { detector ->
            val photo = instrumentation.context.assets.open("mediapipe-male-full-height.jpg").use {
                android.graphics.BitmapFactory.decodeStream(it)
            }
            val detections = detector.detect(photo)
            photo.recycle()
            assertTrue("real model must detect someone in the official full-body photograph",
                detections.any { it.className == "person" && it.confidence >= .4 })
            world.observe(dev.mibot.core.state.PerceptionObservation(1, 50_000, detections,
                30, "PHOTO_FIXTURE/${detector.source}"))
            val facts = world.value.visionFacts(50_100, VisionSource.SOFTWARE_SIM)
            assertTrue(facts.known)
            val observed = facts.facts.orEmpty()
            assertTrue("facts must carry real labels", observed.any { it.label == "person" })
            assertTrue(observed.all { it.confidence in 0.35..1.0 && it.fresh })
            val rendered = VisionFactJson.encode(facts)
            Log.i("MiBotVision", "VISION_FACTS_FIXTURE $rendered")
            File(activity.filesDir, "vision-facts-fixture.txt").writeText(rendered)
        }
    }
}
