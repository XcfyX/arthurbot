package dev.mibot.runtime.perception

import dev.mibot.core.perception.CameraFrameState
import dev.mibot.core.perception.ObservationValidity
import dev.mibot.core.perception.PerceptionDiagnostics
import dev.mibot.core.perception.PerceptionHealth
import dev.mibot.core.perception.PerceptionSnapshot
import dev.mibot.core.perception.VisualRiskMap
import dev.mibot.core.perception.VisualRiskState
import dev.mibot.core.perception.VisualZoneRisk
import dev.mibot.core.perception.perceptionSnapshot
import dev.mibot.core.state.WorldState
import dev.mibot.core.state.WorldStateStore
import dev.mibot.core.vision.FrameSource
import dev.mibot.core.vision.PerceivedFrame
import dev.mibot.core.vision.VisionClock
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout

/**
 * Android-side [FrameSource]: waits for the perception pipeline to publish a frame strictly newer
 * than [minFrameId], and returns it together with the frame's full detection list.
 *
 * Design notes that matter for correctness:
 *
 *  - **No new camera session.** This observes the already-running [AndroidPerception] through
 *    `WorldStateStore`, so an active observation request can never open a second camera client and
 *    fight the live pipeline for the device.
 *  - **A cached frame can never satisfy a request.** The await is keyed on `frameId` being greater
 *    than the caller's high-water mark, so "look now" cannot silently return the frame the model
 *    already reasoned about.
 *  - **A stale frame is returned as-is, not upgraded.** If the pipeline is publishing stale or
 *    unhealthy state, this returns that state and lets `ObservationService` classify it as
 *    UNAVAILABLE. It never fabricates a VALID frame.
 *  - **The full detection list is carried through.** `PerceptionSnapshot` only exposes the primary
 *    person, so the raw `PerceptionInfo.objects` list is attached here for the fact builder.
 *
 * [requestBoost] is an optional hook the host can wire to a perception-pipeline boost (for example
 * temporarily shortening the analysis interval). It is a hint, not a requirement: when absent, the
 * request simply waits for the next scheduled frame.
 */
class AndroidFrameSource(
    private val world: WorldStateStore,
    private val clock: VisionClock,
    private val defaultTimeoutMs: Long = 3_000,
    private val requestBoost: (suspend () -> Unit)? = null,
    /**
     * Read live, not captured at construction: the app can move between foreground and background
     * while the ViewModel lives, and observation is only permitted in the foreground.
     */
    private val foreground: () -> Boolean = { true },
) : FrameSource {

    /**
     * Wait for a frame strictly newer than **the request moment**.
     *
     * ## Why the caller's `minFrameId` alone is not enough
     *
     * The observation service passes its own high-water mark, which is `-1` before the first
     * observation of a session. `frameId > -1` is satisfied by *any* frame, including one the
     * pipeline published before the request arrived — so the first "look now" could be answered with
     * a frame the model had already reasoned about. The floor is therefore raised to whatever frame
     * exists at the instant the request starts: a frame that predates the request is not a new
     * observation, regardless of what the caller asked for.
     *
     * ## Why the state is read once
     *
     * The frame is built from the *same* [WorldState] value that satisfied the predicate. Re-reading
     * `store.value` afterwards could pick up a newer frame, which would splice a fresh timestamp and
     * camera health onto a stale detection list — the observation would then look newer than its own
     * contents. `WorldStateStore.observe` publishes frame id, detections and timestamp in a single
     * `copy`, so one value is a coherent frame.
     */
    override suspend fun awaitFreshSnapshot(minFrameId: Long): PerceivedFrame? {
        // Never serve a frame while backgrounded: the pipeline is stopped then, so anything returned
        // would be from a previous lifecycle and must not be presented as a current observation.
        if (!foreground()) return null
        requestBoost?.let { runCatching { it() } }

        // The baseline is the higher of the caller's mark and the frame that exists right now.
        val floor = maxOf(minFrameId, world.value.perception.frameId)

        return try {
            val state = withTimeout(defaultTimeoutMs) {
                // A frame is usable only once it is newer than the floor AND carries a capture time.
                world.state.first { it.perception.frameId > floor && it.perception.lastFrameAtMs != null }
            }
            frameFromState(state)
        } catch (e: TimeoutCancellationException) {
            // Report the current state so the caller can classify the failure honestly instead of
            // losing the reason. The observation service re-checks the frame id against its own
            // baseline, so a stale frame returned here is rejected rather than accepted as fresh.
            frameFromState(world.value)
        }
    }

    /**
     * Build a frame from one coherent world state.
     *
     * `WorldStateStore.observe` writes the frame id, the detection list and the capture timestamp in
     * a single `copy`, so a single state value is one frame's worth of data. Passing the state in
     * (rather than re-reading the store) is what makes cross-frame splicing impossible.
     */
    private fun frameFromState(state: WorldState): PerceivedFrame {
        val now = clock.nowMs()
        val snapshot = state.perceptionSnapshot(now)
        val detections = state.perception.objects.orEmpty()
        return PerceivedFrame(snapshot, detections)
    }
}

/** Builds a synthetic frame for tests and replay fixtures. Never used by production paths. */
object SyntheticFrames {
    fun frame(frameId: Long, capturedAtMs: Long, detections: List<dev.mibot.core.state.DetectedObject>,
        healthy: Boolean = true, mirrored: Boolean = false,
        risk: VisualRiskMap = VisualRiskMap(emptyList())): PerceivedFrame {
        val camera = CameraFrameState(
            frameId = frameId,
            timestampMs = capturedAtMs,
            validity = if (healthy) ObservationValidity.VALID else ObservationValidity.UNKNOWN,
            health = if (healthy) PerceptionHealth.RUNNING else PerceptionHealth.UNAVAILABLE,
            frontCamera = true, rotationDegrees = 0, mirrored = mirrored)
        val snapshot = PerceptionSnapshot(capturedAtMs, camera,
            detections.firstOrNull { it.className == "person" }, null, risk,
            PerceptionDiagnostics(0.0, 0.0, 0, null, null, null, null, null, null, null))
        return PerceivedFrame(snapshot, detections)
    }

    fun zoneRisk(direction: dev.mibot.core.state.Direction, state: VisualRiskState, score: Double?, at: Long) =
        VisualZoneRisk(direction, score, state, .9, at)
}
