package dev.mibot.core.gimbal

import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * [GimbalDriveAdapter] 纯 JVM 单测：不接 BLE、不接 Android。
 *
 * 覆盖任务书点名的情况：
 * 1. 下发 → 等 DONE → 下一拍（绝对目标折成相对增量）；
 * 2. `ROTATING` 期间的处理策略（选"丢弃"，断言不会补发旧目标）；
 * 3. 断链降级；
 * 4. 在途超时；
 * 5. 软限位夹紧（越界不下发非法值）；
 * 6. 死区内不下发；
 * 7. 连续拒绝熔断与 reset；
 * 8. 驱动受理后状态滞后（保护窗口）不会一拍连发两帧；
 * 9. stop 必须经驱动端口；
 * 10. 仲裁器 + 适配器的逐拍闭环。
 */
class GimbalDriveAdapterTest {

    private class FakeDrive(
        var state: GimbalDriveState = GimbalDriveState.READY,
        var estimated: Double = 0.0,
        var acceptRotate: Boolean = true,
        var durationMs: Long = 800L,
        /** 真驱动 `rotate()` 只入队，状态翻 ROTATING 有延迟；置 false 可复现该滞后。 */
        var rotateFlipsState: Boolean = true,
    ) : GimbalDrivePort {
        val turns = mutableListOf<Pair<Double, Boolean>>()
        var rotateAttempts = 0
            private set
        var stopCount = 0
            private set

        override fun state(): GimbalDriveState = state
        override fun estimatedYawDeg(): Double = estimated
        override fun rotate(turnDeg: Double, clockwise: Boolean): Boolean {
            rotateAttempts += 1
            if (!acceptRotate) return false
            turns += turnDeg to clockwise
            estimated = (estimated + if (clockwise) -turnDeg else turnDeg)
            if (rotateFlipsState) state = GimbalDriveState.ROTATING
            return true
        }
        override fun estimateDurationMs(turnDeg: Double): Long = durationMs
        override fun stop(): Boolean {
            stopCount += 1
            state = GimbalDriveState.READY
            return true
        }

        /** 模拟设备转完回 DONE（端口层即 READY）。 */
        fun completeTurn() {
            state = GimbalDriveState.READY
        }
    }

    private class Clock { var now = 0L }

    private fun adapter(
        drive: GimbalDrivePort?,
        clock: Clock = Clock(),
        config: GimbalDriveConfig = GimbalDriveConfig(),
    ) = GimbalDriveAdapter(drive, config, nowMs = { clock.now })

    private fun GimbalDriveAdapter.out() = assertNotNull(lastOutcome)

    // ---------------------------------------------------------------- 1. 正常节奏

    @Test
    fun `absolute target becomes one relative frame and the next beat waits for DONE`() {
        val clock = Clock()
        val drive = FakeDrive()
        val sink = adapter(drive, clock)

        assertTrue(sink.apply(10.0, 0.0))
        assertEquals(GimbalDriveAdapter.Action.DISPATCHED, sink.out().action)
        assertEquals(listOf(10.0 to false), drive.turns) // 正值 = CCW = clockwise=false
        assertEquals(10.0, drive.estimated, 1e-9)
        assertTrue(sink.hasTurnInFlight)

        // ROTATING 期间新目标不下发。
        clock.now = 200
        assertTrue(sink.apply(12.0, 0.0))
        assertEquals(GimbalDriveAdapter.Action.HELD_IN_FLIGHT, sink.out().action)
        assertEquals(1, drive.turns.size)

        // 设备回 DONE（端口 READY）后，下一拍发的是相对增量 2°，不是 12°。
        clock.now = 900
        drive.completeTurn()
        assertTrue(sink.apply(12.0, 0.0))
        assertEquals(GimbalDriveAdapter.Action.DISPATCHED, sink.out().action)
        assertTrue(sink.out().completedPreviousTurn)
        assertEquals(2, drive.turns.size)
        assertEquals(2.0, drive.turns.last().first, 1e-9)
        assertTrue(sink.hasTurnInFlight)
    }

    @Test
    fun `pitch is validated but never dispatched because the hardware has no pitch axis`() {
        val clock = Clock()
        val drive = FakeDrive()
        val sink = adapter(drive, clock)

        assertTrue(sink.apply(10.0, 30.0))
        assertEquals(1, drive.turns.size)
        assertEquals(10.0, drive.turns[0].first, 1e-9)

        assertFalse(sink.apply(10.0, Double.NaN))
        assertEquals(GimbalDriveAdapter.Action.INVALID_TARGET, sink.out().action)
        assertEquals(1, drive.turns.size)
    }

    // ---------------------------------------------------------- 2. ROTATING 策略

    @Test
    fun `rotating drops the beat instead of queueing a stale target`() {
        val clock = Clock()
        val drive = FakeDrive()
        val sink = adapter(drive, clock)

        sink.apply(10.0, 0.0)
        // 在途期间目标反复变到 30°：只允许丢弃，不允许排队后补发 30°。
        clock.now = 300
        repeat(5) { sink.apply(30.0, 0.0) }
        assertEquals(1, drive.turns.size)
        assertEquals(GimbalDriveAdapter.Action.HELD_IN_FLIGHT, sink.out().action)

        clock.now = 900
        drive.completeTurn()
        assertTrue(sink.apply(30.0, 0.0))
        assertEquals(2, drive.turns.size)
        // 增量基于最新目标 30° - 当前估算 10° = 20°；被丢弃的中间拍没有留下"补发"。
        assertEquals(20.0, drive.turns.last().first, 1e-9)
        assertEquals(GimbalDriveAdapter.Action.DISPATCHED, sink.out().action)
    }

    @Test
    fun `a rotation owned by someone else is not reported as delivered`() {
        val clock = Clock()
        // The device is rotating before this adapter sent anything: a manual button or a stuck turn.
        val drive = FakeDrive(state = GimbalDriveState.ROTATING)
        val sink = adapter(drive, clock)

        assertFalse(sink.apply(10.0, 0.0))
        assertEquals(GimbalDriveAdapter.Action.HELD_IN_FLIGHT, sink.out().action)
        assertEquals(0, drive.turns.size)
        assertFalse(sink.hasTurnInFlight)
    }

    @Test
    fun `a lagging driver state cannot produce two frames in one beat cycle`() {
        val clock = Clock()
        val drive = FakeDrive(rotateFlipsState = false) // rotate 返回 true 但状态仍是 READY
        val sink = adapter(drive, clock)

        assertTrue(sink.apply(10.0, 0.0))
        assertEquals(1, drive.turns.size)

        clock.now = 50
        assertTrue(sink.apply(20.0, 0.0))
        assertEquals(GimbalDriveAdapter.Action.HELD_IN_FLIGHT, sink.out().action)
        assertEquals(1, drive.turns.size)

        // 过了保护窗口仍没看到 ROTATING：按完成处理，再走下一拍。
        clock.now = 200
        assertTrue(sink.apply(20.0, 0.0))
        assertEquals(2, drive.turns.size)
        assertEquals(10.0, drive.turns.last().first, 1e-9)
        assertTrue(sink.out().completedPreviousTurn)
    }

    // ------------------------------------------------------------ 3. 断链降级

    @Test
    fun `link loss mid-flight degrades honestly and the estimate survives`() {
        val clock = Clock()
        val drive = FakeDrive()
        val sink = adapter(drive, clock)

        sink.apply(10.0, 0.0)
        drive.state = GimbalDriveState.UNAVAILABLE
        clock.now = 500

        assertFalse(sink.apply(10.0, 0.0))
        assertEquals(GimbalDriveAdapter.Action.LINK_LOST, sink.out().action)
        assertFalse(sink.hasTurnInFlight)
        assertEquals(10.0, drive.estimated, 1e-9) // 受理时已累加，断链不抹掉
        assertEquals(1, drive.turns.size)

        // 重连后从估算角继续，只补差量。
        drive.state = GimbalDriveState.READY
        clock.now = 900
        assertTrue(sink.apply(12.0, 0.0))
        assertEquals(2.0, drive.turns.last().first, 1e-9)
    }

    @Test
    fun `an unavailable drive from the start never pretends to move`() {
        val clock = Clock()
        val drive = FakeDrive(state = GimbalDriveState.UNAVAILABLE)
        val sink = adapter(drive, clock)

        assertFalse(sink.apply(10.0, 0.0))
        assertEquals(GimbalDriveAdapter.Action.LINK_LOST, sink.out().action)
        assertEquals(0, drive.turns.size)
        assertEquals(0.0, drive.estimated, 1e-9)
    }

    // -------------------------------------------------------------- 4. 超时

    @Test
    fun `a stuck rotation times out, then resumes once the drive reports ready`() {
        val clock = Clock()
        val drive = FakeDrive(durationMs = 800L)
        val sink = adapter(drive, clock) // doneSlackMs 默认 1200 → 预期 2000ms

        sink.apply(10.0, 0.0)

        clock.now = 2_100 // 超过 800 + 1200
        assertFalse(sink.apply(15.0, 0.0))
        assertEquals(GimbalDriveAdapter.Action.DONE_TIMEOUT, sink.out().action)
        assertTrue(sink.out().previousTurnTimedOut)
        assertFalse(sink.hasTurnInFlight)

        // 设备仍未停：继续丢弃，且这一拍没有下发任何东西，不能报 delivered=true。
        clock.now = 2_200
        assertFalse(sink.apply(15.0, 0.0))
        assertEquals(GimbalDriveAdapter.Action.HELD_IN_FLIGHT, sink.out().action)
        assertEquals(1, drive.turns.size)

        // 设备结束、驱动 READY：从估算角 10° 补到 15°。
        clock.now = 2_400
        drive.completeTurn()
        assertTrue(sink.apply(15.0, 0.0))
        assertEquals(2, drive.turns.size)
        assertEquals(5.0, drive.turns.last().first, 1e-9)
    }

    // -------------------------------------------------------- 5. 限位 / 6. 死区

    @Test
    fun `out-of-range targets clamp to the soft limits instead of sending illegal angles`() {
        val clock = Clock()
        val drive = FakeDrive()
        val sink = adapter(drive, clock) // 默认 ±90°

        assertTrue(sink.apply(120.0, 0.0))
        assertEquals(90.0, drive.turns.single().first, 1e-9)
        assertEquals(false, drive.turns.single().second)
        assertEquals(90.0, drive.estimated, 1e-9)

        clock.now = 900
        drive.completeTurn()
        // 目标 130° 仍被夹到 90°，已在限位：本拍不下发。
        assertTrue(sink.apply(130.0, 0.0))
        assertEquals(GimbalDriveAdapter.Action.NOOP_DEADZONE, sink.out().action)
        assertEquals(1, drive.turns.size)
    }

    @Test
    fun `negative targets clamp to the lower limit and turn clockwise`() {
        val clock = Clock()
        val drive = FakeDrive()
        val sink = adapter(drive, clock)

        assertTrue(sink.apply(-120.0, 0.0))
        assertEquals(90.0, drive.turns.single().first, 1e-9)
        assertTrue(drive.turns.single().second)
        assertEquals(-90.0, drive.estimated, 1e-9)
    }

    @Test
    fun `a target inside the dead zone sends nothing and is not a failure`() {
        val clock = Clock()
        val drive = FakeDrive()
        val sink = adapter(drive, clock) // deadZone 默认 1.0°

        assertTrue(sink.apply(0.5, 0.0))
        assertEquals(GimbalDriveAdapter.Action.NOOP_DEADZONE, sink.out().action)
        assertEquals(0, drive.turns.size)
        assertEquals(0, drive.rotateAttempts)
    }

    // ------------------------------------------------------ 7. 连续拒绝 / 熔断

    @Test
    fun `consecutive rejects latch and stop hammering until reset`() {
        val clock = Clock()
        val drive = FakeDrive(acceptRotate = false)
        val sink = adapter(drive, clock) // maxConsecutiveRejects = 3

        assertFalse(sink.apply(10.0, 0.0))
        assertEquals(GimbalDriveAdapter.Action.DRIVE_REJECTED, sink.out().action)
        assertFalse(sink.apply(10.0, 0.0))
        assertEquals(GimbalDriveAdapter.Action.DRIVE_REJECTED, sink.out().action)
        assertFalse(sink.apply(10.0, 0.0))
        assertEquals(GimbalDriveAdapter.Action.FAULT_LATCHED, sink.out().action)
        assertTrue(sink.isLatched)
        assertEquals(3, drive.rotateAttempts)

        // 熔断后不再尝试。
        clock.now = 100
        assertFalse(sink.apply(10.0, 0.0))
        assertEquals(GimbalDriveAdapter.Action.FAULT_LATCHED, sink.out().action)
        assertEquals(3, drive.rotateAttempts)

        sink.reset()
        drive.acceptRotate = true
        assertTrue(sink.apply(10.0, 0.0))
        assertEquals(GimbalDriveAdapter.Action.DISPATCHED, sink.out().action)
        assertEquals(4, drive.rotateAttempts)
        assertEquals(listOf(10.0 to false), drive.turns)
    }

    @Test
    fun `a successful dispatch resets the reject counter`() {
        val clock = Clock()
        val drive = FakeDrive()
        val sink = adapter(drive, clock)

        drive.acceptRotate = false
        sink.apply(10.0, 0.0)
        sink.apply(10.0, 0.0)
        assertEquals(2, sink.consecutiveRejectCount)

        // 设备回 DONE，下一次受理成功 → 计数清零。
        clock.now = 200
        drive.stepReady()
        drive.acceptRotate = true
        assertTrue(sink.apply(10.0, 0.0))
        assertEquals(0, sink.consecutiveRejectCount)
    }

    private fun FakeDrive.stepReady() {
        state = GimbalDriveState.READY
    }

    // -------------------------------------------------------------- 8. stop

    @Test
    fun `stop routes through the driver and clears the in-flight flag`() {
        val clock = Clock()
        val drive = FakeDrive()
        val sink = adapter(drive, clock)

        sink.apply(10.0, 0.0)
        assertTrue(sink.hasTurnInFlight)

        assertTrue(sink.stop())
        assertEquals(GimbalDriveAdapter.Action.STOPPED, sink.out().action)
        assertEquals(1, drive.stopCount)
        assertFalse(sink.hasTurnInFlight)
    }

    @Test
    fun `stop without a port does not fabricate success`() {
        val sink = adapter(null)
        assertFalse(sink.stop())
        assertEquals(GimbalDriveAdapter.Action.NO_PORT, sink.out().action)
    }

    // ------------------------------------------------------ 9. 无端口 / 非法值

    @Test
    fun `no port and non-finite values are refused with explicit tokens`() {
        val sink = adapter(null)
        assertFalse(sink.apply(10.0, 0.0))
        assertEquals("NO_PORT", sink.out().token)
        assertContains(sink.out().detail, "没有注入")

        val clock = Clock()
        val drive = FakeDrive()
        val withDrive = adapter(drive, clock)
        assertFalse(withDrive.apply(Double.NaN, 0.0))
        assertEquals(GimbalDriveAdapter.Action.INVALID_TARGET, withDrive.out().action)
        assertEquals("INVALID_TARGET", withDrive.out().action.name)

        drive.estimated = Double.NaN
        assertFalse(withDrive.apply(10.0, 0.0))
        assertEquals(GimbalDriveAdapter.Action.ESTIMATE_INVALID, withDrive.out().action)
        assertEquals(0, drive.turns.size)
    }

    @Test
    fun `every outcome carries a readable detail`() {
        val clock = Clock()
        val drive = FakeDrive()
        val sink = adapter(drive, clock)
        sink.apply(10.0, 0.0)
        assertContains(sink.out().detail, "派发")
    }

    // ------------------------------------------------- 10. 与仲裁器的逐拍闭环

    @Test
    fun `arbiter plus adapter close the loop beat by beat`() {
        val clock = Clock()
        val drive = FakeDrive(durationMs = 200L)
        val sink = adapter(
            drive,
            clock,
            GimbalDriveConfig(doneSlackMs = 0L, minFlightGuardMs = 150L),
        )
        val arbiter = GimbalArbiter(
            GimbalArbiterConfig(
                limits = GimbalLimits(
                    maxYawRateDps = 45.0,
                    maxPitchRateDps = 30.0,
                    damping = 0.35,
                    yawDeadZoneDeg = 1.0,
                    nominalTickMs = 100L,
                    maxTickGapMs = 250L,
                ),
                manualReleaseMs = 3_000L,
            ),
            sink,
        )
        assertTrue(arbiter.request(GimbalPriority.AI, GimbalTarget(20.0, 0.0), 0, "brain")
            is GimbalArbiter.Decision.Accepted)

        var last = arbiter.tick(clock.now)
        assertTrue(last.delivered, "第一拍应下发")
        assertFalse(last.degraded)

        // 每一拍之间模拟"设备已回 DONE"，让适配层走完 下发 → 等 DONE → 下一拍。
        repeat(12) {
            clock.now += 500
            drive.completeTurn()
            last = arbiter.tick(clock.now)
            assertTrue(last.delivered, "第 ${it + 2} 拍应正常处理：${sink.lastOutcome}")
            assertFalse(last.degraded)
        }

        assertEquals(20.0, arbiter.currentYawDeg, 1.5)
        assertTrue(drive.turns.size >= 3, "必须真的是多帧逼近，实际 ${drive.turns.size}")
        assertTrue(drive.turns.all { it.first > 0.0 && it.first <= 90.0 })
    }
}
