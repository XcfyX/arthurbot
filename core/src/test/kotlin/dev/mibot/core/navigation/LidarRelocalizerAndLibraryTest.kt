package dev.mibot.core.navigation

import dev.mibot.core.navigation.facade.NavigationConfig
import dev.mibot.core.navigation.facade.NavigationController
import dev.mibot.core.navigation.mapping.LIDAR_BIN_COUNT
import dev.mibot.core.navigation.mapping.LIDAR_BIN_STEP_DEG
import dev.mibot.core.navigation.mapping.LIDAR_FIRST_BIN_DEG
import dev.mibot.core.navigation.mapping.LidarRelocalizer
import dev.mibot.core.navigation.mapping.LidarSweep
import dev.mibot.core.navigation.mapping.MapLandmark
import dev.mibot.core.navigation.mapping.MapLibraryStore
import dev.mibot.core.navigation.mapping.OccupancyGrid
import dev.mibot.core.navigation.mapping.Pose2D
import dev.mibot.core.navigation.mapping.PoseMath
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class LidarRelocalizerAndLibraryTest {

    // Asymmetric L-shaped room (4m x 3m with a 1.8m x 1.2m cutout in top-right)
    private fun raycastLRoom(pose: Pose2D): DoubleArray {
        val ranges = DoubleArray(LIDAR_BIN_COUNT)
        for (bin in 0 until LIDAR_BIN_COUNT) {
            val angle = pose.yawRad + Math.toRadians(LIDAR_FIRST_BIN_DEG + LIDAR_BIN_STEP_DEG * bin)
            val dx = cos(angle)
            val dy = sin(angle)
            var best = 3.5
            // Step raycast in 1 cm increments to find wall of L-shaped room
            var d = 0.05
            while (d <= 3.5) {
                val x = pose.xM + dx * d
                val y = pose.yM + dy * d
                val inOuter = x in -1.5..2.5 && y in -1.2..1.8
                val inCutout = x > 0.7 && y > 0.6
                if (!inOuter || inCutout) {
                    best = d
                    break
                }
                d += 0.01
            }
            ranges[bin] = best
        }
        return ranges
    }

    private fun makeSweep(pose: Pose2D, atMs: Long, boot: Long = 1L, originId: Long = 1L): LidarSweep {
        val ranges = raycastLRoom(pose)
        return LidarSweep(
            sweepAtMs = atMs,
            receivedAtMs = atMs,
            boot = boot,
            originId = originId,
            session = 1L,
            epoch = 1L,
            health = "FRESH_COMPLETE_SWEEP",
            fresh = true,
            enabled = true,
            coveragePct = 100,
            ageMs = 10L,
            revolutions = atMs / 200L + 1L,
            rangesM = ranges,
            pairedPose = pose,
            pairedPoseOriginId = originId,
        )
    }

    @Test
    fun `global relocalizer recovers kidnapped robot pose in L-shaped room`() {
        val grid = OccupancyGrid(width = 160, height = 160, resolutionM = 0.05, originXM = -4.0, originYM = -4.0)
        // Build map from 3 viewpoints
        val buildPoses = listOf(
            Pose2D(0.0, 0.0, 0.0),
            Pose2D(-0.8, 0.4, 0.3),
            Pose2D(0.2, -0.5, -0.4),
            Pose2D(1.5, -0.4, 0.2),
        )
        for (p in buildPoses) {
            repeat(3) { grid.integrateRangeSweep(p, raycastLRoom(p)) }
        }

        // Kidnap robot to a completely different position & heading (135 deg rotated!)
        val truePose = Pose2D(xM = -0.55, yM = 0.95, yawRad = Math.toRadians(135.0))
        val kidnappedSweep = makeSweep(truePose, atMs = 5000L, boot = 99L, originId = 7L)

        val relocalizer = LidarRelocalizer()
        val result = relocalizer.relocalize(kidnappedSweep, grid)

        assertTrue(result.accepted, "Expected relocalization accepted, got: $result")
        val found = assertNotNull(result.pose)
        val posErr = PoseMath.distance(truePose, found)
        val yawErrDeg = Math.toDegrees(abs(PoseMath.angleDelta(truePose.yawRad, found.yawRad)))
        assertTrue(posErr < 0.12, "Position error too large: $posErr m (found=$found)")
        assertTrue(yawErrDeg < 5.0, "Yaw error too large: $yawErrDeg deg (found=$found)")
    }

    @Test
    fun `relocalizer fails closed when scan has too few beams`() {
        val grid = OccupancyGrid(width = 100, height = 100, resolutionM = 0.05, originXM = -2.5, originYM = -2.5)
        val sparse = LidarSweep(
            sweepAtMs = 1000L, receivedAtMs = 1000L, boot = 1L, originId = 1L,
            session = 1L, epoch = 1L, health = "FRESH_COMPLETE_SWEEP",
            fresh = true, enabled = true, coveragePct = 5, ageMs = 0L, revolutions = 1L,
            rangesM = DoubleArray(90) { Double.NaN },
        )
        val res = LidarRelocalizer().relocalize(sparse, grid)
        assertFalse(res.accepted)
        assertEquals("TOO_FEW_BEAMS", res.reason)
    }

    @Test
    fun `map library saves named map, protects 宿舍, and persists item landmarks`() {
        val tmpDir: File = createTempDirectory("mibot-map-lib").toFile()
        try {
            val store = MapLibraryStore(tmpDir)
            val grid = OccupancyGrid(width = 80, height = 80, resolutionM = 0.05, originXM = -2.0, originYM = -2.0)
            grid.integrateRangeSweep(Pose2D.IDENTITY, raycastLRoom(Pose2D.IDENTITY))

            val dorm = store.saveMap(name = "宿舍", grid = grid, pose = Pose2D.IDENTITY)
            assertTrue(dorm.protected, "宿舍 map must be protected by default")
            assertFalse(store.deleteMap(dorm.id), "Protected map must not be deletable")

            val updated = store.addOrUpdateLandmark(
                dorm.id,
                MapLandmark(name = "充电座", xM = 0.5, yM = -0.3, category = "设施"),
            )
            assertNotNull(updated)
            val updated2 = store.addOrUpdateLandmark(
                dorm.id,
                MapLandmark(name = "水杯", xM = -0.4, yM = 0.8, category = "物品"),
            )
            assertNotNull(updated2)
            assertEquals(2, updated2.landmarks.size)

            val reloaded = store.loadMap(dorm.id)
            assertNotNull(reloaded)
            assertEquals(2, reloaded.first.landmarks.size)
            assertEquals("水杯", reloaded.first.landmarks.last().name)
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun `navigation controller tracks fused distance, speed, trail and relocalizes across reboot`() {
        val tmpDir: File = createTempDirectory("mibot-nav-reloc").toFile()
        try {
            val store = MapLibraryStore(tmpDir)
            val ctrl = NavigationController(NavigationConfig(width = 160, height = 160, resolutionM = 0.05))
            val p1 = Pose2D(0.0, 0.0, 0.0)
            val p2 = Pose2D(0.4, 0.0, 0.0)
            val p3 = Pose2D(0.8, 0.0, 0.0)
            ctrl.onExternalPose(p1, 1000L)
            ctrl.onSweep(makeSweep(p1, 1000L, boot = 10L, originId = 1L))
            ctrl.onExternalPose(p2, 2000L)
            ctrl.onSweep(makeSweep(p2, 2000L, boot = 10L, originId = 1L))
            ctrl.onExternalPose(p3, 3000L)
            ctrl.onSweep(makeSweep(p3, 3000L, boot = 10L, originId = 1L))

            val snap = ctrl.snapshot()
            assertTrue(snap.fusedDistanceM in 0.75..0.85, "Expected ~0.8m fused distance, got ${snap.fusedDistanceM}")
            assertTrue(snap.fusedLinearMps in 0.35..0.45, "Expected ~0.4m/s fused speed, got ${snap.fusedLinearMps}")
            assertEquals(3, snap.fusedTrail.size)

            val saved = assertNotNull(ctrl.saveToLibrary(store, "测试房间", autoSaved = true))
            val (_, loaded) = assertNotNull(store.loadMap(saved.id))

            // Simulate ESP reboot (boot=20) and robot moved to (-0.4, 0.5, 90 deg)
            val ctrl2 = NavigationController(NavigationConfig(width = 160, height = 160, resolutionM = 0.05))
            ctrl2.loadSavedMapForRelocalization(loaded)
            val movedPose = Pose2D(-0.4, 0.5, Math.toRadians(90.0))
            val relocSweep = makeSweep(movedPose, atMs = 100L, boot = 20L, originId = 1L)
                .copy(pairedPose = Pose2D.IDENTITY) // rebooted ESP reports (0,0,0)!
            val res = ctrl2.relocalize(relocSweep, rawOdom = Pose2D.IDENTITY)
            assertTrue(res.accepted, "Relocalization across reboot should succeed: $res")
            assertTrue(ctrl2.snapshot().relocalized)
            val est = assertNotNull(ctrl2.snapshot().pose)
            assertTrue(PoseMath.distance(movedPose, est) < 0.12, "Relocalized pose off: $est vs $movedPose")

            // Kidnapped-robot map-corruption guard:
            // 1. Score at true pose must be high (consistent with map).
            val (okScore, okHit) = LidarRelocalizer().scorePoseConsistency(
                relocSweep,
                ctrl2.readGrid { it },
                est,
            )
            assertTrue(okScore >= 0.45 && okHit >= 0.50, "True pose should be consistent: score=$okScore hit=$okHit")

            // 2. Simulate uncommanded hand-carry to a different pose (0.9, -0.7, -90 deg) without updating odom:
            //    scorePoseConsistency at old pose `est` must drop sharply so map writes are blocked!
            val kidnappedPose = Pose2D(0.9, -0.7, Math.toRadians(-90.0))
            val kidnappedSweep = makeSweep(kidnappedPose, atMs = 2000L, boot = 20L, originId = 1L)
            val (badScore, badHit) = LidarRelocalizer().scorePoseConsistency(
                kidnappedSweep,
                ctrl2.readGrid { it },
                est,
            )
            assertTrue(badScore < 0.36 || badHit < 0.40, "Kidnapped scan must be flagged inconsistent: score=$badScore hit=$badHit")

            // 3. Invalidate localization freezes map writes until re-localized at kidnappedPose.
            ctrl2.invalidateLocalization()
            assertFalse(ctrl2.isRelocalized())
            val reRes = ctrl2.relocalize(kidnappedSweep, rawOdom = Pose2D.IDENTITY)
            assertTrue(reRes.accepted, "Auto-relocalization after kidnapped move should succeed: $reRes")
            assertTrue(ctrl2.isRelocalized())
            val recovered = assertNotNull(ctrl2.pose())
            assertTrue(PoseMath.distance(kidnappedPose, recovered) < 0.12, "Recovered pose off: $recovered vs $kidnappedPose")
        } finally {
            tmpDir.deleteRecursively()
        }
    }
}
