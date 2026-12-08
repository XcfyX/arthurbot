package dev.mibot.core.gimbal

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 仲裁器节拍驱动单测：可注入假时钟，不跑协程、不接设备。
 * 钉住三件事：节拍 ≤100 ms、间隔超过 250 ms 进 STOPPED、手动 3000 ms 释放窗口。
 */
class GimbalArbiterTickerTest {

    private class RecordingSink : GimbalAngleSink {
        val applied = mutableListOf<Pair<Double, Double>>()
        override fun apply(yawDeg: Double, pitchDeg: Double): Boolean {
            applied += yawDeg to pitchDeg
            return true
        }
    }

    private fun arbiter(
        manualReleaseMs: Long = 3_000L,
        sink: GimbalAngleSink? = null,
    ) = GimbalArbiter(GimbalArbiterConfig(GimbalLimits(), manualReleaseMs), sink)

    @Test
    fun `默认节拍是 50 ms 且硬上限 100 ms`() {
        val config = GimbalTickerConfig()
        assertEquals(50L, config.tickIntervalMs)
        assertTrue(config.tickIntervalMs <= 100L)
        val ticker = GimbalArbiterTicker({ null }, config)
        assertEquals(50L, ticker.tickIntervalMs)
        assertFailsWith<IllegalArgumentException>("超过 100 ms 的节拍必须被拒绝") {
            GimbalTickerConfig(tickIntervalMs = 101L)
        }
        assertFailsWith<IllegalArgumentException> {
            GimbalTickerConfig(tickIntervalMs = 0L)
        }
        assertFailsWith<IllegalArgumentException>("maxTickGapMs 必须大于节拍") {
            GimbalTickerConfig(tickIntervalMs = 100L, maxTickGapMs = 100L)
        }
    }

    @Test
    fun `没有仲裁器时返回 IDLE 且不推进时钟`() {
        val ticker = GimbalArbiterTicker({ null })
        val report = ticker.tick(10_000L)
        assertEquals(TickState.IDLE, report.state)
        assertNull(report.output)
        assertNull(ticker.lastTickMs, "空转不应记住节拍起点，仲裁器出现后第一拍不能误判卡顿")
    }

    @Test
    fun `连续 50 ms 节拍推进仲裁 每秒 20 拍且不中断`() {
        val sink = RecordingSink()
        val a = arbiter(sink = sink)
        val ticker = GimbalArbiterTicker({ a })
        assertTrue(a.request(GimbalPriority.AI, GimbalTarget(60.0, 0.0), 0L, "brain") is GimbalArbiter.Decision.Accepted)

        var now = 0L
        val first = ticker.tick(now)
        assertEquals(TickState.RUNNING, first.state)
        assertNull(first.gapMs, "第一拍没有上一拍，间隔应未知")
        repeat(20) {
            now += 50L
            val report = ticker.tick(now)
            assertEquals(TickState.RUNNING, report.state)
            assertEquals(50L, report.gapMs)
            assertEquals(GimbalPriority.AI, report.output?.reason)
        }
        assertEquals(1_000L, now)
        assertTrue(sink.applied.isNotEmpty(), "有目标且驱动可用时必须真的派发")
        assertEquals(0, ticker.stopCount)
    }

    @Test
    fun `节拍 100 ms 仍是合法上限`() {
        val a = arbiter()
        val ticker = GimbalArbiterTicker({ a }, GimbalTickerConfig(tickIntervalMs = 100L))
        ticker.tick(0L)
        val report = ticker.tick(100L)
        assertEquals(TickState.RUNNING, report.state)
        assertEquals(100L, report.gapMs)
    }

    @Test
    fun `间隔超过 maxTickGapMs 250 时进 STOPPED 并释放 owner`() {
        val sink = RecordingSink()
        val a = arbiter(sink = sink)
        val ticker = GimbalArbiterTicker({ a })
        assertTrue(a.request(GimbalPriority.AI, GimbalTarget(30.0, 0.0), 0L, "brain") is GimbalArbiter.Decision.Accepted)
        ticker.tick(50L)
        assertEquals(GimbalPriority.AI, a.currentPriority)

        // 调度器卡住 400 ms（进程冻结 / 主线程被占）
        val report = ticker.tick(450L)
        assertEquals(TickState.STOPPED, report.state)
        assertEquals(400L, report.gapMs)
        assertNull(report.output, "卡顿的这一拍不推进仲裁，避免按滞后时钟猛甩")
        assertTrue(report.note!!.contains("250"), report.note)
        assertNull(a.currentPriority, "owner 必须被释放")
        assertEquals(1, ticker.stopCount)

        // 下一拍从新时钟点重新开始，不会残留旧目标
        val next = ticker.tick(500L)
        assertEquals(TickState.RUNNING, next.state)
        assertEquals(50L, next.gapMs)
        assertNull(next.output?.reason)
        assertFalse(next.output?.active ?: true)
    }

    @Test
    fun `间隔恰好 250 ms 不触发 STOPPED`() {
        val a = arbiter()
        val ticker = GimbalArbiterTicker({ a })
        ticker.tick(0L)
        val report = ticker.tick(250L)
        assertEquals(TickState.RUNNING, report.state)
        assertEquals(250L, report.gapMs)
        assertEquals(0, ticker.stopCount)
    }

    @Test
    fun `手动输入 3000 ms 后没有新输入就释放 之后 AI 才能接管`() {
        val sink = RecordingSink()
        val a = arbiter(sink = sink)
        val ticker = GimbalArbiterTicker({ a })

        assertTrue(a.request(GimbalPriority.MANUAL, GimbalTarget(20.0, 0.0), 0L, "ui") is GimbalArbiter.Decision.Accepted)
        var now = 0L
        // 3 s 窗口内持续 50 ms 节拍，手动一直持有
        while (now < 2_900L) {
            now += 50L
            val report = ticker.tick(now)
            assertEquals(GimbalPriority.MANUAL, report.output?.reason, "now=$now")
        }

        // 最后一个手动输入在 0 ms；到 3 000 ms 恰好到期
        now = 3_000L
        val expired = ticker.tick(now)
        assertEquals(TickState.RUNNING, expired.state)
        assertEquals("MANUAL_RELEASED_TIMEOUT", expired.note)
        assertNull(a.currentPriority)

        // 释放后 AI 请求可以立即接管
        val ai = a.request(GimbalPriority.AI, GimbalTarget(40.0, 0.0), now + 10L, "brain")
        assertTrue(ai is GimbalArbiter.Decision.Accepted, "手动超时后 AI 应可接管")
        assertEquals(null, ai.preempted)
        val after = ticker.tick(now + 50L)
        assertEquals(GimbalPriority.AI, after.output?.reason)
    }

    @Test
    fun `手动窗口内 AI 请求被拒 且不会排队`() {
        val a = arbiter()
        val ticker = GimbalArbiterTicker({ a })
        assertTrue(a.request(GimbalPriority.MANUAL, GimbalTarget(10.0, 0.0), 0L, "ui") is GimbalArbiter.Decision.Accepted)
        ticker.tick(50L)
        val ai = a.request(GimbalPriority.AI, GimbalTarget(50.0, 0.0), 100L, "brain")
        assertTrue(ai is GimbalArbiter.Decision.Rejected)
        assertEquals("LOWER_PRIORITY_HELD", ai.code)
        val report = ticker.tick(150L)
        assertEquals(GimbalPriority.MANUAL, report.output?.reason, "手动仍是 owner")
    }

    @Test
    fun `连续两次卡顿累计 stopCount 且每次都不派发`() {
        val sink = RecordingSink()
        val a = arbiter(sink = sink)
        val ticker = GimbalArbiterTicker({ a })
        assertTrue(a.request(GimbalPriority.TRACK, GimbalTarget(15.0, 0.0), 0L, "vision") is GimbalArbiter.Decision.Accepted)
        ticker.tick(50L)
        val first = ticker.tick(400L)
        assertEquals(TickState.STOPPED, first.state)
        assertNull(a.currentPriority)
        // 卡顿后重新请求，再卡一次
        assertTrue(a.request(GimbalPriority.TRACK, GimbalTarget(15.0, 0.0), 450L, "vision") is GimbalArbiter.Decision.Accepted)
        ticker.tick(500L)
        val second = ticker.tick(900L)
        assertEquals(TickState.STOPPED, second.state)
        assertEquals(2, ticker.stopCount)
    }

    @Test
    fun `pitch 目标在仲裁层只夹紧不下发 物理拒绝由闸门负责`() {
        val sink = RecordingSink()
        val a = arbiter(sink = sink)
        val ticker = GimbalArbiterTicker({ a })
        a.request(GimbalPriority.AI, GimbalTarget(0.0, 30.0), 0L, "brain")
        val report = ticker.tick(50L)
        val output = assertNotNull(report.output)
        assertEquals(0.0, output.yawDeg)
        assertEquals(1.5, output.pitchDeg, "默认限位下每拍最多走 30 dps × 50 ms = 1.5°，pitch 不越界")
        assertEquals(30.0, output.target?.pitchDeg, "仲裁层按 §5.3 范围夹紧目标")
    }
}
