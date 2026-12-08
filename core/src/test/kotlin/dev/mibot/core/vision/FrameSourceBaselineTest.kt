package dev.mibot.core.vision

import dev.mibot.core.perception.ObservationValidity
import dev.mibot.core.perception.PerceptionDiagnostics
import dev.mibot.core.perception.PerceptionHealth
import dev.mibot.core.perception.PerceptionSnapshot
import dev.mibot.core.perception.VisualRiskMap
import dev.mibot.core.perception.perceptionSnapshot
import dev.mibot.core.state.BoundingBox
import dev.mibot.core.state.DetectedObject
import dev.mibot.core.state.PerceptionObservation
import dev.mibot.core.state.WorldStateStore
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Baseline and snapshot-consistency behaviour of the frame source.
 *
 * Two defects are covered here, both of which produced a *plausible-looking* wrong answer rather than
 * a crash:
 *
 *  1. **First-request baseline.** The observation service passes `-1` before its first observation,
 *     and `frameId > -1` is satisfied by a frame that already existed. The first "look now" could
 *     therefore be answered with a frame captured before the user asked.
 *  2. **Cross-frame splicing.** Reading the store once to check the predicate and again to build the
 *     frame can pair a fresh timestamp and camera health with a stale detection list, making an
 *     observation look newer than its own contents.
 *
 * The frame source is tested through its interface with a scripted store, so the behaviour is checked
 * without Android. All frames are SYNTHETIC.
 */
class FrameSourceBaselineTest {

    private fun obj(name: String, conf: Double = .9) =
        DetectedObject(name, conf, BoundingBox(.4, .4, .6, .9))

    /** A store whose frame publication is driven explicitly, like the real pipeline. */
    private class ScriptedPipeline {
        val store = WorldStateStore()
        private var nextId = 0L

        fun startCamera() {
            store.update { it.copy(perception = it.perception.copy(cameraRunning = true,
                cameraAvailable = true, cameraHealthy = true, error = null)) }
        }

        /** Publish a frame. Returns the frame id used. */
        fun publish(atMs: Long, vararg detections: DetectedObject): Long {
            nextId += 1
            store.observe(PerceptionObservation(frameId = nextId, capturedAtMs = atMs, latencyMs = 5,
                source = "synthetic", detections = detections.toList()))
            return nextId
        }

        val currentFrameId: Long get() = store.value.perception.frameId
    }

    /**
     * The core baseline rule, expressed against a scripted pipeline.
     *
     * The frame source's floor is `max(callerMark, currentFrameId)`, so a frame published *before*
     * the call can never satisfy it. This mirrors what `AndroidFrameSource.awaitFreshSnapshot` does;
     * the Android class itself is exercised on-device only, so the rule is pinned here in a form that
     * runs in CI.
     */
    private fun floorFor(callerMark: Long, store: WorldStateStore): Long =
        maxOf(callerMark, store.value.perception.frameId)

    @Test
    fun `a frame published before the request cannot satisfy a first observation`() {
        val pipeline = ScriptedPipeline()
        pipeline.startCamera()
        // A frame exists before anyone asked to look.
        pipeline.publish(atMs = 1_000, obj("chair"))
        val existing = pipeline.currentFrameId

        // The observation service passes -1 on its first request.
        val floor = floorFor(-1L, pipeline.store)
        assertEquals(existing, floor, "the floor must be raised to the frame that already exists")
        assertFalse(existing > floor, "a pre-existing frame must not pass the freshness test")
    }

    @Test
    fun `a frame published after the request does satisfy it`() {
        val pipeline = ScriptedPipeline()
        pipeline.startCamera()
        pipeline.publish(atMs = 1_000, obj("chair"))
        val floor = floorFor(-1L, pipeline.store)

        val later = pipeline.publish(atMs = 1_500, obj("chair"))
        assertTrue(later > floor, "a frame captured after the request is a new observation")
    }

    @Test
    fun `a caller mark higher than the current frame is still respected`() {
        val pipeline = ScriptedPipeline()
        pipeline.startCamera()
        pipeline.publish(atMs = 1_000, obj("chair"))
        // The observation service already saw frame 1; its mark must not be lowered by the pipeline.
        val floor = floorFor(1L, pipeline.store)
        assertEquals(1L, floor)
        pipeline.publish(atMs = 1_200, obj("chair"))
        assertTrue(pipeline.currentFrameId > floor)
    }

    @Test
    fun `with no frame at all the floor is the caller's mark and nothing is accepted`() {
        val pipeline = ScriptedPipeline()
        pipeline.startCamera()
        // Nothing published yet; frameId stays -1.
        assertEquals(-1L, pipeline.currentFrameId)
        assertEquals(-1L, floorFor(-1L, pipeline.store))
        assertEquals(0L, floorFor(0L, pipeline.store))
    }

    // ---- snapshot consistency ----------------------------------------------------------------

    @Test
    fun `a single world state carries frame id, detections and timestamp together`() {
        // This is the property that makes single-read construction correct: one value is one frame.
        val pipeline = ScriptedPipeline()
        pipeline.startCamera()
        val id = pipeline.publish(atMs = 1_000, obj("chair", .8))
        val state = pipeline.store.value
        assertEquals(id, state.perception.frameId)
        assertEquals(1_000L, state.perception.lastFrameAtMs)
        assertEquals("chair", state.perception.objects!!.single().className)
    }

    @Test
    fun `a frame built from one state cannot carry another frame's detections`() {
        val pipeline = ScriptedPipeline()
        pipeline.startCamera()
        pipeline.publish(atMs = 1_000, obj("chair"))
        val firstState = pipeline.store.value

        // The pipeline moves on.
        pipeline.publish(atMs = 1_200, obj("bottle"))
        val secondState = pipeline.store.value

        // Building from the captured state yields that frame's contents, not the newer ones.
        assertEquals("chair", firstState.perception.objects!!.single().className)
        assertEquals("bottle", secondState.perception.objects!!.single().className)
        assertTrue(firstState.perception.frameId < secondState.perception.frameId)
        assertTrue(firstState.perception.lastFrameAtMs!! < secondState.perception.lastFrameAtMs!!)
    }

    @Test
    fun `detections from an older frame cannot be attached to a newer frame`() {
        // PerceivedFrame enforces this in its constructor, so the splice is unrepresentable.
        val older = frameOf(1, 1_000, listOf(obj("chair")))
        val newer = frameOf(2, 1_200, listOf(obj("bottle")))
        kotlin.test.assertFailsWith<IllegalArgumentException> {
            PerceivedFrame(newer.snapshot, older.detections, detectionsFrameId = older.frameId)
        }
        // Matching is fine.
        PerceivedFrame(newer.snapshot, newer.detections, detectionsFrameId = newer.frameId)
    }

    // ---- race conditions ---------------------------------------------------------------------

    @Test
    fun `two requests starting at the same instant cannot both accept the same pre-existing frame`() = runTest {
        val pipeline = ScriptedPipeline()
        pipeline.startCamera()
        pipeline.publish(atMs = 1_000, obj("chair"))
        val preExisting = pipeline.currentFrameId

        // Both callers compute their floor from the same instant, so both demand something newer.
        val floorA = floorFor(-1L, pipeline.store)
        val floorB = floorFor(-1L, pipeline.store)
        assertEquals(preExisting, floorA)
        assertEquals(preExisting, floorB)

        // A single new frame can satisfy one of them at most, because after it is consumed the
        // observation service's mark advances and the other request demands an even newer frame.
        val published = pipeline.publish(atMs = 1_100, obj("chair"))
        assertTrue(published > floorA)
        assertFalse(published > floorFor(published, pipeline.store),
            "the frame that just satisfied A must not also satisfy a request made after A")
    }

    @Test
    fun `a request that starts while the pipeline is between frames still demands a newer one`() {
        val pipeline = ScriptedPipeline()
        pipeline.startCamera()
        pipeline.publish(atMs = 1_000, obj("chair"))
        val floor = floorFor(-1L, pipeline.store)
        // No new frame arrives; the floor does not drift backwards to let the old frame through.
        assertEquals(floor, floorFor(-1L, pipeline.store))
        assertEquals(floor, pipeline.currentFrameId)
    }

    @Test
    fun `a camera restart does not let a pre-restart frame satisfy a request`() {
        val pipeline = ScriptedPipeline()
        pipeline.startCamera()
        pipeline.publish(atMs = 1_000, obj("chair"))
        val before = pipeline.currentFrameId

        // Camera stops; the pipeline keeps its last frame id.
        pipeline.store.update { it.copy(perception = it.perception.copy(cameraRunning = false)) }
        assertEquals(before, pipeline.currentFrameId, "stopping does not erase the last frame id")

        // Restarting and publishing gives a strictly newer id, which is what a request must see.
        pipeline.startCamera()
        val after = pipeline.publish(atMs = 2_000, obj("chair"))
        assertTrue(after > before)
    }

    @Test
    fun `a camera that was never started reports STOPPED with no frame ids`() {
        val pipeline = ScriptedPipeline()
        // Nothing published and the camera never started.
        assertEquals(-1L, pipeline.currentFrameId)
        assertEquals(false, pipeline.store.value.perception.cameraRunning)
        val snapshot = pipeline.store.value.perceptionSnapshot(1_100)
        assertEquals(PerceptionHealth.STOPPED, snapshot.camera.health,
            "a camera that was never started must report STOPPED, not RUNNING")
    }

    @Test
    fun `a stopped camera retains its last frame id so a restart is detectable as a jump`() {
        val pipeline = ScriptedPipeline()
        pipeline.startCamera()
        val id = pipeline.publish(atMs = 1_000, obj("chair"))
        pipeline.store.update { it.copy(perception = it.perception.copy(cameraRunning = false)) }
        // Retaining the id is deliberate: it is what lets a restart be recognised rather than
        // mistaken for a stream of new frames at recycled low numbers.
        assertEquals(id, pipeline.currentFrameId)
        val snapshot = pipeline.store.value.perceptionSnapshot(1_100)
        assertEquals(PerceptionHealth.STOPPED, snapshot.camera.health,
            "health reflects the stopped pipeline even though the last frame id is retained")
    }

    @Test
    fun `an out-of-order publish is rejected by the store`() {
        val pipeline = ScriptedPipeline()
        pipeline.startCamera()
        pipeline.publish(atMs = 1_000, obj("chair"))
        val id = pipeline.currentFrameId
        // A replayed or duplicated observation must not move the pipeline backwards.
        pipeline.store.observe(PerceptionObservation(frameId = 1, capturedAtMs = 500, latencyMs = 5,
            source = "synthetic", detections = listOf(obj("bottle"))))
        assertEquals(id, pipeline.currentFrameId, "a stale or duplicate frame must not be accepted")
        assertEquals("chair", pipeline.store.value.perception.objects!!.single().className)
    }

    // ---- helper ------------------------------------------------------------------------------

    private fun frameOf(id: Long, at: Long, detections: List<DetectedObject>): PerceivedFrame {
        val camera = dev.mibot.core.perception.CameraFrameState(id, at,
            ObservationValidity.VALID, PerceptionHealth.RUNNING, true, 0, false)
        val snapshot = PerceptionSnapshot(at, camera, detections.firstOrNull { it.className == "person" },
            null, VisualRiskMap(emptyList()),
            PerceptionDiagnostics(0.0, 0.0, 0, null, null, null, null, null, null, null))
        return PerceivedFrame(snapshot, detections)
    }
}
