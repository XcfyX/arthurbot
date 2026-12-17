package dev.mibot.core.navigation

import dev.mibot.core.navigation.mapping.GaussNewtonScanMatcher
import dev.mibot.core.navigation.mapping.GridCellState
import dev.mibot.core.navigation.mapping.LIDAR_BIN_COUNT
import dev.mibot.core.navigation.mapping.LidarRelocalizer
import dev.mibot.core.navigation.mapping.LidarSweep
import dev.mibot.core.navigation.mapping.OccupancyGrid
import dev.mibot.core.navigation.mapping.Pose2D
import dev.mibot.core.navigation.mapping.SweepMapper
import kotlin.math.cos
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class NavigationStabilityHardeningTest {

    private fun buildBoxRoomGrid(
        width: Int = 60,
        height: Int = 60,
        leaveCenterUnknown: Boolean = false,
    ): OccupancyGrid {
        val cells = ByteArray(width * height) { OccupancyGrid.FREE_BYTE.toByte() }
        // Rectangular room walls at x=10..50, y=10..50 (0.5m..2.5m) with an asymmetric pillar
        for (y in 0 until height) {
            for (x in 0 until width) {
                val onWall = x == 10 || x == 50 || y == 10 || y == 50
                val onPillar = x in 18..20 && y in 36..38
                if (onWall || onPillar) {
                    cells[y * width + x] = OccupancyGrid.OCCUPIED_BYTE.toByte()
                }
            }
        }
        if (leaveCenterUnknown) {
            // Simulate unmapped standing footprint around (30, 30) -> (1.5m, 1.5m)
            for (dy in -1..1) {
                for (dx in -1..1) {
                    cells[(30 + dy) * width + (30 + dx)] = OccupancyGrid.UNKNOWN_BYTE.toByte()
                }
            }
        }
        return OccupancyGrid.fromInt8(
            payload = cells,
            width = width,
            height = height,
            resolutionM = 0.05,
            originXM = 0.0,
            originYM = 0.0,
        )
    }

    private fun raycastSweep(grid: OccupancyGrid, pose: Pose2D, atMs: Long = 1000L): LidarSweep {
        val ranges = DoubleArray(LIDAR_BIN_COUNT) { Double.NaN }
        for (bin in 0 until LIDAR_BIN_COUNT) {
            val bearing = Math.toRadians(2.0 + bin * 4.0)
            val a = pose.yawRad + bearing
            val dx = cos(a)
            val dy = sin(a)
            var d = 0.08
            while (d <= 4.0) {
                val cell = grid.worldToCell(pose.xM + d * dx, pose.yM + d * dy) ?: break
                if (grid.stateAt(cell.x, cell.y) == GridCellState.OCCUPIED) {
                    ranges[bin] = d
                    break
                }
                d += 0.025
            }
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
            ageMs = 20L,
            revolutions = 10L,
            rangesM = ranges,
        )
    }

    @Test
    fun relocalizeLocalHandlesUnknownStandingFootprintSafely() {
        val grid = buildBoxRoomGrid(leaveCenterUnknown = true)
        val truePose = Pose2D(1.52, 1.52, 0.15)
        val sweep = raycastSweep(grid, truePose)
        val prior = Pose2D(1.52, 1.52, 0.0)

        val res = LidarRelocalizer().relocalizeLocal(sweep, grid, prior)
        assertTrue(res.accepted, "Expected local relocalize to accept even on UNKNOWN standing footprint: $res")
        assertNotNull(res.pose)
        assertTrue(res.score >= 0.5)
    }

    @Test
    fun sweepMapperRefinePoseOnlyHonorsAcceptPoseInnovationGuard() {
        val grid = buildBoxRoomGrid()
        val mapper = SweepMapper(
            grid = grid,
            scanMatcher = GaussNewtonScanMatcher(),
            poseCorrectionEnabled = true,
        )
        val start = Pose2D(1.5, 1.5, 0.0)
        mapper.onExternalPose(start, 1000L, resetClock = true)
        val shiftedSweep = raycastSweep(grid, Pose2D(1.56, 1.54, 0.05), atMs = 1200L)

        val rejected = mapper.refinePoseOnly(shiftedSweep) { false }
        if (rejected != null) {
            assertFalse(rejected.accepted, "Rejected pose must not report accepted=true")
        }
        assertEquals(start, mapper.mappingPose, "Rejected match must not mutate mappingPose")
        assertEquals(0.0, mapper.fusedDistanceM, "Rejected match must not mutate fusedDistanceM")
    }
}
