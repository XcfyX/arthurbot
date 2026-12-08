package dev.mibot.core.navigation.planning

import dev.mibot.core.link.EspFiniteGoal
import dev.mibot.core.navigation.mapping.OccupancyGrid
import dev.mibot.core.navigation.mapping.Pose2D
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.hypot

class MotionContactDetectorTest {

    private fun openRoom(widthCells: Int = 120, heightCells: Int = 120, resM: Double = 0.05): OccupancyGrid {
        val cells = ByteArray(widthCells * heightCells) { 0 }
        return OccupancyGrid.fromInt8(
            payload = cells,
            width = widthCells,
            height = heightCells,
            resolutionM = resM,
            originXM = -(widthCells * resM) / 2.0,
            originYM = -(heightCells * resM) / 2.0,
        )
    }

    @Test
    fun firmwareContactFrontInjectsObstacleAndTriggersSmoothDetourAroundScale() {
        val grid = openRoom()
        val before = Pose2D(0.0, 0.0, 0.0)
        // Robot moved 15 cm and hit an undetected bathroom scale head-on -> firmware emits CONTACT_FRONT.
        val after = Pose2D(0.15, 0.0, 0.0)
        val steps = listOf(EspFiniteGoal.Step.Move(millimetres = 800, pwm = 90))

        val contact = MotionContactDetector.evaluateStep(
            poseBefore = before,
            poseAfter = after,
            plannedSteps = steps,
            firmwareReason = "CONTACT_FRONT",
            firmwareSuccess = false,
            grid = grid,
            nowMs = 1_000L,
        )
        assertNotNull("Expected frontal contact detection", contact)
        contact!!
        assertEquals(ContactSide.FRONT, contact.side)
        assertTrue(contact.lidarWasClear)
        assertTrue("Obstacle should be projected ahead of (0.15, 0.0)", contact.obstacleWorldX in 0.40..0.50)
        assertTrue(abs(contact.obstacleWorldY) < 0.05)

        // Backoff step should be safe reverse -120 mm in open room.
        val backoff = MotionContactDetector.planDetourBackoffStep(grid, after, contact.side)
        assertTrue(backoff is EspFiniteGoal.Step.Move && backoff.millimetres == -120)

        // Overlay virtual obstacle onto radar map and replan to (1.5, 0.0).
        val overlay = ContactObstacleOverlay()
        overlay.record(contact, nowMs = 1_000L)
        val updatedGrid = overlay.overlayOnto(grid, nowMs = 1_500L)
        val poseAfterBackoff = Pose2D(0.03, 0.0, 0.0)

        val route = GotoRoutePlanner.plan(
            grid = updatedGrid,
            pose = poseAfterBackoff,
            goal = WorldPoint(1.5, 0.0),
            options = GotoRoutePlanner.Options(robotRadiusM = 0.20),
        )
        assertTrue("Expected valid detour route around injected scale, got $route", route is GotoRoute.Ready)
        val waypoints = (route as GotoRoute.Ready).waypoints
        // Detour path must swing laterally around the obstacle at (~0.45, 0.0).
        val maxLateralM = waypoints.maxOf { abs(it.yM) }
        assertTrue("Expected detour to swing laterally >= 0.25m around scale, got $maxLateralM", maxLateralM >= 0.25)

        // SmoothTrajectoryPlanner should convert the detour into continuous arcs/moves.
        val smooth = SmoothTrajectoryPlanner.plan(updatedGrid, poseAfterBackoff, waypoints, startIndex = 1)
        assertNotNull("Expected smooth trajectory for detour", smooth)
        assertTrue("Expected smooth detour with at least one ARC, got ${smooth!!.steps}", smooth.arcCount >= 1)
    }

    @Test
    fun slamProgressShortfallDetectsSlipperEvenWhenFirmwareSaysDone() {
        val grid = openRoom()
        val before = Pose2D(0.0, 0.0, 0.0)
        // Wheels spun on a smooth scale / pushed a slipper: commanded 600mm, SLAM shows only 8cm + CW yaw -12 deg.
        val after = Pose2D(0.08, -0.02, Math.toRadians(-12.0))
        val steps = listOf(EspFiniteGoal.Step.Move(millimetres = 600, pwm = 90))

        val contact = MotionContactDetector.evaluateStep(
            poseBefore = before,
            poseAfter = after,
            plannedSteps = steps,
            firmwareReason = "RUN_DONE",
            firmwareSuccess = true,
            grid = grid,
            nowMs = 2_000L,
        )
        assertNotNull("Expected SLAM shortfall to catch spinning/slipping contact", contact)
        contact!!
        assertEquals(ContactSide.RIGHT, contact.side)
        assertTrue(contact.reason.startsWith("POSE_SHORTFALL"))
        assertTrue("Right-side obstacle should be projected to negative Y", contact.obstacleWorldY < -0.05)
    }

    @Test
    fun unexpectedYawDeflectionDuringStraightMoveDetectsGrazingLeftContact() {
        val grid = openRoom()
        val before = Pose2D(0.0, 0.0, 0.0)
        // Left front snags a slipper edge: travels 32cm of 60cm, yaws +22 deg CCW.
        val after = Pose2D(0.30, 0.11, Math.toRadians(22.0))
        val steps = listOf(EspFiniteGoal.Step.Move(millimetres = 600, pwm = 90))

        val contact = MotionContactDetector.evaluateStep(
            poseBefore = before,
            poseAfter = after,
            plannedSteps = steps,
            firmwareReason = "RUN_DONE",
            firmwareSuccess = true,
            grid = grid,
            nowMs = 3_000L,
        )
        assertNotNull("Expected grazing deflection detection", contact)
        contact!!
        assertEquals(ContactSide.LEFT, contact.side)
        assertTrue(contact.reason.startsWith("YAW_DEFLECT"))
    }

    @Test
    fun cleanUnobstructedMoveProducesNoFalseContact() {
        val grid = openRoom()
        val before = Pose2D(0.0, 0.0, 0.0)
        val after = Pose2D(0.58, 0.01, Math.toRadians(1.2))
        val steps = listOf(EspFiniteGoal.Step.Move(millimetres = 600, pwm = 90))

        val contact = MotionContactDetector.evaluateStep(
            poseBefore = before,
            poseAfter = after,
            plannedSteps = steps,
            firmwareReason = "RUN_DONE",
            firmwareSuccess = true,
            grid = grid,
            nowMs = 4_000L,
        )
        assertNull("Clean move must not trigger false contact", contact)
    }

    @Test
    fun closedLoopDetourAroundHiddenSlipperReachesGoalWithin12Cm() {
        val radarGrid = openRoom()
        val hiddenSlipperX = 0.65
        val hiddenSlipperY = 0.0
        val hiddenSlipperRadius = 0.14
        val robotRadius = 0.20
        val goal = WorldPoint(1.80, 0.0)

        val overlay = ContactObstacleOverlay()
        var pose = Pose2D(0.0, 0.0, 0.0)
        var nowMs = 10_000L
        var contactsDetected = 0
        var queuedBackoff: EspFiniteGoal.Step? = null

        for (iter in 0 until 12) {
            if (hypot(pose.xM - goal.xM, pose.yM - goal.yM) <= 0.12) break
            val workingGrid = overlay.overlayOnto(radarGrid, nowMs)

            val steps: List<EspFiniteGoal.Step> = if (queuedBackoff != null) {
                val b = queuedBackoff!!
                queuedBackoff = null
                listOf(b)
            } else {
                val planned = GotoRoutePlanner.plan(
                    grid = workingGrid,
                    pose = pose,
                    goal = goal,
                    options = GotoRoutePlanner.Options(robotRadiusM = robotRadius),
                )
                assertTrue("Expected replanning to succeed, got $planned", planned is GotoRoute.Ready)
                val wps = (planned as GotoRoute.Ready).waypoints
                val smooth = SmoothTrajectoryPlanner.plan(
                    grid = workingGrid,
                    pose = pose,
                    waypoints = wps,
                    startIndex = 1,
                    options = SmoothTrajectoryOptions(robotRadiusM = robotRadius, maxSegments = 6, maxHorizonM = 2.4),
                )
                assertNotNull("Expected smooth trajectory plan", smooth)
                smooth!!.steps
            }

            // Simulate execution; stop early with CONTACT_FRONT if robot hits the hidden slipper.
            val poseBefore = pose
            var hitSlipper = false
            var simulated = poseBefore
            for (step in steps) {
                val nextPose = MotionContactDetector.simulateSteps(simulated, listOf(step))
                if (step is EspFiniteGoal.Step.Move && step.millimetres > 0) {
                    val segDist = hypot(nextPose.xM - simulated.xM, nextPose.yM - simulated.yM)
                    val samples = maxOf(2, (segDist / 0.03).toInt())
                    for (s in 1..samples) {
                        val t = s.toDouble() / samples
                        val sx = simulated.xM + (nextPose.xM - simulated.xM) * t
                        val sy = simulated.yM + (nextPose.yM - simulated.yM) * t
                        if (hypot(sx - hiddenSlipperX, sy - hiddenSlipperY) <= robotRadius + hiddenSlipperRadius - 0.04) {
                            simulated = Pose2D(sx, sy, simulated.yawRad)
                            hitSlipper = true
                            break
                        }
                    }
                    if (hitSlipper) break
                }
                simulated = nextPose
            }
            pose = simulated
            nowMs += 1_500L

            val contact = MotionContactDetector.evaluateStep(
                poseBefore = poseBefore,
                poseAfter = pose,
                plannedSteps = steps,
                firmwareReason = if (hitSlipper) "CONTACT_FRONT" else "RUN_DONE",
                firmwareSuccess = !hitSlipper,
                grid = workingGrid,
                nowMs = nowMs,
                robotRadiusM = robotRadius,
            )
            if (contact != null) {
                contactsDetected++
                overlay.record(contact, nowMs)
                queuedBackoff = MotionContactDetector.planDetourBackoffStep(workingGrid, pose, contact.side)
            }
        }

        val finalErrM = hypot(pose.xM - goal.xM, pose.yM - goal.yM)
        assertTrue("Expected robot to detect the hidden slipper at least once", contactsDetected >= 1)
        assertTrue("Expected closed-loop detour to reach (1.80, 0.0) within 12 cm, got err=${finalErrM}m", finalErrM <= 0.12)
    }

    @Test
    fun repeatContactExpandsWideScaleObstacleAndProtectsRobotAxleCell() {
        val grid = openRoom()
        val overlay = ContactObstacleOverlay()
        val c1 = InferredContact(ContactSide.FRONT, 0.95, "FW_CONTACT_FRONT", 0.30, 0.0, 0.16, true, 1_000L)
        val c2 = InferredContact(ContactSide.RIGHT, 0.95, "FW_CONTACT_RIGHT", 0.34, -0.05, 0.14, true, 2_000L)
        overlay.record(c1, 1_000L)
        overlay.record(c2, 2_000L)

        val active = overlay.activeContacts(2_500L)
        assertEquals(1, active.size)
        assertTrue("Expected repeat hit to expand radius above 0.20m, got ${active[0].obstacleRadiusM}", active[0].obstacleRadiusM >= 0.21)

        // Even if robot axle sits near the obstacle edge, its own center cell must stay free.
        val robotPose = Pose2D(0.18, 0.0, 0.0)
        val overlaid = overlay.overlayOnto(grid, 2_500L, robotPose = robotPose)
        val axleCell = overlaid.worldToCell(robotPose.xM, robotPose.yM)!!
        assertEquals(dev.mibot.core.navigation.mapping.GridCellState.FREE, overlaid.stateAt(axleCell.x, axleCell.y))
    }
}
