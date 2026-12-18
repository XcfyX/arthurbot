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
import kotlin.math.min
import kotlin.math.sin

/**
 * Unit & regression tests for the ArthurBot SLAM v2 architecture upgrade:
 * - PersistenceOccupancyGrid: active temporary-clutter erasure while preserving structural walls + 3-snapshot ring
 * - BranchAndBoundMatcher2D + PoseGraph2DOptimizer: global coarse-to-fine matching & SE(2) LM loop closure
 * - EkfPoseTracker2D: Mahalanobis chi-square outlier rejection vs. valid scan-match fusion
 * - MultiFrameBranchAndBoundRelocalizer + VisualKeyframeIndex: multi-frame BnB + gimbal yaw compensation
 */
class SlamV2ArchitectureTest {

    private fun roomBeamsAt(
        pose: Pose2D,
        minX: Double = -2.0,
        maxX: Double = 2.0,
        minY: Double = -1.6,
        maxY: Double = 1.6,
        boxCenter: Pair<Double, Double>? = null,
        boxHalfSize: Double = 0.15,
    ): List<DeskewedBeam> {
        val beams = ArrayList<DeskewedBeam>(90)
        for (i in 0 until 90) {
            val localAngle = Math.toRadians(2.0 + i * 4.0)
            val worldAngle = pose.yawRad + localAngle
            val dx = cos(worldAngle)
            val dy = sin(worldAngle)
            var bestT = 8.0
            if (abs(dx) > 1e-6) {
                val t1 = (minX - pose.xM) / dx
                val t2 = (maxX - pose.xM) / dx
                if (t1 > 0.05) bestT = min(bestT, t1)
                if (t2 > 0.05) bestT = min(bestT, t2)
            }
            if (abs(dy) > 1e-6) {
                val t3 = (minY - pose.yM) / dy
                val t4 = (maxY - pose.yM) / dy
                if (t3 > 0.05) bestT = min(bestT, t3)
                if (t4 > 0.05) bestT = min(bestT, t4)
            }
            if (boxCenter != null) {
                val (bx, by) = boxCenter
                val bMinX = bx - boxHalfSize
                val bMaxX = bx + boxHalfSize
                val bMinY = by - boxHalfSize
                val bMaxY = by + boxHalfSize
                val tX1 = if (abs(dx) > 1e-6) (bMinX - pose.xM) / dx else Double.NEGATIVE_INFINITY
                val tX2 = if (abs(dx) > 1e-6) (bMaxX - pose.xM) / dx else Double.POSITIVE_INFINITY
                val tY1 = if (abs(dy) > 1e-6) (bMinY - pose.yM) / dy else Double.NEGATIVE_INFINITY
                val tY2 = if (abs(dy) > 1e-6) (bMaxY - pose.yM) / dy else Double.POSITIVE_INFINITY
                val tNear = maxOf(min(tX1, tX2), min(tY1, tY2))
                val tFar = minOf(maxOf(tX1, tX2), maxOf(tY1, tY2))
                if (tFar >= tNear && tNear > 0.08) {
                    bestT = min(bestT, tNear)
                }
            }
            val ex = bestT * cos(localAngle)
            val ey = bestT * sin(localAngle)
            beams.add(
                DeskewedBeam(
                    bin = i,
                    originRobotX = 0.0,
                    originRobotY = 0.0,
                    endpointRobotX = ex,
                    endpointRobotY = ey,
                    rangeM = bestT,
                    truncated = bestT >= 7.9,
                ),
            )
        }
        return beams
    }

    @Test
    fun persistenceGridActivelyErasesFirstScanTemporaryClutterAndPreservesWalls() {
        val grid = PersistenceOccupancyGrid(width = 120, height = 120, resolutionM = 0.05)
        val origin = Pose2D(0.0, 0.0, 0.0)

        // First-scan pass: a temporary cardboard box sits at (0.85, 0.0) for 2 sweeps.
        val withBox = roomBeamsAt(origin, boxCenter = 0.85 to 0.0, boxHalfSize = 0.12)
        repeat(2) { grid.integrateBeams(origin, withBox) }

        val boxCell = grid.worldToCell(0.73, 0.0)!!
        assertEquals(
            "Temporary box should initially be marked OCCUPIED after first scan",
            GridCellState.OCCUPIED,
            grid.stateAt(boxCell.x, boxCell.y),
        )

        // Subsequent normal use: box is removed; robot observes clean walls for 10 sweeps while LOCKED.
        val withoutBox = roomBeamsAt(origin, boxCenter = null)
        repeat(10) { grid.integrateBeams(origin, withoutBox) }

        // Box cell must be actively carved back to FREE; permanent east wall at x=2.0 must stay STRUCTURAL OCCUPIED.
        assertEquals(
            "Removed temporary box must be actively erased to FREE after clean ray pierces",
            GridCellState.FREE,
            grid.stateAt(boxCell.x, boxCell.y),
        )
        // Beam 0 hits east wall at its exact endpoint
        val eastWallCell = grid.worldToCell(withoutBox[0].endpointRobotX, withoutBox[0].endpointRobotY)!!
        assertTrue(
            "Permanent room wall must be promoted to structural occupied",
            grid.isStructuralOccupied(eastWallCell.x, eastWallCell.y),
        )

        // Snapshot ring: commit 4 versions, ensure ring caps at 3 and rollback restores state.
        val s1 = grid.commitVerifiedSnapshot(1000L, "v1")
        grid.commitVerifiedSnapshot(2000L, "v2")
        grid.commitVerifiedSnapshot(3000L, "v3")
        val s4 = grid.commitVerifiedSnapshot(4000L, "v4")
        assertEquals(3, grid.snapshotHistory().size)
        assertFalse(grid.snapshotHistory().any { it.versionId == s1.versionId })
        assertTrue(grid.rollbackToSnapshot(s4.versionId))
        assertTrue(grid.isStructuralOccupied(eastWallCell.x, eastWallCell.y))
    }

    @Test
    fun branchAndBoundMatcherAndPoseGraphOptimizerCloseDriftedLoop() {
        // 1. Build a known room grid centered on origin (-3m..+3m) and verify Branch-and-Bound recovers (0.40m, 18 deg)
        val baseGrid = OccupancyGrid(width = 120, height = 120, resolutionM = 0.05, originXM = -3.0, originYM = -3.0)
        val truePose = Pose2D(0.35, -0.25, Math.toRadians(14.0))
        val beams = roomBeamsAt(truePose)
        repeat(6) { baseGrid.integrateBeams(truePose, beams) }

        val pyramid = BranchAndBoundPyramid2D(baseGrid, maxDepth = 3)
        val driftedPrior = Pose2D(0.75, 0.05, Math.toRadians(-4.0))
        val match = BranchAndBoundMatcher2D.match(
            beams = beams,
            pyramid = pyramid,
            prior = driftedPrior,
            linearWindowM = 0.80,
            angularWindowRad = Math.toRadians(35.0),
            angularStepRad = Math.toRadians(2.0),
            minScore = 0.45,
        )
        assertTrue("Branch-and-Bound must accept match within search window", match.accepted)
        assertTrue(
            "Branch-and-Bound position error should be < 0.08m, got ${PoseMath.distance(match.pose, truePose)}",
            PoseMath.distance(match.pose, truePose) < 0.08,
        )
        assertTrue(
            "Branch-and-Bound yaw error should be < 5 deg",
            abs(PoseMath.angleDelta(match.pose.yawRad, truePose.yawRad)) < Math.toRadians(5.0),
        )

        // 2. Verify SE(2) Levenberg-Marquardt PoseGraph2DOptimizer closes a square loop with 40cm drift.
        val trueLoop = listOf(
            Pose2D(0.0, 0.0, 0.0),
            Pose2D(1.0, 0.0, 0.0),
            Pose2D(1.0, 1.0, PI / 2),
            Pose2D(0.0, 1.0, PI),
            Pose2D(0.0, 0.0, -PI / 2),
        )
        val drifted = listOf(
            Pose2D(0.0, 0.0, 0.0),
            Pose2D(1.08, 0.04, 0.05),
            Pose2D(1.16, 1.12, PI / 2 + 0.10),
            Pose2D(0.18, 1.22, PI + 0.16),
            Pose2D(0.35, 0.28, -PI / 2 + 0.22),
        )
        val edges = mutableListOf<PoseGraphEdge2D>()
        for (i in 0 until trueLoop.lastIndex) {
            val rel = PoseMath.compose(PoseMath.inverse(trueLoop[i]), trueLoop[i + 1])
            edges.add(PoseGraphEdge2D(i, i + 1, rel, infoXY = 100.0, infoYaw = 200.0, isLoopClosure = false))
        }
        // Loop closure edge connecting node 4 back to node 0
        val loopRel = PoseMath.compose(PoseMath.inverse(trueLoop[0]), trueLoop[4])
        edges.add(PoseGraphEdge2D(0, 4, loopRel, infoXY = 180.0, infoYaw = 300.0, isLoopClosure = true))

        val solved = PoseGraph2DOptimizer.optimize(drifted, edges)
        assertTrue("Pose graph optimizer must converge", solved.converged)
        assertTrue("Final cost must drop dramatically", solved.finalCost < solved.initialCost * 0.05)
        val endErr = PoseMath.distance(solved.optimizedPoses.last(), trueLoop.last())
        assertTrue("Closed loop end error must be < 0.05m, got $endErr", endErr < 0.05)
    }

    @Test
    fun ekfPoseTrackerRejectsTeleportOutlierAndAcceptsValidUpdate() {
        val ekf = EkfPoseTracker2D()
        ekf.reset(Pose2D(0.0, 0.0, 0.0))
        ekf.predictFromOdomDelta(Pose2D(0.0, 0.0, 0.0), Pose2D(0.20, 0.0, 0.0))

        // Valid small scan-match correction (3cm, 1 deg) -> must be accepted
        val valid = ekf.updatePoseMeasurement(Pose2D(0.23, 0.01, Math.toRadians(1.0)))
        assertTrue("Valid 3cm scan match must pass Mahalanobis gate", valid.accepted)
        assertTrue(valid.pose.xM in 0.20..0.235)

        // Teleport outlier (1.5m jump, 45 deg) -> must be rejected by chi-square gate
        val outlier = ekf.updatePoseMeasurement(Pose2D(1.70, 0.80, Math.toRadians(45.0)))
        assertFalse("1.5m teleport outlier must be rejected by Mahalanobis gate", outlier.accepted)
        assertTrue("Pose must stay anchored after outlier rejection", PoseMath.distance(ekf.pose, valid.pose) < 1e-6)
    }

    @Test
    fun multiFrameBnbRelocalizerAndGimbalYawCompensationRecoverChassisPose() {
        val grid = OccupancyGrid(width = 120, height = 120, resolutionM = 0.05, originXM = -3.0, originYM = -3.0)
        val p1 = Pose2D(-0.40, 0.20, Math.toRadians(20.0))
        val p2 = Pose2D(-0.10, 0.30, Math.toRadians(25.0))
        val b1 = roomBeamsAt(p1)
        val b2 = roomBeamsAt(p2)
        repeat(6) {
            grid.integrateBeams(p1, b1)
            grid.integrateBeams(p2, b2)
        }

        // Suppose the yaw gimbal is turned +45 deg relative to chassis; camera sees map yaw = 25 + 45 = 70 deg.
        val gimbalYawRad = Math.toRadians(45.0)
        val visualPrior = VisualPlacePrior(
            xM = p2.xM + 0.15,
            yM = p2.yM - 0.10,
            cameraYawRad = Math.toRadians(70.0),
            gimbalYawRad = gimbalYawRad,
            confidence = 0.85,
        )
        assertEquals(
            "Chassis prior yaw must equal cameraYaw - gimbalYaw",
            Math.toRadians(25.0),
            visualPrior.toChassisPose().yawRad,
            1e-6,
        )

        val reloc = MultiFrameBranchAndBoundRelocalizer(minAcceptScore = 0.45)
        val res = reloc.relocalize(
            sweeps = listOf(
                TimedDeskewedSweep(p1, b1, 1000L),
                TimedDeskewedSweep(p2, b2, 1400L),
            ),
            grid = grid,
            visualPrior = visualPrior,
        )
        assertTrue("Multi-frame BnB relocalization with gimbal visual prior must succeed", res.accepted)
        assertNotNull(res.pose)
        assertTrue(
            "Relocalized pose error should be < 0.08m, got ${PoseMath.distance(res.pose!!, p2)}",
            PoseMath.distance(res.pose!!, p2) < 0.08,
        )
        assertTrue(
            "Relocalized yaw error should be < 6 deg",
            abs(PoseMath.angleDelta(res.pose!!.yawRad, p2.yawRad)) < Math.toRadians(6.0),
        )

        // Verify VisualKeyframeIndex gimbal yaw round-trip serialization + query compensation
        val desc = VisualDescriptor(FloatArray(VisualDescriptor.DIM) { i -> ((i * 13 + 5) % 29).toFloat() / 29f })
        val index = VisualKeyframeIndex("test_map")
        index.enroll(
            VisualKeyframe(
                id = "kf1",
                mapId = "test_map",
                xM = 1.0,
                yM = 2.0,
                yawRad = Math.toRadians(30.0),
                descriptor = desc,
                capturedAtMs = 12345L,
                gimbalYawRad = Math.toRadians(20.0),
            ),
        )
        val restored = VisualKeyframeIndex.fromJsonString("test_map", index.toJsonString())
        val matches = restored.query(desc, currentGimbalYawRad = Math.toRadians(-10.0))
        assertEquals(1, matches.size)
        // Stored camera yaw = 30 + 20 = 50 deg; current gimbal = -10 deg -> chassis yaw = 50 - (-10) = 60 deg
        assertEquals(Math.toRadians(60.0), matches[0].estimatedPose.yawRad, 1e-3)
    }

    @Test
    fun navigationControllerWiresPersistenceErasureLockGateAndRollbackEndToEnd() {
        val origin = Pose2D(0.0, 0.0, 0.0)
        val savedGrid = OccupancyGrid(width = 120, height = 120, resolutionM = 0.05, originXM = -3.0, originYM = -3.0)
        val withBoxBeams = roomBeamsAt(origin, boxCenter = 0.85 to 0.0, boxHalfSize = 0.12)
        repeat(3) { savedGrid.integrateBeams(origin, withBoxBeams) }
        val boxCell = savedGrid.worldToCell(0.73, 0.0)!!
        assertEquals(GridCellState.OCCUPIED, savedGrid.stateAt(boxCell.x, boxCell.y))

        val loaded = LoadedMap(
            header = MapHeader(
                mapId = "indoor_test",
                createdAt = "2026-12-17T00:00:00Z",
                width = savedGrid.width,
                height = savedGrid.height,
                resolution = savedGrid.resolutionM,
                origin = MapPoseJson(savedGrid.originXM, savedGrid.originYM, 0.0),
                pose = MapPoseJson(0.0, 0.0, 0.0),
                boot = 1L,
                originId = 1L,
            ),
            grid = savedGrid,
            pose = origin,
            compressed = false,
        )

        val ctrl = dev.mibot.core.navigation.facade.NavigationController(
            dev.mibot.core.navigation.facade.NavigationConfig(
                width = 120,
                height = 120,
                resolutionM = 0.05,
                originXM = -3.0,
                originYM = -3.0,
                scanMatchingEnabled = false,
                ekfPoseFusionEnabled = true,
                poseGraphSlamEnabled = true,
                persistenceMapEnabled = true,
                persistenceMapConfig = PersistenceMapConfig(structuralHitThreshold = 10, transientErasePierces = 2),
            ),
        )
        ctrl.loadSavedMapForRelocalization(loaded)
        val snapBefore = ctrl.commitVerifiedMapSnapshot("before_erase", 1000L)

        // Build clean sweeps with the box removed
        val cleanBeams = roomBeamsAt(origin, boxCenter = null)
        val cleanRanges = DoubleArray(90) { i -> cleanBeams[i].rangeM }

        // Relocalize so relocalized == true (LOCKED), then feed clean sweeps via onSweep
        ctrl.adoptExternalRelocalizedPose(origin, origin, boot = 1L, originId = 1L, atMs = 2000L)
        for (k in 0 until 12) {
            val t = 2200L + k * 250L
            ctrl.onExternalPose(origin, t)
            ctrl.onSweep(
                LidarSweep(
                    sweepAtMs = t,
                    receivedAtMs = t,
                    boot = 1L,
                    originId = 1L,
                    session = 1L,
                    epoch = 1L,
                    health = "OK",
                    fresh = true,
                    enabled = true,
                    coveragePct = 100,
                    ageMs = 0L,
                    revolutions = k.toLong() + 1L,
                    rangesM = cleanRanges,
                    pairedPose = origin,
                    pairedPoseOriginId = 1L,
                ),
                receivedAtMs = t,
            )
        }

        // Verify mapper.grid (external read path used by UI, planner, and saveToLibrary) erased the temporary box!
        val afterEraseState = ctrl.readGrid { it.stateAt(boxCell.x, boxCell.y) }
        assertEquals(
            "LOCKED clean sweeps must sync erased temporary box back into mapper.grid",
            GridCellState.FREE,
            afterEraseState,
        )

        // Verify snapshot rollback restores mapper.grid to pre-erase state
        assertTrue(ctrl.rollbackMapSnapshot(snapBefore.versionId))
        val afterRollbackState = ctrl.readGrid { it.stateAt(boxCell.x, boxCell.y) }
        assertEquals(
            "Snapshot rollback must restore mapper.grid",
            GridCellState.OCCUPIED,
            afterRollbackState,
        )
    }
}
