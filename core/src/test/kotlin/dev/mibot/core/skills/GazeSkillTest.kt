package dev.mibot.core.skills

import dev.mibot.core.body.BodyService
import dev.mibot.core.body.MockBodyService
import dev.mibot.core.state.*
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlin.test.*

/**
 * canonical v1.3 云台/观测技能的执行面（G-Brain Step 3），全部用 Fake 通道，不接设备。
 *
 * 三条被钉死的性质：
 *  1. 云台技能**只**调用 GazeService，绝不退化成底盘旋转（防假绿 E：无静默降级）；
 *  2. 三态结果（受理 / 拒绝 / 不可用）分别落到 SUCCESS / BLOCKED / UNAVAILABLE，绝不把"没接线"写成成功；
 *  3. 闸门：云台运动要过 STOP 锁存、前台与系统状态，但**不**要求底盘连接或 MockBody —— 它是独立自由度。
 */
class GazeSkillTest {

    // ------------------------------------------------------------------ fakes

    private class FakeGaze(
        var available: Boolean = true,
        var limits: ClosedFloatingPointRange<Double>? = -90.0..90.0,
        var next: GazeOutcome = GazeOutcome.Accepted("ok"),
    ) : GazeService {
        val looks = mutableListOf<Double>()
        val labels = mutableListOf<String>()
        var scans = 0
        var recenters = 0
        var stops = 0
        override fun available() = available
        override fun yawLimitsDeg() = limits
        override suspend fun lookAtDeg(yawDeg: Double): GazeOutcome { looks += yawDeg; return next }
        override suspend fun scan(): GazeOutcome { scans++; return next }
        override suspend fun track(label: String): GazeOutcome { labels += label; return next }
        override suspend fun recenter(): GazeOutcome { recenters++; return next }
        override fun stop() { stops++ }
    }

    private class CountingBody(private val target: BodyService) : BodyService by target {
        var rotates = 0
        var moves = 0
        override suspend fun rotate(angleRad: Double): ActionResult { rotates++; return target.rotate(angleRad) }
        override suspend fun move(distanceM: Double, speedMps: Double): ActionResult { moves++; return target.move(distanceM, speedMps) }
    }

    private fun world(vararg update: (WorldState) -> WorldState) =
        WorldStateStore(update.fold(WorldState(system = SystemInfo(SystemState.READY), body = BodyInfo(bodyConnected = true))) { w, f -> f(w) })

    private fun executor(gaze: GazeService, store: WorldStateStore, body: BodyService = MockBodyService(isSimulated = true)) =
        SkillExecutor(store, body, dev.mibot.core.voice.SilentSpeechOutput(), dev.mibot.core.events.EventJournal(), { 1_000L }, gaze)

    private fun guard(epoch: Long = 0) = SkillGuard {
        SkillGuardContext(epoch, epoch, 1_000L + 15_000L)
    }

    // ------------------------------------------------------------------ 云台四件

    @Test fun gimbalLookSendsAbsoluteDegreesAndNeverRotatesTheChassis() = kotlinx.coroutines.runBlocking {
        val gaze = FakeGaze()
        val body = CountingBody(MockBodyService(isSimulated = true))
        val store = world()
        val result = executor(gaze, store, body).execute(Skill.GimbalLook(Math.toRadians(45.0)), guard())
        assertEquals(ActionResult.SUCCESS, result.result)
        assertEquals(listOf(45.0), gaze.looks, "lookAtDeg takes degrees, positive = left")
        assertEquals(0, body.rotates, "a gimbal move must never rotate the chassis")
        assertTrue(result.detail.contains("云台"))
    }

    @Test fun gimbalRecenterAndTrackAndScanReachTheGazeChannel() = kotlinx.coroutines.runBlocking {
        val gaze = FakeGaze()
        val store = world({ it.copy(perception = it.perception.copy(cameraRunning = true, cameraHealthy = true, lastFrameAtMs = 900L)) })
        val exec = executor(gaze, store)
        assertEquals(ActionResult.SUCCESS, exec.execute(Skill.GimbalRecenter, guard()).result)
        assertEquals(ActionResult.SUCCESS, exec.execute(Skill.GimbalTrack("cat"), guard()).result)
        assertEquals(ActionResult.SUCCESS, exec.execute(Skill.GimbalScan, guard()).result)
        assertEquals(1, gaze.recenters); assertEquals(listOf("cat"), gaze.labels); assertEquals(1, gaze.scans)
    }

    @Test fun gimbalTrackNeedsAFreshVisualFrame() = kotlinx.coroutines.runBlocking {
        val gaze = FakeGaze()
        // 帧在 100ms 时拍到，执行时已经 10s 后 → 过期（与 Runtime 同一条 2.2s 口径）。
        val stale = world({ it.copy(perception = it.perception.copy(cameraRunning = true, cameraHealthy = true, lastFrameAtMs = 100L)) })
        val exec = SkillExecutor(stale, MockBodyService(isSimulated = true), dev.mibot.core.voice.SilentSpeechOutput(),
            dev.mibot.core.events.EventJournal(), { 10_000L }, gaze)
        val blocked = exec.execute(Skill.GimbalTrack("cat"), guard())
        assertEquals(ActionResult.BLOCKED, blocked.result)
        assertTrue(blocked.detail.contains("视觉帧"), blocked.detail)
        assertTrue(gaze.labels.isEmpty(), "a stale frame must not start a track")

        val noCamera = world()
        assertEquals(ActionResult.BLOCKED, executor(FakeGaze(), noCamera).execute(Skill.GimbalTrack("cat"), guard()).result)
    }

    @Test fun aSecondConcurrentScanIsDeduplicatedInsteadOfStacking() = kotlinx.coroutines.runBlocking {
        val slow = object : GazeService {
            var scans = 0
            override fun available() = true
            override suspend fun scan(): GazeOutcome {
                scans++
                kotlinx.coroutines.delay(50)
                return GazeOutcome.Accepted("ok")
            }
        }
        val exec = executor(slow, world())
        val first = async { exec.execute(Skill.GimbalScan, guard()) }
        // 让第一次真正进入 scan（它内部会挂起），第二次必须被去重拒绝。
        delay(10)
        val second = exec.execute(Skill.GimbalScan, guard())
        assertEquals(ActionResult.BLOCKED, second.result)
        assertTrue(second.detail.contains("已在进行中"), second.detail)
        assertEquals(ActionResult.SUCCESS, first.await().result)
        assertEquals(1, slow.scans)
    }

    @Test fun theThreeOutcomesMapToSuccessBlockedAndUnavailable() = kotlinx.coroutines.runBlocking {
        val refused = FakeGaze(next = GazeOutcome.Refused("超出软限位"))
        assertEquals(ActionResult.BLOCKED, executor(refused, world()).execute(Skill.GimbalRecenter, guard()).result)

        val missing = FakeGaze(next = GazeOutcome.Unavailable("云台未接入"))
        val result = executor(missing, world()).execute(Skill.GimbalRecenter, guard())
        assertEquals(ActionResult.UNAVAILABLE, result.result)
        assertEquals("云台未接入", result.detail)
    }

    @Test fun noGazeServiceMeansUnavailableAndNeverAChassisTurn() = kotlinx.coroutines.runBlocking {
        val body = CountingBody(MockBodyService(isSimulated = true))
        val result = executor(NoGazeService, world(), body).execute(Skill.GimbalLook(1.0), guard())
        assertEquals(ActionResult.UNAVAILABLE, result.result)
        assertEquals(0, body.rotates, "no silent fallback to the chassis (defence E)")
    }

    // ------------------------------------------------------------------ observe_scene

    @Test fun observeSceneUsesTheObserverAndNeverFakesADescription() = kotlinx.coroutines.runBlocking {
        val described = object : SceneObserver {
            override suspend fun observe(prompt: String?): SceneObservation = SceneObservation.Described("桌上有杯子")
        }
        val exec = SkillExecutor(world(), MockBodyService(isSimulated = true), dev.mibot.core.voice.SilentSpeechOutput(),
            dev.mibot.core.events.EventJournal(), { 1_000L }, NoGazeService, described)
        val ok = exec.execute(Skill.ObserveScene("看看桌子"), guard())
        assertEquals(ActionResult.SUCCESS, ok.result)
        assertEquals("桌上有杯子", ok.detail)

        val unwired = SkillExecutor(world(), MockBodyService(isSimulated = true), dev.mibot.core.voice.SilentSpeechOutput(),
            dev.mibot.core.events.EventJournal(), { 1_000L }, NoGazeService, NoSceneObserver)
        val missing = unwired.execute(Skill.ObserveScene(null), guard())
        assertEquals(ActionResult.UNAVAILABLE, missing.result)
        assertTrue(missing.detail.contains("未接线"), missing.detail)
    }

    // ------------------------------------------------------------------ 校验器

    @Test fun executionValidatorBoundsMatchTheRegistry() {
        val ready = WorldState(system = SystemInfo(SystemState.READY), body = BodyInfo(bodyConnected = true))
        assertNull(ExecutionValidator.validate(Skill.GimbalLook(Math.PI), ready))
        assertNull(ExecutionValidator.validate(Skill.GimbalLook(-Math.PI), ready))
        assertNotNull(ExecutionValidator.validate(Skill.GimbalLook(Math.PI * 1.5), ready))
        assertNotNull(ExecutionValidator.validate(Skill.GimbalLook(Double.NaN), ready))
        assertNull(ExecutionValidator.validate(Skill.GimbalTrack("a".repeat(64)), ready))
        assertNotNull(ExecutionValidator.validate(Skill.GimbalTrack("a".repeat(65)), ready))
        assertNotNull(ExecutionValidator.validate(Skill.GimbalTrack("  "), ready))
        assertNull(ExecutionValidator.validate(Skill.ObserveScene(null), ready))
        assertNull(ExecutionValidator.validate(Skill.ObserveScene("x".repeat(200)), ready))
        assertNotNull(ExecutionValidator.validate(Skill.ObserveScene("x".repeat(201)), ready))
        assertNotNull(ExecutionValidator.validate(Skill.ObserveScene(" "), ready))
        // 云台不需要底盘连接；底盘技能仍然需要。
        val disconnected = ready.copy(body = BodyInfo(bodyConnected = false))
        assertNull(ExecutionValidator.validate(Skill.GimbalRecenter, disconnected))
        assertNotNull(ExecutionValidator.validate(Skill.Move(.2), disconnected))
    }

    @Test fun theSafetyValidatorVetoesGimbalMotionOnLatchBackgroundAndBadSystemState() {
        val ready = WorldState(system = SystemInfo(SystemState.READY), body = BodyInfo(bodyConnected = true))
        fun ctx(world: WorldState = ready, foreground: Boolean = true, latched: Boolean = false, epoch: Long = 7) =
            dev.mibot.core.safety.SafetyContext(world, epoch, epoch, 0, 1_000, 9_000, foreground, latched)

        assertIs<dev.mibot.core.safety.SafetyDecision.Allow>(
            dev.mibot.core.safety.SafetyValidator.evaluate(Skill.GimbalRecenter, ctx()))
        assertIs<dev.mibot.core.safety.SafetyDecision.Deny>(
            dev.mibot.core.safety.SafetyValidator.evaluate(Skill.GimbalRecenter, ctx(latched = true)))
        assertIs<dev.mibot.core.safety.SafetyDecision.Deny>(
            dev.mibot.core.safety.SafetyValidator.evaluate(Skill.GimbalLook(0.1), ctx(foreground = false)))
        assertIs<dev.mibot.core.safety.SafetyDecision.Deny>(
            dev.mibot.core.safety.SafetyValidator.evaluate(Skill.GimbalLook(0.1),
                ctx(ready.copy(system = SystemInfo(SystemState.EMERGENCY)))))
        // 被抢占的 epoch 同样拒绝（超时/新输入抢占云台动作）。
        assertIs<dev.mibot.core.safety.SafetyDecision.Deny>(dev.mibot.core.safety.SafetyValidator.evaluate(
            Skill.GimbalRecenter, dev.mibot.core.safety.SafetyContext(ready, 8, 7, 0, 1_000, 9_000)))
    }

    @Test fun gimbalMotionIsAllowedOnAPhysicalBodyWhereChassisMotionIsNot() {
        // 云台是独立自由度：底盘在非 Mock 机身上被 PHYSICAL_DISABLED 挡着，云台不受这条限制。
        val physical = WorldState(system = SystemInfo(SystemState.READY), body = BodyInfo(bodyConnected = true, bodyType = BodyType.USB))
        val context = dev.mibot.core.safety.SafetyContext(physical, 1, 1, 0, 1_000, 9_000)
        assertIs<dev.mibot.core.safety.SafetyDecision.Allow>(
            dev.mibot.core.safety.SafetyValidator.evaluate(Skill.GimbalLook(0.5), context))
        assertIs<dev.mibot.core.safety.SafetyDecision.Deny>(
            dev.mibot.core.safety.SafetyValidator.evaluate(Skill.Move(.2), context))
    }
}
