package dev.mibot.core.autonomy

import dev.mibot.core.navigation.facade.NavigationSnapshot
import dev.mibot.core.navigation.facade.NavigationStatus
import dev.mibot.core.navigation.mapping.LidarSweep
import dev.mibot.core.state.BodyInfo
import dev.mibot.core.state.BodyState
import dev.mibot.core.state.PhoneInfo
import dev.mibot.core.state.Pose
import dev.mibot.core.state.SafetyInfo
import dev.mibot.core.state.SystemInfo
import dev.mibot.core.state.SystemState
import dev.mibot.core.state.WorldState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.assertFailsWith

/**
 * 纯 JVM 单测：快照字段完整性、unknown 语义、体积上限与裁剪顺序。
 * 不接设备、不接 Android。
 */
class VehicleEnvironmentSnapshotTest {

    private fun sweep(
        ranges: DoubleArray,
        fresh: Boolean = true,
        health: String = "OK",
        epoch: Long = 7L,
    ) = LidarSweep(
        sweepAtMs = 100L, receivedAtMs = 120L, boot = 3L, originId = 1L,
        session = 1L, epoch = epoch, health = health, fresh = fresh, enabled = true,
        coveragePct = 90, ageMs = 20L, revolutions = 5L, rangesM = ranges,
    )

    /** 90 格全 NaN 的合法「无回波」圈。 */
    private fun emptyRanges() = DoubleArray(90) { Double.NaN }

    /** 按 bearing 放一个回波：bin i 的 bearing = 2 + 4i。 */
    private fun putAtBearing(ranges: DoubleArray, bearingDeg: Double, rangeM: Double) {
        val bin = ((bearingDeg - 2.0) / 4.0).toInt().coerceIn(0, 89)
        ranges[bin] = rangeM
    }

    private fun emptySnapshot(atMs: Long = 1_000L) = VehicleEnvironmentSnapshot(capturedAtMs = atMs)

    @Test
    fun `未知字段默认全部 null 且列进 unknownFields`() {
        val snapshot = emptySnapshot()
        assertNull(snapshot.chassis.armed)
        assertNull(snapshot.chassis.pose)
        assertNull(snapshot.lidar.frontM)
        assertNull(snapshot.battery.voltageV)
        assertNull(snapshot.link.transport)
        val unknown = snapshot.unknownFields()
        assertTrue("chassis.armed" in unknown)
        assertTrue("chassis.pose" in unknown)
        assertTrue("lidar.health" in unknown)
        assertTrue("battery.voltageV" in unknown)
        assertTrue("link.transport" in unknown)
        assertTrue("memory" in unknown)
        // Stability has to be measured across two independently built snapshots: calling the accessor twice
        // on the same instance would pass even if it returned a fresh, differently-ordered list each time.
        assertEquals(emptySnapshot().unknownFields(), unknown, "unknownFields 必须稳定")
    }

    @Test
    fun `已知为零与未知可以区分`() {
        val snapshot = VehicleEnvironmentSnapshot(
            capturedAtMs = 10L,
            chassis = ChassisSnapshot(armed = false, stopLatched = false),
            battery = BatterySnapshot(socPercent = 0.0, socValid = true),
        )
        assertFalse("chassis.armed" in snapshot.unknownFields())
        assertFalse("chassis.stopLatched" in snapshot.unknownFields())
        assertFalse("battery.socPercent" in snapshot.unknownFields())
        val json = snapshot.toMinimalJson()
        assertTrue(json.contains("\"armed\":false"), json)
        assertTrue(json.contains("\"socPct\":0"), json)
    }

    @Test
    fun `雷达不到四象限最小值且缺失回波不算 0 距离`() {
        val ranges = emptyRanges()
        putAtBearing(ranges, 90.0, 1.5)    // 左
        putAtBearing(ranges, 180.0, 0.8)   // 后
        val lidar = LidarSnapshot.fromSweep(sweep(ranges))
        assertEquals(1.5, lidar.leftM)
        assertEquals(0.8, lidar.rearM)
        assertNull(lidar.frontM, "前方没有回波必须是未知，不是 0")

        val full = emptyRanges()
        putAtBearing(full, 0.0, 2.0)
        putAtBearing(full, 270.0, 0.4)
        val lidar2 = LidarSnapshot.fromSweep(sweep(full))
        assertEquals(2.0, lidar2.frontM)
        assertEquals(0.4, lidar2.rightM)
        assertEquals(0.4, lidar2.nearestM, "nearest 取四象限中已知的最小值")
    }

    @Test
    fun `雷达摘要无 ranges 时只保留健康元数据`() {
        val summary = LidarSweep(
            sweepAtMs = 1L, receivedAtMs = 2L, boot = null, originId = null, session = 1L,
            epoch = 1L, health = "OK", fresh = true, enabled = true, coveragePct = 80,
            ageMs = 10L, revolutions = 2L, rangesM = null,
        )
        val lidar = LidarSnapshot.fromSweep(summary)
        assertTrue(lidar.fresh == true)
        assertEquals("OK", lidar.health)
        assertNull(lidar.frontM)
        assertNull(lidar.nearestM)
    }

    @Test
    fun `雷达环回跨越 0 度时前象限仍正确`() {
        val ranges = emptyRanges()
        putAtBearing(ranges, 358.0, 0.9)  // 车头附近（接近 0°）
        putAtBearing(ranges, 4.0, 1.1)
        val lidar = LidarSnapshot.fromSweep(sweep(ranges))
        assertEquals(0.9, lidar.frontM)
    }

    @Test
    fun `缺位姿时 map 与 chassis 的位姿都是 null`() {
        val world = WorldState(
            system = SystemInfo(SystemState.READY),
            body = BodyInfo(bodyConnected = true, pose = Pose(valid = false)),
        )
        val snapshot = VehicleEnvironmentSnapshot.fromWorld(world, nowMs = 100L)
        assertNull(snapshot.chassis.pose)
        assertNull(snapshot.map.pose)
        assertTrue(snapshot.chassis.connected == true)
    }

    @Test
    fun `真实位姿按来源填入且标记出处`() {
        val world = WorldState(
            body = BodyInfo(
                bodyConnected = true,
                motionState = BodyState.MOVING,
                pose = Pose(1.2, -0.4, 0.5, simulated = false, valid = true, source = "esp-odom"),
            ),
            phone = PhoneInfo(batteryPercent = 55, charging = true),
            safety = SafetyInfo(motionStopLatch = false),
        )
        val snapshot = VehicleEnvironmentSnapshot.fromWorld(
            world, nowMs = 200L, armed = false,
            power = dev.mibot.core.link.RobotPower(
                voltageV = 11.9, currentA = 0.4, powerW = 4.76, averageW = null, peakW = null,
                consumedMah = null, consumedWh = null, socPercent = 62.5, remainingWh = null,
                runtimeMin = null, currentValid = true, voltageValid = true, socValid = true,
                reason = null, standbyWh = null, runningWh = null,
            ),
        )
        val pose = assertNotNull(snapshot.chassis.pose)
        assertEquals(1.2, pose.xM)
        assertEquals("esp-odom", pose.source)
        assertEquals(BodyState.MOVING.name, snapshot.chassis.motionState)
        assertEquals(55, snapshot.battery.phonePercent)
        assertEquals(11.9, snapshot.battery.voltageV)
        assertEquals(62.5, snapshot.battery.socPercent)
        assertTrue(snapshot.battery.socValid == true)
        assertEquals(false, snapshot.chassis.armed)
        assertEquals(false, snapshot.chassis.stopLatched)
    }

    @Test
    fun `模拟体位姿不写进 chassis 位姿`() {
        // B2-19：simulated 位姿是模型算出来的数，不是测量；写进 chassis.pose 会被规划器当真。
        val world = WorldState(
            body = BodyInfo(
                bodyConnected = true,
                pose = Pose(4.0, 5.0, 1.0, simulated = true, valid = true, source = "sim"),
            ),
        )
        val snapshot = VehicleEnvironmentSnapshot.fromWorld(world, nowMs = 200L)
        assertNull(snapshot.chassis.pose)
        assertTrue("chassis.pose" in snapshot.unknownFields())
    }

    @Test
    fun `MINIMAL 级别也保留位姿出处`() {
        val snapshot = VehicleEnvironmentSnapshot(
            capturedAtMs = 1L,
            chassis = ChassisSnapshot(
                connected = true, motionState = "MOVING", armed = true, stopLatched = false,
                pose = PoseSnapshot(0.1, 0.2, 0.3, "lidar-odom"),
            ),
            vision = VisionSnapshot(objects = List(40) { "object_$it" }, lastVlmDescription = "长描述".repeat(60)),
            task = TaskSnapshot("EXPLORE", "RUNNING", 0.3, "探索", true),
            memory = MemorySnapshot("摘要".repeat(60), List(40) { "事件 $it" }),
        )
        val json = snapshot.toMinimalJson(maxBytes = VehicleEnvironmentSnapshot.MIN_JSON_BYTES)
        assertTrue(json.contains("\"truncated\":true"), json)
        assertTrue(json.contains("\"source\":\"lidar-odom\""), "位姿出处不得随裁剪被剥掉：$json")
    }

    @Test
    fun `没有 currentPath 时路点数是未知而不是 0`() {
        val nav = NavigationSnapshot(
            revision = 1L,
            status = NavigationStatus.IDLE,
            pose = null,
            poseAtMs = null,
            grid = grid(4, 3, 0.05, observed = 0.1),
            currentPath = null,
            currentGoal = null,
            lastPlanFailure = null,
            frontierTarget = null,
            frontierReason = null,
            blockage = null,
            recovery = dev.mibot.core.navigation.planning.RecoveryStatus(
                state = dev.mibot.core.navigation.planning.RecoveryState.CLEAR,
                action = dev.mibot.core.navigation.planning.RecoveryAction.NONE,
                replansAttempted = 0, blockedSinceMs = null, lastPath = null, reason = "",
            ),
            lastError = null,
            mapId = null,
            homeRecorded = false,
            frames = dev.mibot.core.navigation.facade.FrameCounters(),
        )
        val snapshot = VehicleEnvironmentSnapshot.fromWorld(WorldState(), nowMs = 10L, navigation = nav)
        assertNull(snapshot.map.pathWaypoints)
        assertTrue("map.pathWaypoints" in snapshot.unknownFields())
    }

    @Test
    fun `导航快照优先于机体位姿并带地图字段`() {
        val world = WorldState(
            body = BodyInfo(bodyConnected = true, pose = Pose(9.0, 9.0, 0.0, valid = true)),
        )
        val nav = NavigationSnapshot(
            revision = 3L,
            status = NavigationStatus.NAVIGATING,
            pose = dev.mibot.core.navigation.mapping.Pose2D(0.5, 0.25, 0.0),
            poseAtMs = 90L,
            grid = grid(60, 40, 0.05, observed = 0.42),
            currentPath = listOf(
                dev.mibot.core.navigation.planning.PlannedWaypoint(0.6, 0.3, 12, 6),
            ),
            currentGoal = dev.mibot.core.navigation.planning.WorldPoint(1.0, 1.0),
            lastPlanFailure = null,
            frontierTarget = null,
            frontierReason = null,
            blockage = null,
            recovery = dev.mibot.core.navigation.planning.RecoveryStatus(
                state = dev.mibot.core.navigation.planning.RecoveryState.CLEAR,
                action = dev.mibot.core.navigation.planning.RecoveryAction.NONE,
                replansAttempted = 0, blockedSinceMs = null, lastPath = null, reason = "",
            ),
            lastError = null,
            mapId = null,
            homeRecorded = true,
            frames = dev.mibot.core.navigation.facade.FrameCounters(),
        )
        val snapshot = VehicleEnvironmentSnapshot.fromWorld(world, nowMs = 120L, navigation = nav)
        assertEquals(0.5, assertNotNull(snapshot.chassis.pose).xM)
        assertEquals(60, snapshot.map.widthCells)
        assertEquals(40, snapshot.map.heightCells)
        assertEquals(42.0, snapshot.map.observedPct)
        assertEquals(1, snapshot.map.pathWaypoints)
        assertEquals(NavigationStatus.NAVIGATING.name, snapshot.map.status)
        assertEquals(true, snapshot.map.homeRecorded)
    }

    @Test
    fun `最小 JSON 不超过 4KB 且安全字段永不裁掉`() {
        val ranges = emptyRanges()
        for (i in 0 until 90) putAtBearing(ranges, 2.0 + 4.0 * i, 1.0 + i * 0.02)
        val big = VehicleEnvironmentSnapshot(
            capturedAtMs = 1_234_567L,
            chassis = ChassisSnapshot(
                connected = true, motionState = "MOVING", armed = true, stopLatched = false,
                pose = PoseSnapshot(1.234, -5.678, 2.5, "lidar-odom"),
                speedMps = 0.12, obstacleBlocked = false, runtimeState = "READY",
                meanWheelRpm = 41.5,
            ),
            lidar = LidarSnapshot.fromSweep(sweep(ranges)),
            map = MapSnapshot(
                status = "NAVIGATING", pose = PoseSnapshot(1.234, -5.678, 2.5, "lidar-odom"),
                widthCells = 512, heightCells = 512, resolutionM = 0.05, observedPct = 87.3,
                goal = PointSnapshot(3.0, 4.0), pathWaypoints = 120,
                frontierTarget = PointSnapshot(-2.0, 1.0), homeRecorded = true,
                planFailure = null, recovery = "CLEAR", blocked = false,
            ),
            gimbal = GimbalSnapshot(true, 12.0, -3.0, false, "AI", "person"),
            battery = BatterySnapshot(71, 40, true, 11.85, 68.0, true),
            link = LinkSnapshot("BLE", true, 45L, true, false),
            vision = VisionSnapshot(
                cameraRunning = true, cameraHealthy = true, personVisible = true,
                objects = List(40) { "chair_$it" },
                landmarks = List(20) { DetectedLandmark("person", "人$it", 1.0 + it, 2.0) },
                lastVlmDescription = "房间很乱到处都是椅子".repeat(20),
                lastVlmAtMs = 1_000L,
            ),
            task = TaskSnapshot("EXPLORE", "RUNNING", 0.4, "探索客厅并回到起点", true),
            memory = MemorySnapshot("用户要求去客厅", List(30) { "事件 $it" }),
        )
        val json = big.toMinimalJson()
        val bytes = json.toByteArray(Charsets.UTF_8).size
        assertTrue(bytes <= VEHICLE_SNAPSHOT_MAX_BYTES, "JSON 体积 $bytes 超过上限")
        // 安全字段必须保留
        assertTrue(json.contains("\"armed\":true"), json)
        assertTrue(json.contains("\"stopLatched\":false"), json)
        assertTrue(json.contains("\"pose\":{\"x\":1.234"), json)
        assertTrue(json.contains("\"voltageV\":11.85"), json)
        assertTrue(json.contains("\"transport\":\"BLE\""), json)
    }

    @Test
    fun `收紧上限时逐级裁剪并标 truncated 安全字段仍在`() {
        val snapshot = VehicleEnvironmentSnapshot(
            capturedAtMs = 7L,
            chassis = ChassisSnapshot(
                connected = true, motionState = "MOVING", armed = true, stopLatched = false,
                pose = PoseSnapshot(0.1, 0.2, 0.3, "test"),
            ),
            battery = BatterySnapshot(robotPercent = 55, voltageV = 11.9, socPercent = 50.0, socValid = true),
            vision = VisionSnapshot(objects = List(40) { "object_$it" }, lastVlmDescription = "描述".repeat(100)),
            task = TaskSnapshot("EXPLORE", "RUNNING", 0.3, "探索", true),
            memory = MemorySnapshot("很长的对话摘要".repeat(50), List(40) { "事件 $it" }),
        )
        val json = snapshot.toMinimalJson(maxBytes = 1_536)
        val bytes = json.toByteArray(Charsets.UTF_8).size
        assertTrue(bytes <= 1_536, "体积 $bytes 超过 1536")
        assertTrue(json.contains("\"truncated\":true"), "裁剪后必须标 truncated")
        assertTrue(json.contains("\"armed\":true"), json)
        assertTrue(json.contains("\"voltageV\":11.9"), json)
    }

    @Test
    fun `宽松上限下按实际内容输出且不标 truncated`() {
        val snapshot = VehicleEnvironmentSnapshot(
            capturedAtMs = 10L,
            chassis = ChassisSnapshot(armed = false, stopLatched = false),
        )
        val json = snapshot.toMinimalJson(maxBytes = 8_192)
        assertTrue(json.contains("\"truncated\":false"), json)
    }

    @Test
    fun `maxBytes 低于下界直接抛错`() {
        val snapshot = emptySnapshot()
        assertFailsWith<IllegalArgumentException> { snapshot.toMinimalJson(maxBytes = 256) }
    }

    @Test
    fun `裁剪到 1KB 时仍是合法 JSON 且包含 unknown 列表`() {
        val snapshot = VehicleEnvironmentSnapshot(
            capturedAtMs = 5L,
            vision = VisionSnapshot(objects = List(50) { "obj$it" }),
        )
        val json = snapshot.toMinimalJson(maxBytes = VehicleEnvironmentSnapshot.MIN_JSON_BYTES)
        assertTrue(json.startsWith("{\"v\":\"BRAIN-CTX/1\""), json)
        assertTrue(json.endsWith("}"), json)
        assertTrue(json.contains("\"unknown\":["), json)
        assertTrue(json.toByteArray(Charsets.UTF_8).size <= VehicleEnvironmentSnapshot.MIN_JSON_BYTES)
    }

    @Test
    fun `链路过期判据用消息年龄而不是连接状态`() {
        val fresh = LinkSnapshot.from(LinkObservation("BLE", true, 100L, 0, true))
        assertEquals(false, fresh.stale)
        val stale = LinkSnapshot.from(LinkObservation("BLE", true, 5_000L, 3, false))
        assertEquals(true, stale.stale)
        val unknownAge = LinkSnapshot.from(LinkObservation("BLE", true, null, null, null))
        assertNull(unknownAge.stale)
        assertNull(unknownAge.lastMessageAgeMs)
    }

    @Test
    fun `负时间戳直接拒绝构造`() {
        assertFailsWith<IllegalArgumentException> { VehicleEnvironmentSnapshot(capturedAtMs = -1L) }
    }

    private fun grid(width: Int, height: Int, res: Double, observed: Double) =
        dev.mibot.core.navigation.facade.GridSnapshot(
            width, height, res, 0.0, 0.0, observed, 1L,
            ByteArray(width * height) { -1 },
        )
}
