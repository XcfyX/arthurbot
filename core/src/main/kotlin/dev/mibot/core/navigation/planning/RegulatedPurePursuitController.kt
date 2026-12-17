package dev.mibot.core.navigation.planning

import dev.mibot.core.navigation.mapping.Pose2D
import dev.mibot.core.navigation.mapping.PoseMath
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.sin

/**
 * Tuning for [RegulatedPurePursuitController] (modeled on Nav2 Regulated Pure Pursuit,
 * Apache-2.0, tailored for ArthurBot's 20x15 cm 4WD differential-drive chassis).
 */
data class RegulatedPurePursuitConfig(
    /** Cruise linear speed in open aisles (m/s). */
    val desiredLinearVelMps: Double = 0.24,
    /** Minimum linear speed when regulated in tight curves or narrow gaps (m/s). */
    val minLinearVelMps: Double = 0.07,
    /** Maximum angular velocity (rad/s). */
    val maxAngularVelRadPs: Double = 1.35,
    /** Velocity-scaled lookahead gain (seconds). */
    val lookaheadTimeS: Double = 0.85,
    val minLookaheadDistM: Double = 0.18,
    val maxLookaheadDistM: Double = 0.55,
    /** Rotate in place first when heading error to lookahead exceeds this (rad). */
    val rotateToHeadingMinAngleRad: Double = Math.toRadians(38.0),
    /** Turning radius below which curvature velocity regulation activates (m). */
    val regulatedMinRadiusM: Double = 0.45,
    /** Distance from nearest obstacle below which cost-regulated slowdown activates (m). */
    val costScalingDistM: Double = 0.24,
    /** Minimum obstacle clearance ratio for speed scaling floor (0..1). */
    val minCostSpeedRatio: Double = 0.35,
    /** Distance to final goal where approach deceleration begins (m). */
    val approachScalingDistM: Double = 0.35,
    /** Position arrival tolerance (m). */
    val goalToleranceM: Double = 0.08,
    /** Optional final heading arrival tolerance (rad). */
    val yawToleranceRad: Double = Math.toRadians(8.0),
    /** Acceleration limits for smooth differential-drive motion. */
    val maxLinearAccelMps2: Double = 0.45,
    val maxAngularAccelRadPs2: Double = 2.5,
)

enum class PursuitPhase {
    TRACKING,
    ROTATE_TO_PATH,
    ALIGN_FINAL_YAW,
    ARRIVED,
    STOPPED_UNSAFE,
}

data class VelocityCommand2D(
    val vxMps: Double,
    val wzRadPs: Double,
    val phase: PursuitPhase,
    val lookaheadPoint: WorldPoint? = null,
    val distanceToGoalM: Double = 0.0,
    val curvature: Double = 0.0,
)

/**
 * Continuous differential-drive path tracker implementing Nav2 Regulated Pure Pursuit
 * (Apache-2.0): lookahead interpolation, rotate-to-heading, curvature regulation,
 * obstacle-proximity cost scaling, approach deceleration, and acceleration smoothing.
 *
 * Replaces discrete Stop-and-Go TURN/MOVE chunks with smooth continuous `vx`/`wz`
 * control while respecting the firmware's 250 ms motion lease safety boundary.
 */
class RegulatedPurePursuitController(
    private val config: RegulatedPurePursuitConfig = RegulatedPurePursuitConfig(),
) {
    private var lastVx = 0.0
    private var lastWz = 0.0

    fun reset() {
        lastVx = 0.0
        lastWz = 0.0
    }

    /**
     * Computes one continuous `(vx, wz)` control step.
     *
     * @param pose current robot pose in map frame
     * @param path ordered global waypoints in map frame
     * @param dtSec elapsed time since previous control tick (e.g. 0.05..0.15 s)
     * @param minObstacleClearanceM closest obstacle distance from local costmap / LiDAR (null = open)
     * @param targetYawRad optional desired final heading at goal
     */
    fun computeCommand(
        pose: Pose2D,
        path: List<PlannedWaypoint>,
        dtSec: Double = 0.10,
        minObstacleClearanceM: Double? = null,
        targetYawRad: Double? = null,
    ): VelocityCommand2D {
        if (!pose.isFinite || path.isEmpty() || !dtSec.isFinite() || dtSec <= 0.0) {
            reset()
            return VelocityCommand2D(0.0, 0.0, PursuitPhase.STOPPED_UNSAFE)
        }

        val goal = path.last()
        val distToGoal = hypot(goal.xM - pose.xM, goal.yM - pose.yM)

        // 1. Check goal arrival & optional final yaw alignment
        if (distToGoal <= config.goalToleranceM) {
            if (targetYawRad != null && targetYawRad.isFinite()) {
                val yawErr = PoseMath.angleDelta(pose.yawRad, targetYawRad)
                if (abs(yawErr) > config.yawToleranceRad) {
                    val rawWz = (yawErr * 1.8).coerceIn(-config.maxAngularVelRadPs, config.maxAngularVelRadPs)
                    val smoothWz = rateLimit(lastWz, rawWz, config.maxAngularAccelRadPs2 * dtSec)
                    val smoothVx = rateLimit(lastVx, 0.0, config.maxLinearAccelMps2 * dtSec)
                    lastVx = smoothVx
                    lastWz = smoothWz
                    return VelocityCommand2D(
                        vxMps = smoothVx,
                        wzRadPs = smoothWz,
                        phase = PursuitPhase.ALIGN_FINAL_YAW,
                        lookaheadPoint = WorldPoint(goal.xM, goal.yM),
                        distanceToGoalM = distToGoal,
                    )
                }
            }
            reset()
            return VelocityCommand2D(
                vxMps = 0.0,
                wzRadPs = 0.0,
                phase = PursuitPhase.ARRIVED,
                lookaheadPoint = WorldPoint(goal.xM, goal.yM),
                distanceToGoalM = distToGoal,
            )
        }

        // 2. Velocity-scaled lookahead distance + interpolated lookahead point
        val lookaheadDist = (abs(lastVx) * config.lookaheadTimeS)
            .coerceIn(config.minLookaheadDistM, config.maxLookaheadDistM)
        val lookahead = findLookaheadPoint(pose, path, lookaheadDist)

        // Transform lookahead into robot base_link frame (X forward, Y left)
        val dx = lookahead.xM - pose.xM
        val dy = lookahead.yM - pose.yM
        val c = cos(pose.yawRad)
        val s = sin(pose.yawRad)
        val localX = c * dx + s * dy
        val localY = -s * dx + c * dy
        val ldSq = localX * localX + localY * localY
        val headingToLookahead = atan2(localY, localX)

        // 3. Rotate-to-heading when lookahead is behind or sharply off-axis
        if (abs(headingToLookahead) >= config.rotateToHeadingMinAngleRad) {
            val rawWz = (headingToLookahead * 1.8)
                .coerceIn(-config.maxAngularVelRadPs, config.maxAngularVelRadPs)
            val smoothVx = rateLimit(lastVx, 0.0, config.maxLinearAccelMps2 * dtSec)
            val smoothWz = rateLimit(lastWz, rawWz, config.maxAngularAccelRadPs2 * dtSec)
            lastVx = smoothVx
            lastWz = smoothWz
            return VelocityCommand2D(
                vxMps = smoothVx,
                wzRadPs = smoothWz,
                phase = PursuitPhase.ROTATE_TO_PATH,
                lookaheadPoint = lookahead,
                distanceToGoalM = distToGoal,
            )
        }

        // 4. Pure Pursuit curvature: kappa = 2 * y_local / L^2
        val curvature = (2.0 * localY) / max(ldSq, 1e-4)
        var targetVx = config.desiredLinearVelMps

        // 4a. Curvature regulation (slow down on sharp bends)
        val absCurv = abs(curvature)
        if (absCurv > 1e-3) {
            val radius = 1.0 / absCurv
            if (radius < config.regulatedMinRadiusM) {
                targetVx *= (radius / config.regulatedMinRadiusM)
            }
        }

        // 4b. Cost / obstacle-proximity regulation (slow down smoothly in narrow gaps)
        if (minObstacleClearanceM != null && minObstacleClearanceM.isFinite() &&
            minObstacleClearanceM < config.costScalingDistM
        ) {
            val ratio = (minObstacleClearanceM / config.costScalingDistM)
                .coerceIn(config.minCostSpeedRatio, 1.0)
            targetVx *= ratio
        }

        // 4c. Approach deceleration near goal
        if (distToGoal < config.approachScalingDistM) {
            val ratio = (distToGoal / config.approachScalingDistM).coerceIn(0.25, 1.0)
            targetVx *= ratio
        }

        targetVx = targetVx.coerceIn(config.minLinearVelMps, config.desiredLinearVelMps)
        var targetWz = targetVx * curvature
        if (abs(targetWz) > config.maxAngularVelRadPs) {
            val scale = config.maxAngularVelRadPs / abs(targetWz)
            targetWz = Math.copySign(config.maxAngularVelRadPs, targetWz)
            targetVx = (targetVx * scale).coerceAtLeast(config.minLinearVelMps * 0.6)
        }

        val smoothVx = rateLimit(lastVx, targetVx, config.maxLinearAccelMps2 * dtSec)
        val smoothWz = rateLimit(lastWz, targetWz, config.maxAngularAccelRadPs2 * dtSec)
        lastVx = smoothVx
        lastWz = smoothWz

        return VelocityCommand2D(
            vxMps = smoothVx,
            wzRadPs = smoothWz,
            phase = PursuitPhase.TRACKING,
            lookaheadPoint = lookahead,
            distanceToGoalM = distToGoal,
            curvature = curvature,
        )
    }

    /** Finds the first point along [path] beyond [lookaheadDistM] from [pose], interpolating segments. */
    private fun findLookaheadPoint(
        pose: Pose2D,
        path: List<PlannedWaypoint>,
        lookaheadDistM: Double,
    ): WorldPoint {
        if (path.size == 1) return WorldPoint(path[0].xM, path[0].yM)
        // Find closest waypoint index first
        var closestIdx = 0
        var closestDist = Double.POSITIVE_INFINITY
        for (i in path.indices) {
            val d = hypot(path[i].xM - pose.xM, path[i].yM - pose.yM)
            if (d < closestDist) {
                closestDist = d
                closestIdx = i
            }
        }
        // Walk forward along segments from closestIdx to find circle-segment intersection
        for (i in closestIdx until path.size - 1) {
            val a = path[i]
            val b = path[i + 1]
            val dB = hypot(b.xM - pose.xM, b.yM - pose.yM)
            if (dB >= lookaheadDistM) {
                val dA = hypot(a.xM - pose.xM, a.yM - pose.yM)
                val segLen = hypot(b.xM - a.xM, b.yM - a.yM)
                if (segLen < 1e-6 || dA >= lookaheadDistM) return WorldPoint(b.xM, b.yM)
                val t = ((lookaheadDistM - dA) / max(1e-6, dB - dA)).coerceIn(0.0, 1.0)
                return WorldPoint(
                    a.xM + t * (b.xM - a.xM),
                    a.yM + t * (b.yM - a.yM),
                )
            }
        }
        val last = path.last()
        return WorldPoint(last.xM, last.yM)
    }

    private fun rateLimit(prev: Double, target: Double, maxDelta: Double): Double {
        val delta = (target - prev).coerceIn(-maxDelta, maxDelta)
        return prev + delta
    }
}
