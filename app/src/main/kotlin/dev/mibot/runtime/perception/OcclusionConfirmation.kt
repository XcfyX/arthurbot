package dev.mibot.runtime.perception

import dev.mibot.core.state.Pose
import dev.mibot.core.vision.GroundOcclusionHit
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin

/**
 * Two-frame confirmation for floor-occlusion hits, bounded by time and (when known) robot pose.
 *
 * A bearing/range match across two frames is only meaningful when both frames describe the same
 * viewpoint. After the robot moved or turned, a real obstacle legitimately changes bearing; matching
 * it against the old frame drops it, while an old hit can still "confirm" a ghost at the old bearing.
 * The previous implementation had no such bound at all. This keeps only the last *valid* scan as the
 * anchor, and resets it when:
 *  - the frames are more than [maxGapMs] apart (stale evidence must not become an obstacle);
 *  - both poses are valid and the robot translated more than [maxTranslationM] or turned more than
 *    [maxHeadingRad].
 *
 * An unknown/invalid pose falls back to the time bound alone: the chassis may be stationary, but with
 * no pose claim there is nothing to compare. Worker-thread only; callers must serialise access.
 */
internal class OcclusionConfirmation(
    private val maxGapMs: Long = 2_200L,
    private val maxTranslationM: Double = .10,
    private val maxHeadingRad: Double = .08,
) {
    private var previous: List<GroundOcclusionHit> = emptyList()
    private var previousAtMs: Long? = null
    private var previousPose: Pose? = null

    @Synchronized
    fun confirm(
        current: List<GroundOcclusionHit>,
        scanValid: Boolean,
        capturedAtMs: Long,
        pose: Pose,
    ): List<GroundOcclusionHit> {
        // A rejected scan proves nothing about the obstacle being gone, so it must not replace the
        // anchor the next valid frame is compared against.
        if (!scanValid) return emptyList()
        val prior = previous
        val priorAt = previousAtMs
        val stale = priorAt == null || capturedAtMs !in priorAt..(priorAt + maxGapMs)
        val moved = !sameViewpoint(previousPose, pose)
        if (prior.isEmpty() || stale || moved) {
            previous = current
            previousAtMs = capturedAtMs
            previousPose = pose
            return emptyList()
        }
        val confirmed = current.mapNotNull { now ->
            val match = prior.firstOrNull {
                abs(it.bearingRad - now.bearingRad) <= .06 &&
                    abs(it.rangeM - now.rangeM) <= .30 + .15 * now.rangeM
            } ?: return@mapNotNull null
            now.copy(rangeM = .6 * now.rangeM + .4 * match.rangeM)
        }
        previous = current
        previousAtMs = capturedAtMs
        previousPose = pose
        return confirmed
    }

    @Synchronized
    fun reset() {
        previous = emptyList()
        previousAtMs = null
        previousPose = null
    }

    private fun sameViewpoint(before: Pose?, now: Pose): Boolean {
        if (before == null || !before.valid || !now.valid) return true
        if (abs(now.xM - before.xM) > maxTranslationM) return false
        if (abs(now.yM - before.yM) > maxTranslationM) return false
        val delta = atan2(sin(now.headingRad - before.headingRad), cos(now.headingRad - before.headingRad))
        return abs(delta) <= maxHeadingRad
    }
}
