package dev.mibot.core.navigation.planning

import dev.mibot.core.navigation.mapping.OccupancyGrid
import dev.mibot.core.navigation.mapping.Pose2D
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin

/**
 * Evaluates whether a candidate forward or reverse arc from [pose] is clear of
 * out-of-bounds, occupied, and passability-inflated cells on [grid].
 */
object FrontierArcClearance {

    fun check(
        grid: OccupancyGrid,
        pose: Pose2D,
        passabilityRadiusM: Double,
        radiusMm: Int,
        degrees: Int,
        reverse: Boolean,
    ): Boolean {
        if (!pose.isFinite || grid.width <= 0 || grid.height <= 0 || grid.resolutionM <= 0.0) {
            return false
        }
        if (radiusMm <= 0 || degrees == 0) return false

        val costmap = if (passabilityRadiusM > 0.0) {
            PlanCostmapBuilder.build(
                grid = grid,
                robotRadiusM = passabilityRadiusM,
                overlay = emptyList(),
                mode = InflationMode.HARD,
                softRadiusM = 0.0,
                softCostWeight = 0.0,
            )
        } else {
            null
        }

        val rM = radiusMm / 1000.0
        val sweepRad = Math.toRadians(degrees.toDouble())
        val arcLenM = abs(sweepRad) * rM
        val stepM = max(grid.resolutionM * 0.5, 0.025)
        val steps = max(1, (arcLenM / stepM).toInt())

        val leftTurn = degrees > 0
        val centerAngle = pose.yawRad + if (leftTurn) (PI * 0.5) else -(PI * 0.5)
        val cx = pose.xM + cos(centerAngle) * rM
        val cy = pose.yM + sin(centerAngle) * rM
        val startTheta = atan2(pose.yM - cy, pose.xM - cx)
        val travelSign = if (reverse) -1.0 else 1.0
        val signedDelta = travelSign * abs(sweepRad) * (if (leftTurn) 1.0 else -1.0)

        for (i in 1..steps) {
            val frac = i.toDouble() / steps.toDouble()
            val theta = startTheta + signedDelta * frac
            val px = cx + cos(theta) * rM
            val py = cy + sin(theta) * rM
            val cell = grid.worldToCell(px, py) ?: return false
            val idx = cell.y * grid.width + cell.x
            if (costmap != null && (costmap.lethal[idx] || costmap.inflated[idx])) {
                return false
            }
        }
        return true
    }
}
