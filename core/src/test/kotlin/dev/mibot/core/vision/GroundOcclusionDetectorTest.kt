package dev.mibot.core.vision

import org.junit.Assert.*
import org.junit.Test
import kotlin.math.abs
import kotlin.math.atan
import kotlin.math.tan

/**
 * The detector must find an unclassified upright box on a flat floor using only
 * camera geometry plus *within-frame* relative inverse depth. These tests build a
 * synthetic frame whose profile is exactly inverseDepth = a + b / range, which is
 * the form the detector fits, so the expected distance is known analytically.
 */
class GroundOcclusionDetectorTest {
    private val intrinsics = CameraIntrinsics(
        focalLengthPx = 250.0, imageWidthPx = 320, imageHeightPx = 320,
        principalPointXPx = 160.0, principalPointYPx = 160.0,
        cameraHeightM = .25, pitchDownRad = .25,
    )
    /** Measured Mi9 mount: 4.5 cm above the floor, essentially level. */
    private val lowMount = intrinsics.copy(cameraHeightM = .045, pitchDownRad = -.0086)

    private fun inverseDepthFor(rangeM: Double): Float = (1.0 + 2.5 / rangeM).toFloat()

    private fun groundRange(row: Int, camera: CameraIntrinsics): Double {
        val down = camera.pitchDownRad + atan((row - camera.principalPointYPx) / camera.focalLengthPx)
        return camera.cameraHeightM / tan(down)
    }

    private fun flatFloor(camera: CameraIntrinsics = intrinsics, size: Int = 320): FloatArray =
        FloatArray(size * size) { i ->
            val y = i / size
            val down = camera.pitchDownRad + atan((y - camera.principalPointYPx) / camera.focalLengthPx)
            if (down <= .01) 0.1f else inverseDepthFor(groundRange(y, camera))
        }

    /**
     * A flat floor plus an upright slab standing at [slabM] between two bearings.
     * Every visible pixel of the slab is at that single distance, and it hides the
     * floor rows behind it — exactly what a cardboard box does.
     */
    private fun floorWithSlab(
        slabM: Double,
        leftRad: Double,
        rightRad: Double,
        camera: CameraIntrinsics = intrinsics,
        size: Int = 320,
    ): FloatArray = FloatArray(size * size) { i ->
        val x = i % size
        val y = i / size
        val down = camera.pitchDownRad + atan((y - camera.principalPointYPx) / camera.focalLengthPx)
        if (down <= .01) {
            0.1f
        } else {
            // Bearing is positive to the left, matching DepthFloorRayEstimator.
            val bearing = atan((camera.principalPointXPx - x) / camera.focalLengthPx)
            val ground = groundRange(y, camera)
            val onSlab = bearing in leftRad..rightRad && ground > slabM
            if (onSlab) inverseDepthFor(slabM) else inverseDepthFor(ground)
        }
    }

    @Test fun unclassifiedSlabIsMeasuredAtItsOwnDistance() {
        val hits = GroundOcclusionDetector.detect(
            floorWithSlab(.90, -.12, .12), 320, 320, intrinsics, 1000)
        assertTrue("expected ground occlusion hits", hits.isNotEmpty())
        // The slab is a vertical face: every accepted bin must agree on its range.
        assertTrue("ranges=${hits.map { it.rangeM }}",
            hits.all { abs(it.rangeM - .90) < .10 })
        assertTrue(hits.all { abs(it.bearingRad) < .18 })
        assertTrue(hits.all { it.observedAtMs == 1000L })
        assertTrue(hits.all { it.confidence >= .45 })
    }

    @Test fun aSlabAtThePlannedFieldDistanceIsAlsoFound() {
        // 110 cm is the distance of the real cardboard box in front of the robot.
        val hits = GroundOcclusionDetector.detect(
            floorWithSlab(1.10, -.12, .12), 320, 320, intrinsics, 2000)
        assertTrue("expected hits at 1.1 m", hits.isNotEmpty())
        assertTrue("ranges=${hits.map { it.rangeM }}",
            hits.all { abs(it.rangeM - 1.10) < .15 })
    }

    @Test fun theMeasuredLowMountStillFindsASlab() {
        val hits = GroundOcclusionDetector.detect(
            floorWithSlab(1.10, -.12, .12, lowMount), 320, 320, lowMount, 3000)
        assertTrue("expected low-mount hits", hits.isNotEmpty())
        assertTrue(hits.all { it.rangeM in .55..1.75 })
    }

    @Test fun openFloorProducesNoObstacle() {
        assertTrue(GroundOcclusionDetector.detect(flatFloor(), 320, 320, intrinsics, 1000).isEmpty())
    }

    @Test fun surfacesCloserThanTheChassisLipAreNotObstacles() {
        // The near limit exists so a surface the camera cannot resolve as an object cannot
        // claim a precise range. Below it, nothing is reported.
        assertTrue(GroundOcclusionDetector.detect(
            floorWithSlab(.20, -.4, .4), 320, 320, intrinsics, 1000).isEmpty())
    }

    @Test fun aDeliberateNearObstacleIsStillReported() {
        // A standing object at arm's length is exactly what the imminent-obstacle STOP
        // needs to see; the near limit must not swallow it.
        val hits = GroundOcclusionDetector.detect(
            floorWithSlab(.35, -.12, .12), 320, 320, intrinsics, 1000)
        assertTrue("near obstacle was not reported", hits.isNotEmpty())
        assertEquals(.35, hits.minByOrNull { kotlin.math.abs(it.bearingRad) }!!.rangeM, .08)
    }

    @Test fun onlyTheSlabSectorIsReported() {
        val hits = GroundOcclusionDetector.detect(
            floorWithSlab(.90, .25, .55), 320, 320, intrinsics, 1000)
        assertTrue(hits.isNotEmpty())
        // A slab on the left must not create hits in front of the robot.
        assertTrue("bearings=${hits.map { it.bearingRad }}",
            hits.none { it.bearingRad < .15 })
    }

    @Test fun aFrameThatIsOneNearSurfaceIsNotAWallOfObstacles() {
        // A textureless constant depth is not a floor: no profile, no claims.
        val wall = FloatArray(320 * 320) { inverseDepthFor(.50) }
        assertTrue(GroundOcclusionDetector.detect(wall, 320, 320, intrinsics, 1000).isEmpty())
        // A surface so close that it swallows almost the whole ground band means the
        // profile is wrong (robot lifted, wall in front, pitch changed) — reject the frame
        // rather than report a wall of obstacles.
        val engulfing = floorWithSlab(.35, -1.0, 1.0)
        assertTrue(GroundOcclusionDetector.detect(engulfing, 320, 320, intrinsics, 1000).isEmpty())
    }

    @Test fun absentCalibrationOrBadBufferProducesNothing() {
        val frame = floorWithSlab(.90, -.12, .12)
        assertTrue(GroundOcclusionDetector.detect(frame, 320, 320, null, 1000).isEmpty())
        assertTrue(GroundOcclusionDetector.detect(frame, 120, 300, intrinsics, 1000).isEmpty())
        assertTrue(GroundOcclusionDetector.detect(FloatArray(10), 320, 320, intrinsics, 1000).isEmpty())
    }

    @Test fun everyDetectedHitSurvivesTheProjectionGate() {
        // A detection that LocalMetricObstacleProjection rejects would never become a
        // BLOCKED cell, which is the whole point, so check the real gate end to end.
        for (slabM in listOf(.90, 1.10, 1.40)) {
            val hits = GroundOcclusionDetector.detect(
                floorWithSlab(slabM, -.12, .12), 320, 320, intrinsics, 1000)
            assertTrue("no hits at $slabM m", hits.isNotEmpty())
            val grid = dev.mibot.core.navigation.RollingLocalGrid()
            grid.updatePose(0.0, 0.0, "esp-boot-1")
            val pose = dev.mibot.core.navigation.LocalRobotPose(0.0, 0.0, 0.0, 1000, "esp-boot-1")
            val mount = dev.mibot.core.navigation.LocalCameraMount(0.0, 0.0, 0.0)
            for (hit in hits) {
                val distance = MetricDistance(hit.rangeM, hit.uncertaintyMeters,
                    DistanceSource.MONOCULAR_FLOOR_OCCLUSION, hit.observedAtMs, hit.confidence)
                val obstacle = dev.mibot.core.navigation.LocalMetricObstacle(
                    distance, hit.bearingRad, .12, false, calibrationVerified = true)
                val projected = dev.mibot.core.navigation.LocalMetricObstacleProjection
                    .recordBlocked(grid, pose, mount, obstacle, 1050)
                assertNotNull("gate rejected a hit at ${hit.rangeM} m", projected)
            }
            val blocked = grid.snapshot(1050, "esp-boot-1")
                .filter { it.state == dev.mibot.core.navigation.LocalCellState.BLOCKED }
            assertTrue("no BLOCKED cell at $slabM m", blocked.isNotEmpty())
            // The BLOCKED footprint must sit on the slab, not somewhere else: it may be
            // widened by its own uncertainty half-width towards the robot (which is the
            // safe direction), but it must not reach past the slab or stay near the origin.
            fun radiusOf(it: dev.mibot.core.navigation.LocalGridSample) = kotlin.math.hypot(
                (it.xCell + .5) * grid.cellSizeM, (it.yCell + .5) * grid.cellSizeM)
            val nearest = blocked.minOf { radiusOf(it) }
            val farthest = blocked.maxOf { radiusOf(it) }
            assertTrue("nearest BLOCKED at $nearest m for a $slabM m slab", nearest <= slabM + .30)
            assertTrue("farthest BLOCKED at $farthest m for a $slabM m slab", farthest >= slabM * .6)
        }
    }
}
