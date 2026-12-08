package dev.mibot.core.voice

/**
 * TTS 播报队列（`TTS-QUEUE/1`）：优先级、打断（barge-in）、STOP 清队、单条长度上限、重试上限。
 *
 * 状态是同步的；真正的发声交给注入的 [SpeechOutputService]。队列**不等待一句讲完**：
 * [dequeue] 启动一段后即返回 [Outcome.Started]，播放结束由调用方以 [finish] 回告，
 * 期间可被 [enqueue]（更高优先级）打断或 [stopAll]（STOP）清队。要让这一切成立，
 * [SpeechOutputService.stop] 必须让在途的 `speak()` 尽快返回；`speak()` 返回的布尔值
 * 只表示「引擎受理并开始播」。
 *
 * 规则（顺序固定，纯内存状态）：
 * - **入队即校验**：空白文本、超过 [TtsQueueConfig.maxChars] 字符的文本直接拒绝，不截断。
 * - **优先级**：`SAFETY > USER > AI > AMBIENT`，同级 FIFO。
 * - **打断（barge-in）**：新入队条目优先级**高于**当前正在播的条目时，立即 `output.stop()`、
 *   丢弃当前条目（计入 [TtsStats.interrupted]），新条目排入待播。同级不打断当前段。
 * - **STOP 清队** [stopAll]：停播 + 清空待播 + 置 `stopLatched`；锁存期间入队一律拒绝
 *   （`STOP_LATCHED`），必须由控制权方显式 [resume] 才能再播。STOP 优先于任何 AI/网络语音。
 * - **重试上限**：`speak()` 返回 false 或抛异常时按 [TtsQueueConfig.maxAttempts] 重排重试，
 *   耗尽后丢弃并计入 `TOO_MANY_ATTEMPTS`。若条目在播放期间已被 STOP/打断移走，按取消处理，不重试。
 * - **积压上限**：待播最长 [TtsQueueConfig.maxQueued]；满了只有在新条目优先级更高时才挤掉
 *   队里最低优先级的条目（`QUEUE_FULL_REPLACED`），否则拒绝（`QUEUE_FULL`）。
 *
 * 本类不写 PWM / H 桥 / 串口，不接语义模型。
 */
class TtsQueue(
    private val output: SpeechOutputService,
    private val config: TtsQueueConfig = TtsQueueConfig(),
) {

    /** 队列条目优先级。序号越小越高。 */
    enum class Priority { SAFETY, USER, AI, AMBIENT }

    data class EnqueueResult(
        val accepted: Boolean,
        val id: Long? = null,
        /** 被本次入队打断 / 挤掉的原有条目 id。 */
        val replacedId: Long? = null,
        val dropReason: TtsDropReason? = null,
        /** 本次入队是否打断了正在播放的条目。 */
        val interrupted: Boolean = false,
    )

    private data class Item(
        val id: Long,
        val text: String,
        val priority: Priority,
        val enqueuedAtMs: Long,
        var attempts: Int = 0,
    )

    private val lock = Any()
    private val queue = ArrayDeque<Item>()
    private var nextId = 1L
    private var current: Item? = null
    private var stopLatched = false

    private var acceptedCount = 0
    private var spokenCount = 0
    private var interruptedCount = 0
    private var retriedCount = 0
    private val drops = LinkedHashMap<TtsDropReason, Int>()

    val isStopLatched: Boolean get() = synchronized(lock) { stopLatched }

    fun currentId(): Long? = synchronized(lock) { current?.id }

    fun currentText(): String? = synchronized(lock) { current?.text }

    fun pendingCount(): Int = synchronized(lock) { queue.size }

    fun stats(): TtsStats = synchronized(lock) {
        TtsStats(
            accepted = acceptedCount,
            spoken = spokenCount,
            interrupted = interruptedCount,
            retried = retriedCount,
            rejected = drops.values.sum(),
            pending = queue.size,
            playing = current != null,
            drops = drops.toMap(),
        )
    }

    /**
     * 入队一条文本。[nowMs] 为调用方单调时钟（毫秒）。
     */
    fun enqueue(
        text: String,
        priority: Priority = Priority.AI,
        nowMs: Long = 0L,
    ): EnqueueResult = synchronized(lock) {
        if (stopLatched) return@synchronized rejected(TtsDropReason.STOP_LATCHED)
        if (nowMs < 0L) return@synchronized rejected(TtsDropReason.CLOCK_INVALID)
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return@synchronized rejected(TtsDropReason.BLANK)
        if (trimmed.length > config.maxChars) return@synchronized rejected(TtsDropReason.TOO_LONG)

        val item = Item(nextId++, trimmed, priority, nowMs)
        val playing = current
        if (playing != null && item.priority.ordinal < playing.priority.ordinal) {
            runCatching { output.stop() }
            current = null
            record(TtsDropReason.INTERRUPTED)
            interruptedCount++
            insertByPriority(item)
            acceptedCount++
            return@synchronized EnqueueResult(
                accepted = true, id = item.id, replacedId = playing.id,
                dropReason = TtsDropReason.INTERRUPTED, interrupted = true,
            )
        }

        if (queue.size >= config.maxQueued) {
            val lowest = queue.maxByOrNull { it.priority.ordinal }
            if (lowest != null && item.priority.ordinal < lowest.priority.ordinal) {
                queue.remove(lowest)
                record(TtsDropReason.QUEUE_FULL_REPLACED)
                insertByPriority(item)
                acceptedCount++
                return@synchronized EnqueueResult(
                    accepted = true, id = item.id, replacedId = lowest.id,
                    dropReason = TtsDropReason.QUEUE_FULL_REPLACED,
                )
            }
            return@synchronized rejected(TtsDropReason.QUEUE_FULL)
        }

        insertByPriority(item)
        acceptedCount++
        EnqueueResult(accepted = true, id = item.id)
    }

    /**
     * 取下一段并启动播放。没有可播条目、STOP 锁存、或上一条还未 [finish] 时返回 [Outcome.Idle]。
     * 播放失败按重试上限重排；被 STOP/打断在途移走的条目不重试。
     */
    suspend fun dequeue(nowMs: Long = 0L): Outcome {
        val next: Item = synchronized(lock) {
            if (stopLatched) return Outcome.Idle("STOP_LATCHED")
            if (current != null) return Outcome.Idle("PLAYING")
            val candidate = queue.removeFirstOrNull() ?: return Outcome.Idle("EMPTY")
            candidate.attempts++
            current = candidate
            candidate
        }

        val delivered = try {
            output.speak(next.text)
        } catch (e: Exception) {
            false
        }

        return synchronized(lock) {
            if (current?.id != next.id) {
                // 播放期间被 STOP / 更高优先级打断移走：取消，不重试、不重复计数。
                Outcome.Dropped(next.id, TtsDropReason.CANCELLED)
            } else if (!delivered) {
                current = null
                if (next.attempts < config.maxAttempts) {
                    retriedCount++
                    insertByPriority(next)
                    Outcome.Retrying(next.id, next.attempts)
                } else {
                    record(TtsDropReason.TOO_MANY_ATTEMPTS)
                    Outcome.Dropped(next.id, TtsDropReason.TOO_MANY_ATTEMPTS)
                }
            } else {
                Outcome.Started(next.id, next.text, next.priority)
            }
        }
    }

    /** 播放自然结束（调用方回告）。返回被结束的条目 id。 */
    fun finish(): Long? = synchronized(lock) {
        val item = current ?: return@synchronized null
        current = null
        spokenCount++
        item.id
    }

    /** 主动取消当前条目（不锁存、不清队）；底层由 [SpeechOutputService.stop] 停播。 */
    fun cancelCurrent(): Long? = synchronized(lock) {
        val item = current ?: return@synchronized null
        runCatching { output.stop() }
        current = null
        record(TtsDropReason.CANCELLED)
        item.id
    }

    /**
     * STOP：停播 + 清空待播 + 锁存。返回本次清掉的待播条目数。锁存期间入队全部拒绝。
     */
    fun stopAll(): Int = synchronized(lock) {
        runCatching { output.stop() }
        if (current != null) {
            record(TtsDropReason.CANCELLED)
            interruptedCount++
        }
        val cleared = queue.size
        if (cleared > 0) {
            drops[TtsDropReason.CLEARED_BY_STOP] = (drops[TtsDropReason.CLEARED_BY_STOP] ?: 0) + cleared
        }
        queue.clear()
        current = null
        stopLatched = true
        cleared
    }

    /**
     * 解除 STOP 锁存。只能由持有控制权的一方在确认停止已完成之后调用；
     * 解除后队列为空，不会自动重播被清掉的旧文本。
     */
    fun resume(): Boolean = synchronized(lock) {
        val was = stopLatched
        stopLatched = false
        was
    }

    private fun insertByPriority(item: Item) {
        var index = 0
        while (index < queue.size && queue[index].priority.ordinal <= item.priority.ordinal) index++
        queue.add(index, item)
    }

    private fun record(reason: TtsDropReason) {
        drops[reason] = (drops[reason] ?: 0) + 1
    }

    private fun rejected(reason: TtsDropReason): EnqueueResult {
        record(reason)
        return EnqueueResult(accepted = false, dropReason = reason)
    }

    /** [dequeue] 的结果。 */
    sealed interface Outcome {
        data class Started(val id: Long, val text: String, val priority: Priority) : Outcome
        data class Retrying(val id: Long, val attempts: Int) : Outcome
        data class Dropped(val id: Long, val reason: TtsDropReason) : Outcome

        /** 没有开始播放；[reason] 为 `EMPTY` / `PLAYING` / `STOP_LATCHED`。 */
        data class Idle(val reason: String) : Outcome
    }
}

enum class TtsDropReason {
    BLANK,
    TOO_LONG,
    STOP_LATCHED,
    CLOCK_INVALID,
    QUEUE_FULL,
    /** 入队时挤掉了低优先级条目（新条目本身已被接受）。 */
    QUEUE_FULL_REPLACED,
    /** 被更高优先级条目打断。 */
    INTERRUPTED,
    /** 主动取消 / STOP 停播了当前正在播的条目。 */
    CANCELLED,
    /** STOP 清掉的待播条目（每个条目计一次）。 */
    CLEARED_BY_STOP,
    TOO_MANY_ATTEMPTS,
}

data class TtsStats(
    val accepted: Int,
    val spoken: Int,
    val interrupted: Int,
    val retried: Int,
    val rejected: Int,
    val pending: Int,
    val playing: Boolean,
    val drops: Map<TtsDropReason, Int>,
)

data class TtsQueueConfig(
    /** 单条播报文本的字符上限；超长直接拒绝，不截断。 */
    val maxChars: Int = 120,
    /** 队列最长待播条目数。 */
    val maxQueued: Int = 8,
    /** 单条播放尝试上限（含第一次）。 */
    val maxAttempts: Int = 2,
) {
    init {
        require(maxChars in 8..2_000) { "maxChars 必须在 [8, 2000]" }
        require(maxQueued in 1..64) { "maxQueued 必须在 [1, 64]" }
        require(maxAttempts in 1..5) { "maxAttempts 必须在 [1, 5]" }
    }
}

/**
 * 可脚本控制的假播放器：默认全部受理并在 `spoken` 里记录，`stop()` 只计次。
 * 无法受理的文本按 [accept] 判定；`accept` 为 false 时不记入 `spoken`。
 */
class FakeSpeechOutput(
    private val accept: (String) -> Boolean = { true },
) : SpeechOutputService {
    val spoken = ArrayList<String>()
    var stops = 0
        private set

    override suspend fun speak(text: String): Boolean {
        val delivered = accept(text)
        if (delivered) spoken += text
        return delivered
    }

    override fun stop() {
        stops++
    }
}
