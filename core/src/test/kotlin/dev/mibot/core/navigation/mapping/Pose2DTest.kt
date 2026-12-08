package dev.mibot.core.navigation.mapping

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

class Pose2DTest {

    @Test fun worldAndRobotFramesRoundTrip() {
        val pose = Pose2D(1.0, 2.0, Math.toRadians(30.0))
        val robot = PoseMath.worldToRobot(pose, 3.0, 2.0)
        val world = PoseMath.robotToWorld(pose, robot.first, robot.second)
        assertEquals(3.0, world.first, 1e-12)
        assertEquals(2.0, world.second, 1e-12)
        val c = cos(pose.yawRad)
        val s = sin(pose.yawRad)
        assertEquals(2.0 * c, robot.first, 1e-12)
        assertEquals(-2.0 * s, robot.second, 1e-12)
    }

    @Test fun robotFrameMatchesBearingConvention() {
        // A robot-frame point straight ahead is world +X at yaw 0; +Y is left.
        val identity = Pose2D.IDENTITY
        val ahead = PoseMath.robotToWorld(identity, 1.0, 0.0)
        assertEquals(1.0, ahead.first, 1e-12)
        assertEquals(0.0, ahead.second, 1e-12)
        val left = PoseMath.robotToWorld(identity, 0.0, 1.0)
        assertEquals(0.0, left.first, 1e-12)
        assertEquals(1.0, left.second, 1e-12)
        // At yaw +90° the robot's +X points to world +Y.
        val turned = Pose2D(0.0, 0.0, PI / 2.0)
        val turnedAhead = PoseMath.robotToWorld(turned, 1.0, 0.0)
        assertEquals(0.0, turnedAhead.first, 1e-12)
        assertEquals(1.0, turnedAhead.second, 1e-12)
    }

    @Test fun normalizeAngleWrapsAcrossPi() {
        assertEquals(0.0, PoseMath.normalizeAngle(2.0 * PI), 1e-12)
        assertEquals(0.0, PoseMath.normalizeAngle(-2.0 * PI), 1e-12)
        assertEquals(3.0, PoseMath.normalizeAngle(3.0), 1e-12)
        assertEquals(-3.0, PoseMath.normalizeAngle(-3.0), 1e-12)
        assertEquals(-1.0, PoseMath.normalizeAngle(-1.0), 1e-12)
        assertEquals(2.0 * PI - 1.0, PoseMath.normalizeAnglePositive(-1.0), 1e-12)
        assertEquals(PI, PoseMath.normalizeAnglePositive(PI), 1e-12)
    }

    @Test fun angleDeltaTakesShortestPath() {
        assertEquals(Math.toRadians(-20.0),
            PoseMath.angleDelta(Math.toRadians(170.0), Math.toRadians(150.0)), 1e-12)
        assertEquals(Math.toRadians(20.0),
            PoseMath.angleDelta(Math.toRadians(-170.0), Math.toRadians(-150.0)), 1e-12)
        assertEquals(Math.toRadians(10.0),
            PoseMath.angleDelta(Math.toRadians(350.0), Math.toRadians(0.0)), 1e-12)
    }

    @Test fun gridCellConversionsUseFloorAndOriginTranslation() {
        val grid = OccupancyGrid(width = 20, height = 20, resolutionM = 0.05,
            originXM = -0.5, originYM = -0.5)
        val center = grid.worldToCell(0.0249, 0.0249)!!
        assertEquals(GridCell(10, 10), center)
        assertEquals(10, grid.worldToCell(0.025, 0.0)!!.x)
        assertEquals(11, grid.worldToCell(0.05, 0.0)!!.x)
        assertEquals(GridCell(0, 0), grid.worldToCell(-0.5, -0.5)!!)
        assertEquals(null, grid.worldToCell(-0.51, 0.0))
        val centerWorld = grid.cellCenterWorld(10, 10)
        assertEquals(0.025, centerWorld.first, 1e-12)
        assertEquals(0.025, centerWorld.second, 1e-12)
    }

    @Test fun distanceAndBearing() {
        assertEquals(3.0, PoseMath.distance(Pose2D(0.0, 0.0, 0.0), Pose2D(3.0, 0.0, 0.0)), 1e-12)
        assertEquals(Math.toRadians(90.0),
            PoseMath.bearingTo(Pose2D.IDENTITY, 0.0, 1.0), 1e-12)
        val invalid = Pose2D(Double.NaN, 0.0, 0.0)
        assertFalse(invalid.isFinite)
        assertTrue(Pose2D(1.0, 2.0, 0.0).isFinite)
    }
}
