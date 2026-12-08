package dev.mibot.core.vision

import dev.mibot.core.state.BoundingBox
import org.junit.Assert.*
import org.junit.Test
import kotlin.math.atan
import kotlin.math.tan

class GroundContactCalibrationTest {
    private val camera = CameraIntrinsics(484.0, 640, 480, 320.0, 240.0, .05, -.054)
    private fun contact(actualM: Double) =
        (255.0 + camera.focalLengthPx * tan(atan(camera.cameraHeightM / actualM) - camera.pitchDownRad)) / 480

    @Test fun oneMeasuredContactCorrectsCentreAndPredictsIndependentDistance() {
        val cy = groundContactPrincipalPointY(contact(.70), .70, camera)!!
        assertEquals(255.0, cy, .000001)
        val box = BoundingBox(.2, .0, .5, contact(1.09))
        val range = groundContactRange(box, camera.copy(principalPointYPx = cy), 1000)
        assertEquals(1.09, (range as RangingOutcome.Measured).distance.meters, .000001)
        // Fitting the centre does not lower the original uncertainty contract.
        assertTrue(range.distance.uncertaintyMeters > .35)
    }

    @Test fun clippedFeetOrImplausibleOpticalCorrectionCannotFit() {
        assertNull(groundContactPrincipalPointY(1.0, .70, camera))
        assertNull(groundContactPrincipalPointY(.9, 1.09, camera))
        assertNull(groundContactPrincipalPointY(.66, Double.NaN, camera))
    }

    @Test fun downwardMountCanCalibrateVisibleContactsAboveImageCentre() {
        val down = camera.copy(cameraHeightM = .1, pitchDownRad = 23.3 * Math.PI / 180)
        val bottom = (250.0 + down.focalLengthPx *
            tan(atan(down.cameraHeightM / .88) - down.pitchDownRad)) / 480
        assertTrue(bottom < .5)
        assertEquals(250.0, groundContactPrincipalPointY(bottom, .88, down)!!, .00001)
        assertNull(groundContactPrincipalPointY(.01, .88, down))
    }
}
