package dev.mibot.core

import dev.mibot.core.body.BodyService
import dev.mibot.core.events.EventJournal
import dev.mibot.core.skills.*
import dev.mibot.core.state.*
import dev.mibot.core.voice.SilentSpeechOutput
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import kotlin.test.*

/**
 * B3-05：守卫上下文由调用方注入，执行器不得自填。
 *
 * 旧实现里 `SkillExecutor` 用 `world.safety.motionEpoch` 同时填 `epoch` 和 `requestEpoch`，用
 * `now + 15_000` 填 `deadlineMs`，再拿这三个自造值去校验自己：`EPOCH_CHANGED` 与
 * `DEADLINE_EXPIRED` 因此不可能触发。这里每个用例都显式传入「调用方会注入的真实值」：
 * 过期截止时间、错位 epoch、完全没有上下文都必须拒绝且理由可见；与场景一致的上下文仍必须
 * 放行，避免把守卫改成“一律拒绝”。测试注入的 context 都与用例的时间/epoch 场景一致，
 * 不是「永远有效」的空壳。
 */
class SkillGuardContextInjectionTest {
    private class FakeBody : BodyService {
        private val backing = MutableStateFlow(BodyInfo(bodyConnected = true))
        override val state = backing
        override val isSimulated: Boolean = true
        var outputs = 0
        override suspend fun connect() {}
        override fun disconnect() {}
        override fun stop() {}
        override fun emergencyStop() {}
        override suspend fun move(distanceM: Double, speedMps: Double): ActionResult { outputs++; return ActionResult.SUCCESS }
        override suspend fun rotate(angleRad: Double): ActionResult { outputs++; return ActionResult.SUCCESS }
    }

    /** SkillExecutor's own per-skill bound; a caller entering at T sets `T + this` once. */
    private val budgetMs = 15_000L
    private fun journal() = EventJournal()
    private fun world() = WorldStateStore(WorldState(system = SystemInfo(SystemState.READY),
        body = BodyInfo(bodyConnected = true)))

    /** The context a caller injects at the entry: fixed deadline, caller's live/request epochs. */
    private fun guard(entryMs: Long, epoch: Long = 0, requestEpoch: Long = epoch) =
        SkillGuard { SkillGuardContext(epoch, requestEpoch, entryMs + budgetMs) }

    @Test fun missingGuardContextBlocksMotion() = runTest {
        val body = FakeBody()
        val result = SkillExecutor(world(), body, SilentSpeechOutput(), journal(), { 0L }).execute(Skill.Move(.1))
        assertEquals(ActionResult.BLOCKED, result.result)
        assertEquals("GUARD_CONTEXT_MISSING", result.detail)
        assertEquals(0, body.outputs)
    }

    @Test fun expiredDeadlineBlocksEvenThoughTheWorldLooksClean() = runTest {
        // The caller entered at 0 ms with its own 15 s budget; the skill is dispatched 20 s later
        // under that same fixed context, so the bound the caller set has really passed.
        val body = FakeBody()
        val result = SkillExecutor(world(), body, SilentSpeechOutput(), journal(), { 20_000L })
            .execute(Skill.Move(.1), guard(entryMs = 0))
        assertEquals(ActionResult.BLOCKED, result.result)
        assertEquals("DEADLINE_EXPIRED", result.detail)
        assertEquals(0, body.outputs)
    }

    @Test fun staleEpochBlocksEvenThoughTheWorldLooksClean() = runTest {
        // The Runtime is live at epoch 2 while this execution reserved epoch 1: the two values come
        // from the caller, so a mismatch is a real comparison instead of a self-compare.
        val body = FakeBody()
        val result = SkillExecutor(world(), body, SilentSpeechOutput(), journal(), { 1_000L })
            .execute(Skill.Move(.1), guard(entryMs = 1_000, epoch = 2, requestEpoch = 1))
        assertEquals(ActionResult.BLOCKED, result.result)
        assertEquals("EPOCH_CHANGED", result.detail)
        assertEquals(0, body.outputs)
    }

    @Test fun aConsistentContextStillAllowsBoundedMockMotion() = runTest {
        val body = FakeBody()
        val result = SkillExecutor(world(), body, SilentSpeechOutput(), journal(), { 1_000L })
            .execute(Skill.Move(.1), guard(entryMs = 1_000))
        assertEquals(ActionResult.SUCCESS, result.result)
        assertEquals(1, body.outputs)
    }

    @Test fun theGuardIsAskedAgainAtEveryCheckSoALateEpochBumpIsCaught() = runTest {
        // A newer input bumps the Runtime epoch while the primitive recheck runs. The world latch is
        // untouched, so only the injected, re-read epoch can refuse the primitive here.
        val body = FakeBody()
        val live = object : SkillGuard {
            var epoch = 1L
            override fun context() = SkillGuardContext(epoch, requestEpoch = 1L, deadlineMs = 16_000L)
        }
        val events = journal()
        var checks = 0
        val result = SkillExecutor(world(), body, SilentSpeechOutput(), events, { 1_000L })
            .execute(Skill.Move(.1), live) {
                if (++checks == 2) live.epoch = 2
                null
            }
        assertEquals(2, checks)
        assertEquals(ActionResult.BLOCKED, result.result)
        assertEquals(0, body.outputs)
        // The primitive-level refusal is visible in the journal, not only in the result detail.
        assertTrue(events.events.value.any { it.event == "SkillGuardDenied" && it.error == "EPOCH_CHANGED" },
            events.events.value.joinToString("\n"))
    }
}
