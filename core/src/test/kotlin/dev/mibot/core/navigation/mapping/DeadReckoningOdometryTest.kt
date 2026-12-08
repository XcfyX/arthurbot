package dev.mibot.core.navigation.mapping

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class DeadReckoningOdometryTest {

    @Test fun straightRunIntegratesDistanceOnForwardAxis() {
        val odom = DeadReckoningOdometry()
        odom.update(OdometrySample(straightCounts(0.0), 0))
        val update = odom.update(OdometrySample(straightCounts(1.0), 50))
        assertTrue(update.accepted)
        assertEquals(OdometrySource.ENCODER, update.source)
        assertEquals(1.0, update.pose.xM, 0.005)
        assertEquals(0.0, update.pose.yM, 1e-9)
        assertEquals(0.0, update.pose.yawRad, 1e-9)
        assertEquals(1.0, odom.pathLengthM, 0.005)
    }

    @Test fun imuHeadingWinsOverWheelDifference() {
        val odom = DeadReckoningOdometry()
        odom.update(OdometrySample(straightCounts(0.5), 0, imuHeadingRad = 0.0))
        val update = odom.update(OdometrySample(straightCounts(0.5), 50, imuHeadingRad = 0.10))
        assertTrue(update.accepted)
        assertEquals(OdometrySource.IMU, update.source)
        assertEquals(0.10, update.pose.yawRad, 1e-9)
    }

    @Test fun encoderDifferentialGivesTurnWithoutImu() {
        val odom = DeadReckoningOdometry()
        odom.update(OdometrySample(turningCounts(0.0, 0.0), 0))
        val update = odom.update(OdometrySample(turningCounts(-0.1, 0.1), 50))
        assertTrue(update.accepted)
        // dRight - dLeft = 0.2 m over 0.146 m track => 1.3699 rad (CCW, i.e. turning left).
        val expectedYaw = 0.2 / DeadReckoningOdometry.DEFAULT_TRACK_WIDTH_M
        assertEquals(expectedYaw, update.pose.yawRad, 1e-3)
        assertEquals(OdometrySource.ENCODER, update.source)
    }

    @Test fun gapBeyondMaxIsRefusedAndRebaselinedWithoutInventingMotion() {
        val odom = DeadReckoningOdometry()
        odom.update(OdometrySample(straightCounts(0.0), 0))
        val moving = odom.update(OdometrySample(straightCounts(0.5), 50))
        assertTrue(moving.accepted)
        val poseBefore = odom.pose
        val gap = odom.update(OdometrySample(straightCounts(3.0), 400))
        assertTrue(!gap.accepted)
        assertEquals(OdometryRejectReason.SAMPLE_GAP, gap.rejectReason)
        assertEquals(poseBefore.xM, gap.pose.xM, 1e-12)
        // The rebaselined sample set the new baseline; the next sample integrates from here.
        val next = odom.update(OdometrySample(straightCounts(3.1), 450))
        assertEquals(0.1, next.pose.xM - poseBefore.xM, 0.005)
    }

    @Test fun nonMonotonicTimestampIsRefused() {
        val odom = DeadReckoningOdometry()
        odom.update(OdometrySample(straightCounts(0.0), 0))
        odom.update(OdometrySample(straightCounts(0.5), 50))
        val stale = odom.update(OdometrySample(straightCounts(0.9), 40))
        assertTrue(!stale.accepted)
        assertEquals(OdometryRejectReason.TIMESTAMP_NOT_MONOTONIC, stale.rejectReason)
    }

    @Test fun wrongWheelCountIsRefused() {
        val odom = DeadReckoningOdometry()
        val bad = odom.update(OdometrySample(intArrayOf(10, 10, 10), 0))
        assertTrue(!bad.accepted)
        assertEquals(OdometryRejectReason.BAD_WHEEL_COUNT, bad.rejectReason)
    }

    @Test fun imuJumpFallsBackToEncoderInsteadOfTeleportingHeading() {
        val odom = DeadReckoningOdometry()
        odom.update(OdometrySample(turningCounts(0.0, 0.0), 0, imuHeadingRad = 0.0))
        val update = odom.update(OdometrySample(turningCounts(-0.05, 0.05), 50,
            imuHeadingRad = Math.toRadians(170.0)))
        assertTrue(update.accepted)
        assertEquals(OdometrySource.IMU_FALLBACK_ENCODER, update.source)
        val expectedYaw = 0.1 / DeadReckoningOdometry.DEFAULT_TRACK_WIDTH_M
        assertEquals(expectedYaw, update.pose.yawRad, 1e-3)
    }

    @Test fun nonFiniteImuHeadingIsRefusedBeforeItReachesThePose() {
        val odom = DeadReckoningOdometry()
        odom.update(OdometrySample(straightCounts(0.0), 0))
        val bad = odom.update(OdometrySample(straightCounts(0.5), 50, imuHeadingRad = Double.NaN))
        assertTrue(!bad.accepted)
        assertEquals(OdometryRejectReason.BAD_IMU_HEADING, bad.rejectReason)
    }

    @Test fun resetReturnsToIdentityAndDropsBaseline() {
        val odom = DeadReckoningOdometry()
        odom.update(OdometrySample(straightCounts(0.0), 0))
        odom.update(OdometrySample(straightCounts(1.0), 50))
        assertEquals(1.0, odom.pose.xM, 0.005)
        odom.reset()
        assertEquals(Pose2D.IDENTITY, odom.pose)
        assertEquals(0.0, odom.pathLengthM, 1e-12)
        assertTrue(odom.lastAtMs == null)
        assertNull(odom.lastSource)
        odom.update(OdometrySample(straightCounts(5.0), 100))
        assertEquals(0.0, odom.pose.xM, 1e-12)
    }

    @Test fun accumulatedEncodersMatchNominalScale() {
        // Ten 10 cm steps at the firmware's 19.7104 counts/mm must land on 1.0 m,
        // not on a 43 mm placeholder diameter's 0.98 m or 45.2 mm's 1.05 m.
        val odom = DeadReckoningOdometry()
        var at = 0L
        odom.update(OdometrySample(straightCounts(0.0), at))
        for (step in 1..10) {
            at += 50
            odom.update(OdometrySample(straightCounts(0.1 * step), at))
        }
        assertEquals(1.0, odom.pose.xM, 5e-5)
        assertTrue(abs(odom.pose.yM) < 1e-9)
    }
}
