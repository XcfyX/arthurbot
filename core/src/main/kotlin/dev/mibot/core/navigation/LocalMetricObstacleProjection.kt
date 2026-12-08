package dev.mibot.core.navigation

import dev.mibot.core.vision.MetricDistance
import dev.mibot.core.vision.DistanceSource
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/**
 * Converts a genuinely measured obstacle position into the same odometry frame
 * used by RollingLocalGrid. It does not estimate depth or authorize motion.
 *
 * Calibration verification is intentionally separate from the fact that a
 * MetricDistance happens to contain metres: entering a mount angle is not
 * verification against measured real-world distances.
 */
data class LocalRobotPose(
    val xM: Double,
    val yM: Double,
    val headingRad: Double,
    val timestampMs: Long,
    val epoch: String,
)

data class LocalCameraMount(
    val forwardM: Double,
    val leftM: Double,
    val yawRad: Double = 0.0,
)

/**
 * Bearing is measured from the camera optical axis in the horizontal plane,
 * positive left. All coordinates are in metres in the active ESP odom epoch.
 *
 * [calibrationVerified] must come from actual installed-camera calibration,
 * not simply from having saved a camera height/pitch or seeing a 2D box.
 */
data class LocalMetricObstacle(
    val distance: MetricDistance,
    val bearingRad: Double,
    val obstacleRadiusM: Double,
    val isDynamic: Boolean,
    val calibrationVerified: Boolean,
)

data class ProjectedLocalObstacle(
    val xM: Double,
    val yM: Double,
    val occupiedRadiusM: Double,
    val occupiedCells: Int,
)

object LocalMetricObstacleProjection {
    /** Continuous in-place sweep, including camera offset and range uncertainty. */
    /**
     * Would rotating in place hit this obstacle?
     *
     * The comparison is against [footprintRadiusM] alone, not footprint plus
     * obstacleRadiusM. [LocalMetricObstacle.distance] is the range to the **visible
     * surface** — the ground-contact point of a detection, or the inferred contact point of
     * a floor occlusion — so the object's own radius is already accounted for by how near
     * that surface reads. Adding obstacleRadiusM on top inflated the bar by 0.12 m: a robot
     * whose body sweeps 0.1614 m refused to turn near anything inside 0.2814 m, and on
     * device that surfaced as "车身旋转范围内有障碍，保持停止" while the obstruction sat
     * outside the real sweep. Range uncertainty is still respected through the
     * clamped [along] projection below.
     */
    fun overlapsRotation(mount: LocalCameraMount, obstacle: LocalMetricObstacle,
        footprintRadiusM: Double): Boolean {
        if (!obstacle.calibrationVerified || !listOf(mount.forwardM, mount.leftM,
                mount.yawRad, obstacle.bearingRad, obstacle.obstacleRadiusM, footprintRadiusM)
                .all { it.isFinite() } || footprintRadiusM <= 0.0 || obstacle.obstacleRadiusM < 0.0)
            return true
        val angle = mount.yawRad + obstacle.bearingRad
        val dx = cos(angle)
        val dy = sin(angle)
        val along = (-(mount.forwardM * dx + mount.leftM * dy))
            .coerceIn(obstacle.distance.minMeters, obstacle.distance.maxMeters)
        return hypot(mount.forwardM + along * dx, mount.leftM + along * dy) <= footprintRadiusM
    }

    private const val MAX_POSE_SKEW_MS = 150L
    private const val MAX_OBSERVATION_AGE_MS = 1_200L
    /**
     * Must outlive the depth refresh interval or every BLOCKED cell clears between two
     * perfectly consistent detections and the map flickers. The producer refreshes at
     * roughly 700 ms, so this keeps several refresh cycles of evidence while still
     * expiring an obstacle that is no longer seen.
     */
    private const val EVIDENCE_TTL_MS = 2_400L

    /**
     * Explicit obstacle evidence only. No ray in this version paints FREE:
     * a depth pixel does not prove that a ground corridor is free of low items.
     *
     * A stale timestamp, changed odometry epoch, unverified camera calibration,
     * implausible depth or out-of-window hit yields null without mutating the map.
     */
    fun recordBlocked(
        grid: RollingLocalGrid,
        pose: LocalRobotPose,
        mount: LocalCameraMount,
        obstacle: LocalMetricObstacle,
        nowMs: Long,
        maxPoseSkewMs: Long = MAX_POSE_SKEW_MS,
    ): ProjectedLocalObstacle? {
        val range = obstacle.distance
        if (!obstacle.calibrationVerified || pose.epoch.isBlank() ||
            grid.epoch != pose.epoch || nowMs < 0L || pose.timestampMs < 0L ||
            range.timestampMs > nowMs || nowMs - range.timestampMs > MAX_OBSERVATION_AGE_MS ||
            abs(range.timestampMs - pose.timestampMs) > maxPoseSkewMs) return null
        if (!listOf(pose.xM, pose.yM, pose.headingRad, mount.forwardM,
                mount.leftM, mount.yawRad, obstacle.bearingRad, obstacle.obstacleRadiusM)
                .all { it.isFinite() }) return null
        if (abs(pose.headingRad) > 1000 * PI || abs(mount.yawRad) > PI ||
            abs(obstacle.bearingRad) > PI / 2) return null
        if (mount.forwardM !in -2.0..2.0 || mount.leftM !in -2.0..2.0 ||
            obstacle.obstacleRadiusM !in 0.05..0.70) return null
        if (range.meters !in 0.1..5.0 || range.minMeters <= 0.0 ||
            range.confidence < 0.45 ||
            range.uncertaintyMeters > range.meters * 0.35 ||
            range.uncertaintyMeters > 0.55) return null

        val heading = pose.headingRad
        val originX = pose.xM + mount.forwardM * cos(heading) - mount.leftM * sin(heading)
        val originY = pose.yM + mount.forwardM * sin(heading) + mount.leftM * cos(heading)
        val rayAngle = heading + mount.yawRad + obstacle.bearingRad
        val hitX = originX + range.meters * cos(rayAngle)
        val hitY = originY + range.meters * sin(rayAngle)
        // Floor-occlusion range uncertainty is along the camera ray, not sideways.
        // Its 0.06-rad bearing bins give lateral uncertainty independently.
        // Box-centre detections retain circular bounds (object width is unknown).
        val extent = obstacle.obstacleRadiusM + range.uncertaintyMeters
        val lateralExtent = if (range.source == DistanceSource.MONOCULAR_FLOOR_OCCLUSION)
            obstacle.obstacleRadiusM + range.meters * .06
        else extent
        // If a projection is outside the active 4 m window, don't report a hit.
        if (!hitX.isFinite() || !hitY.isFinite() ||
            !grid.insideWindow(hitX, hitY)) return null

        val evidence = LocalGridEvidence(
            state = LocalCellState.BLOCKED,
            source = PassabilitySource.DEPTH,
            observedAtMs = range.timestampMs,
            validUntilMs = range.timestampMs + EVIDENCE_TTL_MS,
            confidence = range.confidence,
        )
        val radiusCells = ceil(extent / grid.cellSizeM).toInt()
        var written = 0
        for (dx in -radiusCells..radiusCells) {
            for (dy in -radiusCells..radiusCells) {
                // Sample at tile centres in a bounded circle around the obstacle.
                val xx = hitX + dx * grid.cellSizeM
                val yy = hitY + dy * grid.cellSizeM
                val along = dx * grid.cellSizeM * cos(rayAngle) +
                    dy * grid.cellSizeM * sin(rayAngle)
                val across = -dx * grid.cellSizeM * sin(rayAngle) +
                    dy * grid.cellSizeM * cos(rayAngle)
                if (along * along / (extent * extent) +
                    across * across / (lateralExtent * lateralExtent) > 1.0) continue
                if (grid.observe(xx, yy, pose.epoch,
                        if (obstacle.isDynamic) LocalGridLayer.DYNAMIC else LocalGridLayer.STATIC,
                        evidence)) written++
            }
        }
        return if (written > 0) ProjectedLocalObstacle(hitX, hitY, extent, written) else null
    }
}
