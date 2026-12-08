package dev.mibot.core.voice

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * TTS 队列：优先级、barge-in、STOP 清队、单条长度上限、重试上限；
 * fake 播放器断言并发与取消的确定性（同一时刻只有一条 current）。
 */
class TtsQueueTest {

    private fun queue(
        output: SpeechOutputService = FakeSpeechOutput(),
        config: TtsQueueConfig = TtsQueueConfig(),
    ) = TtsQueue(output, config)

    // ---- 长度上限 -------------------------------------------------------------------------

    @Test
    fun `空白与超长文本直接拒绝不截断`() {
        val q = queue(config = TtsQueueConfig(maxChars = 10))
        assertFalse(q.enqueue("   ").accepted)
        assertEquals(TtsDropReason.BLANK, q.enqueue("\t\n").dropReason)
        val tooLong = q.enqueue("一二三四五六七八九十一").dropReason
        assertEquals(TtsDropReason.TOO_LONG, tooLong)
        assertEquals(0, q.pendingCount())
        assertEquals(3, q.stats().rejected, "三次拒绝都计入")
    }

    @Test
    fun `临界长度接受 正好等于上限`() {
        val q = queue(config = TtsQueueConfig(maxChars = 8))
        assertTrue(q.enqueue("一二三四五六七八").accepted)
        assertEquals(1, q.pendingCount())
    }

    // ---- 优先级 ---------------------------------------------------------------------------

    @Test
    fun `同级 FIFO 高优先级插队`() {
        val q = queue()
        q.enqueue("甲", TtsQueue.Priority.AI)
        q.enqueue("乙", TtsQueue.Priority.AI)
        q.enqueue("丙", TtsQueue.Priority.USER)
        val order = mutableListOf<String>()
        for (i in 1..3) {
            val outcome = kotlinx.coroutines.runBlocking { q.dequeue() } as TtsQueue.Outcome.Started
            order += outcome.text
            q.finish()
        }
        assertEquals(listOf("丙", "甲", "乙"), order)
    }

    @Test
    fun `SAFETY 最高 先播`() {
        val q = queue()
        q.enqueue("环境播报", TtsQueue.Priority.AMBIENT)
        q.enqueue("安全播报", TtsQueue.Priority.SAFETY)
        val first = kotlinx.coroutines.runBlocking { q.dequeue() } as TtsQueue.Outcome.Started
        assertEquals("安全播报", first.text)
        assertEquals(TtsQueue.Priority.SAFETY, first.priority)
    }

    // ---- barge-in -------------------------------------------------------------------------

    @Test
    fun `更高优先级打断正在播放的条目并停播`() {
        val output = FakeSpeechOutput()
        val q = queue(output)
        q.enqueue("很长的环境播报", TtsQueue.Priority.AMBIENT)
        val started = kotlinx.coroutines.runBlocking { q.dequeue() } as TtsQueue.Outcome.Started
        assertEquals(started.id, q.currentId())

        val barged = q.enqueue("用户打断", TtsQueue.Priority.USER)
        assertTrue(barged.accepted)
        assertTrue(barged.interrupted)
        assertEquals(started.id, barged.replacedId)
        assertEquals(1, q.stats().drops[TtsDropReason.INTERRUPTED])
        assertEquals(1, output.stops, "打断必须调用播放器 stop")
        assertEquals(1, q.stats().interrupted)
        assertNull(q.currentId(), "被中断的条目不再是 current")
        assertEquals(1, q.pendingCount(), "新条目成为下一条待播")
    }

    @Test
    fun `同级入队不打断当前正在播放的条目`() {
        val q = queue()
        q.enqueue("第一句", TtsQueue.Priority.USER)
        kotlinx.coroutines.runBlocking { q.dequeue() }
        val second = q.enqueue("第二句", TtsQueue.Priority.USER)
        assertTrue(second.accepted)
        assertFalse(second.interrupted)
        assertTrue(q.currentId() != null, "同级不能切掉正在说的话")
        assertEquals(1, q.pendingCount())
    }

    @Test
    fun `低优先级入队不打断`() {
        val q = queue()
        q.enqueue("用户说话", TtsQueue.Priority.USER)
        kotlinx.coroutines.runBlocking { q.dequeue() }
        assertFalse(q.enqueue("环境杂音", TtsQueue.Priority.AMBIENT).interrupted)
    }

    // ---- STOP ----------------------------------------------------------------------------

    @Test
    fun `STOP 停播清队并锁存`() {
        val output = FakeSpeechOutput()
        val q = queue(output)
        q.enqueue("一句", TtsQueue.Priority.USER)
        q.enqueue("二句", TtsQueue.Priority.AI)
        q.enqueue("三句", TtsQueue.Priority.AMBIENT)
        kotlinx.coroutines.runBlocking { q.dequeue() }

        assertEquals(2, q.stopAll(), "清掉两条待播")
        assertTrue(q.isStopLatched)
        assertEquals(0, q.pendingCount())
        assertNull(q.currentId())
        assertEquals(1, output.stops)
        assertEquals(2, q.stats().drops[TtsDropReason.CLEARED_BY_STOP])

        val blocked = q.enqueue("STOP 之后不能再播", TtsQueue.Priority.SAFETY)
        assertFalse(blocked.accepted)
        assertEquals(TtsDropReason.STOP_LATCHED, blocked.dropReason)
    }

    @Test
    fun `STOP 后必须显式 resume 才能再播 且不会重播旧文本`() {
        val q = queue()
        q.enqueue("旧文本", TtsQueue.Priority.AI)
        q.stopAll()
        assertTrue(q.resume(), "resume 返回是否解除过锁存")
        assertFalse(q.isStopLatched)
        val outcome = kotlinx.coroutines.runBlocking { q.dequeue() }
        assertEquals(TtsQueue.Outcome.Idle("EMPTY"), outcome, "旧文本已清，不会自动重播")
        assertTrue(q.enqueue("新文本", TtsQueue.Priority.USER).accepted)
    }

    @Test
    fun `STOP 时没有在播也不算打断`() {
        val q = queue()
        q.stopAll()
        assertEquals(0, q.stats().interrupted)
    }

    @Test
    fun `STOP 在播报途中到达必须取消当前清空待播且不重试`() = runBlocking {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val speaks = AtomicInteger()
        var stops = 0
        val output = object : SpeechOutputService {
            override suspend fun speak(text: String): Boolean {
                speaks.incrementAndGet()
                entered.countDown()
                release.await(5, TimeUnit.SECONDS)
                // A real engine's speak returns as soon as stop() interrupts it; false here also
                // proves the cancelled item is not put through the retry path.
                return false
            }

            override fun stop() { stops++ }
        }
        val q = queue(output, TtsQueueConfig(maxAttempts = 2))
        q.enqueue("正在播", TtsQueue.Priority.USER)
        q.enqueue("待播一", TtsQueue.Priority.AI)
        q.enqueue("待播二", TtsQueue.Priority.AMBIENT)

        val playing = async(Dispatchers.Default) { q.dequeue() }
        assertTrue(entered.await(5, TimeUnit.SECONDS), "the first dequeue never reached the player")
        val currentId = assertNotNull(q.currentId())
        assertEquals(2, q.stopAll(), "STOP must clear both queued items")
        assertTrue(q.isStopLatched)
        assertEquals(0, q.pendingCount())
        assertNull(q.currentId())
        assertEquals(1, stops, "STOP must reach the player while it is still speaking")
        release.countDown()

        val outcome = withTimeout(5_000) { playing.await() }
        assertEquals(TtsQueue.Outcome.Dropped(currentId, TtsDropReason.CANCELLED), outcome,
            "STOP during playback cancels the in-flight item; it must not become a retry")
        assertEquals(2, q.stats().drops[TtsDropReason.CLEARED_BY_STOP], "both queued items were cleared by STOP")
        val afterStop = q.enqueue("STOP 之后", TtsQueue.Priority.SAFETY)
        assertFalse(afterStop.accepted)
        assertEquals(TtsDropReason.STOP_LATCHED, afterStop.dropReason)
    }

    // ---- 重试 -----------------------------------------------------------------------------

    @Test
    fun `播放失败按上限重试后丢弃`() {
        val output = FakeSpeechOutput(accept = { false })
        val q = queue(output, TtsQueueConfig(maxAttempts = 2))
        q.enqueue("播不出来", TtsQueue.Priority.AI)
        val first = kotlinx.coroutines.runBlocking { q.dequeue() } as TtsQueue.Outcome.Retrying
        assertEquals(1, first.attempts)
        assertEquals(1, q.stats().retried)
        assertEquals(1, q.pendingCount(), "重试条目重新排队")

        val second = kotlinx.coroutines.runBlocking { q.dequeue() }
        assertTrue(second is TtsQueue.Outcome.Dropped)
        assertEquals(TtsDropReason.TOO_MANY_ATTEMPTS, (second as TtsQueue.Outcome.Dropped).reason)
        assertEquals(0, q.pendingCount())
        assertTrue(output.spoken.isEmpty())
    }

    @Test
    fun `播放失败一次后成功则正常播`() {
        var calls = 0
        val output = FakeSpeechOutput(accept = { calls++; calls > 1 })
        val q = queue(output)
        q.enqueue("第二次才成功", TtsQueue.Priority.USER)
        kotlinx.coroutines.runBlocking { q.dequeue() }
        val second = kotlinx.coroutines.runBlocking { q.dequeue() }
        assertTrue(second is TtsQueue.Outcome.Started)
        assertEquals(1, output.spoken.size)
        q.finish()
        assertEquals(1, q.stats().spoken)
    }

    @Test
    fun `播放抛异常按失败处理`() {
        val output = object : SpeechOutputService {
            override suspend fun speak(text: String): Boolean = throw IllegalStateException("引擎崩了")
            override fun stop() {}
        }
        val q = queue(output, TtsQueueConfig(maxAttempts = 1))
        q.enqueue("x", TtsQueue.Priority.AI)
        val outcome = kotlinx.coroutines.runBlocking { q.dequeue() }
        assertTrue(outcome is TtsQueue.Outcome.Dropped)
        assertEquals(TtsDropReason.TOO_MANY_ATTEMPTS, (outcome as TtsQueue.Outcome.Dropped).reason)
    }

    // ---- 单飞 / 确定性 ----------------------------------------------------------------------

    @Test
    fun `同一时刻只有一条 current 未 finish 前不取下一段`() {
        val output = FakeSpeechOutput()
        val q = queue(output)
        q.enqueue("甲", TtsQueue.Priority.AI)
        q.enqueue("乙", TtsQueue.Priority.AI)
        kotlinx.coroutines.runBlocking { q.dequeue() }
        assertEquals(TtsQueue.Outcome.Idle("PLAYING"), kotlinx.coroutines.runBlocking { q.dequeue() })
        assertEquals(listOf("甲"), output.spoken)
        q.finish()
        val next = kotlinx.coroutines.runBlocking { q.dequeue() } as TtsQueue.Outcome.Started
        assertEquals("乙", next.text)
    }

    @Test
    fun `两个真实线程同时取播报 只有一个能启动`(): Unit = runBlocking {
        val firstEntered = CountDownLatch(1)
        val releaseFirst = CountDownLatch(1)
        val speaks = AtomicInteger()
        val output = object : SpeechOutputService {
            override suspend fun speak(text: String): Boolean {
                val call = speaks.incrementAndGet()
                if (call == 1) {
                    firstEntered.countDown()
                    return releaseFirst.await(5, TimeUnit.SECONDS)
                }
                // If a broken queue lets the second caller reach the player, fail fast instead of
                // leaving both calls blocked on the latch.
                return false
            }

            override fun stop() {}
        }
        val q = queue(output)
        q.enqueue("甲", TtsQueue.Priority.AI)

        val first = async(Dispatchers.Default) { q.dequeue() }
        assertTrue(firstEntered.await(5, TimeUnit.SECONDS), "the first dequeue never reached the player")
        val second = async(Dispatchers.Default) { q.dequeue() }
        val secondOutcome = withTimeout(5_000) { second.await() }
        releaseFirst.countDown()

        assertEquals(TtsQueue.Outcome.Idle("PLAYING"), secondOutcome,
            "a second concurrent dequeue must see the in-flight item, not start another")
        val firstOutcome = withTimeout(5_000) { first.await() }
        assertTrue(firstOutcome is TtsQueue.Outcome.Started)
        assertEquals("甲", (firstOutcome as TtsQueue.Outcome.Started).text)
        assertEquals(1, speaks.get(), "two concurrent dequeues must not start two utterances")
        q.finish()
    }

    @Test
    fun `播放途中并发取消只取消当前 不清队且不重试`() = runBlocking {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val speaks = AtomicInteger()
        var stops = 0
        val output = object : SpeechOutputService {
            override suspend fun speak(text: String): Boolean {
                speaks.incrementAndGet()
                entered.countDown()
                return release.await(5, TimeUnit.SECONDS)
            }

            override fun stop() { stops++ }
        }
        val q = queue(output)
        q.enqueue("甲", TtsQueue.Priority.AI)
        q.enqueue("乙", TtsQueue.Priority.AI)

        val playing = async(Dispatchers.Default) { q.dequeue() }
        assertTrue(entered.await(5, TimeUnit.SECONDS), "the first dequeue never reached the player")
        val currentId = assertNotNull(q.currentId(), "the queue must expose the in-flight item")
        val cancelled = q.cancelCurrent()
        assertEquals(currentId, cancelled, "cancelCurrent must cancel exactly the in-flight item")
        assertEquals(1, stops, "cancel must reach the player's stop()")
        release.countDown()

        val outcome = withTimeout(5_000) { playing.await() }
        assertEquals(TtsQueue.Outcome.Dropped(currentId, TtsDropReason.CANCELLED), outcome,
            "a cancelled in-flight item is dropped, not retried as a fresh utterance")
        assertEquals(1, q.pendingCount(), "cancelCurrent must leave the queued item alone")
        assertFalse(q.isStopLatched, "cancelCurrent must not latch STOP")
        assertNull(q.currentId())
        assertEquals(1, speaks.get())
    }

    @Test
    fun `队列空时 dequeue 返回 EMPTY`() {
        assertEquals(TtsQueue.Outcome.Idle("EMPTY"), kotlinx.coroutines.runBlocking { queue().dequeue() })
    }

    @Test
    fun `STOP 锁存时 dequeue 返回 STOP_LATCHED`() {
        val q = queue()
        q.stopAll()
        assertEquals(
            TtsQueue.Outcome.Idle("STOP_LATCHED"),
            kotlinx.coroutines.runBlocking { q.dequeue() },
        )
    }

    @Test
    fun `cancelCurrent 只取消当前 不清队`() {
        val output = FakeSpeechOutput()
        val q = queue(output)
        q.enqueue("甲", TtsQueue.Priority.AI)
        q.enqueue("乙", TtsQueue.Priority.AI)
        val started = kotlinx.coroutines.runBlocking { q.dequeue() } as TtsQueue.Outcome.Started
        assertEquals(started.id, q.cancelCurrent())
        assertEquals(1, output.stops)
        assertEquals(1, q.pendingCount(), "待播乙仍在")
        assertFalse(q.isStopLatched, "cancelCurrent 不锁存")
        assertNull(q.currentId())
        assertEquals(1, q.stats().drops[TtsDropReason.CANCELLED])
    }

    @Test
    fun `队列满时高优先级挤掉最低优先级 否则拒绝`() {
        val q = queue(config = TtsQueueConfig(maxQueued = 2))
        q.enqueue("AI 一", TtsQueue.Priority.AI)
        q.enqueue("AI 二", TtsQueue.Priority.AI)
        val ambient = q.enqueue("环境", TtsQueue.Priority.AMBIENT)
        assertFalse(ambient.accepted)
        assertEquals(TtsDropReason.QUEUE_FULL, ambient.dropReason)

        val user = q.enqueue("用户", TtsQueue.Priority.USER)
        assertTrue(user.accepted, "USER 高于 AI，可以挤掉")
        assertEquals(2, q.pendingCount())
        assertEquals(1, q.stats().drops[TtsDropReason.QUEUE_FULL_REPLACED])
    }

    @Test
    fun `时钟非法拒绝`() {
        val q = queue()
        val result = q.enqueue("文本", TtsQueue.Priority.AI, nowMs = -1L)
        assertFalse(result.accepted)
        assertEquals(TtsDropReason.CLOCK_INVALID, result.dropReason)
    }

    @Test
    fun `配置非法时构造抛错`() {
        val factories = listOf<() -> TtsQueue>(
            { TtsQueue(FakeSpeechOutput(), TtsQueueConfig(maxChars = 4)) },
            { TtsQueue(FakeSpeechOutput(), TtsQueueConfig(maxQueued = 0)) },
            { TtsQueue(FakeSpeechOutput(), TtsQueueConfig(maxAttempts = 0)) },
        )
        for (make in factories) {
            var threw = false
            try { make() } catch (e: IllegalArgumentException) { threw = true }
            assertTrue(threw, "非法配置应抛错")
        }
    }

    @Test
    fun `统计单调累加 不因锁存重置`() {
        val q = queue()
        q.enqueue("a", TtsQueue.Priority.AI)
        kotlinx.coroutines.runBlocking { q.dequeue() }
        q.finish()
        q.stopAll()
        q.resume()
        q.enqueue("b", TtsQueue.Priority.USER)
        kotlinx.coroutines.runBlocking { q.dequeue() }
        q.finish()
        val stats = q.stats()
        assertEquals(2, stats.accepted)
        assertEquals(2, stats.spoken)
        assertFalse(stats.playing)
    }
}
