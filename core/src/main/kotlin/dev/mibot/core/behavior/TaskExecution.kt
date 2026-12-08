package dev.mibot.core.behavior

import dev.mibot.core.skills.Skill
import dev.mibot.core.state.TaskPhase
import kotlin.math.abs

/**
 * One ordered step of a task. [stepId] is 1-based and stable for the whole task, so a status line, a
 * journal entry and a Brain feedback all name the same step.
 */
data class TaskStep(
    val stepId: Int,
    val skill: Skill,
    val label: String,
    /**
     * What has to hold before this step counts as finished. Only the deterministic default exists today:
     * the Runtime's own terminal [dev.mibot.core.control.ControlResult]. A Brain-side completion
     * condition can be added here later without touching the executor, which is why the field exists
     * with a default instead of being invented when a provider first needs one.
     */
    val expected: StepExpectation = StepExpectation.SKILL_SUCCEEDED,
) {
    init {
        require(stepId >= 1) { "stepId is 1-based" }
        require(label.isNotBlank() && label.length <= MAX_LABEL_CHARS) { "step label must be short and readable" }
    }

    companion object {
        const val MAX_LABEL_CHARS = 80

        /** A step numbered after the steps already accepted. */
        fun next(stepId: Int, skill: Skill): TaskStep = TaskStep(stepId, skill, TaskLabels.of(skill))
    }
}

/** What must hold before a step counts as finished. */
enum class StepExpectation { SKILL_SUCCEEDED }

/**
 * The plan-expansion layer between every Brain grammar and the Runtime's single action queue.
 *
 * Three producer shapes exist and all of them must run through the *same* ordered queue, so the
 * executor never depends on which one produced it:
 *
 * - **one action** — the ordinary single command (`TaskPlan.of(listOf(skill))`).
 * - **an ordered list** — a rule match, a legacy provider's `validationPlan`, or canonical v1 driven by
 *   repeated decisions; each accepted action is appended as the next step ([TaskRun.append]).
 * - **canonical v1.1 `steps:[…]`** — several actions in one decision, at most six ([ofCanonical]).
 *
 * Expanding here — not inside the runner — is what makes a protocol upgrade a change to the producer
 * only: the executor still sees one ordered list, and v1's repeated-decision path is unaffected because
 * a one-step plan is never reported as "N/N steps".
 */
data class TaskPlan(val steps: List<TaskStep>, val single: Boolean) {
    init {
        require(steps.isNotEmpty()) { "a task needs at least one step" }
        require(steps.size <= MAX_STEPS) { "a task carries at most $MAX_STEPS steps" }
        require(steps.withIndex().all { (index, step) -> step.stepId == index + 1 }) { "step ids must be 1..n in order" }
        // A plan made of one step is never reported as "N/N steps": the single-command path keeps its
        // existing task wording, which is what existing callers and tests read.
        require(single == (steps.size == 1)) { "single must agree with the step count" }
    }

    val size: Int get() = steps.size

    companion object {
        /**
         * The per-turn execution budget for plans the Runtime itself expands (a rule match, a legacy
         * provider's `validationPlan`, a repeated-decision loop). It is **not** the canonical v1.1 bound:
         * a v1.1 `steps` payload is decoded by [dev.mibot.core.brain.CanonicalSequenceJson], whose own
         * bound refuses a longer array at decode time. The two differ because they bound different things
         * — one model answer carries at most six steps, while one Runtime turn may accumulate up to this
         * many actions across repeated decisions — so a mismatch is expected, never a defect.
         */
        const val MAX_STEPS = 8

        /** canonical v1.1's own bound, taken from its decoder so the protocol stays the single source. */
        const val CANONICAL_MAX_STEPS = dev.mibot.core.brain.CanonicalSequenceJson.MAX_STEPS

        /**
         * Normalises one producer's actions into an ordered, step-numbered plan.
         *
         * Two producer-level rules are applied here, once, instead of in every executor:
         *
         * - **A Stop truncates the plan.** If any step is `stop`, the plan is exactly `[Stop]` and every
         *   later action is discarded. Running the actions after a stop is a safety defect, not a feature.
         * - **The plan is only as long as its producer allows** ([MAX_STEPS], or [CANONICAL_MAX_STEPS]).
         *
         * *Whole-plan* validation stays with [dev.mibot.core.skills.ExecutionValidator]: one invalid step
         * refuses the plan rather than skipping it, so no valid prefix escapes.
         */
        fun of(skills: List<Skill>, limit: Int = MAX_STEPS): TaskPlan {
            require(skills.isNotEmpty()) { "a task needs at least one step" }
            require(skills.size <= limit) { "a plan from this producer carries at most $limit steps" }
            val ordered = if (skills.any { it == Skill.Stop }) listOf(Skill.Stop) else skills
            return TaskPlan(ordered.mapIndexed { index, skill -> TaskStep.next(index + 1, skill) }, ordered.size == 1)
        }

        /** The canonical v1.1 `steps:[…]` shape: the same expansion under the six-step grammar bound. */
        fun ofCanonical(skills: List<Skill>): TaskPlan = of(skills, CANONICAL_MAX_STEPS)

        /**
         * A canonical v1.1 plan, already resolved by the protocol layer
         * ([dev.mibot.core.brain.CanonicalSequenceContract]), expanded into numbered steps.
         *
         * The protocol layer owns *what the answer means*: the per-step capability intersection, the
         * whole-plan refusal and the stop-dominates rule. This function therefore adds nothing but
         * numbering — it never parses a payload and never re-decides a refusal, because a
         * [dev.mibot.core.brain.CanonicalSequenceContract.Resolution.Plan] only exists when nothing was
         * refused and its `steps` are already in the payload's own order.
         */
        fun ofCanonical(plan: dev.mibot.core.brain.CanonicalSequenceContract.Resolution.Plan): TaskPlan =
            ofCanonical(plan.steps)
    }
}

/** Human-readable labels for steps; never a raw class name in a user-facing status line. */
object TaskLabels {
    fun of(skill: Skill): String = when (skill) {
        is Skill.Move -> {
            val cm = (abs(skill.distanceM) * 100).toInt()
            (if (skill.distanceM >= 0) "前进" else "后退") + " ${cm}cm"
        }
        is Skill.Rotate -> {
            val deg = (abs(skill.angleRad) * 180 / Math.PI).toInt()
            (if (skill.angleRad > 0) "左转" else "右转") + " ${deg}度"
        }
        // canonical v1.3：云台只有偏航，且正值 = 向左（CCW）。
        is Skill.GimbalLook -> {
            val deg = (abs(skill.yawRad) * 180 / Math.PI).toInt()
            (if (skill.yawRad >= 0) "云台向左" else "云台向右") + " ${deg}度"
        }
        Skill.GimbalScan -> "云台环视"
        is Skill.GimbalTrack -> "云台跟随 ${skill.label}"
        Skill.GimbalRecenter -> "云台回中"
        is Skill.ObserveScene -> "观察场景"
        else -> skill.id
    }
}

/** How a task ended early, which decides whether the STOP latch was touched. */
enum class TaskStopKind {
    /** `skill=stop` or the app's STOP: the full cancellation authority ran, and the latch is set. */
    STOP,
    /** canonical `mode=cancel`: the remaining task is abandoned, the latch is left exactly as it was. */
    CANCEL,
}

/**
 * Where one task is, on its own axis.
 *
 * Written by the turn (or the autonomous runner) that owns the task and sampled by
 * [RobotRuntime.stop]; every field is volatile so a STOP from another thread reads one consistent
 * sample instead of a half-updated queue. The queue itself is not stored: [total], [completed] and
 * [current] are what a cancellation has to report, and "what never ran" is derivable from them.
 */
internal class TaskRun internal constructor(val taskId: Long, val source: String) {
    @Volatile var phase: TaskPhase = TaskPhase.PENDING

    /** Steps accepted into the queue so far. Grows when a decision appends its one action. */
    @Volatile var total: Int = 0

    /** Steps that reached a terminal SUCCESS. */
    @Volatile var completed: Int = 0

    /** The step in flight, if any; its label is what a cancellation names. */
    @Volatile var current: TaskStep? = null
    @Volatile var detail: String = ""
    @Volatile var lastLabel: String? = null
    @Volatile var failed: Boolean = false

    /**
     * Set under the Runtime's request lock when a stop or cancel owns the task from here on.
     *
     * Every write this run makes to the task axis is gated on it, in that same lock, which is what
     * makes "no late motion after STOP" hold for the task bookkeeping as well as for the body: a step
     * that was already dispatched cannot publish progress or completion into a state STOP now owns.
     * The epoch cannot serve this purpose — a canonical action reserves its own token and advances the
     * epoch past the turn that proposed it, while that turn is still the live one.
     */
    @Volatile var stopped: TaskStopKind? = null
        private set

    val cancelled: Boolean get() = stopped != null

    fun markStopped(kind: TaskStopKind) { stopped = kind }

    /** A task of one step keeps the single-command wording; only a real sequence is reported as N/N. */
    val isSequence: Boolean get() = total > 1

    /** Steps accepted but never started: exactly what a cancellation at this moment abandons. */
    val queuedNotStarted: Int
        get() = (total - completed - (if (current != null) 1 else 0)).coerceAtLeast(0)

    /** Accept one more action as the next step of this task (the repeated-decision flow). */
    fun append(skill: Skill, label: String = TaskLabels.of(skill)): TaskStep {
        val step = TaskStep(total + 1, skill, label)
        total = step.stepId
        return step
    }

    /** Accept a whole ordered plan at once (a rule match, a legacy plan, or canonical v1.1 `steps`). */
    fun enqueue(plan: TaskPlan) {
        total += plan.size
    }

    fun snapshot(): TaskProgress = TaskProgress(taskId, phase, current?.stepId, completed, total,
        queuedNotStarted, current?.label ?: lastLabel, detail, source, stopped)
}

/** Immutable sample of a task, for logs, tests and any upper layer that only wants to read. */
data class TaskProgress(
    val taskId: Long,
    val phase: TaskPhase,
    val stepId: Int?,
    val stepIndex: Int,
    val total: Int,
    val queuedNotStarted: Int,
    val label: String?,
    val detail: String,
    val source: String,
    val stoppedBy: TaskStopKind? = null,
)
