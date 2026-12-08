package dev.mibot.core.vision

import dev.mibot.core.state.BoundingBox
import dev.mibot.core.state.DetectedObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class GroundContactCandidatesTest {
    private val camera = CameraIntrinsics(
        focalLengthPx = 600.0, imageWidthPx = 480, imageHeightPx = 640,
        principalPointXPx = 240.0, principalPointYPx = 320.0,
        cameraHeightM = 0.28, pitchDownRad = 0.25
    )

    @Test fun noCalibrationMeansNoRange() {
        val chair = DetectedObject("chair", 0.95, BoundingBox(.2, .4, .5, .75))
        assertTrue(groundContactCandidates(listOf(chair), null, 1000).isEmpty())
    }

    @Test fun onlyPlausibleFloorContactsBecomeUnverifiedCandidates() {
        val chair = DetectedObject("chair", .9, BoundingBox(.2, .4, .5, .75))
        val tv = DetectedObject("tv", .98, BoundingBox(.5, .4, .8, .77))
        val cutOff = DetectedObject("person", .99, BoundingBox(.3, .1, .55, .99))
        val result = groundContactCandidates(listOf(chair, tv, cutOff), camera, 1000)
        assertEquals(1, result.size)
        assertEquals("chair", result.single().className)
        assertTrue(result.single().distance.meters > 0)
        assertEquals(DistanceSource.MONOCULAR_GROUND_CONTACT, result.single().distance.source)
        assertEquals(1000L, result.single().distance.timestampMs)
        assertTrue(result.single().distance.confidence <= .45)
    }

    @Test fun unknownOrAboveHorizonNeverGeneratesMeasurements() {
        val distant = DetectedObject("chair", .9, BoundingBox(.1, .1, .5, .59))
        val level = camera.copy(pitchDownRad = -0.6)
        assertTrue(groundContactCandidates(listOf(distant), level, 2000).isEmpty())
    }

    @Test fun croppedChairBackDoesNotDiscardVisibleFeet() {
        val chair = DetectedObject("chair", .7, BoundingBox(.15, .0, .59, .66))
        assertEquals(1, groundContactCandidates(listOf(chair), camera, 3000).size)
        assertTrue(groundContactCandidates(listOf(chair.copy(
            boundingBox = BoundingBox(.15, .0, .59, 1.0))), camera, 3000).isEmpty())
    }
}
