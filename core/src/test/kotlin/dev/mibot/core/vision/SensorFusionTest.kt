package dev.mibot.core.vision

import kotlin.test.*

class SensorFusionTest {

    private fun vision(distanceM: Double, ts: Long = 1000, confidence: Double = 0.8,
        uncertainty: Double = 0.2, method: RangingMethod = RangingMethod.GROUND_CONTACT) =
        DistanceInput(RangeSource.VISION_MONOCULAR, distanceM, uncertainty, ts, confidence, method)

    private fun tof(distanceM: Double, ts: Long = 1000, confidence: Double = 0.9, uncertainty: Double = 0.05) =
        DistanceInput(RangeSource.TOF, distanceM, uncertainty, ts, confidence)

    private fun odometry(distanceM: Double, ts: Long = 1000, confidence: Double = 0.6, uncertainty: Double = 0.3) =
        DistanceInput(RangeSource.ODOMETRY, distanceM, uncertainty, ts, confidence)

    private fun imu(pitchDownRad: Double = 0.05, gravityValid: Boolean = true, ts: Long = 1000, confidence: Double = 0.9) =
        AttitudeInput(pitchDownRad, gravityValid, ts, confidence)

    private fun cfg(now: Long = 1100, age: Long = 400, minConf: Double = 0.25, agree: Double = 0.35) =
        FusionConfig(now, age, minConf, agree)

    // ---- 状态枚举本身没有 FREE ---------------------------------------------------

    @Test fun rangeStateHasNoFreeOrClearMember() {
        val names = RangeState.entries.map { it.name }
        assertFalse(names.contains("FREE"))
        assertFalse(names.contains("CLEAR"))
        assertEquals(listOf("CALIBRATED", "UNKNOWN"), names)
    }

    // ---- 单源与多源一致 ----------------------------------------------------------

    @Test fun singleSourceIsCalibratedAndKeepsProvenance() {
        val fused = SensorFusion.fuse(listOf(tof(2.0)), cfg())
        assertEquals(RangeState.CALIBRATED, fused.state)
        assertEquals(listOf(RangeSource.TOF), fused.contributors)
        assertEquals(DistanceSource.TOF_SENSOR, fused.distance!!.source)
        assertEquals(2.0, fused.distance!!.meters, 1e-9)
        assertTrue(fused.rejected.isEmpty())
    }

    @Test fun visionAndTofAgreeingFuseWithBothContributors() {
        val fused = SensorFusion.fuse(listOf(vision(2.0), tof(2.2)), cfg())
        assertEquals(RangeState.CALIBRATED, fused.state)
        assertEquals(setOf(RangeSource.VISION_MONOCULAR, RangeSource.TOF), fused.contributors.toSet())
        assertEquals(DistanceSource.FUSED, fused.distance!!.source)
        // Weighted toward the more confident / tighter ToF but still between the two inputs.
        assertTrue(fused.distance!!.meters in 2.0..2.2, "fused=${fused.distance!!.meters}")
    }

    @Test fun higherConfidenceSourcePullsTheEstimate() {
        // Relax the agreement gate to isolate the weighting behaviour from the conflict rule.
        val fused = SensorFusion.fuse(listOf(vision(4.0, confidence = 0.3, uncertainty = 1.0), tof(2.0, confidence = 0.95)), cfg(agree = 1.5))
        assertEquals(RangeState.CALIBRATED, fused.state)
        val mean = fused.distance!!.meters
        assertTrue(mean < 2.5, "a low-confidence vision outlier must not drag the estimate to $mean")
        // Sanity: an unweighted average would sit at 3.0; weighting keeps us near the ToF.
        assertTrue(mean < 2.5)
    }

    // ---- 冲突降级为 UNKNOWN ------------------------------------------------------

    @Test fun conflictingSourcesDegradeToUnknownNotAnAverage() {
        val fused = SensorFusion.fuse(listOf(vision(2.0), tof(5.0)), cfg())
        assertEquals(RangeState.UNKNOWN, fused.state)
        assertNull(fused.distance, "a conflict must never produce a confident averaged number")
        assertTrue(fused.contributors.isEmpty())
        assertTrue(fused.reason.contains("conflict"), "reason=${fused.reason}")
    }

    @Test fun tofInconsistentWithVisionTakesTheUnknownPath() {
        // Consistency path
        assertTrue(SensorFusion.fuse(listOf(vision(2.0), tof(2.1)), cfg()).state == RangeState.CALIBRATED)
        // Inconsistency path
        val inconsistent = SensorFusion.fuse(listOf(vision(2.0), tof(4.0)), cfg())
        assertEquals(RangeState.UNKNOWN, inconsistent.state)
        assertNull(inconsistent.distance)
    }

    @Test fun threeWayConflictIsAlsoUnknown() {
        val fused = SensorFusion.fuse(listOf(vision(1.0), tof(3.0), odometry(6.0)), cfg())
        assertEquals(RangeState.UNKNOWN, fused.state)
        assertNull(fused.distance)
    }

    // ---- 时间对齐与过期判定 ------------------------------------------------------

    @Test fun staleSamplesAreRejected() {
        val fused = SensorFusion.fuse(listOf(tof(2.0, ts = 1000)), cfg(now = 1500, age = 400))
        assertEquals(RangeState.UNKNOWN, fused.state)
        assertNull(fused.distance)
        assertEquals(1, fused.rejected.size)
        assertEquals(RangeSource.TOF, fused.rejected[0].source)
        assertTrue(fused.rejected[0].reason.contains("stale"))
    }

    @Test fun sampleExactlyAtMaxAgeIsStillAccepted() {
        val fused = SensorFusion.fuse(listOf(tof(2.0, ts = 1000)), cfg(now = 1400, age = 400))
        assertEquals(RangeState.CALIBRATED, fused.state)
    }

    @Test fun oneMillisecondPastTheAgeBoundaryIsRejected() {
        val fused = SensorFusion.fuse(listOf(tof(2.0, ts = 999)), cfg(now = 1400, age = 400))
        assertEquals(RangeState.UNKNOWN, fused.state)
        assertNull(fused.distance)
        assertTrue(fused.rejected.single().reason.contains("stale"))
    }

    @Test fun zeroMaxSampleAgeAcceptsOnlyTheExactInstant() {
        val at = SensorFusion.fuse(listOf(tof(2.0, ts = 1000)), FusionConfig(nowMs = 1000, maxSampleAgeMs = 0))
        assertEquals(RangeState.CALIBRATED, at.state)
        val past = SensorFusion.fuse(listOf(tof(2.0, ts = 999)), FusionConfig(nowMs = 1000, maxSampleAgeMs = 0))
        assertEquals(RangeState.UNKNOWN, past.state)
        assertTrue(past.rejected.single().reason.contains("stale"))
    }

    @Test fun futureTimestampsAreRejected() {
        val fused = SensorFusion.fuse(listOf(tof(2.0, ts = 1200)), cfg(now = 1100))
        assertEquals(RangeState.UNKNOWN, fused.state)
        assertTrue(fused.rejected.single().reason.contains("future"))
    }

    @Test fun oneMillisecondInTheFutureIsStillRejected() {
        val fused = SensorFusion.fuse(listOf(tof(2.0, ts = 1001)), cfg(now = 1000))
        assertEquals(RangeState.UNKNOWN, fused.state)
        assertNull(fused.distance)
        assertTrue(fused.rejected.single().reason.contains("future"))
    }

    @Test fun aStaleSourceDoesNotPoisonAFreshOne() {
        val fused = SensorFusion.fuse(listOf(tof(2.0, ts = 1000), vision(2.1, ts = 1080)), cfg(now = 1100, age = 60))
        assertEquals(RangeState.CALIBRATED, fused.state)
        assertEquals(listOf(RangeSource.VISION_MONOCULAR), fused.contributors)
        assertEquals(1, fused.rejected.size)
        assertEquals(RangeSource.TOF, fused.rejected.single().source)
    }

    // ---- 置信度与非法输入 --------------------------------------------------------

    @Test fun lowConfidenceSamplesAreRejected() {
        val fused = SensorFusion.fuse(listOf(tof(2.0, confidence = 0.1)), cfg(minConf = 0.25))
        assertEquals(RangeState.UNKNOWN, fused.state)
        assertTrue(fused.rejected.single().reason.contains("low confidence"))
    }

    @Test fun confidenceExactlyAtThresholdIsAcceptedButJustBelowIsRejected() {
        val atThreshold = SensorFusion.fuse(listOf(tof(2.0, confidence = 0.25)), cfg(minConf = 0.25))
        assertEquals(RangeState.CALIBRATED, atThreshold.state)
        val below = SensorFusion.fuse(listOf(tof(2.0, confidence = Math.nextDown(0.25))), cfg(minConf = 0.25))
        assertEquals(RangeState.UNKNOWN, below.state)
        assertTrue(below.rejected.single().reason.contains("low confidence"))
    }

    @Test fun agreementRatioBoundaryIsInclusive() {
        // Two equal-weight sources at 2.0 m and 3.0 m: mean 2.5, relative spread 1.0/2.5.
        val a = DistanceInput(RangeSource.TOF, 2.0, 0.1, 1000, 0.8)
        val b = DistanceInput(RangeSource.ODOMETRY, 3.0, 0.1, 1000, 0.8)
        val ratio = 1.0 / 2.5
        val atLimit = SensorFusion.fuse(listOf(a, b), cfg(agree = ratio))
        assertEquals(RangeState.CALIBRATED, atLimit.state)
        assertNotNull(atLimit.distance)
        val justInside = SensorFusion.fuse(listOf(a, b), cfg(agree = Math.nextDown(ratio)))
        assertEquals(RangeState.UNKNOWN, justInside.state)
        assertTrue(justInside.reason.contains("conflict"), justInside.reason)
    }

    @Test fun invalidDistanceAndUncertaintyAreRejectedNotPropagated() {
        val fused = SensorFusion.fuse(listOf(
            DistanceInput(RangeSource.TOF, Double.NaN, 0.05, 1000, 0.9),
            DistanceInput(RangeSource.ODOMETRY, -3.0, 0.1, 1000, 0.9),
            DistanceInput(RangeSource.VISION_MONOCULAR, 2.0, -0.1, 1000, 0.9, RangingMethod.GROUND_CONTACT),
        ), cfg())
        assertEquals(RangeState.UNKNOWN, fused.state)
        assertEquals(3, fused.rejected.size)
        assertTrue(fused.rejected.any { it.reason.contains("invalid distance") })
        assertTrue(fused.rejected.any { it.reason.contains("invalid uncertainty") })
    }

    @Test fun zeroConfidenceSamplesAtZeroThresholdFailClosedWithoutDividingByZero() {
        // Both weights are zero, so the weighted mean is 0/0. The conflict gate must still turn
        // that into UNKNOWN instead of letting a NaN reach MetricDistance (which would throw).
        val fused = SensorFusion.fuse(listOf(
            vision(2.0, confidence = 0.0, uncertainty = 0.1),
            tof(2.2, confidence = 0.0, uncertainty = 0.1),
        ), cfg(minConf = 0.0, agree = 0.4))
        assertEquals(RangeState.UNKNOWN, fused.state)
        assertNull(fused.distance)
        assertTrue(fused.reason.contains("conflict"), fused.reason)
    }

    @Test fun emptyInputIsUnknown() {
        val fused = SensorFusion.fuse(emptyList(), cfg())
        assertEquals(RangeState.UNKNOWN, fused.state)
        assertNull(fused.distance)
        assertTrue(fused.contributors.isEmpty())
    }

    @Test fun invalidConfigIsRejected() {
        assertFailsWith<IllegalArgumentException> { FusionConfig(-1) }
        assertFailsWith<IllegalArgumentException> { FusionConfig(1000, minConfidence = 1.5) }
        assertFailsWith<IllegalArgumentException> { FusionConfig(1000, agreementRatio = -0.1) }
        assertFailsWith<IllegalArgumentException> { FusionConfig(1000, maxSampleAgeMs = -1) }
    }

    // ---- IMU 门控地面接触几何 ----------------------------------------------------

    @Test fun invalidGravityDropsGroundContactVisionInsteadOfTrustingIt() {
        val fused = SensorFusion.fuse(listOf(vision(2.0), imu(gravityValid = false)), cfg())
        assertEquals(RangeState.UNKNOWN, fused.state)
        assertNull(fused.distance)
        assertTrue(fused.rejected.any { it.source == RangeSource.VISION_MONOCULAR && it.reason.contains("attitude invalid") })
    }

    @Test fun validGravityKeepsGroundContactVisionUsable() {
        val fused = SensorFusion.fuse(listOf(vision(2.0), imu(gravityValid = true)), cfg())
        assertEquals(RangeState.CALIBRATED, fused.state)
        assertEquals(listOf(RangeSource.VISION_MONOCULAR), fused.contributors)
        // The IMU carries no distance, so it must not appear as a distance contributor.
        assertFalse(fused.contributors.contains(RangeSource.IMU_ATTITUDE))
    }

    @Test fun knownHeightVisionIsNotGatedByAttitude() {
        val fused = SensorFusion.fuse(listOf(vision(2.0, method = RangingMethod.KNOWN_HEIGHT), imu(gravityValid = false)), cfg())
        assertEquals(RangeState.CALIBRATED, fused.state)
        assertEquals(DistanceSource.MONOCULAR_KNOWN_HEIGHT, fused.distance!!.source)
    }

    // ---- 融合结果仍带误差界 ------------------------------------------------------

    @Test fun fusedDistanceCarriesAnUncertaintyBound() {
        val fused = SensorFusion.fuse(listOf(vision(2.0, uncertainty = 0.3), tof(2.2, uncertainty = 0.05)), cfg())
        val d = fused.distance!!
        assertTrue(d.uncertaintyMeters > 0.0)
        assertTrue(d.maxMeters > d.minMeters)
        assertTrue(d.confidence in 0.0..1.0)
    }

    @Test fun zeroUncertaintyUsesTheVarianceFloorInsteadOfDividingByZero() {
        // The weight formula adds 1e-6 to uncertainty^2; without that floor this is a division by
        // zero. The fused value must stay finite rather than becoming NaN/Infinity.
        val fused = SensorFusion.fuse(listOf(
            tof(2.0, confidence = 0.8, uncertainty = 0.0),
            odometry(2.2, confidence = 0.8, uncertainty = 0.0),
        ), cfg())
        assertEquals(RangeState.CALIBRATED, fused.state)
        val d = fused.distance!!
        assertTrue(d.meters.isFinite(), "fused metres must be finite: ${d.meters}")
        assertTrue(d.uncertaintyMeters.isFinite(), "fused uncertainty must be finite: ${d.uncertaintyMeters}")
        assertTrue(d.uncertaintyMeters >= 0.0)
    }
}
