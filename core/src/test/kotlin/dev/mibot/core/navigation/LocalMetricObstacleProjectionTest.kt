package dev.mibot.core.navigation

import dev.mibot.core.vision.DistanceSource
import dev.mibot.core.vision.MetricDistance
import org.junit.Assert.*
import org.junit.Test
import kotlin.math.PI

class LocalMetricObstacleProjectionTest {
    private val pose = LocalRobotPose(0.0, 0.0, 0.0, 1000, "esp-boot-1")
    private val camera = LocalCameraMount(0.0, 0.0, 0.0)
    private val range = MetricDistance(0.70, 0.05, DistanceSource.MONOCULAR_GROUND_CONTACT, 1000, 0.8)
    private val hit = LocalMetricObstacle(range, 0.0, 0.10, false, calibrationVerified = true)

    @Test fun unverifiedOrStaleDistanceDoesNotWriteAnyMapCell() {
        val map = RollingLocalGrid()
        map.updatePose(0.0, 0.0, "esp-boot-1")
        assertNull(LocalMetricObstacleProjection.recordBlocked(map, pose, camera,
            hit.copy(calibrationVerified = false), 1050))
        assertNull(LocalMetricObstacleProjection.recordBlocked(map, pose, camera, hit, 2300))
        assertNull(LocalMetricObstacleProjection.recordBlocked(map,
            pose.copy(epoch = "other-boot"), camera, hit, 1050))
        assertTrue(map.snapshot(1050, "esp-boot-1").isEmpty())
    }

    @Test fun validObstacleProjectsFromRobotYawWithCameraOffset() {
        val map = RollingLocalGrid()
        map.updatePose(0.0, 0.0, "esp-boot-1")
        val rotated = pose.copy(headingRad = PI / 2)
        val mount = LocalCameraMount(forwardM = .1, leftM = 0.0)
        val result = LocalMetricObstacleProjection.recordBlocked(map, rotated, mount, hit, 1050)
        assertNotNull(result)
        assertEquals(0.0, result!!.xM, 1e-6)
        assertEquals(.8, result.yM, 1e-6)
        assertEquals(LocalCellState.BLOCKED, map.sample(0.0, .8, 1050, pose.epoch).state)
        assertEquals(LocalCellState.UNKNOWN, map.sample(.0, -.8, 1050, pose.epoch).state)
    }

    @Test fun expiredDynamicObstacleReturnsUnknownNotFree() {
        val map = RollingLocalGrid()
        map.updatePose(0.0, 0.0, "esp-boot-1")
        val moving = hit.copy(isDynamic = true)
        assertNotNull(LocalMetricObstacleProjection.recordBlocked(map, pose, camera, moving, 1100))
        assertEquals(LocalCellState.BLOCKED, map.sample(.7, .0, 1100, pose.epoch).state)
        // Evidence must outlive the depth refresh interval, or the cell blinks between two
        // identical detections. 701 ms after a capture is inside that window.
        assertEquals(LocalCellState.BLOCKED, map.sample(.7, .0, 1801, pose.epoch).state)
        // Well past retention, stale dynamic evidence must not persist.
        assertEquals(LocalCellState.UNKNOWN, map.sample(.7, .0, 6000, pose.epoch).state)
        assertEquals(LocalCellState.UNKNOWN, map.sample(.3, .0, 1100, pose.epoch).state)
    }

    @Test fun floorOcclusionRangeErrorDoesNotBecomeLateralWall() {
        val map = RollingLocalGrid()
        map.updatePose(0.0, 0.0, "esp-boot-1")
        val uncertain = hit.copy(distance = MetricDistance(1.0, .28,
            DistanceSource.MONOCULAR_FLOOR_OCCLUSION, 1000, .60),
            obstacleRadiusM = .12)
        val projected = LocalMetricObstacleProjection.recordBlocked(
            map, pose, camera, uncertain, 1050)
        assertNotNull(projected)
        assertEquals(LocalCellState.BLOCKED, map.sample(.7, .0, 1050, pose.epoch).state)
        assertEquals(LocalCellState.BLOCKED, map.sample(1.3, .0, 1050, pose.epoch).state)
        // The side gap stays UNKNOWN, not falsely marked as FREE.
        assertEquals(LocalCellState.UNKNOWN, map.sample(1.0, .3, 1050, pose.epoch).state)
        val circular = uncertain.copy(distance = uncertain.distance.copy(
            source = DistanceSource.MONOCULAR_GROUND_CONTACT))
        val legacy = RollingLocalGrid()
        legacy.updatePose(0.0, 0.0, pose.epoch)
        assertNotNull(LocalMetricObstacleProjection.recordBlocked(
            legacy, pose, camera, circular, 1050))
        assertEquals(LocalCellState.BLOCKED, legacy.sample(1.0, .3, 1050, pose.epoch).state)
    }

    @Test fun lostPoseAlignmentAndVeryUncertainRangeAreRejected() {
        val map = RollingLocalGrid()
        map.updatePose(0.0, 0.0, "esp-boot-1")
        assertNull(LocalMetricObstacleProjection.recordBlocked(map,
            pose.copy(timestampMs = 200), camera, hit, 1050))
        assertNull(LocalMetricObstacleProjection.recordBlocked(map, pose, camera,
            hit.copy(distance = range.copy(uncertaintyMeters = 0.5)), 1050))
        assertTrue(map.snapshot(1050, pose.epoch).isEmpty())
    }
    @Test fun rotationSweepUsesVisibleSurfaceRatherThanAddingObjectRadius() {
        val outside = LocalMetricObstacle(
            MetricDistance(.25, .03, DistanceSource.MONOCULAR_FLOOR_OCCLUSION, 1000, .6),
            0.0, .12, false, true)
        assertFalse(LocalMetricObstacleProjection.overlapsRotation(
            LocalCameraMount(0.0, 0.0), outside, .161421356))
        val touching = outside.copy(distance = outside.distance.copy(meters = .10))
        assertTrue(LocalMetricObstacleProjection.overlapsRotation(
            LocalCameraMount(0.0, 0.0), touching, .161421356))
        assertTrue(LocalMetricObstacleProjection.overlapsRotation(
            LocalCameraMount(0.0, 0.0),
            outside.copy(calibrationVerified = false), .161421356))
    }

}
