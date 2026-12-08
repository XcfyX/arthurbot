package dev.mibot.core.gimbal

import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 纯 JVM 单测：不接 BLE、不接 Android、不碰真机。
 *
 * 覆盖任务书要求的六类：
 * 1. 优先级抢占（含同级后来者不抢占）；
 * 2. 手动释放超时回落；
 * 3. 角度夹紧；
 * 4. 速率限制与死区、阻尼；
 * 5. 无驱动时的空转降级；
 * 6. 非法参数拒绝。
 */
class GimbalArbiterTest {

    private class RecordingSink(private val accept: (Double, Double) -> Boolean = { _, _ -> true }) : GimbalAngleSink {
        val applied = mutableListOf<Pair<Double, Double>>()
        override fun apply(yawDeg: Double, pitchDeg: Double): Boolean {
            applied += yawDeg to pitchDeg
            return accept(yawDeg, pitchDeg)
        }
    }

    private fun fastLimits() = GimbalLimits(
        maxYawRateDps = 1_000.0,
        maxPitchRateDps = 1_000.0,
        damping = 1.0,
        yawDeadZoneDeg = 0.0,
        pitchDeadZoneDeg = 0.0,
        nominalTickMs = 100L,
        maxTickGapMs = 100L,
    )

    private fun arbiter(
        limits: GimbalLimits = fastLimits(),
        manualReleaseMs: Long = 3_000L,
        sink: GimbalAngleSink? = null,
    ) = GimbalArbiter(GimbalArbiterConfig(limits, manualReleaseMs), sink)

    private fun target(yaw: Number, pitch: Number = 0) = GimbalTarget(yaw.toDouble(), pitch.toDouble())

    // ------------------------------------------------------------ 1. 优先级

    @Test
    fun higherPriorityPreemptsAndLowerPriorityIsReleasedNotQueued() {
        val a = arbiter()
        assertTrue(a.request(GimbalPriority.TRACK, target(10), 0, "vision") is GimbalArbiter.Decision.Accepted)

        val ai = a.request(GimbalPriority.AI, target(20), 10, "brain")
        assertTrue(ai is GimbalArbiter.Decision.Accepted)
        assertEquals(GimbalPriority.TRACK, ai.preempted, "AI 应抢占 TRACK")
        val outAi = a.tick(20)
        assertEquals(GimbalPriority.AI, outAi.reason)
        assertEquals("brain", outAi.ownerId)

        val safety = a.request(GimbalPriority.SAFETY, target(0), 30, "guard")
        assertTrue(safety is GimbalArbiter.Decision.Accepted)
        assertEquals(GimbalPriority.AI, safety.preempted, "Safety 应抢占 AI")

        val manual = a.request(GimbalPriority.MANUAL, target(5), 40, "ui")
        assertTrue(manual is GimbalArbiter.Decision.Accepted)
        assertEquals(GimbalPriority.SAFETY, manual.preempted, "Manual 应抢占 Safety")

        // 被抢占者必须已释放，不能排在 Manual 后面等待。
        assertEquals(GimbalPriority.MANUAL, a.currentPriority)
        val lowerAi = a.request(GimbalPriority.AI, target(30), 50, "brain")
        assertTrue(lowerAi is GimbalArbiter.Decision.Rejected)
        assertEquals("LOWER_PRIORITY_HELD", lowerAi.code)
        val lowerTrack = a.request(GimbalPriority.TRACK, target(30), 60, "vision")
        assertTrue(lowerTrack is GimbalArbiter.Decision.Rejected)
    }

    @Test
    fun samePriorityLaterSourceDoesNotPreemptAndSameSourceRefreshes() {
        val a = arbiter()
        assertTrue(a.request(GimbalPriority.TRACK, target(10), 0, "vision-a") is GimbalArbiter.Decision.Accepted)

        val other = a.request(GimbalPriority.TRACK, target(40), 10, "vision-b")
        assertTrue(other is GimbalArbiter.Decision.Rejected)
        assertEquals("SAME_PRIORITY_HELD", other.code)
        assertEquals(10.0, a.currentTarget!!.yawDeg, "同级后来者不能改变目标")

        val refresh = a.request(GimbalPriority.TRACK, target(25), 20, "vision-a")
        assertTrue(refresh is GimbalArbiter.Decision.Accepted)
        assertTrue(refresh.updated)
        assertEquals(25.0, refresh.target.yawDeg)
    }

    // ------------------------------------------------------ 2. 手动超时回落

    @Test
    fun manualOverrideTimesOutAndFallsBackToIdle() {
        val a = arbiter(manualReleaseMs = 3_000L)
        a.request(GimbalPriority.MANUAL, target(30), 0, "ui")

        val withinHold = a.tick(1_000)
        assertTrue(withinHold.active)
        assertEquals(GimbalPriority.MANUAL, withinHold.reason)

        val expired = a.tick(3_000)
        assertFalse(expired.active)
        assertEquals("MANUAL_RELEASED_TIMEOUT", expired.note)
        assertEquals(null, a.currentPriority)

        // 超时后的普通一拍只报空闲，不重复报超时。
        assertFalse(a.tick(3_100).active)

        // 低于手动的 Safety 在手动释放后可以正常接管。
        assertTrue(a.request(GimbalPriority.SAFETY, target(0), 3_200, "guard") is GimbalArbiter.Decision.Accepted)
        assertEquals(GimbalPriority.SAFETY, a.currentPriority)
    }

    @Test
    fun manualInputRefreshesReleaseDeadline() {
        val a = arbiter(manualReleaseMs = 3_000L)
        a.request(GimbalPriority.MANUAL, target(30), 0, "ui")
        val refresh = a.request(GimbalPriority.MANUAL, target(35), 2_000, "ui")
        assertTrue(refresh is GimbalArbiter.Decision.Accepted)
        assertTrue(refresh.updated)

        assertTrue(a.tick(4_500).active, "刷新后 2 s，仍在持有期")
        assertFalse(a.tick(5_000).active, "最后一次输入 2 s + 3 s 后才释放")
    }

    @Test
    fun manualRequestCanOverrideItsOwnHoldWindow() {
        val a = arbiter(manualReleaseMs = 3_000L)
        a.request(GimbalPriority.MANUAL, target(10), 0, "ui", holdMs = 500L)
        assertTrue(a.tick(400).active)
        assertFalse(a.tick(500).active)
    }

    // ---------------------------------------------------------- 3. 角度夹紧

    @Test
    fun targetIsClampedToConfiguredLimits() {
        val sink = RecordingSink()
        val a = arbiter(
            limits = fastLimits().copy(yawMinDeg = -90.0, yawMaxDeg = 90.0, pitchMinDeg = -45.0, pitchMaxDeg = 45.0),
            sink = sink,
        )
        val decision = a.request(GimbalPriority.AI, target(200, 60), 0, "brain")
        assertTrue(decision is GimbalArbiter.Decision.Accepted)
        assertEquals(90.0, decision.target.yawDeg)
        assertEquals(45.0, decision.target.pitchDeg)

        val out = a.tick(100)
        assertTrue(out.clamped)
        assertEquals(90.0, out.yawDeg)
        assertEquals(45.0, out.pitchDeg)
        assertEquals(90.0 to 45.0, sink.applied.last())
    }

    @Test
    fun negativeYawIsClampedToLowerLimit() {
        val a = arbiter(limits = GimbalLimits(yawMinDeg = -90.0, yawMaxDeg = 90.0))
        val d = a.request(GimbalPriority.AI, target(-200), 0, "brain")
        assertTrue(d is GimbalArbiter.Decision.Accepted)
        assertEquals(-90.0, d.target.yawDeg)
    }

    // ------------------------------------------------- 4. 速率 / 死区 / 阻尼

    @Test
    fun rateLimitCapsEachTickAndSurvivesLongStalls() {
        val limiter = GimbalMotionLimiter(
            GimbalLimits(
                maxYawRateDps = 100.0,
                damping = 1.0,
                yawDeadZoneDeg = 0.0,
                nominalTickMs = 100L,
                maxTickGapMs = 100L,
            )
        )
        assertEquals(10.0, limiter.step(target(30), 0).yawDeg, 1e-6)
        assertEquals(20.0, limiter.step(target(30), 100).yawDeg, 1e-6)
        assertEquals(30.0, limiter.step(target(30), 200).yawDeg, 1e-6)

        // 卡顿 5 s 后也只按 maxTickGap(100 ms) 的额度走，不能按 5 s 猛甩。
        val stalled = limiter.step(target(90), 5_200)
        assertEquals(40.0, stalled.yawDeg, 1e-6)
        assertEquals(100L, stalled.dtMs)
    }

    @Test
    fun dampingWalksPercentageOfRemainingErrorEachTick() {
        val limiter = GimbalMotionLimiter(
            GimbalLimits(
                maxYawRateDps = 1_000.0,
                damping = 0.5,
                yawDeadZoneDeg = 0.0,
                nominalTickMs = 100L,
            )
        )
        assertEquals(5.0, limiter.step(target(10), 0).yawDeg, 1e-6)
        assertEquals(7.5, limiter.step(target(10), 100).yawDeg, 1e-6)
        assertEquals(8.75, limiter.step(target(10), 200).yawDeg, 1e-6)
    }

    @Test
    fun deadZoneSuppressesMicroCommandsButAllowsLargerOnes() {
        val limiter = GimbalMotionLimiter(
            GimbalLimits(
                maxYawRateDps = 1_000.0,
                damping = 1.0,
                yawDeadZoneDeg = 1.0,
                pitchDeadZoneDeg = 1.0,
                nominalTickMs = 100L,
            )
        )
        val inside = limiter.step(target(0.8), 0)
        assertFalse(inside.moved, "死区内不应产生动作")
        assertEquals(0.0, inside.yawDeg, 1e-6)

        val outside = limiter.step(target(2.0), 100)
        assertTrue(outside.moved)
        assertEquals(2.0, outside.yawDeg, 1e-6)

        // 已到目标附近 0.5°，又落回死区 → 不再抖。
        val settle = limiter.step(target(2.5), 200)
        assertFalse(settle.moved)
        assertEquals(2.0, settle.yawDeg, 1e-6)
    }

    @Test
    fun pitchAxisIsLimitedIndependently() {
        val limiter = GimbalMotionLimiter(
            GimbalLimits(
                maxYawRateDps = 1_000.0,
                maxPitchRateDps = 10.0,
                damping = 1.0,
                nominalTickMs = 100L,
            )
        )
        val r = limiter.step(target(0.0, 40.0), 0)
        assertEquals(1.0, r.pitchDeg, 1e-6, "pitch 速率 10°/s × 0.1 s = 1°")
        assertEquals(0.0, r.yawDeg, 1e-6)
    }

    @Test
    fun yawAndPitchBothReachTarget() {
        val sink = RecordingSink()
        val a = arbiter(
            limits = GimbalLimits(
                maxYawRateDps = 100.0,
                maxPitchRateDps = 100.0,
                damping = 1.0,
                yawDeadZoneDeg = 0.0,
                pitchDeadZoneDeg = 0.0,
            ),
            sink = sink,
        )
        a.request(GimbalPriority.AI, target(30, 10), 0, "brain")
        repeat(20) { step -> a.tick(step * 100L) }
        assertEquals(30.0, a.currentYawDeg, 1e-6)
        assertEquals(10.0, a.currentPitchDeg, 1e-6)
        assertEquals(30.0 to 10.0, sink.applied.last())
    }

    // ------------------------------------------------------ 5. 无驱动空转降级

    @Test
    fun noActuatorDegradesWithoutThrowingOrFakingMotion() {
        val a = arbiter(sink = null)
        a.request(GimbalPriority.AI, target(45), 0, "brain")

        val out = a.tick(100)
        assertTrue(out.active)
        assertEquals(GimbalPriority.AI, out.reason)
        assertTrue(out.degraded)
        assertFalse(out.delivered)
        assertFalse(out.moved)
        assertEquals("NO_ACTUATOR", out.note)
        assertEquals(0.0, out.yawDeg, "没有执行器时估算角不应假装前进")
        assertEquals(0.0, a.currentYawDeg)
    }

    @Test
    fun refusingActuatorIsReportedAsDegraded() {
        val sink = RecordingSink { _, _ -> false }
        val a = arbiter(sink = sink)
        a.request(GimbalPriority.AI, target(10), 0, "brain")
        val out = a.tick(100)
        assertTrue(out.degraded)
        assertFalse(out.delivered)
        assertEquals("ACTUATOR_REFUSED", out.note)
    }

    @Test
    fun throwingActuatorDoesNotBreakTheTick() {
        val sink = GimbalAngleSink { _, _ -> error("BLE 断链") }
        val a = arbiter(sink = sink)
        a.request(GimbalPriority.AI, target(10), 0, "brain")
        val out = a.tick(100)
        assertTrue(out.degraded)
        assertEquals("ACTUATOR_REFUSED", out.note)
    }

    // ------------------------------------------------------ 6. 非法参数拒绝

    @Test
    fun nonFiniteTargetIsRejectedNotClamped() {
        val a = arbiter()
        val nan = a.request(GimbalPriority.AI, target(Double.NaN), 0, "brain")
        assertTrue(nan is GimbalArbiter.Decision.Rejected)
        assertEquals("NOT_FINITE", nan.code)

        val inf = a.request(GimbalPriority.AI, target(Double.POSITIVE_INFINITY), 10, "brain")
        assertTrue(inf is GimbalArbiter.Decision.Rejected)
        assertEquals("NOT_FINITE", inf.code)
        assertEquals(null, a.currentPriority, "被拒请求不能留下 owner")
    }

    @Test
    fun nonPositiveHoldIsRejected() {
        val a = arbiter()
        val d = a.request(GimbalPriority.MANUAL, target(10), 0, "ui", holdMs = 0L)
        assertTrue(d is GimbalArbiter.Decision.Rejected)
        assertEquals("INVALID_HOLD", d.code)
    }

    @Test
    fun invalidLimitConfigIsRefusedAtConstruction() {
        assertFailsWith<IllegalArgumentException> { GimbalLimits(yawMinDeg = 10.0, yawMaxDeg = 0.0) }
        assertFailsWith<IllegalArgumentException> { GimbalLimits(pitchMinDeg = 10.0, pitchMaxDeg = 0.0) }
        assertFailsWith<IllegalArgumentException> { GimbalLimits(maxYawRateDps = -1.0) }
        assertFailsWith<IllegalArgumentException> { GimbalLimits(maxPitchRateDps = 0.0) }
        assertFailsWith<IllegalArgumentException> { GimbalLimits(damping = 0.0) }
        assertFailsWith<IllegalArgumentException> { GimbalLimits(damping = 1.5) }
        assertFailsWith<IllegalArgumentException> { GimbalLimits(yawDeadZoneDeg = -1.0) }
        assertFailsWith<IllegalArgumentException> { GimbalLimits(nominalTickMs = 0L) }
        assertFailsWith<IllegalArgumentException> { GimbalLimits(yawMinDeg = Double.NaN) }
        assertFailsWith<IllegalArgumentException> { GimbalArbiterConfig(manualReleaseMs = 0L) }
    }

    // ------------------------------------------------------------ 释放 / STOP

    @Test
    fun releaseRequiresMatchingPriorityAndOwner() {
        val a = arbiter()
        a.request(GimbalPriority.MANUAL, target(10), 0, "ui")
        assertFalse(a.release(GimbalPriority.MANUAL, 10, "pad"), "来源不匹配不能释放")
        assertTrue(a.release(GimbalPriority.MANUAL, 10))
        assertFalse(a.tick(20).active)
    }

    @Test
    fun cancelAllFreezesAtCurrentAngleAndIsIdempotent() {
        val sink = RecordingSink()
        val a = arbiter(sink = sink)
        a.request(GimbalPriority.AI, target(20), 0, "brain")
        a.tick(100)
        val frozen = a.currentYawDeg
        assertTrue(a.cancelAll())
        assertFalse(a.cancelAll())
        val idle = a.tick(200)
        assertFalse(idle.active)
        assertEquals(frozen, idle.yawDeg)
    }
}
