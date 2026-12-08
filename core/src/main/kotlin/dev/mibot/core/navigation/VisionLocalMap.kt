package dev.mibot.core.navigation

import dev.mibot.core.vision.FloorRayEvidence
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.hypot
import kotlin.math.atan2

/** A time-stamped metric camera observation ready to align with ESP odometry. */
data class LocalVisualObservation(
    val capturedAtMs: Long,
    val epoch: String,
    val cameraFrontFacing: Boolean,
    val calibrationVerified: Boolean,
    val floorRays: List<FloorRayEvidence>,
    val obstacles: List<LocalMetricObstacle>,
)

/**
 * Bounded fusion: observed floor must be geometrically consistent in TWO fresh
 * frames before producing FREE cells. Explicit measured obstacles produce BLOCKED.
 * No monocular heuristic can override stale odometry or a changed ESP pose epoch.
 */
class VisionLocalMap(
    private val grid: RollingLocalGrid = RollingLocalGrid(),
    private val bodyRadiusM: Double = .20,
) {
    init { require(bodyRadiusM.isFinite() && bodyRadiusM in .10..0.55) }
    // Retain the first usable anchor until another observation is at least 300ms
    // later. Replacing it on every 100–200ms CameraX frame prevents high-FPS
    // streams from ever confirming FREE space.
    private var previous: LocalVisualObservation? = null
    private var previousPose: LocalRobotPose? = null
    private var seenAtMs = -1L
    val map: RollingLocalGrid get() = grid
    var lastFreeCount: Int = 0
        private set
    var lastBlockedCount: Int = 0
        private set

    /**
     * @param maxPairSkewMs how far the camera frame and the odometry sample may differ.
     *   150 ms suits a moving robot: the pose must describe where it was when the frame
     *   was captured. A stationary mapping session can accept a wider pair, otherwise a
     *   5 Hz odometry stream and a ~1.4 Hz depth stream almost never align and the map
     *   never fills in.
     */
    fun accept(
        frame: LocalVisualObservation,
        pose: LocalRobotPose,
        camera: LocalCameraMount,
        maxPairSkewMs: Long = 150L,
        /**
         * Obstacles nearer than this are observed but not written to the grid.
         *
         * Close-range floor gives MiDaS almost nothing to work with — specular sheen and
         * low texture read as surface — and projecting those readings blankets the grid
         * around the robot with phantom BLOCKED cells (measured: 138 -> 200 blocked cells,
         * free cells 13). Planning needs a clean map; safety at 0.3 m is the job of the
         * imminent-obstacle STOP, which reads the raw obstacle list instead.
         */
        minMapRangeM: Double = 0.0,
    ): Boolean {
        if (!frame.cameraFrontFacing || !frame.calibrationVerified ||
            pose.epoch != frame.epoch || frame.capturedAtMs <= seenAtMs ||
            abs(pose.timestampMs - frame.capturedAtMs) > maxPairSkewMs ||
            !grid.updatePose(pose.xM, pose.yM, pose.epoch)) return false
        val before = previous
        val beforePose = previousPose
        val elapsed = before?.takeIf { it.epoch == frame.epoch }
            ?.let { frame.capturedAtMs - it.capturedAtMs }
        // An old/other-epoch anchor is not evidence. Keep a recent anchor
        // through intervening sub-300ms frames; advance after a comparison.
        if (elapsed == null || elapsed !in 0..2500 || elapsed >= 300) {
            previous = frame
            previousPose = pose
        }
        seenAtMs = frame.capturedAtMs
        lastFreeCount = 0
        lastBlockedCount = 0

        // Measured obstacles are written before any FREE claim. RollingLocalGrid keeps only the
        // newest evidence per cell and rejects an older timestamp, so a range sample stamped even
        // slightly before this frame would be silently dropped once the 60 s floor FREE evidence
        // is in place. No FREE write below may erase a live blocker.
        for (obstacle in frame.obstacles) {
            // Very near readings are kept for the imminent-obstacle STOP but not trusted
            // enough to become permanent map geometry.
            if (obstacle.distance.meters < minMapRangeM) continue
            val result = LocalMetricObstacleProjection.recordBlocked(
                grid, pose, camera, obstacle, frame.capturedAtMs, maxPairSkewMs)
            if (result != null) lastBlockedCount += result.occupiedCells
        }

        // Body physically occupies its standing footprint. The area outside
        // that footprint is still UNKNOWN until the floor is actually seen.
        val body = LocalGridEvidence(LocalCellState.FREE, PassabilitySource.ODOMETRY,
            frame.capturedAtMs, frame.capturedAtMs + 900L, .65)
        val radiusCells = ceil(bodyRadiusM / grid.cellSizeM).toInt()
        for (x in -radiusCells..radiusCells) for (y in -radiusCells..radiusCells) {
            if (x * x + y * y > radiusCells * radiusCells) continue
            val wx = pose.xM + x * grid.cellSizeM
            val wy = pose.yM + y * grid.cellSizeM
            // A currently detected obstacle takes precedence over the body's
            // assumed standing footprint; do not overwrite a live blocker.
            if (grid.sample(wx, wy, frame.capturedAtMs, pose.epoch).state != LocalCellState.BLOCKED &&
                grid.observe(wx, wy, pose.epoch, LocalGridLayer.STATIC, body))
                lastFreeCount++
        }
        if (before != null && beforePose != null && elapsed != null && elapsed in 300..2500 &&
            hypot(pose.xM - beforePose.xM, pose.yM - beforePose.yM) <= .03 &&
            abs(atan2(sin(pose.headingRad - beforePose.headingRad),
                cos(pose.headingRad - beforePose.headingRad))) <= PI / 60) {
            val evidence = LocalGridEvidence(LocalCellState.FREE, PassabilitySource.DEPTH,
                // Overlapping stationary views plus BLE uploads take up to a minute.
                // Keep static floor through that scan; a fresh measured blocker still
                // outranks this FREE claim, and every short step requires a fresh
                // camera observation.
                frame.capturedAtMs, frame.capturedAtMs + 60_000L, .60)
            for (ray in frame.floorRays) {
                if (!listOf(ray.bearingRad, ray.nearestM, ray.farthestM, ray.confidence,
                        ray.originLeftM).all { it.isFinite() } || ray.nearestM <= 0.0 ||
                    ray.farthestM < ray.nearestM) continue
                val prior = before.floorRays.firstOrNull { old ->
                    abs(old.bearingRad - ray.bearingRad) < .025 &&
                        abs(old.originLeftM - ray.originLeftM) <= .02 &&
                        abs(old.farthestM - ray.farthestM) <= .25 &&
                        abs(old.nearestM - ray.nearestM) <= .18
                } ?: continue
                if (ray.confidence < .5 || prior.confidence < .5) continue
                val dir = pose.headingRad + camera.yawRad + ray.bearingRad
                val camX = pose.xM + camera.forwardM * cos(pose.headingRad) -
                    camera.leftM * sin(pose.headingRad) -
                    ray.originLeftM * sin(pose.headingRad + camera.yawRad)
                val camY = pose.yM + camera.forwardM * sin(pose.headingRad) +
                    camera.leftM * cos(pose.headingRad) +
                    ray.originLeftM * cos(pose.headingRad + camera.yawRad)
                var distance = maxOf(.10, ray.nearestM, prior.nearestM)
                val last = minOf(ray.farthestM, prior.farthestM, 1.0)
                while (distance <= last) {
                    val px = camX + distance * cos(dir)
                    val py = camY + distance * sin(dir)
                    // A fresh measured blocker always outranks floor FREE, even when its range
                    // sample timestamp is a few hundred ms older than this frame: an obstacle
                    // must never be silently replaced by long-lived floor evidence.
                    if (grid.sample(px, py, frame.capturedAtMs, pose.epoch).state !=
                        LocalCellState.BLOCKED &&
                        grid.observe(px, py, pose.epoch, LocalGridLayer.STATIC, evidence))
                        lastFreeCount++
                    distance += grid.cellSizeM / 2
                }
            }
        }
        return true
    }

    fun clear() {
        previous = null
        previousPose = null
        seenAtMs = -1L
        lastFreeCount = 0
        lastBlockedCount = 0
        // The first next pose will set a fresh epoch and discard old evidence.
        grid.updatePose(0.0, 0.0, "VISION_MAP_CLEARED_" + System.nanoTime())
    }
}
