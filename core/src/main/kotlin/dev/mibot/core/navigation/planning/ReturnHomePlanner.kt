package dev.mibot.core.navigation.planning

import dev.mibot.core.navigation.mapping.GridCell
import dev.mibot.core.navigation.mapping.OccupancyGrid
import dev.mibot.core.navigation.mapping.Pose2D
import dev.mibot.core.navigation.mapping.PoseMath

/**
 * Remembers the pose where exploration started and reuses [GlobalPathPlanner]
 * to plan the way back.
 *
 * The home pose is a plain recording, not an absolute world fix: it lives in
 * the same odometry frame as the map. If the odometry epoch is reset, the
 * caller must [clearHome] and [rememberStart] again — this class cannot detect
 * that by itself.
 */
class ReturnHomePlanner(
    private val planner: GlobalPathPlanner = GlobalPathPlanner(),
) {

    private var home: Pose2D? = null

    val homePose: Pose2D? get() = home

    /** Records the start pose. Non-finite poses are rejected and leave the old record untouched. */
    fun rememberStart(pose: Pose2D): Boolean {
        if (!pose.isFinite) return false
        home = pose
        return true
    }

    fun clearHome() {
        home = null
    }

    /** True when [current] lies within [toleranceM] of the recorded start. */
    fun atHome(current: Pose2D, toleranceM: Double = 0.15): Boolean {
        val start = home ?: return false
        if (!current.isFinite || !toleranceM.isFinite() || toleranceM < 0.0) return false
        return PoseMath.distance(current, start) <= toleranceM
    }

    /**
     * Plans from the current pose back to the recorded start. Failure codes are
     * the planner's own plus [PlanErrorCode.NO_HOME] when nothing was recorded.
     *
     * The recorded start is the cell the chassis actually stood on, and the
     * mapper never writes the robot's own cell, so it is normally UNKNOWN in
     * the map — and often wall-adjacent, i.e. inside the inflation ring. A bare
     * planner call would fail on GOAL_UNKNOWN / GOAL_IN_OBSTACLE every time, so
     * the home goal gets the same standing-position exemptions as a start pose.
     * The rest of the route still has to be verified FREE with full clearance.
     */
    fun planReturn(
        grid: OccupancyGrid,
        current: Pose2D,
        options: PlanOptions = PlanOptions(),
        dynamicObstacles: Collection<GridCell> = emptyList(),
    ): PlanResult {
        val start = home
            ?: return PlanResult.Failure(PlanErrorCode.NO_HOME, "尚未记录起点位姿")
        return planner.plan(
            grid = grid,
            start = current,
            goal = WorldPoint(start.xM, start.yM),
            options = options.copy(
                allowUnknownGoal = true,
                goalExemptFromInflation = true,
            ),
            dynamicObstacles = dynamicObstacles,
        )
    }
}
