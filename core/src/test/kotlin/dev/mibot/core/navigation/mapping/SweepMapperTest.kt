package dev.mibot.core.navigation.mapping

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SweepMapperTest {

    private fun mapper(grid: OccupancyGrid = OccupancyGrid(width = 60, height = 60,
        resolutionM = 0.05, originXM = -1.0, originYM = -1.0)) =
        SweepMapper(grid)

    private fun seedOdometry(mapper: SweepMapper, distanceM: Double = 0.0, atMs: Long = 900) {
        mapper.onOdometry(OdometrySample(straightCounts(0.0), atMs - 50))
        mapper.onOdometry(OdometrySample(straightCounts(distanceM), atMs))
    }

    @Test fun acceptedSweepWritesCellsAtTheOdometryPose() {
        val mapper = mapper()
        seedOdometry(mapper, atMs = 990)
        val result = mapper.onSweep(sweep(DoubleArray(LIDAR_BIN_COUNT) { 1.0 }))
        assertTrue(result.accepted)
        assertNull(result.reason)
        assertFalse(result.degraded)
        assertNotNull(result.stats)
        // Bin 0 bearing 2° at 1.0 m: world (0.9994, 0.0349) -> cell (39,20) with origin (-1,-1).
        assertEquals(GridCellState.OCCUPIED, mapper.grid.stateAt(39, 20))
    }

    @Test fun summaryOnlyFrameIsDroppedWithReason() {
        val mapper = mapper()
        seedOdometry(mapper, atMs = 990)
        val summaryJson = """{"lidar":{"device":"FM1828","fresh":true,"sweepAt":1000,
            "coveragePct":100,"health":"FRESH_COMPLETE_SWEEP"}}"""
        val result = mapper.onTelemetryLidar(summaryJson, 1000)
        assertFalse(result.accepted)
        assertEquals(SweepDropReason.SUMMARY_ONLY, result.reason)
        assertEquals(0.0, mapper.grid.observedFraction(), 1e-12)
    }

    @Test fun malformedDocumentIsDroppedNotGuessed() {
        val mapper = mapper()
        seedOdometry(mapper, atMs = 990)
        val result = mapper.onLidarApiJson("{broken", 1000)
        assertFalse(result.accepted)
        assertEquals(SweepDropReason.MALFORMED_INPUT, result.reason)
    }

    @Test fun staleAndOutOfOrderSweepsAreDropped() {
        val mapper = mapper()
        seedOdometry(mapper, atMs = 990)
        val stale = mapper.onSweep(sweep(allBins(1.0), sweepAtMs = 1000, fresh = false))
        assertEquals(SweepDropReason.NOT_FRESH, stale.reason)
        val first = mapper.onSweep(sweep(allBins(1.0), sweepAtMs = 1000))
        assertTrue(first.accepted)
        val duplicate = mapper.onSweep(sweep(allBins(1.0), sweepAtMs = 1000))
        assertEquals(SweepDropReason.OUT_OF_ORDER, duplicate.reason)
        val older = mapper.onSweep(sweep(allBins(1.0), sweepAtMs = 900))
        assertEquals(SweepDropReason.OUT_OF_ORDER, older.reason)
    }

    @Test fun poseSkewBeyond250msDropsTheSweep() {
        val mapper = mapper()
        seedOdometry(mapper, atMs = 700)
        val result = mapper.onSweep(sweep(allBins(1.0), sweepAtMs = 1000))
        assertEquals(SweepDropReason.POSE_STALE, result.reason)
        // 251 ms exactly is out; 250 ms is in.
        val atLimitMapper = mapper()
        seedOdometry(atLimitMapper, atMs = 750)
        assertTrue(atLimitMapper.onSweep(sweep(allBins(1.0), sweepAtMs = 1000)).accepted)
    }

    @Test fun sweepBeforeAnyOdometryIsRefused() {
        val mapper = mapper()
        val result = mapper.onSweep(sweep(allBins(1.0), sweepAtMs = 1000))
        assertEquals(SweepDropReason.POSE_STALE, result.reason)
    }

    @Test fun lowCoverageAndFewEchoesAreDropped() {
        val mapper = mapper()
        seedOdometry(mapper, atMs = 990)
        val lowCoverage = mapper.onSweep(sweep(allBins(1.0), sweepAtMs = 1000, coveragePct = 65))
        assertEquals(SweepDropReason.COVERAGE_LOW, lowCoverage.reason)
        val fewEchoes = mapper.onSweep(sweep(bins(0 to 1.0, 1 to 1.0), sweepAtMs = 1000))
        assertEquals(SweepDropReason.NO_VALID_RANGE, fewEchoes.reason)
        // 70% is the drop line: 70 maps, 69 does not.
        val atMin = mapper.onSweep(sweep(allBins(1.0), sweepAtMs = 1000, coveragePct = 70))
        assertTrue(atMin.accepted)
        assertTrue(atMin.degraded)
    }

    @Test fun degradedCoverageStillMaps() {
        val mapper = mapper()
        seedOdometry(mapper, atMs = 990)
        val degraded = mapper.onSweep(sweep(allBins(1.0), sweepAtMs = 1000, coveragePct = 80,
            rejectedPoints = 2))
        assertTrue(degraded.accepted)
        assertTrue(degraded.degraded)
        assertTrue(mapper.grid.observedFraction() > 0.0)
    }

    @Test fun epochChangeClearsGridAndOdometryThenAcceptsNewEpoch() {
        val mapper = mapper()
        seedOdometry(mapper, atMs = 990)
        assertTrue(mapper.onSweep(sweep(allBins(1.0), sweepAtMs = 1000, boot = 7L)).accepted)
        assertTrue(mapper.grid.observedFraction() > 0.0)

        // New ESP boot -> everything from the old origin is meaningless.
        val restart = mapper.onSweep(sweep(allBins(1.5), sweepAtMs = 1100, boot = 8L))
        assertFalse(restart.accepted)
        assertTrue(restart.restartedEpoch)
        assertEquals(SweepDropReason.POSE_STALE, restart.reason)
        assertEquals(0.0, mapper.grid.observedFraction(), 1e-12)
        assertNull(mapper.mappingPose)

        // Re-baseline the new epoch, then mapping resumes.
        seedOdometry(mapper, atMs = 1190)
        val resumed = mapper.onSweep(sweep(allBins(1.5), sweepAtMs = 1200, boot = 8L))
        assertTrue(resumed.accepted)
        // Bin 0 at 1.5 m from origin (-1,-1): world (1.4994, 0.0524) -> cell (49,21).
        assertEquals(GridCellState.OCCUPIED, mapper.grid.stateAt(49, 21))
    }

    @Test fun originIdChangeAlsoResetsEpoch() {
        val mapper = mapper()
        seedOdometry(mapper, atMs = 990)
        assertTrue(mapper.onSweep(sweep(allBins(1.0), sweepAtMs = 1000, originId = 1L)).accepted)
        val restart = mapper.onSweep(sweep(allBins(1.0), sweepAtMs = 1100, originId = 2L))
        assertTrue(restart.restartedEpoch)
        assertEquals(0.0, mapper.grid.observedFraction(), 1e-12)
    }

    @Test fun identityMatcherLeavesThePoseAlone() {
        val mapper = mapper()
        seedOdometry(mapper, distanceM = 1.0, atMs = 990).let { }
        mapper.onSweep(sweep(allBins(1.0), sweepAtMs = 1000))
        val pose = mapper.mappingPose!!
        assertEquals(1.0, pose.xM, 0.006)
        assertFalse(mapper.lastResult!!.poseRefinement!!.accepted)
    }

    @Test fun naiveMatcherRecoversASmallYawErrorAgainstAWall() {
        // Straight wall at world x = 2.0, y in [-1, 1] -> grid cells x=100, y=40..80.
        val grid = OccupancyGrid(width = 120, height = 120, resolutionM = 0.05,
            originXM = -3.0, originYM = -3.0)
        val payload = ByteArray(120 * 120) { OccupancyGrid.UNKNOWN_BYTE.toByte() }
        for (y in 40..80) payload[y * 120 + 100] = OccupancyGrid.OCCUPIED_BYTE.toByte()
        grid.importInt8(payload)

        val ranges = DoubleArray(LIDAR_BIN_COUNT) { Double.NaN }
        for (bin in 0..10) {
            ranges[bin] = 2.0 / kotlin.math.cos(Math.toRadians(2.0 + 4.0 * bin))
        }
        for (bin in 79..89) {
            ranges[bin] = 2.0 / kotlin.math.cos(Math.toRadians(2.0 + 4.0 * bin))
        }
        val wallSweep = sweep(ranges, sweepAtMs = 1000)

        val matcher = NaiveScanMatcher()
        // True yaw 0; the odometry prior is 1.5° off, exactly recoverable by the offset set.
        val prior = Pose2D(0.0, 0.0, Math.toRadians(1.5))
        val refined = matcher.refine(prior, wallSweep, grid)
        assertTrue(refined.priorScore.isFinite())
        assertTrue(refined.accepted)
        assertEquals(0.0, refined.pose.yawRad, 1e-9)
        assertTrue(refined.score > refined.priorScore)

        // No known cells -> every candidate ties at 0 and no "refinement" is claimed.
        val emptyGrid = OccupancyGrid(width = 40, height = 40)
        val noEvidence = matcher.refine(Pose2D(1.0, 1.0, 0.0), wallSweep, emptyGrid)
        assertFalse(noEvidence.accepted)
    }

    @Test fun mapperSurvivesTheMatcherThroughItsOwnPath() {
        val mapper = SweepMapper(OccupancyGrid(width = 80, height = 80, resolutionM = 0.05,
            originXM = -2.0, originYM = -2.0), scanMatcher = NaiveScanMatcher())
        mapper.onOdometry(OdometrySample(straightCounts(0.0), 940))
        mapper.onOdometry(OdometrySample(straightCounts(0.0), 990))
        assertTrue(mapper.onSweep(sweep(allBins(1.0), sweepAtMs = 1000)).accepted)
        // Second sweep at the same pose against the map just built.
        val second = mapper.onSweep(sweep(allBins(1.0), sweepAtMs = 1100))
        assertTrue(second.accepted)
        assertNotNull(second.poseRefinement)
    }

    @Test fun resetWipesEverything() {
        val mapper = mapper()
        seedOdometry(mapper, atMs = 990)
        mapper.onSweep(sweep(allBins(1.0), sweepAtMs = 1000))
        mapper.reset()
        assertEquals(0.0, mapper.grid.observedFraction(), 1e-12)
        assertNull(mapper.mappingPose)
        assertNull(mapper.mappingPoseAtMs)
        assertNull(mapper.lastResult)
    }

    // ---------------------------------------------------------------- Q4: paired pose

    private fun wideMapper() = SweepMapper(OccupancyGrid(200, 200, 0.05, -5.0, -5.0))

    @Test fun pairedPosePlacesTheSweepAndBypassesTheSkewGate() {
        val mapper = wideMapper()
        mapper.onExternalPose(Pose2D(0.0, 0.0, 0.0), 1_000)
        // One second later the live pose would fail the 250 ms skew gate; the pose
        // carried by the sweep is contemporaneous, so the gate must not apply.
        val paired = Pose2D(0.6, 0.2, Math.toRadians(15.0))
        val result = mapper.onSweep(
            sweep(allBins(1.0), sweepAtMs = 2_000, pairedPose = paired, pairedPoseOriginId = 1L))

        assertTrue(result.accepted)
        assertEquals(MappingPoseSource.PAIRED, result.poseSource)
        assertEquals(paired.xM, result.pose!!.xM, 1e-9)
        assertEquals(paired.yM, result.pose.yM, 1e-9)
    }

    @Test fun pairedPoseFromAnotherOriginIsIgnoredAndTheLivePoseSkewApplies() {
        val mapper = wideMapper()
        mapper.onExternalPose(Pose2D(0.0, 0.0, 0.0), 1_000)
        val result = mapper.onSweep(
            sweep(allBins(1.0), sweepAtMs = 2_000,
                pairedPose = Pose2D(0.6, 0.2, 0.0), pairedPoseOriginId = 99L))

        assertFalse(result.accepted)
        assertEquals(SweepDropReason.POSE_STALE, result.reason)
    }

    @Test fun pairedPoseInTheWrongFrameIsIgnored() {
        val mapper = wideMapper()
        mapper.onExternalPose(Pose2D(0.0, 0.0, 0.0), 1_950)
        // 40 m away in the same epoch: a unit/frame error, not motion. The matcher
        // must fall back to the live pose instead of mapping into the wall.
        val result = mapper.onSweep(
            sweep(allBins(1.0), sweepAtMs = 2_000,
                pairedPose = Pose2D(40.0, 0.0, 0.0), pairedPoseOriginId = 1L))

        assertTrue(result.accepted)
        assertEquals(MappingPoseSource.EXTERNAL, result.poseSource)
        assertEquals(0.0, result.pose!!.xM, 1e-9)
    }

    // ------------------------------------------------------------- Q2: out-of-grid pose

    @Test fun aPoseOutsideTheGridIsReportedNotSwallowed() {
        // 40 x 40 at 5 cm covers 0..2 m; (5, 5) is far outside.
        val mapper = SweepMapper(OccupancyGrid(40, 40, 0.05, 0.0, 0.0))
        mapper.onExternalPose(Pose2D(5.0, 5.0, 0.0), 990)

        val result = mapper.onSweep(sweep(allBins(1.0), sweepAtMs = 1_000))

        assertFalse(result.accepted)
        assertEquals(SweepDropReason.POSE_OUT_OF_BOUNDS, result.reason)
        assertEquals(0.0, mapper.grid.observedFraction(), 1e-12)
    }

    // ---------------------------------------------------- Q1: map <- odom accumulation

    @Test fun anAcceptedMatchAccumulatesTheMapFromOdomCorrection() {
        // A matcher that always claims +10 cm in x, so the accumulated correction is
        // observable without depending on the real Gauss-Newton convergence.
        val shifter = object : ScanMatcher {
            override fun refine(
                prior: Pose2D,
                sweep: LidarSweep,
                grid: OccupancyGrid,
                limits: ScanMatchLimits,
            ): PoseRefinement = PoseRefinement(
                Pose2D(prior.xM + 0.10, prior.yM, prior.yawRad), 10.0, 0.0, accepted = true)
        }
        val mapper = SweepMapper(
            OccupancyGrid(200, 200, 0.05, -5.0, -5.0),
            scanMatcher = shifter,
            poseCorrectionEnabled = true,
        )
        mapper.onExternalPose(Pose2D(0.0, 0.0, 0.0), 990)
        mapper.onSweep(sweep(allBins(1.0), sweepAtMs = 1_000))

        // correction = observed ∘ inverse(raw) = (0.1, 0) ∘ (0, 0) = (0.1, 0).
        assertEquals(0.10, mapper.mappingPose!!.xM, 1e-6)

        // The next raw pose starts from the firmware value again; the correction must
        // survive it, otherwise the matcher would re-learn the same error every sweep.
        mapper.onExternalPose(Pose2D(0.20, 0.0, 0.0), 1_100)
        assertEquals(0.30, mapper.mappingPose!!.xM, 1e-6)
    }

    @Test fun theCorrectionIsNotAccumulatedWhenDisabled() {
        val shifter = object : ScanMatcher {
            override fun refine(
                prior: Pose2D,
                sweep: LidarSweep,
                grid: OccupancyGrid,
                limits: ScanMatchLimits,
            ): PoseRefinement = PoseRefinement(
                Pose2D(prior.xM + 0.10, prior.yM, prior.yawRad), 10.0, 0.0, accepted = true)
        }
        val mapper = SweepMapper(
            OccupancyGrid(200, 200, 0.05, -5.0, -5.0),
            scanMatcher = shifter,
            poseCorrectionEnabled = false,
        )
        mapper.onExternalPose(Pose2D(0.0, 0.0, 0.0), 990)
        mapper.onSweep(sweep(allBins(1.0), sweepAtMs = 1_000))

        assertEquals(0.0, mapper.mappingPose!!.xM, 1e-9)
    }
}
