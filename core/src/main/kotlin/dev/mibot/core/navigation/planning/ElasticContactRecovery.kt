package dev.mibot.core.navigation.planning

import dev.mibot.core.navigation.mapping.GridCell
import dev.mibot.core.navigation.mapping.OccupancyGrid
import dev.mibot.core.navigation.mapping.Pose2D
import kotlin.math.cos
import kotlin.math.sin

/**
 * Elastic bump-and-detour recovery plan for ArthurBot's flexible narrow-passage mode.
 *
 * When a low obstacle (slipper, cable, thin chair leg below the 2D LiDAR plane)
 * triggers contact/stall detection, instead of aborting the mission:
 * 1. Injects a temporary obstacle patch at the front bumper contact point;
 * 2. Backs up 8..12 cm cleanly;
 * 3. Pivots 30..40° toward the side with greater LiDAR clearance and resumes planning.
 */
data class ElasticRecoveryPlan(
    val shouldAbort: Boolean,
    val backupDistanceM: Double,
    val detourTurnDeg: Double,
    val injectedObstacleCells: List<GridCell>,
    val attemptNumber: Int,
    val reason: String,
)

class ElasticContactRecovery(
    private val maxConsecutiveContacts: Int = 4,
    private val bumperOffsetM: Double = 0.12,
    private val backupDistanceM: Double = 0.10,
    private val detourAngleDeg: Double = 35.0,
) {
    private var consecutiveContacts = 0

    fun onProgressMade() {
        consecutiveContacts = 0
    }

    fun reset() {
        consecutiveContacts = 0
    }

    fun planRecovery(
        pose: Pose2D,
        grid: OccupancyGrid,
        leftClearanceM: Double?,
        rightClearanceM: Double?,
    ): ElasticRecoveryPlan {
        consecutiveContacts++
        val contactX = pose.xM + bumperOffsetM * cos(pose.yawRad)
        val contactY = pose.yM + bumperOffsetM * sin(pose.yawRad)
        val injected = ArrayList<GridCell>(9)
        grid.worldToCell(contactX, contactY)?.let { center ->
            for (dy in -1..1) {
                for (dx in -1..1) {
                    val gx = center.x + dx
                    val gy = center.y + dy
                    if (grid.inBounds(gx, gy)) {
                        grid.markCellOccupied(gx, gy)
                        injected.add(GridCell(gx, gy))
                    }
                }
            }
        }

        if (consecutiveContacts > maxConsecutiveContacts) {
            return ElasticRecoveryPlan(
                shouldAbort = true,
                backupDistanceM = 0.0,
                detourTurnDeg = 0.0,
                injectedObstacleCells = injected,
                attemptNumber = consecutiveContacts,
                reason = "连续碰撞超过 $maxConsecutiveContacts 次，停止避免死循环",
            )
        }

        val left = leftClearanceM?.takeIf { it.isFinite() } ?: 0.5
        val right = rightClearanceM?.takeIf { it.isFinite() } ?: 0.5
        // Pick the side with more clearance; alternate slightly if tied on repeated attempts
        val turnLeft = when {
            left > right + 0.05 -> true
            right > left + 0.05 -> false
            else -> (consecutiveContacts % 2 == 1)
        }
        val signedTurn = if (turnLeft) detourAngleDeg else -detourAngleDeg
        return ElasticRecoveryPlan(
            shouldAbort = false,
            backupDistanceM = backupDistanceM,
            detourTurnDeg = signedTurn,
            injectedObstacleCells = injected,
            attemptNumber = consecutiveContacts,
            reason = "弹性碰障恢复 #$consecutiveContacts：后退 ${(backupDistanceM * 100).toInt()}cm 并向${if (turnLeft) "左" else "右"}绕行 ${detourAngleDeg.toInt()}°",
        )
    }
}
