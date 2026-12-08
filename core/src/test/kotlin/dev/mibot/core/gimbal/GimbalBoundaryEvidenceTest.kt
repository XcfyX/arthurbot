package dev.mibot.core.gimbal

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 边界证据单测：逐条对应验收要求里的四个点（优先级、死区/阻尼、软限位、无驱动降级）。
 * 纯 JVM，假时钟 / 假 sink，不接 BLE、不碰真机。
 *
 * 与既有 `GimbalArbiterTest` / `GimbalDriveAdapterTest` 互补：这里只钉**边界值**，
 * 正常路径的覆盖仍在原测试里。
 */
class GimbalBoundaryEvidenceTest {
    private class RecordingSink : GimbalAngleSink {
        val applied = mutableListOf<Pair<Double, Double>>()
        override fun apply(yawDeg: Double, pitchDeg: Double): Boolean {
            applied += yawDeg to pitchDeg
            return true
        }
    }

    private fun arbiter(limits: GimbalLimits = GimbalLimits(), sink: GimbalAngleSink? = null) =
        GimbalArbiter(GimbalArbiterConfig(limits), sink)

    // --------------------------------------------------------------- ① 优先级

    @Test
    fun `优先级次序 Manual 大于 Safety 大于 AI 大于 Tracking 大于 Mood 且逐级抢占`() {
        assertEquals(
            listOf(
                GimbalPriority.MANUAL, GimbalPriority.SAFETY, GimbalPriority.AI,
                GimbalPriority.TRACK, GimbalPriority.MOOD,
            ),
            GimbalPriority.entries.sortedBy { it.ordinal },
        )
        val a = arbiter()
        assertTrue(a.request(GimbalPriority.MOOD, GimbalTarget(0.0, 0.0), 0L, "idle") is GimbalArbiter.Decision.Accepted)

        val track = a.request(GimbalPriority.TRACK, GimbalTarget(10.0, 0.0), 10L, "vision")
        assertTrue(track is GimbalArbiter.Decision.Accepted)
        assertEquals(GimbalPriority.MOOD, track.preempted)

        val ai = a.request(GimbalPriority.AI, GimbalTarget(20.0, 0.0), 20L, "brain")
        assertTrue(ai is GimbalArbiter.Decision.Accepted)
        assertEquals(GimbalPriority.TRACK, ai.preempted)

        val safety = a.request(GimbalPriority.SAFETY, GimbalTarget(0.0, 0.0), 30L, "guard")
        assertTrue(safety is GimbalArbiter.Decision.Accepted)
        assertEquals(GimbalPriority.AI, safety.preempted)

        val manual = a.request(GimbalPriority.MANUAL, GimbalTarget(5.0, 0.0), 40L, "ui")
        assertTrue(manual is GimbalArbiter.Decision.Accepted)
        assertEquals(GimbalPriority.SAFETY, manual.preempted)

        // 抢占是释放，不是排队：低优先级后来者一律拒绝。
        val lower = a.request(GimbalPriority.TRACK, GimbalTarget(30.0, 0.0), 50L, "vision")
        assertTrue(lower is GimbalArbiter.Decision.Rejected)
        assertEquals("LOWER_PRIORITY_HELD", lower.code)
    }

    @Test
    fun `手动释放窗口 3000 ms：2999 ms 仍持有 3000 ms 释放 3001 ms 保持空闲`() {
        val sink = RecordingSink()
        val a = arbiter(sink = sink)
        val ticker = GimbalArbiterTicker({ a })
        assertTrue(a.request(GimbalPriority.MANUAL, GimbalTarget(20.0, 0.0), 0L, "ui") is GimbalArbiter.Decision.Accepted)

        var now = 0L
        while (now < 2_950L) {
            now += 50L
            assertEquals(GimbalPriority.MANUAL, ticker.tick(now).output?.reason, "now=$now")
        }

        val justBefore = ticker.tick(2_999L)
        assertEquals(TickState.RUNNING, justBefore.state)
        assertEquals(GimbalPriority.MANUAL, justBefore.output?.reason, "2999 ms 仍应在 3 s 窗口内")
        assertEquals(GimbalPriority.MANUAL, a.currentPriority)

        val atDeadline = ticker.tick(3_000L)
        assertEquals("MANUAL_RELEASED_TIMEOUT", atDeadline.note, "第 3000 ms 恰好释放")
        assertNull(a.currentPriority)

        val after = ticker.tick(3_001L)
        assertFalse(after.output?.active ?: true)
        assertNull(a.currentPriority)
    }

    // ------------------------------------------------------------ ② 死区 / 阻尼

    @Test
    fun `死区 1_0 度边界：0_9 与 1_0 不动 1_1 才动`() {
        fun limiter() = GimbalMotionLimiter(
            GimbalLimits(maxYawRateDps = 1_000.0, damping = 0.35, yawDeadZoneDeg = 1.0, nominalTickMs = 50L),
        )
        listOf(0.9, 1.0).forEach { target ->
            val result = limiter().step(GimbalTarget(target, 0.0), 0L)
            assertFalse(result.moved, "目标 $target° 在死区 1.0° 内不应产生动作")
            assertEquals(0.0, result.yawDeg, 1e-9)
        }
        val outside = limiter().step(GimbalTarget(1.1, 0.0), 0L)
        assertTrue(outside.moved, "1.1° 超出死区必须动")
        assertEquals(1.1 * 0.35, outside.yawDeg, 1e-9, "位移 = 剩余误差 × damping 0.35")
    }

    @Test
    fun `阻尼 0_35 每拍走剩余误差的 35%`() {
        val limiter = GimbalMotionLimiter(
            GimbalLimits(maxYawRateDps = 1_000.0, damping = 0.35, yawDeadZoneDeg = 0.0, nominalTickMs = 50L),
        )
        val first = limiter.step(GimbalTarget(10.0, 0.0), 0L)
        assertEquals(3.5, first.yawDeg, 1e-9)
        val second = limiter.step(GimbalTarget(10.0, 0.0), 50L)
        assertEquals(3.5 + (10.0 - 3.5) * 0.35, second.yawDeg, 1e-9)
        val third = limiter.step(GimbalTarget(10.0, 0.0), 100L)
        assertEquals(second.yawDeg + (10.0 - second.yawDeg) * 0.35, third.yawDeg, 1e-9)
    }

    @Test
    fun `死区与阻尼默认值就是验收值 1_0 度与 0_35`() {
        val limits = GimbalLimits()
        assertEquals(1.0, limits.yawDeadZoneDeg)
        assertEquals(0.35, limits.damping)
        assertEquals(45.0, limits.maxYawRateDps)
        assertEquals(-180.0, limits.yawMinDeg)
        assertEquals(180.0, limits.yawMaxDeg)
    }

    // --------------------------------------------------------------- ③ 软限位

    @Test
    fun `yaw 目标 180 度必须被 90 度软限位夹住 每拍不超过 45 dps`() {
        val limiter = GimbalMotionLimiter(
            GimbalLimits(
                yawMinDeg = -90.0, yawMaxDeg = 90.0,
                maxYawRateDps = 45.0, damping = 1.0, yawDeadZoneDeg = 0.0,
                nominalTickMs = 50L, maxTickGapMs = 250L,
            ),
        )
        var now = 0L
        var last = limiter.step(GimbalTarget(180.0, 0.0), now)
        assertTrue(last.clamped, "180° 超出 ±90° 软限位，必须标 clamped")
        assertEquals(2.25, last.yawDeg, 1e-9, "50 ms × 45 dps = 2.25°")
        repeat(40) {
            now += 50L
            val next = limiter.step(GimbalTarget(180.0, 0.0), now)
            assertTrue(next.yawDeg - last.yawDeg <= 2.25 + 1e-9, "now=$now 每拍不得超过 45 dps")
            last = next
        }
        assertEquals(90.0, last.yawDeg, 1e-9, "最终只能到软限位 90°")
        assertEquals(90.0, limiter.step(GimbalTarget(180.0, 0.0), now + 50L).yawDeg, 1e-9)
    }

    @Test
    fun `仲裁输出目标同样按软限位夹紧 而驱动侧默认软限位是正负 90`() {
        val a = arbiter(
            limits = GimbalLimits(yawMinDeg = -90.0, yawMaxDeg = 90.0),
        )
        val accepted = a.request(GimbalPriority.AI, GimbalTarget(180.0, 0.0), 0L, "brain")
        assertTrue(accepted is GimbalArbiter.Decision.Accepted)
        assertEquals(90.0, accepted.target.yawDeg)
        val out = a.tick(50L)
        assertTrue(out.clamped)
        assertEquals(90.0, out.target?.yawDeg)

        assertEquals(-90.0, GimbalDriveConfig().minYawDeg)
        assertEquals(90.0, GimbalDriveConfig().maxYawDeg)
    }

    // ---------------------------------------------------- ④ 无驱动静默降级

    @Test
    fun `没有驱动端口时返回 NO_PORT 不抛异常也不驱动设备`() {
        val adapter = GimbalDriveAdapter(port = null, nowMs = { 0L })
        assertFalse(adapter.apply(10.0, 0.0))
        assertEquals(GimbalDriveAdapter.Action.NO_PORT, adapter.lastOutcome?.action)
        assertFalse(adapter.apply(Double.NaN, 0.0))
        assertEquals(GimbalDriveAdapter.Action.INVALID_TARGET, adapter.lastOutcome?.action)
        assertFalse(adapter.stop())
        assertEquals(GimbalDriveAdapter.Action.NO_PORT, adapter.lastOutcome?.action)
    }

    @Test
    fun `仲裁器没有 sink 时 tick 只降级不抛异常 节拍照常推进`() {
        val a = arbiter(sink = null)
        val ticker = GimbalArbiterTicker({ a })
        assertTrue(a.request(GimbalPriority.AI, GimbalTarget(30.0, 0.0), 0L, "brain") is GimbalArbiter.Decision.Accepted)
        val out = ticker.tick(50L)
        assertEquals(TickState.RUNNING, out.state)
        assertEquals(true, out.output?.degraded)
        assertEquals(false, out.output?.delivered)
        assertEquals(0.0, out.output?.yawDeg ?: -1.0, 1e-9, "没有执行器时估算角不前进")
    }
}
