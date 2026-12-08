package dev.mibot.core.vision

import dev.mibot.core.state.BoundingBox
import kotlin.math.PI
import kotlin.math.atan
import kotlin.math.tan
import kotlin.test.*

class MonocularRangingTest {

    /** Synthetic level camera: 500px focal, 480p, optical center 0.12m above the floor, no tilt. */
    private fun intrinsics(
        f: Double = 500.0,
        heightM: Double = 0.12,
        pitch: Double = 0.0,
        heightSigma: Double = 0.02,
        pitchSigma: Double = 0.02,
        edgeSigma: Double = 2.0,
    ) = CameraIntrinsics(f, 640, 480, 320.0, 240.0, heightM, pitch,
        heightUncertaintyM = heightSigma, pitchUncertaintyRad = pitchSigma, bottomEdgeUncertaintyPx = edgeSigma)

    /** Build the box whose bottom edge lands exactly at ground distance [d] for the given camera. */
    private fun groundBox(d: Double, cam: CameraIntrinsics = intrinsics()): BoundingBox {
        val yPx = cam.principalPointYPx + cam.focalLengthPx * tan(atan(cam.cameraHeightM / d) - cam.pitchDownRad)
        val bottom = (yPx / cam.imageHeightPx).coerceIn(0.001, 0.999)
        return BoundingBox(0.4, (bottom - 0.3).coerceAtLeast(0.001), 0.6, bottom)
    }

    /** Box whose projected height corresponds to a [realHeightM] object at distance [d]. */
    private fun knownHeightBox(realHeightM: Double, d: Double, cam: CameraIntrinsics, top: Double = 0.05): BoundingBox {
        val hPx = cam.focalLengthPx * realHeightM / d
        val bottom = (top + hPx / cam.imageHeightPx).coerceAtMost(0.999)
        return BoundingBox(0.45, top, 0.55, bottom)
    }

    private fun measured(outcome: RangingOutcome): MetricDistance {
        assertTrue(outcome is RangingOutcome.Measured, "expected a measurement, got $outcome")
        return (outcome as RangingOutcome.Measured).distance
    }

    private fun failure(outcome: RangingOutcome): RangingFailure {
        assertTrue(outcome is RangingOutcome.Unavailable, "expected UNAVAILABLE, got $outcome")
        assertTrue((outcome as RangingOutcome.Unavailable).reason.isNotBlank())
        return outcome.failure
    }

    // ---- 地面接触测距：已知几何下数值正确 ----------------------------------------

    @Test fun groundContactRecoversKnownGeometry() {
        val cam = intrinsics()
        for (truth in listOf(0.5, 1.0, 2.0, 3.0, 6.0)) {
            val d = measured(groundContactRange(groundBox(truth, cam), cam, 1000, confidence = 0.8))
            assertEquals(truth, d.meters, 0.02, "ground contact should recover ${truth}m")
            assertEquals(DistanceSource.MONOCULAR_GROUND_CONTACT, d.source)
            assertEquals(1000L, d.timestampMs)
            assertTrue(d.uncertaintyMeters > 0.0, "a calibrated estimate must carry a non-zero bound")
        }
    }

    @Test fun tiltedCameraGeometryIsStillExact() {
        val cam = intrinsics(pitch = 0.15) // looking down ~8.6 degrees
        for (truth in listOf(0.8, 2.0, 4.0)) {
            val d = measured(groundContactRange(groundBox(truth, cam), cam, 1000))
            assertEquals(truth, d.meters, 0.02, "pitch must be accounted for at ${truth}m")
        }
    }

    @Test fun differentCameraHeightStillRoundTrips() {
        for (h in listOf(0.12, 0.30)) {
            val cam = intrinsics(heightM = h)
            val d = measured(groundContactRange(groundBox(2.0, cam), cam, 1000))
            assertEquals(2.0, d.meters, 0.02, "round trip at camera height ${h}m")
        }
    }

    // ---- 误差界随距离增大而变宽 --------------------------------------------------

    @Test fun uncertaintyWidensWithGroundDistance() {
        val cam = intrinsics()
        val sigmas = listOf(0.5, 1.0, 2.0, 4.0).map { measured(groundContactRange(groundBox(it, cam), cam, 1000)).uncertaintyMeters }
        for (i in 1 until sigmas.size) {
            assertTrue(sigmas[i] > sigmas[i - 1], "sigma must grow with distance: $sigmas")
        }
        // Far ranges become proportionally useless, which is exactly why we cap the working range.
        val near = measured(groundContactRange(groundBox(0.5, cam), cam, 1000))
        val far = measured(groundContactRange(groundBox(4.0, cam), cam, 1000))
        assertTrue(far.relativeUncertainty > near.relativeUncertainty)
    }

    @Test fun uncertaintyWidensWithKnownHeightDistance() {
        val cam = intrinsics(f = 200.0)
        val sigmas = listOf(1.0, 2.0, 3.0, 4.0).map {
            measured(knownHeightRange(knownHeightBox(1.7, it, cam), 1.7, 0.05, cam, 1000)).uncertaintyMeters
        }
        for (i in 1 until sigmas.size) {
            assertTrue(sigmas[i] > sigmas[i - 1], "sigma must grow with distance: $sigmas")
        }
    }

    // ---- 已知高度相似三角形测距 --------------------------------------------------

    @Test fun knownHeightRecoversKnownGeometry() {
        val cam = intrinsics(f = 200.0)
        for (truth in listOf(1.0, 2.0, 3.0)) {
            val d = measured(knownHeightRange(knownHeightBox(1.7, truth, cam), 1.7, 0.05, cam, 1000, confidence = 0.6))
            assertEquals(truth, d.meters, 0.02, "known-height should recover ${truth}m")
            assertEquals(DistanceSource.MONOCULAR_KNOWN_HEIGHT, d.source)
        }
        // A wrong real height scales the answer proportionally - documented failure mode.
        val wrong = measured(knownHeightRange(knownHeightBox(1.7, 3.0, cam), 1.4, 0.05, cam, 1000))
        assertEquals(3.0 * 1.4 / 1.7, wrong.meters, 0.05)
    }

    // ---- 缺失/不合理标定 → UNAVAILABLE 且给出原因 --------------------------------

    @Test fun missingCalibrationReturnsUnavailableWithReason() {
        val box = groundBox(2.0)
        assertEquals(RangingFailure.NO_CALIBRATION, failure(groundContactRange(box, null, 1000)))
        assertEquals(RangingFailure.NO_CALIBRATION, failure(groundContactRange(box, intrinsics(f = 0.0), 1000)))
        assertEquals(RangingFailure.NO_CALIBRATION, failure(knownHeightRange(box, 1.7, 0.05, null, 1000)))
        assertEquals(RangingFailure.NO_CALIBRATION, failure(knownHeightRange(box, 1.7, 0.05, intrinsics(f = 0.0), 1000)))
    }

    @Test fun nonsensicalCalibrationReturnsUnavailable() {
        val box = groundBox(2.0)
        assertEquals(RangingFailure.INVALID_GEOMETRY, failure(groundContactRange(box, intrinsics(heightM = 0.0), 1000)))
        assertEquals(RangingFailure.INVALID_GEOMETRY, failure(groundContactRange(box, intrinsics(pitch = PI / 2), 1000)))
        assertEquals(RangingFailure.INVALID_GEOMETRY, failure(groundContactRange(box, intrinsics(edgeSigma = -1.0), 1000)))
        assertFalse(intrinsics(heightM = 0.0).isUsable())
    }

    @Test fun uncalibratedRangingProducesUnavailableDepthNotGuessedMeters() {
        val estimate = groundContactRange(groundBox(2.0), null, 1234).asDepthEstimate(1234)
        assertEquals(DepthAvailability.UNAVAILABLE, estimate.availability)
        assertNull(estimate.metric, "an uncalibrated path must never invent meters")
        assertNotNull(estimate.reason)
        val measuredEstimate = groundContactRange(groundBox(2.0), intrinsics(), 1234).asDepthEstimate(1234)
        assertEquals(DepthAvailability.CALIBRATED, measuredEstimate.availability)
        assertEquals(2.0, measuredEstimate.metric!!.meters, 0.02)
    }

    // ---- 明确记录的失效条件 ------------------------------------------------------

    @Test fun contactPointAboveHorizonNeverMeetsTheFloor() {
        val aboveHorizon = BoundingBox(0.4, 0.1, 0.6, 0.45) // bottom above the image center / horizon
        assertEquals(RangingFailure.ABOVE_HORIZON, failure(groundContactRange(aboveHorizon, intrinsics(), 1000)))
    }

    @Test fun farObjectsAreRejectedInsteadOfReportedConfidently() {
        val cam = intrinsics()
        assertEquals(RangingFailure.OUT_OF_RANGE, failure(groundContactRange(groundBox(13.0, cam), cam, 1000)))
        // A tiny far blob is also refused by the known-height path.
        val tiny = BoundingBox(0.49, 0.50, 0.51, 0.505)
        assertEquals(RangingFailure.OUT_OF_RANGE, failure(knownHeightRange(tiny, 1.7, 0.05, cam, 1000)))
    }

    @Test fun tooCloseContactIsRejected() {
        // Tall, steeply-pitched camera: the contact pixel sits very low in frame -> sub-minimum range.
        val cam = intrinsics(heightM = 0.30, pitch = 1.0)
        val tooClose = BoundingBox(0.4, 0.3, 0.6, 0.999)
        assertEquals(RangingFailure.OUT_OF_RANGE, failure(groundContactRange(tooClose, cam, 1000)))
    }

    @Test fun knownHeightRejectsDegenerateAndInvalidObjectParameters() {
        val cam = intrinsics()
        val flat = BoundingBox(0.4, 0.5, 0.6, 0.5 + 1e-9)
        assertEquals(RangingFailure.OUT_OF_RANGE, failure(knownHeightRange(flat, 1.7, 0.05, cam, 1000)))
        assertEquals(RangingFailure.INVALID_GEOMETRY, failure(knownHeightRange(groundBox(2.0), 0.0, 0.05, cam, 1000)))
        assertEquals(RangingFailure.INVALID_GEOMETRY, failure(knownHeightRange(groundBox(2.0), -1.7, 0.05, cam, 1000)))
        assertEquals(RangingFailure.INVALID_GEOMETRY, failure(knownHeightRange(groundBox(2.0), Double.NaN, 0.05, cam, 1000)))
        assertEquals(RangingFailure.INVALID_GEOMETRY, failure(knownHeightRange(groundBox(2.0), 1.7, -0.05, cam, 1000)))
        assertEquals(RangingFailure.INVALID_GEOMETRY, failure(knownHeightRange(groundBox(2.0), 1.7, Double.NaN, cam, 1000)))
    }

    @Test fun nonFiniteIntrinsicsAreRejectedAtConstruction() {
        assertFailsWith<IllegalArgumentException> { CameraIntrinsics(Double.NaN, 640, 480, 320.0, 240.0, 0.12, 0.0) }
        assertFailsWith<IllegalArgumentException> { CameraIntrinsics(500.0, 640, 480, 320.0, 240.0, Double.POSITIVE_INFINITY, 0.0) }
        assertFailsWith<IllegalArgumentException> { CameraIntrinsics(500.0, 640, 480, 320.0, 240.0, 0.12, Double.NaN) }
        assertFailsWith<IllegalArgumentException> { CameraIntrinsics(500.0, 640, 480, 320.0, 240.0, 0.12, 0.0, pitchUncertaintyRad = Double.NEGATIVE_INFINITY) }
    }

    @Test fun badConfidenceAndRangeBoundsAreRejected() {
        val cam = intrinsics()
        assertFailsWith<IllegalArgumentException> { groundContactRange(groundBox(2.0), cam, 1000, confidence = 1.5) }
        assertFailsWith<IllegalArgumentException> { groundContactRange(groundBox(2.0), cam, 1000, confidence = Double.NaN) }
        assertFailsWith<IllegalArgumentException> { knownHeightRange(groundBox(2.0), 1.7, 0.05, cam, 1000, confidence = -0.1) }
        assertFailsWith<IllegalArgumentException> { groundContactRange(groundBox(2.0), cam, 1000, maxRangeM = 1.0, minRangeM = 2.0) }
    }
}
