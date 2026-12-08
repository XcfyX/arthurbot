package dev.mibot.core.ble

/**
 * Independent, device-free reproduction and log analysis for the two BLE failure modes the review
 * asked about: `BLE_BUSY` and `CONTROL_SESSION_LOST`.
 *
 * This is a *model of the client's observable policy*, not the client itself. EspBleClient is
 * read-only for this task, so the numbers below are mirrored from its source and pinned by tests:
 *  - the status loop does `delay(250)` and then fires one `submit { heartbeat(); readStatus() }`
 *    without waiting for the previous one (EspBleClient status loop);
 *  - that block performs three ATT exchanges: HEARTBEAT write, HEARTBEAT read, STATUS read;
 *  - non-priority submissions use `serial.tryLock()` and are dropped with `BLE_BUSY` when the lock is
 *    held (they are never queued);
 *  - `heartbeat()` marks the control session lost when the HEARTBEAT ack does not match sid/epoch/seq.
 *
 * Nothing here talks to a device, and none of it can command motion.
 */
data class BleAttPolicy(
    /** EspBleClient status loop: delay(250) between submissions. */
    val pollIntervalMs: Long = 250L,
    /** HEARTBEAT write + HEARTBEAT read + STATUS read. */
    val attExchangesPerPoll: Int = 3,
    /** EspBleProtocol.OPERATION_MS. */
    val operationTimeoutMs: Long = EspBleProtocol.OPERATION_MS,
    /** Idle window the firmware comment in EspBleClient refers to, unverified against firmware source. */
    val firmwareIdleWindowMs: Long = 1_500L,
) {
    /** Per-exchange budget implied by the fixed tick: any longer latency starts dropping polls. */
    val perExchangeBudgetMs: Long get() = pollIntervalMs / attExchangesPerPoll
}

enum class BleTraceKind { POLL, ATT_BEGIN, ATT_END, HEARTBEAT_TX, HEARTBEAT_ACK, STATUS_READ, BUSY, CONTROL_SESSION_LOST, STOP_TX, STOP_ACK, DISCONNECT, ERROR }

data class BleTraceEvent(val atMs: Long, val kind: BleTraceKind, val detail: String = "")

enum class BleLossCause { STOP_EPOCH_DRIFT, IDLE_WINDOW_EXCEEDED, SESSION_OR_OWNER_CHANGE, UNKNOWN }

data class BleBusyBurst(val startMs: Long, val endMs: Long, val rejections: Int) {
    val spanMs: Long get() = endMs - startMs
}

data class BleLossFinding(val atMs: Long, val hypothesis: BleLossCause, val evidence: String) {
    val cause: BleLossCause get() = BleLossCause.UNKNOWN
}

data class BleTraceReport(
    val events: Int,
    val busyRejections: Int,
    val busyBursts: List<BleBusyBurst>,
    val losses: List<BleLossFinding>,
    val pollPeriodMs: Long?,
    val maxGapBetweenPollsMs: Long?,
    val hypotheses: List<String>,
)

/** Strict, bounded parser for a captured BLE exchange trace. Malformed lines are rejected, not guessed. */
object BleTraceParser {
    const val MAX_LINE_CHARS = 240
    const val MAX_EVENTS = 20_000

    fun parse(text: String): List<BleTraceEvent> {
        val events = mutableListOf<BleTraceEvent>()
        text.lineSequence().forEachIndexed { index, raw ->
            val line = raw.trim()
            if (line.isEmpty() || line.startsWith("#")) return@forEachIndexed
            val where = "line ${index + 1}"
            require(line.length <= MAX_LINE_CHARS) { "$where exceeds $MAX_LINE_CHARS chars" }
            val fields = line.split(' ')
            val atField = fields.firstOrNull { it.startsWith("t=") }
            require(atField != null) { "$where: missing t=" }
            val kindField = fields.firstOrNull { it.startsWith("kind=") }
            require(kindField != null) { "$where: missing kind=" }
            val at = atField.removePrefix("t=").toLongOrNull()
            require(at != null) { "$where: bad t" }
            require(at >= 0) { "$where: negative t" }
            val kind = BleTraceKind.entries.firstOrNull { it.name == kindField.removePrefix("kind=") }
            require(kind != null) { "$where: unknown kind" }
            require(events.size < MAX_EVENTS) { "trace exceeds $MAX_EVENTS events" }
            require(events.isEmpty() || at >= events.last().atMs) { "$where: t went backwards" }
            val detail = fields.firstOrNull { it.startsWith("detail=") }?.removePrefix("detail=").orEmpty()
            events += BleTraceEvent(at, kind, detail)
        }
        return events
    }
}

object BleTraceAnalyzer {
    /** Two consecutive poll ticks without progress is already a burst; the bound keeps it conservative. */
    private const val BURST_GAP_FACTOR = 2L

    fun analyze(events: List<BleTraceEvent>, policy: BleAttPolicy = BleAttPolicy()): BleTraceReport {
        val busy = events.filter { it.kind == BleTraceKind.BUSY }
        val polls = events.filter { it.kind == BleTraceKind.POLL }.map { it.atMs }
        val pollsWithAtt = if (polls.isEmpty()) events.filter { it.kind == BleTraceKind.ATT_BEGIN }.map { it.atMs } else polls
        val pollPeriod = pollsWithAtt.zipWithNext { a, b -> b - a }.maxOrNull()
        val maxGap = pollsWithAtt.zipWithNext { a, b -> b - a }.maxOrNull()

        val bursts = mutableListOf<BleBusyBurst>()
        busy.forEach { event ->
            val last = bursts.lastOrNull()
            if (last != null && event.atMs - last.endMs <= policy.pollIntervalMs * BURST_GAP_FACTOR) {
                bursts[bursts.lastIndex] = last.copy(endMs = event.atMs, rejections = last.rejections + 1)
            } else bursts += BleBusyBurst(event.atMs, event.atMs, 1)
        }

        val losses = events.filter { it.kind == BleTraceKind.CONTROL_SESSION_LOST }.map { event ->
            val before = events.filter { it.atMs <= event.atMs && it !== event }
            val lastStop = before.lastOrNull { it.kind == BleTraceKind.STOP_TX }
            val lastAck = before.lastOrNull { it.kind == BleTraceKind.HEARTBEAT_ACK }
            val previousEvent = before.lastOrNull()
            val silent = previousEvent?.let { event.atMs - it.atMs } ?: 0L
            when {
                lastStop != null && event.atMs - lastStop.atMs <= policy.operationTimeoutMs ->
                    BleLossFinding(event.atMs, BleLossCause.STOP_EPOCH_DRIFT,
                        "STOP sent ${event.atMs - lastStop.atMs} ms earlier at t=${lastStop.atMs}; epoch drift is only a hypothesis until wire identities are correlated")
                silent > policy.firmwareIdleWindowMs ->
                    BleLossFinding(event.atMs, BleLossCause.IDLE_WINDOW_EXCEEDED,
                        "no exchange for ${silent} ms, past the ${policy.firmwareIdleWindowMs} ms idle window the client comment refers to")
                lastAck != null && lastAck.detail.contains("MISMATCH", ignoreCase = true) ->
                    BleLossFinding(event.atMs, BleLossCause.SESSION_OR_OWNER_CHANGE,
                        "previous HEARTBEAT ack mismatch: ${lastAck.detail}")
                else -> BleLossFinding(event.atMs, BleLossCause.UNKNOWN, "no correlated trigger found in this trace")
            }
        }

        val hypotheses = buildList {
            if (bursts.isNotEmpty()) {
                val worst = bursts.maxByOrNull { it.rejections }!!
                val budget = policy.perExchangeBudgetMs
                add(
                    "BLE_BUSY: ${busy.size} rejection(s) in ${bursts.size} burst(s); the fixed ${policy.pollIntervalMs} ms tick " +
                        "issues ${policy.attExchangesPerPoll} ATT exchanges without waiting for the previous poll, so any ATT " +
                        "latency above ${budget} ms per exchange makes the next tryLock fail and the poll is dropped (never queued). " +
                        "Longest burst ${worst.spanMs} ms with ${worst.rejections} rejection(s).",
                )
            }
            if (losses.any { it.hypothesis == BleLossCause.STOP_EPOCH_DRIFT }) {
                add("Hypothesis only - CONTROL_SESSION_LOST after STOP: stop() raises epoch and the following HEARTBEAT is checked against the new epoch, so the ack no longer matches.")
            }
            if (losses.any { it.hypothesis == BleLossCause.IDLE_WINDOW_EXCEEDED }) {
                add(
                    "Hypothesis only - CONTROL_SESSION_LOST after a long silent gap: the app's effective poll period (max(${policy.pollIntervalMs} ms, " +
                        "${policy.attExchangesPerPoll} x ATT)) must stay below the ${policy.firmwareIdleWindowMs} ms idle window; " +
                        "exceeding it makes the next HEARTBEAT rejectable.",
                )
            }
            if (losses.any { it.hypothesis == BleLossCause.SESSION_OR_OWNER_CHANGE }) {
                add("Hypothesis only - CONTROL_SESSION_LOST with an ack mismatch: boot/session/seq changed underneath the heartbeat (another owner, or a firmware session reset).")
            }
            if (pollPeriod != null && pollPeriod > policy.firmwareIdleWindowMs) {
                add("Observed poll period ${pollPeriod} ms already exceeds the ${policy.firmwareIdleWindowMs} ms idle window.")
            }
        }

        return BleTraceReport(
            events = events.size,
            busyRejections = busy.size,
            busyBursts = bursts,
            losses = losses,
            pollPeriodMs = pollPeriod,
            maxGapBetweenPollsMs = maxGap,
            hypotheses = hypotheses,
        )
    }
}

/**
 * Deterministic stress reproduction of the poll loop. It answers "how slow must an ATT exchange be
 * before the console starts reporting BLE_BUSY" without needing a device, and it produces the exact
 * tick numbers a real capture can be compared against.
 */
object BleBusyStress {
    data class Result(
        val polls: Int,
        val busyRejections: Int,
        val busyBursts: List<BleBusyBurst>,
        val attLatencyMs: Long,
        val pollWorkMs: Long,
        val firstBusyAtMs: Long?,
        val exceedsIdleWindow: Boolean,
    )

    /** Simulates the client loop for [polls] ticks with a constant ATT latency. */
    fun withConstantLatency(attLatencyMs: Long, polls: Int = 200, policy: BleAttPolicy = BleAttPolicy()): Result {
        require(polls in 1..20_000) { "polls must be in 1..20000" }
        require(attLatencyMs >= 0) { "attLatencyMs must be >= 0" }
        require(policy.pollIntervalMs > 0 && policy.attExchangesPerPoll > 0)
        val work = Math.multiplyExact(attLatencyMs, policy.attExchangesPerPoll.toLong())
        var busy = 0
        var firstBusy: Long? = null
        val events = mutableListOf<BleTraceEvent>()
        var releaseAt = -1L
        for (tick in 0 until polls) {
            val at = tick * policy.pollIntervalMs
            events += BleTraceEvent(at, BleTraceKind.POLL)
            // The previous poll still holds the lock when its work outlasts one tick.
            if (at < releaseAt) {
                busy++
                if (firstBusy == null) firstBusy = at
                events += BleTraceEvent(at, BleTraceKind.BUSY, "poll ${tick}")
            } else {
                releaseAt = Math.addExact(at, work)
                events += BleTraceEvent(at, BleTraceKind.ATT_BEGIN)
                events += BleTraceEvent(releaseAt, BleTraceKind.ATT_END, "work=${work}ms")
            }
        }
        val report = BleTraceAnalyzer.analyze(events.sortedBy { it.atMs }, policy)
        return Result(
            polls = polls,
            busyRejections = busy,
            busyBursts = report.busyBursts,
            attLatencyMs = attLatencyMs,
            pollWorkMs = work,
            firstBusyAtMs = firstBusy,
            exceedsIdleWindow = work > policy.firmwareIdleWindowMs,
        )
    }

    /** Simulates a single stalled exchange (e.g. an 8 s ATT timeout) and the busy tail it causes. */
    fun withStall(stallAtTick: Int, stallMs: Long, polls: Int = 200, policy: BleAttPolicy = BleAttPolicy()): Result {
        require(polls in 1..20_000 && stallAtTick in 0 until polls && stallMs >= 0)
        require(policy.pollIntervalMs > 0)
        val events = mutableListOf<BleTraceEvent>()
        var busy = 0
        var firstBusy: Long? = null
        var releaseAt = -1L
        for (tick in 0 until polls) {
            val at = tick * policy.pollIntervalMs
            events += BleTraceEvent(at, BleTraceKind.POLL)
            if (tick == stallAtTick) releaseAt = at + stallMs
            if (tick > stallAtTick && at < releaseAt) {
                busy++
                if (firstBusy == null) firstBusy = at
                events += BleTraceEvent(at, BleTraceKind.BUSY, "blocked by stalled poll $stallAtTick")
            }
        }
        val report = BleTraceAnalyzer.analyze(events.sortedBy { it.atMs }, policy)
        return Result(polls, busy, report.busyBursts, stallMs, stallMs, firstBusy, stallMs > policy.firmwareIdleWindowMs)
    }
}
