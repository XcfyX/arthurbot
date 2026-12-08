package dev.mibot.core

import dev.mibot.core.behavior.RobotRuntime
import dev.mibot.core.body.BodyService
import dev.mibot.core.body.MockBodyService
import dev.mibot.core.brain.BrainProvider
import dev.mibot.core.brain.BrainRequest
import dev.mibot.core.brain.BrainResult
import dev.mibot.core.brain.BrainRouter
import dev.mibot.core.brain.ProductBrainContract
import dev.mibot.core.brain.ProductBrainProvider
import dev.mibot.core.control.ControlStatus
import dev.mibot.core.control.RobotAction
import dev.mibot.core.skills.GazeOutcome
import dev.mibot.core.skills.GazeService
import dev.mibot.core.state.*
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.*
import java.io.File
import kotlin.test.*

/**
 * G-Brain Step 4：RobotRuntime 的云台接线。
 *
 *  - `RobotAction.HeadMove` 从"没有控制器"的硬拒改成云台偏航技能，走 `SkillExecutor` + `GazeService`，
 *    仍受同一个 request lock / epoch 约束；俯仰非 0 直接判 INVALID（本机没有俯仰轴）。
 *  - `stop()` / 动作失败兜底同步 `gaze.stop()`：底盘停了云台不能还在转（防假绿 E 的 STOP 联锁）。
 *  - canonical 提供者给的、C4 词表里没有的技能（云台/观测/语音…）现在走**同一条**规范管线，
 *    任务轴上有 stepId/stepTotal，也有 ACCEPTED/EXECUTING/终态生命周期。
 */
@OptIn(ExperimentalCoroutinesApi::class)
class GimbalRuntimeTest {

    private class SpyGaze : GazeService {
        val looks = mutableListOf<Double>()
        var stops = 0
        var available = true
        override fun available() = available
        override fun yawLimitsDeg(): ClosedFloatingPointRange<Double>? = -90.0..90.0
        override suspend fun lookAtDeg(yawDeg: Double): GazeOutcome {
            looks += yawDeg
            return GazeOutcome.Accepted("sent $yawDeg")
        }
        override fun stop() { stops++ }
    }

    private class CountingBody(private val target: BodyService) : BodyService by target {
        var rotates = 0
        override suspend fun rotate(angleRad: Double): ActionResult { rotates++; return target.rotate(angleRad) }
    }

    private fun contract(): ProductBrainContract {
        fun read(name: String) = File("../app/src/main/assets/brain/$name").readText(Charsets.UTF_8)
        return ProductBrainContract(read("MIBOT_PRODUCT_SYSTEM_PROMPT_V13.md"), read("SKILL_SET_FROZEN_V13.json"),
            read("mibot_canonical_v13.gbnf"))
    }

    private fun TestScope.robot(
        gaze: GazeService = SpyGaze(),
        provider: BrainProvider = TextPlanBrain(),
        body: BodyService? = null,
    ): RobotRuntime {
        val clock = { testScheduler.currentTime }
        val installed = body ?: CountingBody(MockBodyService(monotonicMs = clock, isSimulated = true))
        val world = WorldStateStore(WorldState(system = SystemInfo(SystemState.READY), body = BodyInfo(bodyConnected = true)))
        return RobotRuntime(backgroundScope, world, installed, router = BrainRouter(provider, timeoutMs = 1_000),
            voice = dev.mibot.core.voice.SilentSpeechOutput(), gaze = gaze, monotonicMs = clock)
            .also { it.start(); runCurrent() }
    }

    // ------------------------------------------------------------------ HeadMove

    @Test fun headMoveIsADispatchedGimbalYawAndNeverATurnOfTheChassis() = runTest {
        val gaze = SpyGaze()
        val body = CountingBody(MockBodyService(monotonicMs = { testScheduler.currentTime }, isSimulated = true))
        val runtime = robot(gaze, body = body)
        try {
            val result = runtime.actions.dispatch(RobotAction.HeadMove(Math.toRadians(35.0), 0.0))
            assertEquals(ControlStatus.SUCCESS, result.status, result.detail)
            assertEquals(listOf(35.0), gaze.looks, "the gimbal receives absolute degrees (positive = left)")
            assertEquals(0, body.rotates, "a head move must never rotate the chassis")
            assertTrue(runtime.journal.events.value.any { it.event == "SkillStarted" && it.state == "gimbal_look_at" },
                runtime.journal.events.value.map { "${it.event}=${it.state}" }.toString())
        } finally { runtime.close() }
    }

    @Test fun headMoveWithATiltIsRefusedBecauseThisGimbalHasNoPitchAxis() = runTest {
        val gaze = SpyGaze()
        val runtime = robot(gaze)
        try {
            val result = runtime.actions.dispatch(RobotAction.HeadMove(0.1, 0.2))
            assertEquals(ControlStatus.INVALID, result.status, result.detail)
            assertTrue(result.detail.contains("GIMBAL_NO_PITCH_AXIS"), result.detail)
            assertTrue(gaze.looks.isEmpty(), "nothing may be dispatched for an unsupported axis")
        } finally { runtime.close() }
    }

    @Test fun aGimbalRefusalIsReportedNotFakedAsSuccess() = runTest {
        val refused = object : GazeService {
            override fun available() = true
            override fun yawLimitsDeg() = -90.0..90.0
            override suspend fun lookAtDeg(yawDeg: Double) = GazeOutcome.Refused("超出软限位")
        }
        val runtime = robot(refused)
        try {
            val result = runtime.actions.dispatch(RobotAction.HeadMove(0.5, 0.0))
            assertEquals(ControlStatus.REJECTED, result.status)
            assertEquals("超出软限位", result.detail)
        } finally { runtime.close() }
    }

    // ------------------------------------------------------------------ STOP 联锁

    @Test fun stopBreaksTheGimbalTooNotJustTheChassis() = runTest {
        val gaze = SpyGaze()
        val runtime = robot(gaze)
        try {
            runtime.stop(reason = "UserStop")
            assertEquals(1, gaze.stops, "STOP must reach the gimbal: the chassis stopping is not enough")
            runtime.stop(emergency = true)
            assertEquals(2, gaze.stops, "an emergency stop reaches the gimbal the same way")
        } finally { runtime.close() }
    }

    @Test fun aStoppedRuntimeRefusesTheNextGimbalMotion() = runTest {
        val gaze = SpyGaze()
        val runtime = robot(gaze)
        try {
            runtime.stop(reason = "UserStop")
            val blocked = runtime.actions.dispatch(RobotAction.HeadMove(0.0, 0.0))
            assertEquals(ControlStatus.REJECTED, blocked.status, blocked.detail)
            assertTrue(blocked.detail.contains("MOTION_STOP_LATCHED"), blocked.detail)
            assertTrue(gaze.looks.isEmpty(), "a latched STOP must keep the gimbal still")
        } finally { runtime.close() }
    }

    // ------------------------------------------------------------------ canonical v1.3 管线

    @Test fun aCanonicalGimbalAnswerRunsOnTheSamePipelineWithTaskAxisAndLifecycle() = runTest {
        val gaze = SpyGaze()
        val raw = """{"mode":"act","action":{"skill":"gimbal_look_at","args":{"yaw_deg":30}}}"""
        val runtime = robot(gaze, provider = ProductBrainProvider(contract(), { raw }))
        try {
            runtime.submit("看看左边三十度")!!.join(); runCurrent()
            assertEquals(1, gaze.looks.size, "the canonical answer reached the gimbal channel")
            assertEquals(30.0, gaze.looks.single(), 1e-6, "absolute degrees, positive = left")
            assertEquals(0.0, runtime.world.value.body.pose.headingRad, "and never turned the chassis")
            val events = runtime.journal.events.value
            assertTrue(events.any { it.event == "CanonicalLifecycle" && it.state?.endsWith(":ACCEPTED") == true },
                "the canonical pipeline publishes the accepted phase")
            assertTrue(events.any { it.event == "CanonicalLifecycle" && it.state?.endsWith(":COMPLETED") == true },
                "and its terminal phase")
            assertEquals(1, runtime.world.value.task.stepTotal, "the step is accounted on the task axis")
            assertEquals(1, runtime.world.value.task.stepIndex)
            assertEquals(ActionResult.SUCCESS, runtime.world.value.task.lastActionResult)
            assertEquals(TaskPhase.COMPLETED, runtime.world.value.task.phase)
        } finally { runtime.close() }
    }

    @Test fun aCanonicalAnswerNamingARetiredSkillExecutesNothing() = runTest {
        val gaze = SpyGaze()
        val raw = """{"mode":"act","action":{"skill":"look_direction","args":{"direction":"left"}}}"""
        val runtime = robot(gaze, provider = ProductBrainProvider(contract(), { raw }))
        try {
            runtime.submit("看看左边")!!.join(); runCurrent()
            assertTrue(gaze.looks.isEmpty(), "a retired skill is not executable")
            assertEquals(0.0, runtime.world.value.body.pose.headingRad)
            // 载荷不可用：走既有的"模型不可用"失败闭合，任务轴写 BLOCKED，不产生动作。
            assertEquals(ActionResult.BLOCKED, runtime.world.value.task.lastActionResult)
            assertEquals(BrainStatus.UNAVAILABLE, runtime.world.value.brain.status)
        } finally { runtime.close() }
    }

    @Test fun anObservationAnswerThatIsNotWiredReportsUnavailableInsteadOfInventingAScene() = runTest {
        val raw = """{"mode":"act","action":{"skill":"observe_scene","args":{}}}"""
        val runtime = robot(provider = ProductBrainProvider(contract(), { raw }))
        try {
            runtime.submit("看看现在什么情况")!!.join(); runCurrent()
            // 没有注入 SceneObserver：技能如实报 UNAVAILABLE，任务轴上是 BLOCKED（不是 SUCCESS）。
            assertEquals(ActionResult.BLOCKED, runtime.world.value.task.lastActionResult)
            val feedback = runtime.world.value.task.detail.orEmpty()
            assertTrue(feedback.contains("未接线"), feedback)
        } finally { runtime.close() }
    }
}
