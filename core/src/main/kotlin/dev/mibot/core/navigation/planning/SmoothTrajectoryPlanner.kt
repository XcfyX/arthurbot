package dev.mibot.core.navigation.planning

import dev.mibot.core.link.EspFiniteGoal
import dev.mibot.core.navigation.mapping.OccupancyGrid
import dev.mibot.core.navigation.mapping.Pose2D
import dev.mibot.core.navigation.mapping.PoseMath
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan

/**
 * Configuration for converting a pruned A* polyline into a continuous, non-stop
 * multi-segment `EspFiniteGoal` plan (straight `MOVE` + tangent fillet `ARC` chains).
 */
data class SmoothTrajectoryOptions(
    val robotRadiusM: Double = GotoRoutePlanner.ROBOT_RADIUS_M,
    val pwm: Int = 90,
    val maxMoveMm: Int = 800,
    val maxSegments: Int = 6,
    val maxHorizonM: Double = 2.4,
    val minArcRadiusMm: Int = 180,
    val maxArcRadiusMm: Int = 600,
    val alignToleranceDeg: Double = 6.0,
    val maxSingleTurnDeg: Int = 90,
    val minFilletAngleDeg: Double = 8.0,
    val maxFilletAngleDeg: Double = 130.0,
    val allowLeadInArc: Boolean = true,
    val maxLeadInHeadingErrorDeg: Double = 70.0,
    val minMoveMm: Int = 25,
    val rememberedStandingPose: Boolean = false,
)

/** Output of [SmoothTrajectoryPlanner.plan], including smoothness telemetry. */
data class SmoothTrajectoryPlan(
    val steps: List<EspFiniteGoal.Step>,
    val plannedLengthM: Double,
    val arcCount: Int,
    val turnCount: Int,
    val lastWaypointIndexCovered: Int,
) {
    val isContinuousRolling: Boolean get() = steps.isNotEmpty() && turnCount == 0
}

/**
 * Converts an A* waypoint polyline into a collision-checked, continuous multi-segment
 * `EspFiniteGoal` sequence (`MOVE` + `ARC` fillets + optional Dubins lead-in `ARC`)
 * so the robot executes multi-leg paths without stopping at every corner.
 *
 * Every candidate arc and tangent straight is validated against the same HARD-inflated
 * [PlanCostmap] as [GlobalPathPlanner]; whenever a corner is too tight for a fillet,
 * it falls back cleanly to a straight segment + in-place `TURN`.
 */
object SmoothTrajectoryPlanner {

    fun plan(
        grid: OccupancyGrid,
        pose: Pose2D,
        waypoints: List<PlannedWaypoint>,
        startIndex: Int = 0,
        options: SmoothTrajectoryOptions = SmoothTrajectoryOptions(),
    ): SmoothTrajectoryPlan? {
        if (!pose.isFinite || waypoints.isEmpty()) return null
        val safeStart = startIndex.coerceIn(0, waypoints.lastIndex)
        val remaining = waypoints.subList(safeStart, waypoints.size)
        if (remaining.isEmpty()) return null

        val costmap = buildCostmap(grid, pose, remaining.last(), options)

        // Build polyline starting from current pose, filtering near-duplicate points (< 3 cm).
        val pts = ArrayList<WorldPoint>(remaining.size + 1)
        val wpIndices = ArrayList<Int>(remaining.size + 1)
        pts.add(WorldPoint(pose.xM, pose.yM))
        wpIndices.add(safeStart)
        for (i in remaining.indices) {
            val wp = remaining[i]
            val prev = pts.last()
            if (hypot(wp.xM - prev.xM, wp.yM - prev.yM) >= 0.03) {
                pts.add(WorldPoint(wp.xM, wp.yM))
                wpIndices.add(safeStart + i)
            }
        }
        if (pts.size < 2) return null

        // Pre-compute collision-free circular corner fillets for interior vertices pts[1..size-2].
        data class Fillet(
            val trimM: Double,
            val radiusMm: Int,
            val sweepDeg: Int,
            val entryPoint: WorldPoint,
            val exitPoint: WorldPoint,
            val entryYaw: Double,
            val exitYaw: Double,
        )

        val fillets = arrayOfNulls<Fillet>(pts.size)
        for (i in 1 until pts.lastIndex) {
            val a = pts[i - 1]
            val b = pts[i]
            val c = pts[i + 1]
            val len1 = hypot(b.xM - a.xM, b.yM - a.yM)
            val len2 = hypot(c.xM - b.xM, c.yM - b.yM)
            if (len1 < 0.12 || len2 < 0.12) continue
            val yaw1 = atan2(b.yM - a.yM, b.xM - a.xM)
            val yaw2 = atan2(c.yM - b.yM, c.xM - b.xM)
            val turnRad = PoseMath.angleDelta(yaw1, yaw2)
            val turnDegAbs = abs(Math.toDegrees(turnRad))
            if (turnDegAbs < options.minFilletAngleDeg || turnDegAbs > options.maxFilletAngleDeg) {
                continue
            }
            val halfTan = tan(abs(turnRad) * 0.5)
            if (!halfTan.isFinite() || halfTan <= 1e-4) continue

            // Cap trim at 45% of each adjacent leg so neighbouring fillets never overlap.
            val maxTrimM = 0.45 * min(len1, len2)
            val maxRadiusM = min(options.maxArcRadiusMm / 1000.0, maxTrimM / halfTan)
            val minRadiusM = options.minArcRadiusMm / 1000.0
            if (maxRadiusM < minRadiusM) continue

            val candidates = listOf(maxRadiusM, maxRadiusM * 0.80, maxRadiusM * 0.60, minRadiusM)
                .map { (it * 1000.0).roundToInt().coerceIn(options.minArcRadiusMm, options.maxArcRadiusMm) }
                .distinct()
            val sweepDeg = Math.toDegrees(turnRad).roundToInt()
            if (abs(sweepDeg) < 5) continue

            for (radiusMm in candidates) {
                val rM = radiusMm / 1000.0
                val trimM = rM * halfTan
                if (trimM > maxTrimM + 1e-4) continue
                val entry = WorldPoint(b.xM - cos(yaw1) * trimM, b.yM - sin(yaw1) * trimM)
                val exit = WorldPoint(b.xM + cos(yaw2) * trimM, b.yM + sin(yaw2) * trimM)
                val entryPose = Pose2D(entry.xM, entry.yM, yaw1)
                if (isArcClear(grid, costmap, entryPose, radiusMm, sweepDeg)) {
                    fillets[i] = Fillet(trimM, radiusMm, sweepDeg, entry, exit, yaw1, yaw2)
                    break
                }
            }
        }

        val steps = ArrayList<EspFiniteGoal.Step>(options.maxSegments)
        var totalLengthM = 0.0
        var arcCount = 0
        var turnCount = 0
        var curX = pose.xM
        var curY = pose.yM
        var curYaw = pose.yawRad
        var coveredWpIdx = safeStart

        fun addStraight(distM: Double): Boolean {
            var remainingMm = (distM * 1000.0).roundToInt()
            if (remainingMm < options.minMoveMm) return true
            while (remainingMm >= options.minMoveMm && steps.size < options.maxSegments) {
                val budgetMm = ((options.maxHorizonM - totalLengthM) * 1000.0).roundToInt()
                if (budgetMm < options.minMoveMm) return false
                val chunk = min(remainingMm, min(options.maxMoveMm, budgetMm))
                if (chunk < options.minMoveMm) return false
                val candidate = EspFiniteGoal.Step.Move(chunk, options.pwm)
                if (EspFiniteGoal.encode(1, steps + candidate) == null) return false
                steps.add(candidate)
                totalLengthM += chunk / 1000.0
                curX += cos(curYaw) * (chunk / 1000.0)
                curY += sin(curYaw) * (chunk / 1000.0)
                remainingMm -= chunk
                if (remainingMm < options.minMoveMm) return true
            }
            return remainingMm < options.minMoveMm
        }

        // Handle leg 0..N-1
        for (i in 1 until pts.size) {
            if (steps.size >= options.maxSegments || totalLengthM >= options.maxHorizonM - 0.05) break
            val fillet = fillets[i]
            val targetPt = fillet?.entryPoint ?: pts[i]
            val dx = targetPt.xM - curX
            val dy = targetPt.yM - curY
            val distM = hypot(dx, dy)
            val desiredYaw = if (distM > 1e-3) atan2(dy, dx) else curYaw
            val headingErrRad = PoseMath.angleDelta(curYaw, desiredYaw)
            val headingErrDeg = Math.toDegrees(headingErrRad)

            if (abs(headingErrDeg) > options.alignToleranceDeg) {
                var ledIn = false
                if (i == 1 && options.allowLeadInArc &&
                    abs(headingErrDeg) <= options.maxLeadInHeadingErrorDeg &&
                    distM >= 0.25 && steps.size + 1 < options.maxSegments
                ) {
                    val lead = tryDubinsLeadIn(
                        grid = grid,
                        costmap = costmap,
                        pose = Pose2D(curX, curY, curYaw),
                        target = targetPt,
                        headingErrRad = headingErrRad,
                        options = options,
                    )
                    if (lead != null) {
                        val arcStep = EspFiniteGoal.Step.Arc(lead.radiusMm, lead.sweepDeg, options.pwm)
                        val arcLenM = abs(Math.toRadians(lead.sweepDeg.toDouble())) * (lead.radiusMm / 1000.0)
                        if (totalLengthM + arcLenM <= options.maxHorizonM &&
                            EspFiniteGoal.encode(1, steps + arcStep) != null
                        ) {
                            steps.add(arcStep)
                            totalLengthM += arcLenM
                            arcCount++
                            curX = lead.tangentPoint.xM
                            curY = lead.tangentPoint.yM
                            curYaw = lead.exitYawRad
                            ledIn = true
                            // Drive remaining tangent straight to targetPt
                            val remDist = hypot(targetPt.xM - curX, targetPt.yM - curY)
                            if (remDist >= options.minMoveMm / 1000.0) {
                                if (!addStraight(remDist)) break
                            }
                        }
                    }
                }
                if (!ledIn) {
                    val capDeg = options.maxSingleTurnDeg.coerceIn(1, 180)
                    val turnDeg = headingErrDeg.roundToInt().coerceIn(-capDeg, capDeg)
                    if (turnDeg != 0) {
                        val turnStep = EspFiniteGoal.Step.Turn(turnDeg)
                        if (EspFiniteGoal.encode(1, steps + turnStep) == null) break
                        steps.add(turnStep)
                        turnCount++
                        curYaw = PoseMath.angleDelta(0.0, curYaw + Math.toRadians(turnDeg.toDouble()))
                        // If the turn was clamped (|err| > maxSingleTurnDeg), stop planning here so
                        // the coordinator re-reads pose and finishes turning before moving.
                        if (abs(headingErrDeg) > capDeg + options.alignToleranceDeg) {
                            break
                        }
                    }
                    if (!addStraight(distM)) break
                }
            } else {
                if (!addStraight(distM)) break
            }

            coveredWpIdx = wpIndices[i]

            // Emit the smooth corner fillet arc if present and within budget.
            if (fillet != null && steps.size < options.maxSegments) {
                val arcLenM = abs(Math.toRadians(fillet.sweepDeg.toDouble())) * (fillet.radiusMm / 1000.0)
                if (totalLengthM + arcLenM > options.maxHorizonM) break
                val arcStep = EspFiniteGoal.Step.Arc(fillet.radiusMm, fillet.sweepDeg, options.pwm)
                if (EspFiniteGoal.encode(1, steps + arcStep) == null) break
                steps.add(arcStep)
                totalLengthM += arcLenM
                arcCount++
                curX = fillet.exitPoint.xM
                curY = fillet.exitPoint.yM
                curYaw = fillet.exitYaw
            }
        }

        if (steps.isEmpty()) return null
        return SmoothTrajectoryPlan(
            steps = steps,
            plannedLengthM = totalLengthM,
            arcCount = arcCount,
            turnCount = turnCount,
            lastWaypointIndexCovered = coveredWpIdx,
        )
    }

    private data class LeadInArc(
        val radiusMm: Int,
        val sweepDeg: Int,
        val tangentPoint: WorldPoint,
        val exitYawRad: Double,
    )

    /**
     * Exact circle-to-point external tangent (Dubins CS) lead-in: starts tangent to [pose],
     * curves smoothly at radius R, and exits pointed directly at [target].
     */
    private fun tryDubinsLeadIn(
        grid: OccupancyGrid,
        costmap: PlanCostmap,
        pose: Pose2D,
        target: WorldPoint,
        headingErrRad: Double,
        options: SmoothTrajectoryOptions,
    ): LeadInArc? {
        val leftTurn = headingErrRad > 0.0
        val radiiMm = listOf(360, 260, 200, options.minArcRadiusMm)
            .filter { it in options.minArcRadiusMm..options.maxArcRadiusMm }
            .distinct()

        for (rMm in radiiMm) {
            val rM = rMm / 1000.0
            val centerDir = pose.yawRad + if (leftTurn) (PI * 0.5) else -(PI * 0.5)
            val cx = pose.xM + cos(centerDir) * rM
            val cy = pose.yM + sin(centerDir) * rM
            val dc = hypot(target.xM - cx, target.yM - cy)
            if (dc <= rM + 0.05) continue

            val psi = atan2(target.yM - cy, target.xM - cx)
            val alpha = acos((rM / dc).coerceIn(-1.0, 1.0))
            val tangentTheta = if (leftTurn) (psi - alpha) else (psi + alpha)
            val startTheta = atan2(pose.yM - cy, pose.xM - cx)
            var sweepRad = tangentTheta - startTheta
            if (leftTurn) {
                while (sweepRad <= 0.0) sweepRad += 2.0 * PI
                while (sweepRad > 2.0 * PI) sweepRad -= 2.0 * PI
            } else {
                while (sweepRad >= 0.0) sweepRad -= 2.0 * PI
                while (sweepRad < -2.0 * PI) sweepRad += 2.0 * PI
            }
            val sweepDeg = Math.toDegrees(sweepRad).roundToInt()
            if (abs(sweepDeg) < 6 || abs(sweepDeg) > 105) continue

            val tx = cx + cos(tangentTheta) * rM
            val ty = cy + sin(tangentTheta) * rM
            val exitYaw = PoseMath.angleDelta(0.0, pose.yawRad + Math.toRadians(sweepDeg.toDouble()))

            if (!isArcClear(grid, costmap, pose, rMm, sweepDeg)) continue
            if (!isStraightClear(grid, costmap, WorldPoint(tx, ty), target)) continue

            return LeadInArc(rMm, sweepDeg, WorldPoint(tx, ty), exitYaw)
        }
        return null
    }

    private fun buildCostmap(
        grid: OccupancyGrid,
        pose: Pose2D,
        finalWp: PlannedWaypoint,
        options: SmoothTrajectoryOptions,
    ): PlanCostmap {
        val exemptRadiusCells = ceil(options.robotRadiusM / grid.resolutionM).toInt()
        val exempt = ArrayList<dev.mibot.core.navigation.mapping.GridCell>(2)
        grid.worldToCell(pose.xM, pose.yM)?.let { exempt.add(it) }
        if (options.rememberedStandingPose) {
            grid.worldToCell(finalWp.xM, finalWp.yM)?.let { exempt.add(it) }
        }
        return PlanCostmapBuilder.build(
            grid = grid,
            robotRadiusM = options.robotRadiusM,
            overlay = emptyList(),
            mode = InflationMode.HARD,
            softRadiusM = 0.0,
            softCostWeight = 0.0,
            selfExemptCenters = exempt,
            selfExemptRadiusCells = exemptRadiusCells,
        )
    }

    private fun isArcClear(
        grid: OccupancyGrid,
        costmap: PlanCostmap,
        startPose: Pose2D,
        radiusMm: Int,
        sweepDeg: Int,
    ): Boolean {
        if (radiusMm <= 0 || sweepDeg == 0) return false
        val rM = radiusMm / 1000.0
        val sweepRad = Math.toRadians(sweepDeg.toDouble())
        val arcLenM = abs(sweepRad) * rM
        val stepM = max(grid.resolutionM * 0.5, 0.025)
        val steps = max(2, ceil(arcLenM / stepM).toInt())

        val leftTurn = sweepDeg > 0
        val centerAngle = startPose.yawRad + if (leftTurn) (PI * 0.5) else -(PI * 0.5)
        val cx = startPose.xM + cos(centerAngle) * rM
        val cy = startPose.yM + sin(centerAngle) * rM
        val startTheta = atan2(startPose.yM - cy, startPose.xM - cx)

        for (i in 1..steps) {
            val frac = i.toDouble() / steps.toDouble()
            val theta = startTheta + sweepRad * frac
            val px = cx + cos(theta) * rM
            val py = cy + sin(theta) * rM
            val cell = grid.worldToCell(px, py) ?: return false
            val idx = cell.y * costmap.width + cell.x
            if (!costmap.isFreeCell(unknownTraversable = false, idx)) return false
        }
        return true
    }

    private fun isStraightClear(
        grid: OccupancyGrid,
        costmap: PlanCostmap,
        from: WorldPoint,
        to: WorldPoint,
    ): Boolean {
        val dist = hypot(to.xM - from.xM, to.yM - from.yM)
        if (dist <= 1e-4) return true
        val stepM = max(grid.resolutionM * 0.5, 0.025)
        val steps = max(1, ceil(dist / stepM).toInt())
        for (i in 1..steps) {
            val frac = i.toDouble() / steps.toDouble()
            val px = from.xM + (to.xM - from.xM) * frac
            val py = from.yM + (to.yM - from.yM) * frac
            val cell = grid.worldToCell(px, py) ?: return false
            val idx = cell.y * costmap.width + cell.x
            if (!costmap.isFreeCell(unknownTraversable = false, idx)) return false
        }
        return true
    }
}
