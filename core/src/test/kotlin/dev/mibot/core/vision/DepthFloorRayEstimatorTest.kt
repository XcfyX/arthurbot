package dev.mibot.core.vision

import dev.mibot.core.state.BoundingBox
import dev.mibot.core.state.DetectedObject
import org.junit.Assert.*
import org.junit.Test
import kotlin.math.atan
import kotlin.math.tan

class DepthFloorRayEstimatorTest {
    @Test fun downwardViewValidatesCloserFloorAndStopsAtDepthDiscontinuity() {
        val down = intrinsics.copy(cameraHeightM = .1, pitchDownRad = 23.3 * Math.PI / 180)
        val floor = syntheticFloor(down)
        val rays = DepthFloorRayEstimator.estimate(floor, 320, 320, down, emptyList(), 1000)
        assertTrue(rays.isNotEmpty())
        assertTrue(rays.all { it.nearestM in .10.. .11 })
        val left = rays.first()
        val pixelSlope = (160.0 - (.14 * 319).toInt()) / down.focalLengthPx
        val forward = left.nearestM * kotlin.math.cos(left.bearingRad)
        val actualLeft = left.originLeftM + left.nearestM * kotlin.math.sin(left.bearingRad)
        assertEquals(pixelSlope * (forward * kotlin.math.cos(down.pitchDownRad) +
            down.cameraHeightM * kotlin.math.sin(down.pitchDownRad)), actualLeft, .000001)
        for (i in floor.indices) {
            val angle = down.pitchDownRad + atan((i / 320 - down.principalPointYPx) / down.focalLengthPx)
            if (angle > 0 && down.cameraHeightM / tan(angle) < .12) floor[i] *= 2f
        }
        val interrupted = DepthFloorRayEstimator.estimate(floor, 320, 320, down, emptyList(), 1000)
        assertTrue(interrupted.isNotEmpty())
        assertTrue(interrupted.all { it.nearestM >= .12 })
    }

    private val intrinsics = CameraIntrinsics(
        focalLengthPx = 250.0, imageWidthPx = 320, imageHeightPx = 320,
        principalPointXPx = 160.0, principalPointYPx = 160.0,
        cameraHeightM = .25, pitchDownRad = .25,
    )
    private fun syntheticFloor(camera: CameraIntrinsics = intrinsics): FloatArray = FloatArray(320 * 320) { i ->
        val y = i / 320
        val down = camera.pitchDownRad + atan((y - camera.principalPointYPx) / camera.focalLengthPx)
        if (down <= 0.02) 0.1f else (1.0 + 2.5 * tan(down) / camera.cameraHeightM).toFloat()
    }

    @Test fun measuredFloorSlopeRequiredBeforeAnyFreeEvidence() {
        val raw = syntheticFloor()
        val rays = DepthFloorRayEstimator.estimate(raw, 320, 320, intrinsics, emptyList(), 1000)
        assertTrue(rays.size >= 3)
        assertTrue(rays.all { it.farthestM > it.nearestM && it.confidence <= .8 })
        assertTrue(DepthFloorRayEstimator.estimate(FloatArray(320 * 320) { 1f },
            320, 320, intrinsics, emptyList(), 1000).isEmpty())
    }

    @Test fun obstacleBoxMasksAffectedSectorEvenOnSyntheticFloor() {
        val box = DetectedObject("chair", .95,
            BoundingBox(.42, .48, .58, .84))
        val rays = DepthFloorRayEstimator.estimate(syntheticFloor(),
            320, 320, intrinsics, listOf(box), 1000)
        assertTrue(rays.none { kotlin.math.abs(it.bearingRad) < .03 })
        assertTrue(rays.isNotEmpty())
    }

    @Test fun absentCalibrationAndInvalidModelReturnNothing() {
        val raw = syntheticFloor()
        assertTrue(DepthFloorRayEstimator.estimate(raw, 320, 320, null, emptyList(), 1000).isEmpty())
        assertTrue(DepthFloorRayEstimator.estimate(raw, 120, 300, intrinsics, emptyList(), 1000).isEmpty())
    }

    @Test fun lowMountedMi9StillHasEnoughGroundSamples() {
        val low = intrinsics.copy(cameraHeightM = .045, pitchDownRad = -.0086)
        val rays = DepthFloorRayEstimator.estimate(syntheticFloor(low), 320, 320, low, emptyList(), 1000)
        assertTrue(rays.size >= 3)
        assertTrue(rays.all { it.farthestM > .8 && it.nearestM < .25 })
        assertTrue(DepthFloorRayEstimator.estimate(FloatArray(320 * 320) { 1f },
            320, 320, low, emptyList(), 1000).isEmpty())
    }
}
