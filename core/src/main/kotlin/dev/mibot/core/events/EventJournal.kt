package dev.mibot.core.events

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

data class RobotEvent(val timestampMs: Long, val module: String, val event: String, val state: String? = null, val latencyMs: Long? = null, val result: String? = null, val error: String? = null)

/**
 * Bounded event stream also serves diagnostics; safety uses synchronous body state, never a lossy bus.
 *
 * [onRecord] 让宿主把事件再抄一份到系统日志（秤的播报链路需要能被 logcat 取到做验收），
 * 默认不挂。回调异常绝不冒泡：日志挂了不能影响机器人主流程。
 */
class EventJournal(
    private val capacity: Int = DEFAULT_CAPACITY,
    private val now: () -> Long = System::currentTimeMillis,
    private val onRecord: ((RobotEvent) -> Unit)? = null,
) {
    init {
        // Fail fast on a misconfigured buffer: 0 silently discarded every event, and a negative value
        // only threw from takeLast(-1) deep inside record() on the first log line. An unbounded
        // capacity breaks the "bounded event stream" contract this class exists to provide.
        require(capacity in 1..MAX_CAPACITY) { "EventJournal capacity must be in 1..$MAX_CAPACITY, was $capacity" }
    }

    private val mutable = MutableStateFlow<List<RobotEvent>>(emptyList())
    val events = mutable.asStateFlow()

    fun record(module: String, event: String, state: String? = null, latencyMs: Long? = null, result: String? = null, error: String? = null) {
        // Every field is capped; module/result previously bypassed the bound.
        val entry = RobotEvent(now(), module.take(MAX_FIELD_CHARS), event.take(MAX_FIELD_CHARS), state?.take(MAX_FIELD_CHARS),
            latencyMs, result?.take(MAX_FIELD_CHARS), error?.take(MAX_FIELD_CHARS))
        mutable.update { (it + entry).takeLast(capacity) }
        onRecord?.let { sink -> runCatching { sink(entry) } }
    }

    companion object {
        const val DEFAULT_CAPACITY = 160
        /** Diagnostics ring buffer, not a data store: keeps "bounded" enforceable and rejectable. */
        const val MAX_CAPACITY = 4096
        const val MAX_FIELD_CHARS = 600
    }
}
