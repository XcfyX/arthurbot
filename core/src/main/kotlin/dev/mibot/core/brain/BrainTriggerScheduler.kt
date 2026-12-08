package dev.mibot.core.brain

import dev.mibot.core.perception.DepthRange
import dev.mibot.core.state.AttentionType
import dev.mibot.core.state.BodyState
import dev.mibot.core.state.SystemState
import dev.mibot.core.state.WorldState

/**
 * Turns *state changes the robot already tracks* into the canonical v1.2 `trigger` that wakes the Brain
 * (see `BrainRequest.trigger` / `ProductBrainProvider.requestPayload`).
 *
 * This is the missing bridge between the existing behavioural/observational layers and the Brain: until
 * now a request was only ever produced by a human turn (`trigger = USER`). Here the same
 * [WorldState] that [dev.mibot.core.behavior.LivingReducer] and [dev.mibot.core.perception.ForwardClearance]
 * already publish is read once per poll, and — only when a genuine change is seen and the per-trigger
 * budget allows it — one system-injected turn is requested.
 *
 * Design rules, all of them testable and none of them granting execution authority:
 *
 * - **One event per poll.** The caller runs one Brain turn; the next poll starts from the state the
 *   previous turn left behind, so a burst cannot turn into a storm of model calls.
 * - **Safety preempts.** A STOP latch, a FAULT/EMERGENCY system, a NEAR forward clearance or a fresh
 *   denial fires immediately (no cool-down) and always wins over perception/idle. An unchanged safety
 *   condition does not re-fire, so a latched STOP cannot loop.
 * - **Perception is throttled.** High-frequency camera frames collapse into at most one PERCEPTION
 *   request per [perceptionCooldownMs] (default 4 s, inside the 3–5 s band), so the scheduler — and the
 *   model behind it — never spins at frame rate.
 * - **Idle is slow.** A sustained idle state (no attention target, no task, ready body, curiosity/boredom
 *   high) is needed for [idleDwellMs] before IDLE fires, and then at most once per [idleCooldownMs]
 *   (default 25 s, inside the 20–30 s band).
 * - **First poll only seeds the baseline.** No turn is requested on construction, so booting the robot
 *   does not immediately spend a model call.
 *
 * The scheduler never reads a raw depth grid, never fabricates a value, and never decides an action: it
 * only names *why* the Brain is being asked. Whatever the Brain answers still goes through the Runtime's
 * `ExecutionValidator`, STOP latch, epoch, ForwardGate and body gates exactly as a user turn does.
 */
class BrainTriggerScheduler(
    /** PERCEPTION cool-down; the integration guide's band is 3–5 s. */
    val perceptionCooldownMs: Long = 4_000,
    /** IDLE cool-down between two proactive-exploration turns; the guide's band is 20–30 s. */
    val idleCooldownMs: Long = 25_000,
    /** How long the idle condition must persist before IDLE is allowed to fire. */
    val idleDwellMs: Long = 20_000,
    /** A skill result may be followed up quickly, but not on the same millisecond. */
    val toolResultCooldownMs: Long = 1_000,
) {
    init {
        require(perceptionCooldownMs in 3_000..5_000) { "perceptionCooldownMs must stay in the 3–5 s band" }
        require(idleCooldownMs in 20_000..30_000) { "idleCooldownMs must stay in the 20–30 s band" }
        require(idleDwellMs in 1_000..idleCooldownMs) { "idleDwellMs must not exceed the idle cool-down" }
        require(toolResultCooldownMs in 0..5_000) { "toolResultCooldownMs must stay a short debounce" }
    }

    /** One requested system turn: the canonical `trigger` and the human-readable cause. */
    data class Event(val trigger: String, val reason: String)

    private data class Baseline(
        val frameId: Long = -1,
        val visibleObjects: Set<String> = emptySet(),
        val motionDetected: Boolean? = null,
        val clearanceBand: DepthRange.Band? = null,
        val safetyKey: String? = null,
        val resultSequence: Long = 0,
        val lastActionResult: String? = null,
    )

    private var baseline = Baseline()
    private var initialized = false
    private var idleSinceMs: Long? = null
    private val lastFireMs = HashMap<String, Long>()

    /** Re-arm from scratch (e.g. after a manual STOP the caller wants a clean slate). Never fires. */
    fun reset() {
        baseline = Baseline()
        initialized = false
        idleSinceMs = null
        lastFireMs.clear()
    }

    /**
     * Read one state sample and, at most, return one trigger to run.
     *
     * @return the trigger to request, or `null` when nothing changed or the budget is not yet due.
     */
    fun poll(world: WorldState, nowMs: Long): Event? {
        require(nowMs >= 0) { "monotonic time expected" }
        val current = sample(world, nowMs)
        if (!initialized) {
            // Seed the baseline: booting must not consume a model call on its own. The idle dwell clock
            // starts here too, so a robot left alone from boot can still become idle after idleDwellMs.
            baseline = current
            initialized = true
            idleSinceMs = if (idleCondition(world)) nowMs else null
            return safetyEvent(current)?.let { event ->
                // A robot that boots already latched (or already blocked) is a safety event worth hearing,
                // so that one exceptional boot does fire; a healthy boot stays silent.
                lastFireMs[event.trigger] = nowMs
                return event
            }
        }

        val previous = baseline
        val events = mutableListOf<Event>()

        // 1. SAFETY — preempts everything, fires on a new condition only (no cool-down).
        safetyEvent(current)?.let { event ->
            if (current.safetyKey != previous.safetyKey) {
                baseline = current
                markFire(event.trigger, nowMs)
                return event
            }
        }

        // 2. PERCEPTION — a frame/objects/motion/band change, throttled to the 3–5 s band.
        if (perceptionChanged(current, previous) && due("PERCEPTION", nowMs, perceptionCooldownMs)) {
            events += Event("PERCEPTION", perceptionReason(current, previous))
        }

        // 3. TOOL_RESULT — a fresh skill outcome came back this sample.
        if (current.resultSequence != previous.resultSequence && current.lastActionResult != null &&
            due("TOOL_RESULT", nowMs, toolResultCooldownMs)) {
            events += Event("TOOL_RESULT", "skill_result=${current.lastActionResult}")
        }

        // 4. IDLE — sustained, low-stimulus readiness, fire no more than once per idle cool-down.
        val idle = idleCondition(world)
        if (!idle) idleSinceMs = null else if (idleSinceMs == null) idleSinceMs = nowMs
        val idleFor = idleSinceMs?.let { nowMs - it }
        if (idle && idleFor != null && idleFor >= idleDwellMs && due("IDLE", nowMs, idleCooldownMs)) {
            events += Event("IDLE", "idle=${idleFor}ms")
        }

        // The baseline always advances, whether or not a turn was requested: a change we chose not to (or
        // could not yet) act on must not be re-detected as new on the next poll.
        baseline = current

        if (events.isEmpty()) return null
        val chosen = events.first()
        markFire(chosen.trigger, nowMs)
        return chosen
    }

    /** SAFETY can only describe a genuine, current hazard — never an inferred or stale one. */
    private fun safetyEvent(sample: Baseline): Event? {
        val key = sample.safetyKey ?: return null
        return Event("SAFETY", key)
    }

    private fun perceptionChanged(current: Baseline, previous: Baseline): Boolean =
        current.frameId != previous.frameId ||
            current.visibleObjects != previous.visibleObjects ||
            current.motionDetected != previous.motionDetected ||
            current.clearanceBand != previous.clearanceBand

    private fun perceptionReason(current: Baseline, previous: Baseline): String = buildString {
        if (current.frameId != previous.frameId) append("frame:${previous.frameId}->${current.frameId} ")
        if (current.visibleObjects != previous.visibleObjects)
            append("objects:${previous.visibleObjects.size}->${current.visibleObjects.size} ")
        if (current.motionDetected != previous.motionDetected)
            append("motion:${covered(previous.motionDetected)}->${covered(current.motionDetected)} ")
        if (current.clearanceBand != previous.clearanceBand)
            append("clearance:${previous.clearanceBand ?: "null"}->${current.clearanceBand ?: "null"}")
    }.trim().ifEmpty { "perception_change" }

    private fun covered(value: Boolean?): String = when (value) {
        null -> "unknown"; true -> "true"; false -> "false"
    }

    /**
     * What fires IDLE: the robot is awake, connected, stopped, alone, unlatched, with no task in flight,
     * and its internal drive is high enough that doing nothing is itself the problem.
     */
    private fun idleCondition(world: WorldState): Boolean {
        val p = world.living.pet
        return world.body.bodyConnected &&
            world.body.motionState == BodyState.STOPPED &&
            !world.living.paused &&
            world.living.enabled &&
            world.living.attention.type == AttentionType.NONE &&
            world.task.currentTask == null &&
            !world.safety.motionStopLatch &&
            world.system.runtimeState in setOf(SystemState.READY, SystemState.CHARGING) &&
            (p.curiosity >= .55 || p.boredom >= .5)
    }

    private fun sample(world: WorldState, nowMs: Long): Baseline {
        val clearance = world.perception.forwardClearance?.effectiveAt(nowMs)
        return Baseline(
            frameId = world.perception.frameId,
            visibleObjects = world.perception.visibleObjects.orEmpty().toSet(),
            motionDetected = world.perception.motionDetected,
            clearanceBand = clearance?.takeIf { it.valid }?.band,
            safetyKey = safetyKey(world, clearance?.takeIf { it.valid }),
            resultSequence = world.task.resultSequence,
            lastActionResult = world.task.lastActionResult?.name,
        )
    }

    /**
     * A non-null key means a current hazard is present. It encodes *which* hazard (and the denial text)
     * so a latched STOP that keeps being reported counts as unchanged, while a *new* denial re-fires.
     */
    private fun safetyKey(world: WorldState, validClearance: dev.mibot.core.perception.ForwardClearance?): String? {
        if (world.safety.motionStopLatch) return "MOTION_STOP_LATCHED"
        when (world.system.runtimeState) {
            SystemState.FAULT -> return "SYSTEM_FAULT"
            SystemState.EMERGENCY -> return "SYSTEM_EMERGENCY"
            else -> Unit
        }
        world.body.obstacleBlocked.let { if (it) return "OBSTACLE_BLOCKED" }
        if (validClearance?.band == DepthRange.Band.NEAR) return "FORWARD_CLEARANCE_NEAR"
        world.safety.lastDenial?.let { return "DENIAL:${it.take(80)}" }
        return null
    }

    private fun due(trigger: String, nowMs: Long, cooldownMs: Long): Boolean {
        val last = lastFireMs[trigger] ?: return true
        return nowMs - last >= cooldownMs
    }

    private fun markFire(trigger: String, nowMs: Long) { lastFireMs[trigger] = nowMs }

    // Test observation only: the last-fire timestamps the budget was computed from.
    internal fun lastFireAt(trigger: String): Long? = lastFireMs[trigger]
}
