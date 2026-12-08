package dev.mibot.core.autonomy

import com.google.gson.JsonParser
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * ③ 感知快照注入完整：BRAIN-CTX/1、4 KB 上限、未知字段是 null 而不是 0、
 * NaN 雷达值不变成 0、超限裁剪顺序正确且 armed/stopLatched/电压永不裁掉。
 * 只检查提示词里的快照 JSON，不接模型/网络。
 */
class LlmPromptSnapshotTest {

    private val config = LlmPlannerConfig()

    private fun requestJson(
        snapshot: VehicleEnvironmentSnapshot,
        config: LlmPlannerConfig = this.config,
    ): String {
        val request = PlanPrompts.build(snapshot, LoopHistory(), ActionToolRegistry.default, config)
        val json = request.userPrompt
            .substringAfter("环境快照（BRAIN-CTX/1 最小 JSON）：\n")
            .substringBefore("\n最近动作：")
        JsonParser.parseString(json) // 必须是合法 JSON
        return json
    }

    private fun bytes(json: String): Int = json.toByteArray(Charsets.UTF_8).size

    @Test
    fun `完整字段注入 包含底盘 armed stopLatched 电压与链路`() {
        val snapshot = VehicleEnvironmentSnapshot(
            capturedAtMs = 1_000L,
            chassis = ChassisSnapshot(
                connected = true, motionState = "IDLE", armed = true, stopLatched = false,
                pose = PoseSnapshot(1.0, 2.0, 0.5, "test"),
                speedMps = 0.1, obstacleBlocked = false, runtimeState = "READY", meanWheelRpm = 12.0,
            ),
            battery = BatterySnapshot(robotPercent = 80, voltageV = 11.7, socPercent = 75.0, socValid = true),
            link = LinkSnapshot("BLE", true, 20L, true, false),
        )
        val json = requestJson(snapshot)
        assertTrue(json.contains("\"v\":\"BRAIN-CTX/1\""), json)
        assertTrue(json.contains("\"armed\":true"), json)
        assertTrue(json.contains("\"stopLatched\":false"), json)
        assertTrue(json.contains("\"voltageV\":11.7"), json)
        assertTrue(json.contains("\"transport\":\"BLE\""), json)
        assertTrue(json.contains("\"wheelRpm\":12"), json)
        assertTrue(json.contains("\"truncated\":false"), json)
    }

    @Test
    fun `拿不到的字段是 null 而不是 0`() {
        val json = requestJson(VehicleEnvironmentSnapshot(capturedAtMs = 0L))
        assertTrue(json.contains("\"armed\":null"), json)
        assertTrue(json.contains("\"stopLatched\":null"), json)
        assertTrue(json.contains("\"voltageV\":null"), json)
        assertTrue(json.contains("\"wheelRpm\":null"), json)
        assertTrue(json.contains("\"observedPct\":null"), json)
        assertTrue(json.contains("\"unknown\":["), json)
        assertTrue(json.contains("chassis.armed"), json)
        assertFalse(json.contains("\"armed\":0"), "未知不能写成 0")
        assertFalse(json.contains("\"voltageV\":0"), "未知不能写成 0")
    }

    @Test
    fun `NaN 雷达值写成 null 绝不变成 0`() {
        val snapshot = VehicleEnvironmentSnapshot(
            capturedAtMs = 2L,
            lidar = LidarSnapshot(frontM = Double.NaN, nearestM = Double.NaN, leftM = 1.25),
        )
        val json = requestJson(snapshot)
        assertTrue(json.contains("\"frontM\":null"), json)
        assertTrue(json.contains("\"nearestM\":null"), json)
        assertTrue(json.contains("\"leftM\":1.25"), json)
        assertFalse(json.contains("\"frontM\":0"), "NaN 回波不是 0 距离，也不是 FREE")
        assertFalse(json.contains("\"nearestM\":0"), "NaN 回波不是 0 距离")
    }

    @Test
    fun `收紧到 1KB 时按固定顺序裁掉可选块 安全字段仍在`() {
        val big = VehicleEnvironmentSnapshot(
            capturedAtMs = 7L,
            chassis = ChassisSnapshot(
                connected = true, motionState = "MOVING", armed = true, stopLatched = false,
                pose = PoseSnapshot(0.1, 0.2, 0.3, "test"),
            ),
            battery = BatterySnapshot(robotPercent = 55, voltageV = 11.9, socPercent = 50.0, socValid = true),
            vision = VisionSnapshot(
                cameraRunning = true,
                objects = List(40) { "object_$it" },
                landmarks = List(20) { DetectedLandmark("person", "人$it", 1.0 + it, 2.0) },
                lastVlmDescription = "描述".repeat(100),
            ),
            task = TaskSnapshot("EXPLORE", "RUNNING", 0.3, "探索", true),
            memory = MemorySnapshot("很长的对话摘要".repeat(50), List(40) { "事件 $it" }),
        )
        val json = requestJson(big, LlmPlannerConfig(maxSnapshotBytes = VehicleEnvironmentSnapshot.MIN_JSON_BYTES))
        assertTrue(bytes(json) <= VehicleEnvironmentSnapshot.MIN_JSON_BYTES, "体积 ${bytes(json)}")
        assertTrue(json.contains("\"truncated\":true"), json)
        // 裁剪顺序：先丢 vision/task/memory 这些可选块（MINIMAL 形态）
        assertFalse(json.contains("\"vision\":{"), "可选块 vision 应先被裁掉")
        assertFalse(json.contains("\"task\":{"), "可选块 task 应先被裁掉")
        // 安全字段永不裁掉
        assertTrue(json.contains("\"armed\":true"), json)
        assertTrue(json.contains("\"stopLatched\":false"), json)
        assertTrue(json.contains("\"voltageV\":11.9"), json)
        assertTrue(json.contains("\"pose\":{\"x\":0.1"), json)
    }

    @Test
    fun `默认 4KB 上限下大快照仍不超限且保留安全字段`() {
        val big = VehicleEnvironmentSnapshot(
            capturedAtMs = 9L,
            chassis = ChassisSnapshot(
                connected = true, motionState = "MOVING", armed = true, stopLatched = false,
                pose = PoseSnapshot(1.234, -5.678, 2.5, "lidar-odom"),
                speedMps = 0.12, obstacleBlocked = false, runtimeState = "READY", meanWheelRpm = 41.5,
            ),
            battery = BatterySnapshot(robotPercent = 71, voltageV = 11.85, socPercent = 68.0, socValid = true),
            link = LinkSnapshot("BLE", true, 45L, true, false),
            vision = VisionSnapshot(objects = List(40) { "chair_$it" }, lastVlmDescription = "房间很乱".repeat(50)),
            task = TaskSnapshot("EXPLORE", "RUNNING", 0.4, "探索客厅并回到起点", true),
            memory = MemorySnapshot("摘要".repeat(200), List(40) { "事件 $it" }),
        )
        val json = requestJson(big)
        assertTrue(bytes(json) <= VEHICLE_SNAPSHOT_MAX_BYTES, "体积 ${bytes(json)} 超过 4 KB")
        assertTrue(json.contains("\"armed\":true"), json)
        assertTrue(json.contains("\"stopLatched\":false"), json)
        assertTrue(json.contains("\"voltageV\":11.85"), json)
    }

    @Test
    fun `快照注入带工具白名单与结构化输出约束`() {
        val request = PlanPrompts.build(
            VehicleEnvironmentSnapshot(capturedAtMs = 0L),
            LoopHistory(),
            ActionToolRegistry.default,
            config,
        )
        assertTrue(request.userPrompt.contains("\"v\":\"BRAIN-CTX/1\""))
        assertTrue(request.grammar.contains("root"))
        assertTrue(request.jsonSchema.contains("MiBotPlanProposal"))
        assertTrue("flash_firmware" !in request.toolNames)
        assertTrue("arm_motion" !in request.toolNames)
        assertEquals(config.maxResponseChars, request.maxResponseChars)
    }
}
