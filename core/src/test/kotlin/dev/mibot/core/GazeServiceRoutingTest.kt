package dev.mibot.core

import dev.mibot.core.body.BodyService
import dev.mibot.core.events.EventJournal
import dev.mibot.core.skills.*
import dev.mibot.core.state.*
import dev.mibot.core.voice.SilentSpeechOutput
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import kotlin.math.PI
import kotlin.test.*

/**
 * 云台接入大脑技能后的路由：`look_direction` 优先云台，`search` / `inspect` 先小扫一圈。
 *
 * 全部用 [GazeService] 的假实现验证，不接 BLE、不接相机：
 * - 云台可用且受理 → 底盘零动作；
 * - 云台到达软限位（返回 false）、抛异常、未连接 → 无感回退原底盘旋转，技能链不抛；
 * - 观察类技能先扫一次，扫失败也不阻断技能本身。
 */
class GazeServiceRoutingTest {

    private class CountingBody : BodyService {
        private val backing = MutableStateFlow(BodyInfo(bodyConnected = true))
        override val state = backing
        override val isSimulated = true
        var rotates = 0
        var moves = 0
        override suspend fun connect() {}
        override fun disconnect() {}
        override fun stop() {}
        override fun emergencyStop() {}
        override suspend fun move(distanceM: Double, speedMps: Double): ActionResult { moves++; return ActionResult.SUCCESS }
        override suspend fun rotate(angleRad: Double): ActionResult { rotates++; return ActionResult.SUCCESS }
    }

    private class FakeGaze(private val onLook: (Double) -> Boolean = { true }) : GazeService {
        var available = true
        var lookCalls = 0
        var sweepCalls = 0
        var lastAngle: Double? = null
        var yaw: Double? = 0.0
        var throwOnLook = false
        var sweepResult = true

        override fun available(): Boolean = available
        override fun estimatedYawDeg(): Double? = yaw
        override suspend fun look(angleRad: Double): Boolean {
            lookCalls++
            lastAngle = angleRad
            if (throwOnLook) error("BLE 链路已断开")
            return onLook(angleRad)
        }
        override suspend fun sweep(): Boolean { sweepCalls++; return sweepResult }
    }

    private fun world() = WorldStateStore(WorldState(system = SystemInfo(SystemState.READY),
        body = BodyInfo(bodyConnected = true)))
    private fun executor(w: WorldStateStore, body: BodyService, gaze: GazeService) =
        SkillExecutor(w, body, SilentSpeechOutput(), EventJournal(), { 0L }, gaze)
    /** The caller's guard context for these scenarios: epoch 0, fixed 15 s budget from t=0. */
    private fun guard() = SkillGuard { SkillGuardContext(0, 0, 15_000) }

    @Test
    fun `look_direction goes to the gimbal and never rotates the chassis`() = runTest {
        val gaze = FakeGaze()
        val body = CountingBody()
        val angle = 0.785 // 45°
        val result = executor(world(), body, gaze).execute(Skill.LookDirection(angle), guard())
        assertEquals(ActionResult.SUCCESS, result.result)
        assertEquals(1, gaze.lookCalls)
        assertEquals(angle, gaze.lastAngle)
        assertEquals(0, body.rotates, "云台受理时底盘必须一只轮子都不动")
        assertTrue(result.detail.contains("云台"))
    }

    @Test
    fun `a soft-limit refusal degrades to the original chassis rotate`() = runTest {
        val gaze = FakeGaze { false } // 模拟已到软限位：云台不受理
        val body = CountingBody()
        val result = executor(world(), body, gaze).execute(Skill.LookDirection(-0.5), guard())
        assertEquals(ActionResult.SUCCESS, result.result)
        assertEquals(1, body.rotates)
        assertEquals(1, gaze.lookCalls)
    }

    @Test
    fun `a broken gimbal link never throws and never blocks the skill chain`() = runTest {
        val gaze = FakeGaze().apply { throwOnLook = true }
        val body = CountingBody()
        val result = executor(world(), body, gaze).execute(Skill.LookDirection(PI / 2), guard())
        assertEquals(ActionResult.SUCCESS, result.result)
        assertEquals(1, body.rotates, "异常必须被吞掉并回退底盘")
    }

    @Test
    fun `a disconnected gimbal is simply not chosen`() = runTest {
        val gaze = FakeGaze().apply { available = false }
        val body = CountingBody()
        val result = executor(world(), body, gaze).execute(Skill.LookDirection(PI / 2), guard())
        assertEquals(ActionResult.SUCCESS, result.result)
        assertEquals(0, gaze.lookCalls)
        assertEquals(1, body.rotates)
    }

    @Test
    fun `the chain keeps working when the gimbal disappears between looks`() = runTest {
        val gaze = FakeGaze()
        val body = CountingBody()
        val executor = executor(world(), body, gaze)
        executor.execute(Skill.LookDirection(0.4), guard())
        gaze.available = false // 假装动作中途断链
        executor.execute(Skill.LookDirection(0.4), guard())
        assertEquals(1, gaze.lookCalls)
        assertEquals(1, body.rotates)
    }

    @Test
    fun `search takes one small sweep before the chassis navigates`() = runTest {
        val gaze = FakeGaze()
        val body = CountingBody()
        val result = executor(world(), body, gaze).execute(Skill.Search("person-1"), guard())
        assertEquals(1, gaze.sweepCalls)
        assertNotNull(result, "search 必须有结果而不是抛异常")
    }

    @Test
    fun `a failed sweep never stops the observation skill`() = runTest {
        val gaze = FakeGaze().apply { sweepResult = false }
        val body = CountingBody()
        val result = executor(world(), body, gaze).execute(Skill.Inspect, guard())
        assertEquals(1, gaze.sweepCalls)
        assertEquals(ActionResult.UNAVAILABLE, result.result, "没有相机时仍如实报 UNAVAILABLE")
    }

    @Test
    fun `a latched stop refuses the inspect gimbal sweep while observation stays readable`() = runTest {
        val gaze = FakeGaze()
        val body = CountingBody()
        val w = WorldStateStore(WorldState(
            system = SystemInfo(SystemState.READY),
            body = BodyInfo(bodyConnected = true),
            safety = SafetyInfo(motionStopLatch = true),
        ))
        val result = executor(w, body, gaze).execute(Skill.Inspect, guard())
        assertEquals(0, gaze.sweepCalls, "STOP 锁存时云台不许再动")
        assertEquals(ActionResult.UNAVAILABLE, result.result, "纯观测仍可执行，只是没有云台动作/没有相机事实")
    }

    @Test
    fun `emergency and fault states refuse the inspect gimbal sweep too`() = runTest {
        for (state in listOf(SystemState.EMERGENCY, SystemState.FAULT)) {
            val gaze = FakeGaze()
            val body = CountingBody()
            val w = WorldStateStore(WorldState(
                system = SystemInfo(state),
                body = BodyInfo(bodyConnected = true),
            ))
            val result = executor(w, body, gaze).execute(Skill.Inspect, guard())
            assertEquals(0, gaze.sweepCalls, "$state 下云台不许动")
            assertEquals(ActionResult.UNAVAILABLE, result.result, state.name)
        }
    }

    @Test
    fun `inspect without a caller guard may observe but never sweep the gimbal`() = runTest {
        val gaze = FakeGaze()
        val body = CountingBody()
        val result = executor(world(), body, gaze).execute(Skill.Inspect)
        assertEquals(0, gaze.sweepCalls, "没有调用方 guard 上下文就没有云台运动授权")
        assertEquals(ActionResult.UNAVAILABLE, result.result)
    }

    @Test
    fun `without a gimbal the path is exactly the old chassis behaviour`() = runTest {
        val body = CountingBody()
        val result = executor(world(), body, NoGazeService).execute(Skill.LookDirection(0.3), guard())
        assertEquals(ActionResult.SUCCESS, result.result)
        assertEquals(1, body.rotates)
    }
}
