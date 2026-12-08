package dev.mibot.core.vision

import dev.mibot.core.perception.perceptionSnapshot
import dev.mibot.core.state.WorldState

/**
 * Derives visual facts from the **live camera pipeline** rather than from the observation service's
 * last explicit look.
 *
 * ## Why this exists
 *
 * `ObservationService.latestFacts()` only has something to return after an explicit observation has
 * run. That means the very first visual question of a session — "你现在看到了什么？" — would be
 * answered with "I have not looked", even though the camera pipeline has been publishing frames the
 * whole time. The user has to know to say "look" first, which is not how anyone talks to a robot.
 *
 * ## What it does NOT do
 *
 *  - It does **not** open a camera session. It reads the snapshot the already-running pipeline has
 *    published, exactly like the perception UI does.
 *  - It does **not** run inference. No model is invoked here; it only reshapes facts the detector
 *    already produced.
 *  - It does **not** force a new frame. If the pipeline is between frames, the previous facts are
 *    still described — with their true age, so the model can judge whether to trust them.
 *
 * ## Freshness is preserved, never invented
 *
 * The facts carry the pipeline's own capture timestamp, and [buildFromWorld] stamps a validity window
 * from it. A frame that is already stale yields STALE facts, which the model is told about. Reading
 * the live pipeline must never make old information look new.
 */
class LiveVisualFacts(
    /** How long a frame stays usable. Defaults to the pipeline's own staleness horizon. */
    private val validForMs: Long = dev.mibot.core.behavior.LivingReducer.FRAME_STALE_MS,
) {
    private var previous: VisualSceneFacts? = null

    /**
     * Build facts from the current world state.
     *
     * @param world the live state; its `perception.objects` is the detector's real output for the
     *   newest frame, which is why it is preferred over the snapshot's primary-person-only view.
     * @param nowMs monotonic now, used to classify freshness and to derive motion age.
     * @param source provenance label; callers must pass REPLAY_FIXTURE for recorded input.
     */
    fun buildFromWorld(
        world: WorldState,
        nowMs: Long,
        source: VisualFactSource = VisualFactSource.LIVE_CAMERA,
    ): VisualSceneFacts {
        val snapshot = world.perceptionSnapshot(nowMs)
        val detections = world.perception.objects.orEmpty()
        val facts = buildVisualFacts(snapshot, nowMs, source, previous, detections)
        // Remember the freshest observed set so the next call can derive image-space motion. A
        // degraded read must not overwrite a good baseline with an empty one, or motion would
        // silently reset to "no movement" every time the camera hiccuped.
        if (facts.observed) previous = facts
        return facts
    }

    /** Forget the motion baseline. Used when the pipeline restarts or the camera is toggled. */
    fun reset() {
        previous = null
    }

    /** The facts most recently derived, for diagnostics. */
    fun lastFacts(): VisualSceneFacts? = previous
}
