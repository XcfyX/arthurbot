package dev.mibot.core.navigation.facade

import dev.mibot.core.navigation.mapping.MapFileCodec
import dev.mibot.core.navigation.mapping.OccupancyGrid
import dev.mibot.core.navigation.mapping.Pose2D
import dev.mibot.core.navigation.planning.PlanErrorCode
import dev.mibot.core.navigation.planning.PlanOptions
import dev.mibot.core.navigation.planning.PlanResult
import dev.mibot.core.navigation.planning.WorldPoint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Map save/load through the facade, including every version/geometry refusal. */
class NavigationControllerPersistenceTest {

    private fun tempMap(): File =
        File.createTempFile("nav-map", ".map").also { it.deleteOnExit() }

    private fun preparedController(
        grid: OccupancyGrid = openGrid(),
        pose: Pose2D = Pose2D(0.05, -1.0, Math.PI / 2.0),
    ): NavigationController {
        val controller = NavigationController(
            navConfig(planOptions = PlanOptions(robotRadiusM = 0.0)))
        val loaded = controller.loadMap(writeMapFile(tempMap(), grid, pose))
        assertTrue("preparing a controller needs a loaded map, got $loaded",
            loaded is MapLoadResult.Loaded)
        return controller
    }

    @Test
    fun saveThenLoadRestoresGridPoseAndMapId() {
        val controller = preparedController()
        // Move away so the pose written is not the loaded one.
        controller.onEncoderCounts(intArrayOf(3942, 3942, 3942, 3942), 1_000L, 0.0)
        val file = File.createTempFile("nav-save", ".map").also { it.deleteOnExit() }
        val saved = controller.saveMap(file, atMs = 1_000L)
        assertTrue("save failed: $saved", saved is MapSaveResult.Saved)
        val header = (saved as MapSaveResult.Saved).header
        assertEquals(MapFileCodec.VERSION, header.v)
        assertTrue("the saved file must be on disk", file.length() > 0)

        val second = NavigationController(navConfig(planOptions = PlanOptions(robotRadiusM = 0.0)))
        val loaded = second.loadMap(file)
        assertTrue("load failed: $loaded", loaded is MapLoadResult.Loaded)
        assertEquals(controller.snapshot().grid, second.snapshot().grid)
        assertNotNull(second.pose())
        assertEquals(
            controller.pose()!!.xM, second.pose()!!.xM, 1e-9)
        assertEquals(header.mapId, second.snapshot().mapId)
        assertTrue(second.snapshot().homeRecorded)
    }

    @Test
    fun compressedRoundTripWorks() {
        val controller = preparedController()
        val file = File.createTempFile("nav-gz", ".map").also { it.deleteOnExit() }
        val saved = controller.saveMap(file, atMs = 1_000L, compress = true)
        assertTrue(saved is MapSaveResult.Saved)
        val bytes = file.readBytes()
        assertEquals("gzip magic expected", 0x1f, bytes[0].toInt() and 0xff)
        val second = NavigationController(navConfig())
        val loaded = second.loadMap(file)
        assertTrue("load failed: $loaded", loaded is MapLoadResult.Loaded)
        assertEquals(controller.snapshot().grid, second.snapshot().grid)
    }

    @Test
    fun versionMismatchIsRefusedAndLeavesTheLiveMapUntouched() {
        val controller = preparedController()
        val live = controller.snapshot().grid
        val file = writeMapFile(
            tempMap(), openGrid(), Pose2D(0.0, 0.0, 0.0), version = "MBT-MAP/2")
        val result = controller.loadMap(file)
        assertTrue(result is MapLoadResult.Failed)
        assertEquals(
            MapPersistenceError.VERSION_MISMATCH, (result as MapLoadResult.Failed).code)
        assertEquals(live, controller.snapshot().grid)
        assertEquals(MapPersistenceError.VERSION_MISMATCH, controller.snapshot().lastError?.code)
    }

    @Test
    fun geometryMismatchIsRefused() {
        val controller = NavigationController(navConfig())
        val smaller = OccupancyGrid.fromInt8(
            ByteArray(10 * 10) { OccupancyGrid.FREE_BYTE.toByte() }, 10, 10, 0.1)
        val file = writeMapFile(tempMap(), smaller, Pose2D(0.0, 0.0, 0.0))
        val result = controller.loadMap(file)
        assertTrue(result is MapLoadResult.Failed)
        assertEquals(
            MapPersistenceError.GEOMETRY_MISMATCH, (result as MapLoadResult.Failed).code)
    }

    @Test
    fun missingFileIsANamedError() {
        val controller = NavigationController(navConfig())
        val result = controller.loadMap(File("definitely-not-there.map"))
        assertTrue(result is MapLoadResult.Failed)
        assertEquals(MapPersistenceError.NOT_FOUND, (result as MapLoadResult.Failed).code)
    }

    @Test
    fun corruptedFileIsRefusedWithoutPartiallyApplying() {
        val controller = preparedController()
        val live = controller.snapshot().grid
        val file = File.createTempFile("nav-corrupt", ".map").also { it.deleteOnExit() }
        file.writeText("{\"v\":\"MBT-MAP/1\",\"occupancyEncoding\":\"int8\"")
        val result = controller.loadMap(file)
        assertTrue(result is MapLoadResult.Failed)
        assertTrue(
            "corrupt file must map to INVALID_FILE, got $result",
            (result as MapLoadResult.Failed).code == MapPersistenceError.INVALID_FILE)
        assertEquals(live, controller.snapshot().grid)
    }

    @Test
    fun foreignFirmwareEpochIsRefusedAfterALiveSweep() {
        val controller = NavigationController(
            navConfig(planOptions = PlanOptions(robotRadiusM = 0.0)))
        controller.onEncoderCounts(intArrayOf(0, 0, 0, 0), 1_000L, 0.0)
        val live = roomSweep(controller.pose()!!, 1_000L, boot = 7L, originId = 3L)
        assertTrue(controller.onLidarApi(sweepToApiJson(live), 1_000L).accepted)

        val file = writeMapFile(tempMap(), openGrid(), Pose2D(0.0, 0.0, 0.0),
            boot = 1L, originId = 1L)
        val result = controller.loadMap(file, 1_100L)
        assertTrue(result is MapLoadResult.Failed)
        assertEquals(MapPersistenceError.EPOCH_MISMATCH, (result as MapLoadResult.Failed).code)
        // The accepted live sweep must still be there: pick a real observed
        // wall cell and require it to remain OCCUPIED after the refused load.
        val occupied = firstOccupiedCell(controller.snapshot().grid)
        assertNotNull("the accepted sweep must have marked the room walls", occupied)
        val (cx, cy) = occupied!!
        assertEquals(
            dev.mibot.core.navigation.mapping.GridCellState.OCCUPIED,
            controller.snapshot().grid.stateAt(cx, cy),
        )
    }

    @Test
    fun saveWithoutAPoseFailsWithNoPose() {
        val controller = NavigationController(navConfig())
        val result = controller.saveMap(tempMap(), atMs = 1_000L)
        assertTrue(result is MapSaveResult.Failed)
        assertEquals(MapPersistenceError.NO_POSE, (result as MapSaveResult.Failed).code)
        assertEquals(MapPersistenceError.NO_POSE, controller.snapshot().lastError?.code)
    }

    @Test
    fun aLoadedMapIsUsableForPlanningAndReturnHome() {
        val controller = preparedController(
            grid = corridorGrid(), pose = corridorStartPose())
        val plan = controller.planTo(corridorGoal(), 1_000L)
        assertTrue("loaded corridor must be plannable: $plan", plan is PlanResult.Success)
        val home = controller.planReturnHome(1_100L)
        assertTrue("home was the loaded pose, so a return route must exist: $home",
            home is PlanResult.Success)
    }

    @Test
    fun loadResetsPlanningStateFromTheOldMap() {
        val controller = preparedController()
        controller.planTo(WorldPoint(1.0, 0.0), 1_000L)
        assertNotNull(controller.snapshot().currentPath)
        val second = writeMapFile(tempMap(), openGrid(), Pose2D(-1.0, 0.0, 0.0))
        val loaded = controller.loadMap(second, 1_100L)
        assertTrue(loaded is MapLoadResult.Loaded)
        val snapshot = controller.snapshot()
        assertNull("a load must not keep an old route", snapshot.currentPath)
        assertNull(snapshot.currentGoal)
        assertNull(snapshot.lastPlanFailure)
        assertEquals(NAV_TEST_WIDTH, snapshot.grid.width)
        assertEquals((loaded as MapLoadResult.Loaded).header.mapId, snapshot.mapId)
        assertTrue(snapshot.homeRecorded)
    }
}
