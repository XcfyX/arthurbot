package dev.mibot.core.navigation.mapping

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/**
 * Regression suite for the 6-part ArthurBot SLAM upgrade:
 * 1. LiDAR mounting extrinsics (`LidarMountExtrinsics.MIBOT9_MEASURED`)
 * 2. Constant-velocity intra-sweep motion deskew (`LidarSweepProcessor`)
 * 3. Isolated flying-pixel outlier rejection
 * 4. Per-sweep cell deduplication (HIT wins over MISS) + dual-layer dynamic overlay
 * 5. Stationary anchor write cap in `SweepMapper`
 * 6. Thin-wall max-preserving coarse pyramid in `GaussNewtonScanMatcher` +
 *    `LidarRelocalizer` likelihood field caching & Top-K multi-frame disambiguation.
 */
class SlamUpgradeRegressionTest {

    private fun makeSweep(
        ranges: DoubleArray,
        sweepAtMs: Long = 2_000L,
        sweepStartAtMs: Long? = null,
        sectorDtMs: IntArray? = null,
        pairedPose: Pose2D? = Pose2D.IDENTITY,
        pairedPoseLinearMps: Double? = 0.0,
        pairedPoseAngularDps: Double? = 0.0,
        rev: Long = 1L,
    ): LidarSweep = LidarSweep(
        receivedAtMs = sweepAtMs,
        sweepAtMs = sweepAtMs,
        boot = 1L,
        originId = 1L,
        session = 1L,
        epoch = 1L,
        health = "FRESH_COMPLETE_SWEEP",
        fresh = true,
        enabled = true,
        coveragePct = 100,
        ageMs = 10L,
        revolutions = rev,
        rangesM = ranges,
        sweepStartAtMs = sweepStartAtMs,
        sectorDtMs = sectorDtMs?.toList(),
        pairedPose = pairedPose,
        pairedPoseOriginId = 1L,
        pairedPoseLinearMps = pairedPoseLinearMps,
        pairedPoseAngularDps = pairedPoseAngularDps,
    )

    @Test
    fun lidarMountExtrinsicsAlignsWallsAcross180DegreeTurnaround() {
        val mount = LidarMountExtrinsics.MIBOT9_MEASURED // forwardM = -0.020, leftM = -0.010
        val wallWorldX = 1.50
        val pose0 = Pose2D(0.0, 0.0, 0.0)
        val pose180 = Pose2D(0.0, 0.0, PI)

        val angle0 = mount.beamAngleInRobotRad(0) // +2 deg
        val r0 = (wallWorldX - mount.forwardM) / cos(angle0)

        val angle45 = mount.beamAngleInRobotRad(45) // +182 deg
        val (s180x, _) = mount.sensorOriginInWorld(pose180)
        val worldAngle180 = pose180.yawRad + angle45
        val r180 = (wallWorldX - s180x) / cos(worldAngle180)

        val sweep0 = makeSweep(DoubleArray(LIDAR_BIN_COUNT) { if (it == 0) r0 else Double.NaN })
        val sweep180 = makeSweep(DoubleArray(LIDAR_BIN_COUNT) { if (it == 45) r180 else Double.NaN })

        val beam0 = LidarSweepProcessor.extractBeams(sweep0, mount = mount, deskewEnabled = false).single()
        val beam180 = LidarSweepProcessor.extractBeams(sweep180, mount = mount, deskewEnabled = false).single()

        val (wx0, _) = PoseMath.robotToWorld(pose0, beam0.endpointRobotX, beam0.endpointRobotY)
        val (wx180, _) = PoseMath.robotToWorld(pose180, beam180.endpointRobotX, beam180.endpointRobotY)

        assertEquals(wallWorldX, wx0, 1e-6)
        assertEquals(wallWorldX, wx180, 1e-6)

        val raw0 = LidarSweepProcessor.extractBeams(sweep0, mount = LidarMountExtrinsics.IDENTITY, deskewEnabled = false).single()
        val raw180 = LidarSweepProcessor.extractBeams(sweep180, mount = LidarMountExtrinsics.IDENTITY, deskewEnabled = false).single()
        val (rwx0, _) = PoseMath.robotToWorld(pose0, raw0.endpointRobotX, raw0.endpointRobotY)
        val (rwx180, _) = PoseMath.robotToWorld(pose180, raw180.endpointRobotX, raw180.endpointRobotY)
        assertTrue("IDENTITY should show ~4 cm double-wall split", abs(rwx0 - rwx180) > 0.035)
    }

    @Test
    fun motionDeskewCompensatesRotationalSweepSkew() {
        val bin = 4 // 2 + 4*4 = 18 deg
        val ranges = DoubleArray(LIDAR_BIN_COUNT) { Double.NaN }
        ranges[bin] = 2.0
        val sectorDt = IntArray(LIDAR_BIN_COUNT) { i -> (i * 200) / LIDAR_BIN_COUNT }
        sectorDt[bin] = 0

        val sweep = makeSweep(
            ranges = ranges,
            sweepAtMs = 1_200L,
            sweepStartAtMs = 1_000L,
            sectorDtMs = sectorDt,
            pairedPose = Pose2D(0.0, 0.0, 0.0),
            pairedPoseLinearMps = 0.0,
            pairedPoseAngularDps = 90.0,
        )

        val deskewed = LidarSweepProcessor.extractBeams(sweep, deskewEnabled = true).single()
        val raw = LidarSweepProcessor.extractBeams(sweep, deskewEnabled = false).single()

        val errDeskewed = hypot(deskewed.endpointRobotX - 2.0, deskewed.endpointRobotY - 0.0)
        val errRaw = hypot(raw.endpointRobotX - 2.0, raw.endpointRobotY - 0.0)

        assertTrue("Deskewed endpoint should be within 1 cm of (2,0), was $errDeskewed", errDeskewed < 0.01)
        assertTrue("Un-deskewed endpoint should smear by > 0.5 m, was $errRaw", errRaw > 0.50)
    }

    @Test
    fun flyingPixelFilterRejectsIsolatedSpikeButPreservesMultiBinObstacle() {
        val ranges = DoubleArray(LIDAR_BIN_COUNT) { 2.0 }
        ranges[20] = 0.80
        ranges[45] = 1.10
        ranges[46] = 1.12
        ranges[47] = 1.11

        val sweep = makeSweep(ranges)
        val filtered = LidarSweepProcessor.extractBeams(sweep, deskewEnabled = false, filterFlyingPixels = true)
        val keptBins = filtered.map { it.bin }.toSet()

        assertFalse("Isolated flying pixel at bin 20 should be rejected", 20 in keptBins)
        assertTrue("Multi-bin obstacle bin 45 should be preserved", 45 in keptBins)
        assertTrue("Multi-bin obstacle bin 46 should be preserved", 46 in keptBins)
        assertTrue("Multi-bin obstacle bin 47 should be preserved", 47 in keptBins)
        assertEquals(LIDAR_BIN_COUNT - 1, filtered.size)
    }

    @Test
    fun occupancyGridPerSweepDeduplicationHitWinsOverMiss() {
        val grid = OccupancyGrid(width = 60, height = 60, resolutionM = 0.05, originXM = -1.5, originYM = -1.5)
        val v0 = grid.mutationVersion

        val beams = listOf(
            DeskewedBeam(0, 0.0, 0.0, 0.50, 0.0, 0.50, truncated = false),
            DeskewedBeam(1, 0.0, 0.0, 1.00, 0.0, 1.00, truncated = false),
        )
        grid.integrateBeams(Pose2D.IDENTITY, beams)

        val hitCell = grid.worldToCell(0.50, 0.0)!!
        assertEquals(GridCellState.OCCUPIED, grid.stateAt(hitCell.x, hitCell.y))
        assertEquals(
            "Cell hit once in a sweep should get exact hitLogOdds without MISS cancellation",
            OccupancyGrid.DEFAULT_HIT_LOG_ODDS.toDouble(),
            grid.logOddsAt(hitCell.x, hitCell.y).toDouble(),
            1e-5,
        )
        assertTrue("mutationVersion should increment after integration", grid.mutationVersion > v0)
    }

    @Test
    fun dualLayerDynamicOverlayProtectsSavedStaticBaseAndDecaysClutter() {
        val grid = OccupancyGrid(width = 80, height = 80, resolutionM = 0.05, originXM = -2.0, originYM = -2.0)
        val wallSweep = DoubleArray(LIDAR_BIN_COUNT) { if (it == 0) 1.0 else Double.NaN }
        repeat(4) { grid.integrateRangeSweep(Pose2D.IDENTITY, wallSweep) }

        val wallCell = grid.worldToCell(1.0 * cos(Math.toRadians(2.0)), 1.0 * sin(Math.toRadians(2.0)))!!
        val freeMidCell = grid.worldToCell(0.50 * cos(Math.toRadians(2.0)), 0.50 * sin(Math.toRadians(2.0)))!!
        assertEquals(GridCellState.OCCUPIED, grid.stateAt(wallCell.x, wallCell.y))
        assertEquals(GridCellState.FREE, grid.stateAt(freeMidCell.x, freeMidCell.y))

        grid.enableDynamicOverlay()
        assertTrue(grid.isDynamicOverlayEnabled)

        val throughWall = DoubleArray(LIDAR_BIN_COUNT) { if (it == 0) 1.6 else Double.NaN }
        repeat(3) { grid.integrateRangeSweep(Pose2D.IDENTITY, throughWall) }
        assertEquals("Saved static wall must resist 3 noisy misses", GridCellState.OCCUPIED, grid.stateAt(wallCell.x, wallCell.y))

        repeat(10) { grid.integrateRangeSweep(Pose2D.IDENTITY, throughWall) }
        assertEquals("Sustained misses should temporarily open live cell", GridCellState.FREE, grid.stateAt(wallCell.x, wallCell.y))
        val staticExport = grid.exportStaticBaseInt8()
        assertEquals(
            "Static base map must remain intact",
            OccupancyGrid.OCCUPIED_BYTE.toByte(),
            staticExport[wallCell.y * grid.width + wallCell.x],
        )

        grid.clearDynamicOverlay()
        val clutterSweep = DoubleArray(LIDAR_BIN_COUNT) { if (it == 0) 0.50 else Double.NaN }
        repeat(4) { grid.integrateRangeSweep(Pose2D.IDENTITY, clutterSweep) }
        assertEquals("Dynamic clutter should mark live cell OCCUPIED", GridCellState.OCCUPIED, grid.stateAt(freeMidCell.x, freeMidCell.y))
        assertEquals(
            "Static base free cell must remain FREE",
            OccupancyGrid.FREE_BYTE.toByte(),
            grid.exportStaticBaseInt8()[freeMidCell.y * grid.width + freeMidCell.x],
        )

        val unrelatedSweep = DoubleArray(LIDAR_BIN_COUNT) { if (it == 45) 1.0 else Double.NaN }
        repeat(80) { grid.integrateRangeSweep(Pose2D.IDENTITY, unrelatedSweep) }
        assertEquals("Dynamic clutter should decay back to static FREE", GridCellState.FREE, grid.stateAt(freeMidCell.x, freeMidCell.y))
    }

    @Test
    fun sweepMapperStationaryAnchorCapPreventsDwellOversaturation() {
        val grid = OccupancyGrid(width = 80, height = 80, resolutionM = 0.05, originXM = -2.0, originYM = -2.0)
        val mapper = SweepMapper(
            grid = grid,
            maxStationarySweepsAtAnchor = 3,
        )
        val ranges = DoubleArray(LIDAR_BIN_COUNT) { 1.2 }

        for (i in 1..10) {
            val sweep = makeSweep(
                ranges = ranges,
                sweepAtMs = 1_000L + i * 250L,
                pairedPose = Pose2D(0.0, 0.0, 0.0),
                rev = i.toLong(),
            )
            mapper.onSweep(sweep)
        }
        val versionAfterDwell = grid.mutationVersion
        assertEquals("Grid should only be mutated at most 3 times at the same stationary anchor", 3L, versionAfterDwell)

        val movedSweep = makeSweep(
            ranges = ranges,
            sweepAtMs = 5_000L,
            pairedPose = Pose2D(0.10, 0.0, 0.0),
            rev = 11L,
        )
        mapper.onSweep(movedSweep)
        assertEquals("Moving off the anchor must resume grid updates", 4L, grid.mutationVersion)
    }

    @Test
    fun gaussNewtonPreservesThinWallOnCoarsePyramidAndMatchesOffsetPose() {
        val w = 120
        val h = 120
        val bytes = ByteArray(w * h) { OccupancyGrid.FREE_BYTE.toByte() }
        for (x in 30..90) {
            bytes[36 * w + x] = OccupancyGrid.OCCUPIED_BYTE.toByte()
            bytes[84 * w + x] = OccupancyGrid.OCCUPIED_BYTE.toByte()
        }
        for (y in 36..84) {
            bytes[y * w + 30] = OccupancyGrid.OCCUPIED_BYTE.toByte()
            bytes[y * w + 90] = OccupancyGrid.OCCUPIED_BYTE.toByte()
        }
        val grid = OccupancyGrid.fromInt8(bytes, w, h, resolutionM = 0.05, originXM = -3.0, originYM = -3.0)
        val roomRanges = simulateBoxRoomRanges(Pose2D(0.0, 0.0, 0.0), minX = -1.475, maxX = 1.525, minY = -1.175, maxY = 1.225)
        repeat(2) { grid.integrateRangeSweep(Pose2D(0.0, 0.0, 0.0), roomRanges) }

        val matcher = GaussNewtonScanMatcher(
            config = GaussNewtonLimits(pyramidLevels = 2, maxTotalTranslationM = 0.15, maxTotalYawRad = Math.toRadians(10.0)),
        )
        val truePose = Pose2D(0.0, 0.0, 0.0)
        val noisyPrior = Pose2D(0.05, -0.05, Math.toRadians(2.0))
        val sweep = makeSweep(roomRanges, pairedPose = noisyPrior)

        val result = matcher.refine(noisyPrior, sweep, grid, ScanMatchLimits())
        assertTrue("Matcher should accept refinement on 1-cell thin-wall room", result.accepted)
        val errBefore = PoseMath.distance(noisyPrior, truePose)
        val errAfter = PoseMath.distance(result.pose, truePose)
        assertTrue("Refined pose ($errAfter m) should be much closer than prior ($errBefore m)", errAfter < errBefore * 0.6)
    }

    @Test
    fun relocalizerCachesFieldAndMultiFrameDisambiguatesSymmetricRoom() {
        val grid = OccupancyGrid(width = 140, height = 140, resolutionM = 0.05, originXM = -3.5, originYM = -3.5)
        val posesToMap = listOf(
            Pose2D(0.0, 0.0, 0.0),
            Pose2D(0.6, 0.0, 0.0),
            Pose2D(-0.6, 0.0, 0.0),
        )
        for (p in posesToMap) {
            repeat(3) {
                grid.integrateRangeSweep(p, simulateAsymmetricRoomRanges(p))
            }
        }
        val relocalizer = LidarRelocalizer()
        val p1 = Pose2D(0.2, 0.0, 0.0)
        val p2 = Pose2D(0.7, 0.0, 0.0)
        val s1 = makeSweep(simulateAsymmetricRoomRanges(p1), sweepAtMs = 1_000L, pairedPose = p1, rev = 1L)
        val s2 = makeSweep(simulateAsymmetricRoomRanges(p2), sweepAtMs = 2_000L, pairedPose = p2, rev = 2L)

        val r1 = relocalizer.relocalize(s1, grid)
        val r2 = relocalizer.relocalize(s1, grid)
        assertNotNull(r1.pose)
        assertNotNull(r2.pose)
        assertEquals(r1.score, r2.score, 1e-6)

        val multi = relocalizer.relocalizeMultiFrame(
            observations = listOf(
                s1 to Pose2D(0.0, 0.0, 0.0),
                s2 to Pose2D(0.5, 0.0, 0.0),
            ),
            grid = grid,
        )
        assertTrue("Multi-frame relocalization should succeed: ${multi.reason}", multi.accepted)
        assertNotNull(multi.pose)
        assertTrue("Multi-frame pose should be within 0.25 m of p2", PoseMath.distance(multi.pose!!, p2) < 0.25)
    }

    private fun simulateAsymmetricRoomRanges(pose: Pose2D): DoubleArray {
        val base = simulateBoxRoomRanges(pose, minX = -1.5, maxX = 1.5, minY = -1.0, maxY = 1.0)
        for (bin in 0 until LIDAR_BIN_COUNT) {
            val angle = pose.yawRad + Math.toRadians(LIDAR_FIRST_BIN_DEG + LIDAR_BIN_STEP_DEG * bin)
            val dx = cos(angle)
            val dy = sin(angle)
            var best = if (base[bin].isFinite()) base[bin] else Double.POSITIVE_INFINITY
            if (abs(dx) > 1e-9) {
                val t = (0.85 - pose.xM) / dx
                val hy = pose.yM + t * dy
                if (t > 0.05 && t < best && hy in 0.45..0.95) best = t
            }
            if (abs(dy) > 1e-9) {
                val t = (0.45 - pose.yM) / dy
                val hx = pose.xM + t * dx
                if (t > 0.05 && t < best && hx in 0.85..1.35) best = t
            }
            if (best.isFinite() && best < LIDAR_MAX_RANGE_M) base[bin] = best
        }
        return base
    }

    private fun simulateBoxRoomRanges(
        pose: Pose2D,
        minX: Double,
        maxX: Double,
        minY: Double,
        maxY: Double,
    ): DoubleArray {
        val out = DoubleArray(LIDAR_BIN_COUNT) { Double.NaN }
        for (bin in 0 until LIDAR_BIN_COUNT) {
            val angle = pose.yawRad + Math.toRadians(LIDAR_FIRST_BIN_DEG + LIDAR_BIN_STEP_DEG * bin)
            val dx = cos(angle)
            val dy = sin(angle)
            var best = Double.POSITIVE_INFINITY
            if (abs(dx) > 1e-9) {
                val t1 = (minX - pose.xM) / dx
                if (t1 > 0.05 && t1 < best) best = t1
                val t2 = (maxX - pose.xM) / dx
                if (t2 > 0.05 && t2 < best) best = t2
            }
            if (abs(dy) > 1e-9) {
                val t3 = (minY - pose.yM) / dy
                if (t3 > 0.05 && t3 < best) best = t3
                val t4 = (maxY - pose.yM) / dy
                if (t4 > 0.05 && t4 < best) best = t4
            }
            if (best.isFinite() && best < LIDAR_MAX_RANGE_M) out[bin] = best
        }
        return out
    }
}
