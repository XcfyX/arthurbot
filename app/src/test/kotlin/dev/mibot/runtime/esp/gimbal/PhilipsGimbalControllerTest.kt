package dev.mibot.runtime.esp.gimbal

import dev.mibot.runtime.esp.gimbal.PhilipsGimbalController.Channel
import dev.mibot.runtime.esp.gimbal.PhilipsGimbalController.State
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 云台协议与状态策略的纯逻辑测试。
 *
 * 控制器只做 GATT 收发，帧、角度、拒绝规则和 DONE 去重都在 [GimbalProtocol] /
 * [GimbalActionTracker] 里，所以这些用例不需要 Android 运行时，也不需要真机 BLE。
 */
class PhilipsGimbalControllerTest {

    private fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02X".format(it) }

    private fun bytes(text: String): ByteArray {
        val clean = text.filter { !it.isWhitespace() }
        require(clean.length % 2 == 0) { "odd hex length" }
        return ByteArray(clean.length / 2) { i ->
            clean.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
    }

    /** 雷军 2026-11-24 在 VC10 真机抓到的两帧：同一次 45° 右转的启动与完成。 */
    private val realStartFrame = "111011010208020001030188"
    private val realDoneFrame = "111011010208020001030288"

    // ---------------------------------------------------------------- 帧构造

    @Test
    fun `frame is exactly 17 bytes with the fixed header and no checksum`() {
        val frame = GimbalProtocol.buildFrame(45f, clockwise = true, channelCode = Channel.FAST.code)
        assertEquals(17, frame.size)
        // 帧头 11 01 55 01，子类型 02 08 —— 任何一位改动整帧都会被设备丢弃。
        assertEquals("110155010208", hex(frame.copyOfRange(0, 6)))
        // 尾部 00 0D 0A：无校验和，正文全部由即时常量或参数写入。
        assertEquals("000D0A", hex(frame.copyOfRange(14, 17)))
        assertEquals(0x00, frame[14].toInt())
        assertEquals(0x0D, frame[15].toInt())
        assertEquals(0x0A, frame[16].toInt())
    }

    @Test
    fun `45 degrees clockwise matches the captured wire frame`() {
        // 真机日志样例：rotateGimbal(45f, clockwise = true, FAST)
        assertEquals(
            "1101550102080200000388888888000D0A",
            hex(GimbalProtocol.buildFrame(45f, clockwise = true, channelCode = Channel.FAST.code)),
        )
    }

    @Test
    fun `counter clockwise writes direction byte 0x01`() {
        // 真机日志样例：rotateGimbal(45f, clockwise = false, FAST)
        assertEquals(
            "1101550102080200010388888888000D0A",
            hex(GimbalProtocol.buildFrame(45f, clockwise = false, channelCode = Channel.FAST.code)),
        )
    }

    @Test
    fun `angle scaling matches the verified round trip table`() {
        assertEquals(0x0000, GimbalProtocol.rawAngle(0f))
        assertEquals(0x0100, GimbalProtocol.rawAngle(22.5f))
        assertEquals(0x0200, GimbalProtocol.rawAngle(45f))
        assertEquals(0x0400, GimbalProtocol.rawAngle(90f))
        assertEquals(0x0800, GimbalProtocol.rawAngle(180f))
        assertEquals(0x1000, GimbalProtocol.rawAngle(360f))
    }

    @Test
    fun `angle bytes are big endian and unsigned`() {
        val frame = GimbalProtocol.buildFrame(180f, clockwise = true, channelCode = Channel.MEDIUM.code)
        assertEquals(0x08, frame[6].toInt())
        assertEquals(0x00, frame[7].toInt())
        assertEquals(0x04, frame[9].toInt())
    }

    @Test
    fun `stop frame matches the captured wire bytes`() {
        assertEquals(
            "1101550102080000010088888888000D0A",
            hex(GimbalProtocol.stopFrame()),
        )
        assertEquals(17, GimbalProtocol.stopFrame().size)
    }

    @Test
    fun `channel codes match the verified byte values`() {
        assertEquals(0x01, Channel.SLOW.code)
        assertEquals(0x02, Channel.SLOWEST.code)
        assertEquals(0x03, Channel.FAST.code)
        assertEquals(0x04, Channel.MEDIUM.code)
        // 未知码回落 FAST，若静默返回其它值会发到"只启动不完成"的通道。
        assertEquals(Channel.FAST, Channel.of(0x08))
    }

    // -------------------------------------------------------------- 角度准入

    @Test
    fun `negative angle is folded to positive and its direction flipped`() {
        val r = GimbalProtocol.normalizeTurn(-45f, clockwise = false) as GimbalProtocol.Turn.Valid
        assertEquals(45f, r.degrees, 0f)
        assertTrue(r.clockwise)
        val s = GimbalProtocol.normalizeTurn(-45f, clockwise = true) as GimbalProtocol.Turn.Valid
        assertEquals(45f, s.degrees, 0f)
        assertFalse(s.clockwise)
    }

    @Test
    fun `out of range angles are rejected before any frame is built`() {
        assertTrue(GimbalProtocol.normalizeTurn(400f, true) is GimbalProtocol.Turn.Rejected)
        assertTrue(GimbalProtocol.normalizeTurn(-400f, false) is GimbalProtocol.Turn.Rejected)
        // 小于 0.1° 也拒绝：规格里没有"微调 0.05°"。
        assertTrue(GimbalProtocol.normalizeTurn(0.05f, true) is GimbalProtocol.Turn.Rejected)
        assertTrue(GimbalProtocol.normalizeTurn(0f, true) is GimbalProtocol.Turn.Rejected)
    }

    @Test
    fun `non finite angles are rejected`() {
        val nan = GimbalProtocol.normalizeTurn(Float.NaN, true) as GimbalProtocol.Turn.Rejected
        assertEquals("NON_FINITE_ANGLE", nan.reason)
        assertTrue(GimbalProtocol.normalizeTurn(Float.POSITIVE_INFINITY, true) is GimbalProtocol.Turn.Rejected)
        assertTrue(GimbalProtocol.normalizeTurn(Float.NEGATIVE_INFINITY, false) is GimbalProtocol.Turn.Rejected)
    }

    @Test
    fun `duration estimate keeps the measured fast-channel timing`() {
        // 45° / 34.3 °/s ≈ 1312 ms，加 400 ms 回包余量 = 1712 ms（与真机 expect 一致）。
        assertEquals(1712L, GimbalProtocol.estimateDurationMs(45f, Channel.FAST.dps))
        assertEquals(1712L + 1200L, GimbalProtocol.timeoutMs(45f, Channel.FAST.dps))
        // 估计值不参与安全判定，但必须随通道变化。
        assertNotEquals(
            GimbalProtocol.estimateDurationMs(45f, Channel.FAST.dps),
            GimbalProtocol.estimateDurationMs(45f, Channel.SLOW.dps),
        )
    }

    // ------------------------------------------------------------ 回包解析

    @Test
    fun `the captured start frame parses as tag 0x01 with direction byte 0x01`() {
        val reply = GimbalProtocol.parseReply(bytes(realStartFrame)) as GimbalProtocol.Reply.Accepted
        assertEquals(GimbalProtocol.TAG_START, reply.tag)
        assertEquals(0x01, reply.direction)
        // 旧实现读 byte[11]，真机帧里那是 0x88 填充，于是启动帧也被忽略。
        assertNotEquals(0x88, reply.tag)
    }

    @Test
    fun `the captured done frame parses as tag 0x02 and the two frames differ only there`() {
        val start = bytes(realStartFrame)
        val done = bytes(realDoneFrame)
        assertEquals(start.size, done.size)
        val differing = start.indices.filter { start[it] != done[it] }
        assertEquals(listOf(GimbalProtocol.TAG_INDEX), differing)
        val reply = GimbalProtocol.parseReply(done) as GimbalProtocol.Reply.Accepted
        assertEquals(GimbalProtocol.TAG_DONE, reply.tag)
        assertEquals(0x01, reply.direction)
    }

    @Test
    fun `the real replies are 12 bytes and must still be accepted`() {
        assertEquals(12, bytes(realDoneFrame).size)
        assertTrue(bytes(realDoneFrame).size < GimbalProtocol.FRAME_BYTES)
        // 发送帧是 17 字节，回包只到 T1 加一个填充字节；按发送帧长度去卡会把真机回包全丢掉。
        assertTrue(GimbalProtocol.parseReply(bytes(realStartFrame)) is GimbalProtocol.Reply.Accepted)
        assertTrue(GimbalProtocol.parseReply(bytes(realDoneFrame)) is GimbalProtocol.Reply.Accepted)
    }

    @Test
    fun `short and foreign frames are ignored, never treated as progress`() {
        val short = GimbalProtocol.parseReply(ByteArray(11)) as GimbalProtocol.Reply.Ignored
        assertEquals("SHORT len=11", short.reason)
        assertTrue(GimbalProtocol.parseReply(ByteArray(16)) is GimbalProtocol.Reply.Ignored)
        // 发送帧原样回显（byte[1]=0x01）不是应答，不能推进状态。
        val echo = GimbalProtocol.parseReply(GimbalProtocol.buildFrame(45f, true, Channel.FAST.code))
            as GimbalProtocol.Reply.Ignored
        assertTrue(echo.reason.startsWith("NOT_A_REPLY"))
    }

    // ------------------------------------------ 回包 → 状态迁移（不依赖兜底定时器）

    @Test
    fun `start then done finishes the action at the real timing, not at the timeout`() {
        // 真机：09:52:31.462 收到 0x01，09:52:32.745 收到 0x02，间隔 1283 ms；
        // 45°/34.3°/s 的预期时长是 1712 ms（含 400 ms 余量）。
        val tracker = GimbalActionTracker()
        val seq = tracker.beginAction()
        assertEquals(1, seq)
        val startReply = GimbalProtocol.parseReply(bytes(realStartFrame)) as GimbalProtocol.Reply.Accepted
        val doneReply = GimbalProtocol.parseReply(bytes(realDoneFrame)) as GimbalProtocol.Reply.Accepted
        val expect = 1712L

        assertEquals(ReplyDecision.Start, tracker.decide(startReply.tag, 20, expect))
        val done = tracker.decide(doneReply.tag, 1283, expect) as ReplyDecision.Done
        assertTrue("完成帧到达时必须立即投递 DONE，不能等 DONE_TIMEOUT", done.deliver)
        assertEquals(seq, done.sequence)
        assertTrue(tracker.isDoneDelivered(seq))
        // 同一条完成帧重复到达（回包与兜底定时器竞争）只投递一次。
        assertEquals(false, (tracker.decide(doneReply.tag, 1300, expect) as ReplyDecision.Done).deliver)
    }

    @Test
    fun `a late done from the previous action does not finish the new one`() {
        val tracker = GimbalActionTracker()
        val first = tracker.beginAction()
        assertEquals(ReplyDecision.Start, tracker.decide(0x01, 10, 1712))
        assertTrue((tracker.decide(0x02, 1300, 1712) as ReplyDecision.Done).deliver)

        val second = tracker.beginAction()
        // 新动作刚开始（还没收到自己的 0x01），上一条动作迟到的 0x02 到达：必须忽略。
        val stale = tracker.decide(0x02, 40, 1712) as ReplyDecision.Ignore
        assertTrue(stale.reason.startsWith("STALE_DONE"))
        assertFalse(tracker.isDoneDelivered(second))
        // 新动作自己的启动帧与完成帧照常生效。
        assertEquals(ReplyDecision.Start, tracker.decide(0x01, 60, 1712))
        assertTrue((tracker.decide(0x02, 1283, 1712) as ReplyDecision.Done).deliver)
        assertEquals(first + 1, second)
    }

    @Test
    fun `a done without a start frame is only accepted once the turn should be over`() {
        val tracker = GimbalActionTracker()
        tracker.beginAction()
        // 启动帧丢了（BLE 通知偶发丢失）：动作未走完前的 0x02 不可信。
        assertTrue((tracker.decide(0x02, 200, 1712) as ReplyDecision.Ignore).reason.startsWith("STALE_DONE"))
        // 走到预期时长之后，兜底定时器本来也该报 DONE，这时认回包不会提前结束动作。
        assertTrue((tracker.decide(0x02, 1800, 1712) as ReplyDecision.Done).deliver)
    }

    @Test
    fun `a stop frame with no start reply accepts its own done immediately`() {
        val tracker = GimbalActionTracker()
        tracker.beginAction()
        // 停止帧预期时长 0：设备可能不回 0x01，直接 0x02 是正常路径。
        assertTrue((tracker.decide(0x02, 149, 0) as ReplyDecision.Done).deliver)
    }

    @Test
    fun `an unknown tag is ignored instead of guessed`() {
        val tracker = GimbalActionTracker()
        tracker.beginAction()
        assertTrue((tracker.decide(0x88, 100, 1712) as ReplyDecision.Ignore).reason.startsWith("UNKNOWN_TAG"))
    }

    @Test
    fun `a start frame arriving after the action already finished is ignored`() {
        val tracker = GimbalActionTracker()
        tracker.beginAction()
        assertTrue((tracker.decide(0x02, 1800, 1712) as ReplyDecision.Done).deliver)
        val late = tracker.decide(0x01, 100, 1712) as ReplyDecision.Ignore
        assertTrue(late.reason.startsWith("START_AFTER_DONE"))
        assertFalse(tracker.isDoneDelivered(tracker.actionSequence + 1))
    }

    // -------------------------------------------- DONE 与第二次 rotate（硬指标）

    @Test
    fun `a second turn is dispatchable as soon as the first reports DONE`() {
        // READY：第一条动作可以下发。
        assertTrue(canDispatchTurn(State.READY))
        // ROTATING：UI 必须禁用旋转类按钮，否则连点会覆盖当前动作。
        assertFalse(canDispatchTurn(State.ROTATING))
        // 收到 0x02 → DONE。这里曾经是死锁点：gimbalReady 只认 READY，动作完成后按钮永久禁用。
        assertTrue(canDispatchTurn(State.DONE))

        // 序号推进证明第二次 rotate 能真的下发（不是靠"断开重连"恢复）。
        val tracker = GimbalActionTracker()
        assertEquals(1, tracker.beginAction())
        assertTrue(tracker.deliverDone(tracker.actionSequence))
        assertEquals(2, tracker.beginAction())
    }

    @Test
    fun `connecting, disconnected and error states refuse dispatch`() {
        assertFalse(canDispatchTurn(State.DISCONNECTED))
        assertFalse(canDispatchTurn(State.CONNECTING))
        assertFalse(canDispatchTurn(State.ERROR))
    }

    @Test
    fun `the reply and the fallback timer share one DONE gate`() {
        val tracker = GimbalActionTracker()
        val seq = tracker.beginAction()
        // 0x02 回包先到。
        assertTrue(tracker.deliverDone(seq))
        // 兜底定时器随后到期：同一次动作不能推第二个 DONE。
        assertFalse(tracker.deliverDone(seq))
    }

    @Test
    fun `a failed write closes the action so the fallback cannot report DONE`() {
        // B1b-15: a GATT write failure publishes ERROR. If the fallback timer armed by the same
        // action stayed alive, it would later publish DONE and overwrite that ERROR.
        val tracker = GimbalActionTracker()
        val seq = tracker.beginAction()
        assertEquals(ReplyDecision.Start, tracker.decide(0x01, 10, 1712))
        tracker.abortAction()
        assertTrue("the action is already settled, so its fallback must not deliver",
            tracker.isDoneDelivered(seq))
        // A late completion frame for the failed action is deduplicated, never a fresh DONE.
        assertFalse((tracker.decide(0x02, 1800, 1712) as ReplyDecision.Done).deliver)
        // A new action is still startable afterwards.
        val next = tracker.beginAction()
        assertEquals(ReplyDecision.Start, tracker.decide(0x01, 10, 1712))
        assertTrue((tracker.decide(0x02, 1800, 1712) as ReplyDecision.Done).deliver)
        assertEquals(seq + 1, next)
    }

    @Test
    fun `a late completion from an earlier action does not finish the current one`() {
        val tracker = GimbalActionTracker()
        val first = tracker.beginAction()
        tracker.deliverDone(first)
        val second = tracker.beginAction()
        // 旧动作迟到的 0x02 被去重门挡掉；当前动作的完成仍未投递。
        assertFalse(tracker.deliverDone(first))
        assertFalse(tracker.isDoneDelivered(second))
        assertTrue(tracker.deliverDone(second))
    }

    // ---------------------------------------------------------------- 停止准入

    @Test
    fun `stop is refused when no link is connected`() {
        val decision = GimbalProtocol.decideStop(hasLink = false, hasWriteCharacteristic = false)
        val refused = decision as GimbalProtocol.StopDecision.Refused
        assertEquals("NOT_CONNECTED", refused.reason)
        val noChar = GimbalProtocol.decideStop(hasLink = true, hasWriteCharacteristic = false)
            as GimbalProtocol.StopDecision.Refused
        assertEquals("CHARACTERISTIC_MISSING", noChar.reason)
    }

    @Test
    fun `stop is allowed on a live link with a writable characteristic`() {
        assertEquals(GimbalProtocol.StopDecision.Send, GimbalProtocol.decideStop(true, true))
    }
}
