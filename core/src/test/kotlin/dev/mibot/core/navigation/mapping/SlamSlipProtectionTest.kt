package dev.mibot.core.navigation.mapping

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/**
 * Regression tests for wheel-slip ghost-wall protection:
 * 1. Moderate rotational slip (~22°, outside GN's ±8° basin) is recovered via local BnB + GN polish.
 * 2. Extreme unrecoverable slip (~55°, outside local BnB ±35° window) is dropped BEFORE writing
 *    to the grid so it never smears rotated double walls onto the map.
 */
class SlamSlipProtectionTest {

    private fun syntheticBoxSweep(
        truePose: Pose2D,
        halfW: Double = 2.0,
        halfH: Double = 1.5,
        atMs: Long = 1000L,
    ): LidarSweep {
        val ranges = DoubleArray(90)
        for (bin in 0 until 90) {
            val worldAngle = truePose.yawRad + Math.toRadians(bin * 4.0)
            val dx = cos(worldAngle)
            val dy = sin(worldAngle)
            var t = 8.0
            if (abs(dx) > 1e-6) {
                val tx1 = (halfW - truePose.xM) / dx
                val tx2 = (-halfW - truePose.xM) / dx
                if (tx1 > 0.05) t = min(t, tx1)
                if (tx2 > 0.05) t = min(t, tx2)
            }
            if (abs(dy) > 1e-6) {
                val ty1 = (halfH - truePose.yM) / dy
                val ty2 = (-halfH - truePose.yM) / dy
                if (ty1 > 0.05) t = min(t, ty1)
                if (ty2 > 0.05) t = min(t, ty2)
            }
            ranges[bin] = t
        }
        return LidarSweep(
            sweepAtMs = atMs,
            receivedAtMs = atMs,
            boot = 1L,
            originId = 1L,
            session = 1L,
            epoch = 1L,
            health = "OK",
            fresh = true,
            enabled = true,
            coveragePct = 100,
            ageMs = 10L,
            revolutions = atMs / 200L,
            rangesM = ranges,
        )
    }

    @Test
    fun moderateWheelSlip22DegRecoversViaLocalBnbWithoutSmearing() {
        val grid = OccupancyGrid(width = 160, height = 160, resolutionM = 0.05, originXM = -4.0, originYM = -4.0)
        val mapper = SweepMapper(
            grid = grid,
            scanMatcher = GaussNewtonScanMatcher(
                config = GaussNewtonLimits(enableLocalSlipRecovery = true),
            ),
            poseCorrectionEnabled = true,
            ekfPoseTracker = EkfPoseTracker2D(Pose2D.IDENTITY),
            rejectMisalignedWrites = true,
        )
        val truePose = Pose2D(0.0, 0.0, 0.0)
        // Bootstrap 4 clean sweeps so the rectangular room walls are well-established.
        for (i in 1..4) {
            val t = i * 500L
            mapper.onExternalPose(truePose, atMs = t)
            val r = mapper.onSweep(syntheticBoxSweep(truePose, atMs = t))
            assertTrue("Bootstrap sweep $i should be accepted", r.accepted)
        }

        // Now simulate a 22-degree wheel slip in odometry while robot is actually still at truePose.
        val slippedOdom = Pose2D(0.05, -0.04, Math.toRadians(22.0))
        mapper.onExternalPose(slippedOdom, atMs = 2500L)
        val slipRes = mapper.onSweep(syntheticBoxSweep(truePose, atMs = 2500L))
        assertTrue("22-deg slip should be recovered by local BnB", slipRes.accepted)
        assertTrue("Should flag recoveredViaSlipSearch", slipRes.poseRefinement?.recoveredViaSlipSearch == true)
        assertEquals(1L, mapper.slipRecoveries)
        val yawErrDeg = abs(Math.toDegrees(PoseMath.angleDelta(slipRes.pose!!.yawRad, 0.0)))
        assertTrue("Recovered yaw error should be < 4 deg, was $yawErrDeg", yawErrDeg < 4.0)
    }

    @Test
    fun extremeUnrecoverableSlipDropsSweepBeforeWritingGhostWalls() {
        val grid = OccupancyGrid(width = 160, height = 160, resolutionM = 0.05, originXM = -4.0, originYM = -4.0)
        val mapper = SweepMapper(
            grid = grid,
            scanMatcher = GaussNewtonScanMatcher(
                config = GaussNewtonLimits(enableLocalSlipRecovery = true),
            ),
            poseCorrectionEnabled = true,
            ekfPoseTracker = EkfPoseTracker2D(Pose2D.IDENTITY),
            rejectMisalignedWrites = true,
        )
        val truePose = Pose2D(0.0, 0.0, 0.0)
        for (i in 1..4) {
            val t = i * 500L
            mapper.onExternalPose(truePose, atMs = t)
            assertTrue(mapper.onSweep(syntheticBoxSweep(truePose, atMs = t)).accepted)
        }
        val versionBeforeSlip = grid.mutationVersion

        // 55-deg slip is outside local BnB (±35°): must be rejected BEFORE mutating the grid!
        val wildOdom = Pose2D(0.20, 0.15, Math.toRadians(55.0))
        mapper.onExternalPose(wildOdom, atMs = 2500L)
        val res = mapper.onSweep(syntheticBoxSweep(truePose, atMs = 2500L))
        assertFalse("Unrecoverable 55-deg slip must NOT be written to grid", res.accepted)
        assertEquals(SweepDropReason.SCAN_MISALIGNED, res.reason)
        assertEquals(1L, mapper.misalignedDrops)
        assertEquals("Grid must remain completely untouched on misaligned drop", versionBeforeSlip, grid.mutationVersion)
    }
}
