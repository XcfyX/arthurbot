package dev.mibot.core.navigation

import dev.mibot.core.vision.DistanceSource
import dev.mibot.core.vision.FloorRayEvidence
import dev.mibot.core.vision.MetricDistance
import org.junit.Assert.*
import org.junit.Test

class VisionLocalMapTest {
    @Test fun newNearExtensionNeedsItsOwnSecondObservation() {
        val fusion = VisionLocalMap()
        fun put(t: Long, nearest: Double) = fusion.accept(
            LocalVisualObservation(t, "boot-a", true, true,
                listOf(FloorRayEvidence(0.0, nearest, .8, .75, t)), emptyList()),
            LocalRobotPose(0.0, 0.0, 0.0, t, "boot-a"), LocalCameraMount(.2, 0.0))
        put(1000, .25)
        put(1400, .10)
        assertEquals(LocalCellState.UNKNOWN, fusion.map.sample(.35, .0, 1400, "boot-a").state)
        put(1800, .10)
        assertEquals(LocalCellState.FREE, fusion.map.sample(.35, .0, 1800, "boot-a").state)
    }

    @Test fun differentViewingDirectionsCannotConfirmTheSameFloorRay() {
        val fusion = VisionLocalMap()
        fun put(t: Long, heading: Double) = fusion.accept(
            LocalVisualObservation(t, "boot-a", true, true,
                listOf(FloorRayEvidence(0.0, .25, .8, .75, t)), emptyList()),
            LocalRobotPose(0.0, 0.0, heading, t, "boot-a"), LocalCameraMount(0.0, 0.0))
        put(1000, 0.0)
        put(1400, Math.PI / 2)
        assertEquals(LocalCellState.UNKNOWN, fusion.map.sample(0.0, .6, 1400, "boot-a").state)
        put(1800, Math.PI / 2)
        assertEquals(LocalCellState.FREE, fusion.map.sample(0.0, .6, 1800, "boot-a").state)
    }

    @Test fun limitedScanLeavesUnknownFloorBetweenViews() {
        // Nothing observed inside 0.35 m: that is past the chassis footprint, so it is a
        // real blind gap, not mere self-occupancy. The near band under the robot is handled
        // separately (rays start ahead of it and never see their own feet).
        assertTrue(scanDecision(.35) is LocalAutonomySteps.Decision.NoRoute)
    }

    @Test fun unobservedGroundUnderTheChassisStillLetsTheRunStart() {
        // Regression for field runs 16-19: rays begin ~0.14 m ahead, so the cells under the
        // robot are always UNKNOWN and a FREE-only start check rejected every plan.
        assertTrue(scanDecision(.16) is LocalAutonomySteps.Decision.Command)
    }

    @Test fun seeingCloserFloorConnectsTheSameStandingFootprint() {
        assertTrue(scanDecision(.14) is LocalAutonomySteps.Decision.Command)
    }

    @Test fun validatedNearFloorConnectsShoulderAtFieldOdometryOrigin() {
        val origin = LocalRobotPose(.151636, .037955, 2.495268, 1000, "boot-a")
        val directions = listOf(0, 45, 90, 45, 0, -45, -90, -45, 0)
        assertTrue(scanDecision(.140474, origin, listOf(0, 90, -90, 0))
            is LocalAutonomySteps.Decision.NoRoute)
        assertTrue(scanDecision(.140474, origin, directions)
            is LocalAutonomySteps.Decision.Command)
        assertTrue(scanDecision(.10, origin, directions)
            is LocalAutonomySteps.Decision.Command)
    }

    private fun floorFrame(t: Long, obstacleAt: Long?): LocalVisualObservation =
        LocalVisualObservation(t, "boot-a", true, true,
            listOf(FloorRayEvidence(0.0, .25, .8, .75, t)),
            obstacleAt?.let { stamp ->
                listOf(LocalMetricObstacle(
                    MetricDistance(.55, .08, DistanceSource.MONOCULAR_GROUND_CONTACT, stamp, .9),
                    bearingRad = 0.0, obstacleRadiusM = .20, isDynamic = false,
                    calibrationVerified = true))
            } ?: emptyList())

    private fun scanDecision(nearestM: Double,
        origin: LocalRobotPose = LocalRobotPose(0.0, 0.0, 0.0, 1000, "boot-a"),
        directions: List<Int> = listOf(0, 60, -60, 0),
    ): LocalAutonomySteps.Decision {
        val fusion = VisionLocalMap(bodyRadiusM = .161421356)
        val mount = LocalCameraMount(.08, -.06)
        var t = 1000L
        var pose = origin
        for (degrees in directions) repeat(2) {
            t += 400
            pose = pose.copy(headingRad = origin.headingRad + degrees * Math.PI / 180, timestampMs = t)
            val rays = (0..24).map {
                val x = (.14 + it * .03) * 639
                FloorRayEvidence(kotlin.math.atan((320 - x) / 483.84878), nearestM, 1.4126, .8, t)
            }
            fusion.accept(LocalVisualObservation(t, pose.epoch, true, true, rays, emptyList()), pose, mount)
        }
        val goal = LocalGridWaypoint(origin.xM + .4 * kotlin.math.cos(origin.headingRad),
            origin.yM + .4 * kotlin.math.sin(origin.headingRad))
        return LocalAutonomySteps.next(fusion.map, pose, goal, t, .161421356)
    }

    @Test fun confirmedFloorSurvivesScanButStillExpires() {
        val fusion = VisionLocalMap()
        for (t in listOf(1000L, 1400L)) fusion.accept(
            LocalVisualObservation(t, "boot-a", true, true,
                listOf(FloorRayEvidence(0.0, .25, .8, .75, t)), emptyList()),
            LocalRobotPose(0.0, 0.0, 0.0, t, "boot-a"), LocalCameraMount(0.0, 0.0))
        assertEquals(LocalCellState.FREE, fusion.map.sample(.6, 0.0, 41_400, "boot-a").state)
        assertEquals(LocalCellState.UNKNOWN, fusion.map.sample(.6, 0.0, 61_401, "boot-a").state)
    }

    @Test fun unverifiedOrSingleImageCannotProduceFloorFreeSpace() {
        val fusion = VisionLocalMap()
        val pose = LocalRobotPose(0.0, 0.0, 0.0, 1000, "boot-a")
        val ray = FloorRayEvidence(0.0, .25, .8, .75, 1000)
        val frame = LocalVisualObservation(1000, "boot-a", true, false, listOf(ray), emptyList())
        assertFalse(fusion.accept(frame, pose, LocalCameraMount(0.0, 0.0)))
        assertTrue(fusion.map.snapshot(1000, "boot-a").isEmpty())

        val ok = frame.copy(calibrationVerified = true)
        assertTrue(fusion.accept(ok, pose, LocalCameraMount(0.0, 0.0)))
        assertEquals(LocalCellState.UNKNOWN,
            fusion.map.sample(.6, 0.0, 1000, "boot-a").state)
        val second = ok.copy(capturedAtMs = 2000,
            floorRays = listOf(ray.copy(observedAtMs = 2000)))
        assertTrue(fusion.accept(second, pose.copy(timestampMs = 2000),
            LocalCameraMount(0.0, 0.0)))
        assertEquals(LocalCellState.FREE,
            fusion.map.sample(.6, 0.0, 2050, "boot-a").state)
    }

    @Test fun highFrameRateStillBuildsFreeFloorFromSeparatedObservations() {
        val fusion = VisionLocalMap()
        val camera = LocalCameraMount(0.0, 0.0)
        for (t in listOf(1000L, 1120L, 1240L)) {
            val ray = FloorRayEvidence(0.0, .25, .8, .75, t)
            assertTrue(fusion.accept(
                LocalVisualObservation(t, "boot-a", true, true, listOf(ray), emptyList()),
                LocalRobotPose(0.0, 0.0, 0.0, t, "boot-a"), camera))
            assertEquals("rapid intervening frames alone are not FREE",
                LocalCellState.UNKNOWN,
                fusion.map.sample(.6, 0.0, t, "boot-a").state)
        }
        val t = 1360L
        assertTrue(fusion.accept(
            LocalVisualObservation(t, "boot-a", true, true,
                listOf(FloorRayEvidence(0.0, .25, .8, .75, t)), emptyList()),
            LocalRobotPose(0.0, 0.0, 0.0, t, "boot-a"), camera))
        assertEquals(LocalCellState.FREE,
            fusion.map.sample(.6, 0.0, t, "boot-a").state)
    }

    @Test fun oldOrOtherEpochAnchorCannotConfirmNewFloor() {
        val fusion = VisionLocalMap()
        val camera = LocalCameraMount(0.0, 0.0)
        fun put(t: Long, epoch: String): Boolean =
            fusion.accept(LocalVisualObservation(t, epoch, true, true,
                    listOf(FloorRayEvidence(0.0, .25, .8, .75, t)), emptyList()),
                LocalRobotPose(0.0, 0.0, 0.0, t, epoch), camera)
        assertTrue(put(1000, "boot-a"))
        assertTrue(put(1360, "boot-a"))
        assertEquals(LocalCellState.FREE, fusion.map.sample(.6, 0.0, 1360, "boot-a").state)

        assertTrue(put(1480, "boot-b"))
        assertEquals(LocalCellState.UNKNOWN, fusion.map.sample(.6, 0.0, 1480, "boot-b").state)
        assertTrue(put(1600, "boot-b"))
        assertEquals(LocalCellState.UNKNOWN, fusion.map.sample(.6, 0.0, 1600, "boot-b").state)
        assertTrue(put(1840, "boot-b"))
        assertEquals(LocalCellState.FREE, fusion.map.sample(.6, 0.0, 1840, "boot-b").state)
    }

    @Test fun staleAnchorNeedsTwoNewObservations() {
        val fusion = VisionLocalMap()
        val camera = LocalCameraMount(0.0, 0.0)
        fun put(t: Long): Boolean =
            fusion.accept(LocalVisualObservation(t, "boot-a", true, true,
                    listOf(FloorRayEvidence(0.0, .25, .8, .75, t)), emptyList()),
                LocalRobotPose(0.0, 0.0, 0.0, t, "boot-a"), camera)
        assertTrue(put(1000))
        assertTrue(put(3700)) // previous frame is older than 2.5 seconds
        assertEquals(LocalCellState.UNKNOWN, fusion.map.sample(.6, 0.0, 3700, "boot-a").state)
        assertTrue(put(4040))
        assertEquals(LocalCellState.FREE, fusion.map.sample(.6, 0.0, 4040, "boot-a").state)
    }

    @Test fun slightlyOlderRangeObstacleIsNotSilentlyErasedByFloorFree() {
        // A measured obstacle and the confirming floor rays arrive in the same frame. The range
        // sample is stamped a few milliseconds before the frame's capture time (normal producer
        // skew), which must not let the longer-lived floor FREE evidence win the cell.
        val fusion = VisionLocalMap()
        val camera = LocalCameraMount(0.0, 0.0)
        assertTrue(fusion.accept(floorFrame(1000, null),
            LocalRobotPose(0.0, 0.0, 0.0, 1000, "boot-a"), camera))
        assertTrue(fusion.accept(floorFrame(1400, 1300),
            LocalRobotPose(0.0, 0.0, 0.0, 1400, "boot-a"), camera))
        assertEquals(LocalCellState.BLOCKED,
            fusion.map.sample(.55, 0.0, 1400, "boot-a").state)
    }

    @Test fun freshBlockedOutlivesLaterFloorFreeFramesUntilItExpires() {
        val fusion = VisionLocalMap()
        val camera = LocalCameraMount(0.0, 0.0)
        fun frame(t: Long, obstacleAt: Long?) = floorFrame(t, obstacleAt)
        fun put(t: Long, obstacleAt: Long? = null) =
            fusion.accept(frame(t, obstacleAt),
                LocalRobotPose(0.0, 0.0, 0.0, t, "boot-a"), camera)
        assertTrue(put(1000, 900))
        // Blocked evidence stays through the depth TTL even while floor rays keep confirming.
        assertTrue(put(1400))
        assertEquals(LocalCellState.BLOCKED,
            fusion.map.sample(.55, 0.0, 1400, "boot-a").state)
        assertTrue(put(1800))
        assertEquals(LocalCellState.BLOCKED,
            fusion.map.sample(.55, 0.0, 1800, "boot-a").state)
        // Once the obstacle evidence expires, confirmed floor can be mapped again.
        assertTrue(put(4000))
        assertEquals(LocalCellState.FREE,
            fusion.map.sample(.55, 0.0, 4000, "boot-a").state)
    }

    @Test fun cameraSwitchOrPoseMismatchCannotWriteMap() {
        val fusion = VisionLocalMap()
        val pose = LocalRobotPose(0.0, 0.0, 0.0, 1000, "boot-a")
        val frame = LocalVisualObservation(1000, "boot-a", false, true, emptyList(), emptyList())
        assertFalse(fusion.accept(frame, pose, LocalCameraMount(0.0, 0.0)))
        assertFalse(fusion.accept(frame.copy(cameraFrontFacing = true),
            pose.copy(timestampMs = 1300), LocalCameraMount(0.0, 0.0)))
    }
}
