package dev.mibot.core.motion

import kotlin.math.abs

/**
 * A deterministic software body that answers the frozen W1 count-goal grammar.
 *
 * It exists so the Runtime path — plan, dispatch, renew, read, correlate, complete or fail — can be
 * exercised end to end without a device. It models the firmware behaviours the Runtime has to survive:
 *
 * - `MOVECOUNTS` is **accepted**, not executed: the reply is a plain ACK and carries no progress.
 * - progress only advances while a live lease exists; once the lease lapses the wheels are cut and the
 *   monotonic stop counter advances, exactly as `Controller::halt()` does.
 * - a reached target goes through `SETTLING` before `COMPLETED`, so a caller that treats any
 *   non-error state as done is caught by the tests rather than by a real robot.
 * - `STOP` cuts output immediately and advances the stop counter; the ACK is not the evidence.
 *
 * **This class cannot drive anything.** It has no transport, no PWM, no serial port and no network
 * client; it produces bytes from arithmetic. Its [source] is [MotionSource.SOFTWARE_SIM], and
 * [CountGoalTask] refuses a [MotionSource.PHYSICAL] endpoint outright, so a simulated run can never be
 * promoted into physical authorisation. `COUNT_TARGET_HARDWARE_QUALIFIED` stays false.
 */
class SimulatedCountGoalEndpoint(
    private val identity: CountGoalIdentity,
    /** When set, every `GOALSTATUS` reports this firmware fault reason instead of progress. */
    var faultReason: String? = null,
    /** When true, no reply is produced at all — models a dropped link, not a rejected command. */
    var silent: Boolean = false,
    /** When true, only command ACKs are produced; `GOALSTATUS` reads never arrive. */
    var ackOnly: Boolean = false,
    /** When true, a `MOVECOUNTS` is refused the way an unqualified build refuses it. */
    var refuseGoal: Boolean = false,
    private val clock: () -> Long = { System.nanoTime() / 1_000_000 },
) : CountGoalEndpoint {
    override val source: MotionSource = MotionSource.SOFTWARE_SIM

    /** This model *is* the firmware: its lease arithmetic and the frame expiry share one clock. */
    override fun firmwareNow(): Long = clock()

    private data class Goal(
        val delta: List<Int>,
        val originSeq: Long,
        val maxCps: Int,
        val startedAt: Long,
    )

    private var goal: Goal? = null
    private var leaseExpiry = 0L
    private var reachedAt: Long? = null
    private var halted = false

    /**
     * When the output was cut, or null while it is still live.
     *
     * The class contract is that output stops when the lease lapses or `STOP` arrives, so travel must
     * stop with it: [progressOf] freezes at this instant. Without it the model would keep reporting a
     * growing `progress` for wheels it had just declared cut — a body that can never be shown to have
     * stopped, which is exactly what an interrupted-motion test needs to be able to prove.
     */
    private var haltedAt: Long? = null
    private var stops = 0L
    private var sequence = 0L

    /**
     * Guards the modelled firmware state.
     *
     * `stop()` is reachable from the Runtime's STOP path on any thread while the task's coroutine is
     * mid-`exchange`, so the model is serialised the way the firmware's single control task is.
     */
    private val lock = Any()

    /** Frames the endpoint received, in order. Test-facing only; never surfaced as device evidence. */
    val received: MutableList<String> = mutableListOf()

    override fun stopCounter(): Long = synchronized(lock) { stops }

    override fun stop() = synchronized(lock) {
        stops += 1
        halted = true
        // Cut the wheels now: travel freezes here, not when somebody next looks at the goal.
        if (haltedAt == null) haltedAt = clock()
        reachedAt = null
        // Output is cut, but the goal itself is left bound, matching the firmware: a goal can still
        // read RUNNING after halt, which is why the caller must judge a stop by this counter.
        leaseExpiry = 0
    }

    override fun exchange(frame: String): ByteArray? = synchronized(lock) {
        received += frame
        if (silent) return null
        val tokens = frame.trim().split(' ')
        if (tokens.size < 5 || tokens[0] != "W1") return null
        val session = tokens[1].toLongOrNull() ?: return null
        val epoch = tokens[2].toLongOrNull() ?: return null
        val seq = tokens[3].toLongOrNull() ?: return null
        if (session != identity.session || epoch != identity.epoch) return null
        sequence = seq
        // A lapsed lease means the firmware has already cut the wheels; nothing may look fresh again
        // without a new goal.
        if (!halted && goal != null && clock() > leaseExpiry) {
            halted = true
            // The wheels are cut the instant the lease lapses; travel freezes at that same instant.
            if (haltedAt == null) haltedAt = clock()
            stops += 1
            reachedAt = null
        }
        return when (tokens[4]) {
            "MOVECOUNTS" -> moveCounts(seq, tokens)
            "RENEWCOUNTS" -> renewCounts(seq, tokens)
            "GOALSTATUS" -> goalStatus(seq)
            "STOP" -> {
                stop()
                reply(seq, "STOP", ok = true)
            }
            else -> null
        }
    }

    private fun moveCounts(seq: Long, tokens: List<String>): ByteArray? {
        if (tokens.size < 12) return null
        val delta = tokens.subList(5, 9).mapNotNull { it.toIntOrNull() }.takeIf { it.size == 4 } ?: return null
        val maxCps = tokens[9].toIntOrNull() ?: return null
        val ttl = tokens[10].toLongOrNull() ?: return null
        if (refuseGoal) return reply(seq, "TARGET_UNAVAILABLE", ok = false)
        // A new goal supersedes whatever was bound; a stale goal must never be resumed by renewal.
        goal = Goal(delta, seq, maxCps, clock())
        leaseExpiry = clock() + ttl
        reachedAt = null
        halted = false
        // A new goal starts a new travel record; the previous cut no longer freezes this one.
        haltedAt = null
        return reply(seq, "MOVECOUNTS", ok = true)
    }

    private fun renewCounts(seq: Long, tokens: List<String>): ByteArray? {
        if (tokens.size < 8) return null
        val origin = tokens[5].toLongOrNull() ?: return null
        val ttl = tokens[6].toLongOrNull() ?: return null
        val bound = goal ?: return reply(seq, "STALE", ok = false)
        // A renewal may only extend the goal it names, and only while that goal is still alive.
        if (origin != bound.originSeq) return reply(seq, "STALE", ok = false)
        if (halted) return reply(seq, "REVOKED", ok = false)
        leaseExpiry = clock() + ttl
        return reply(seq, "RENEWCOUNTS", ok = true)
    }

    private fun goalStatus(seq: Long): ByteArray? {
        if (ackOnly) return reply(seq, "GOALSTATUS", ok = true)
        // Nothing is bound: the firmware answers with an IDLE goal rather than a fabricated one.
        val bound = goal ?: return goalJson(seq, Goal(listOf(0, 0, 0, 0), 0, 0, clock()),
            state = "IDLE", reason = "NONE", progress = listOf(0, 0, 0, 0))
        val now = clock()
        faultReason?.let { reason ->
            return goalJson(seq, bound, state = "FAULT", reason = reason, progress = progressOf(bound, now))
        }
        if (halted) {
            return goalJson(seq, bound, state = "RUNNING", reason = "LEASE_LAPSED", progress = progressOf(bound, now))
        }
        val progress = progressOf(bound, now)
        val atTarget = bound.delta.indices.all { abs(progress[it]) >= abs(bound.delta[it]) }
        if (!atTarget) return goalJson(seq, bound, state = "RUNNING", reason = "ACCEPTED", progress = progress)
        val reached = reachedAt ?: now.also { reachedAt = it }
        // Reaching the target is not completion: the firmware holds the body through a stability
        // window with zero output before it reports ENCODER_SETTLED.
        return if (now - reached < SETTLE_MS) goalJson(seq, bound, state = "SETTLING", reason = "ACCEPTED", progress = progress)
        else goalJson(seq, bound, state = "COMPLETED", reason = "ENCODER_SETTLED", progress = progress)
    }

    private fun progressOf(bound: Goal, now: Long): List<Int> {
        // Travel stops when the output stops: after a halt the model reports where the wheels came to
        // rest, not a number that keeps climbing with the wall clock. A halted endpoint that kept
        // reporting growth would contradict its own "wheels are cut" contract and make a stopped body
        // indistinguishable from a running one.
        val until = haltedAt?.let { minOf(now, it) } ?: now
        val travelled = (until - bound.startedAt).coerceAtLeast(0) * bound.maxCps / 1000
        return bound.delta.map { target ->
            val magnitude = minOf(abs(target).toLong(), travelled).toInt()
            if (target < 0) -magnitude else magnitude
        }
    }

    private fun reply(seq: Long, result: String, ok: Boolean): ByteArray = (
        """{"protocol":"ESP-COMM/1.1","boot":${identity.boot},"at":${clock() and 0xffffffffL},""" +
            """"session":${identity.session},"epoch":${identity.epoch},"seq":$seq,"ok":$ok,"result":"$result"}"""
        ).toByteArray(Charsets.UTF_8)

    private fun goalJson(seq: Long, bound: Goal, state: String, reason: String, progress: List<Int>): ByteArray = (
        """{"protocol":"ESP-COMM/1.1","boot":${identity.boot},"at":${clock() and 0xffffffffL},""" +
            """"session":${identity.session},"epoch":${identity.epoch},"seq":$seq,"ok":true,"result":"GOALSTATUS",""" +
            """"available":false,"goal":{"session":${identity.session},"epoch":${identity.epoch},"seq":${bound.originSeq},""" +
            """"state":"$state","reason":"$reason","delta":[${bound.delta.joinToString(",")}],""" +
            """"progress":[${progress.joinToString(",")}]}}"""
        ).toByteArray(Charsets.UTF_8)

    companion object {
        /** Matches the firmware's post-target stability window. */
        const val SETTLE_MS = 100L
    }
}
