package dev.mibot.core.vision

import dev.mibot.core.skills.Skill
import dev.mibot.core.state.BodyType
import dev.mibot.core.state.WorldState
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The single place that decides whether a visual capability may run, and the single place that runs
 * it. Every provider — local Qwen, cloud, auxiliary router, deterministic rules — routes its
 * `look`-family output through here.
 *
 * ## The problem this solves
 *
 * Before this file, capability decisions for the four observation skills lived in several places:
 * `CanonicalDecision` hard-rejected them, `ProductBrainProvider` had its own pre-check, and
 * `VisionCommandJson` would happily parse them. The same model output could therefore be
 * *supported* by one path and *rejected* by another — and a cloud-mode user could be told "not
 * supported" while a local-mode user got an observation. That inconsistency is a correctness bug,
 * not a cosmetic one: it makes the robot's stated abilities depend on which model happened to answer.
 *
 * ## What is centralised here
 *
 * 1. **Support**: [VisualCapability] is the one answer to "can this robot observe at all".
 * 2. **Execution**: [dispatch] is the one path from a decoded command to a real observation.
 * 3. **Honesty**: the result carries the blocker code, so every provider can report the same reason.
 *
 * ## What is deliberately NOT here
 *
 * No motion. `look_direction` observes a region of the current picture; it does not rotate the
 * chassis. Turning the robot is a motion decision that must pass the safety gate, and letting a
 * vision command imply motion would be exactly the kind of bypass this codebase forbids.
 */

/** Whether visual observation is available, and why not when it is not. */
sealed interface VisualCapability {
    /** Observation is available. */
    data object Supported : VisualCapability

    /** Observation is understood but currently impossible; [reason] is user-facing. */
    data class Unavailable(val reason: String) : VisualCapability

    /**
     * Observation is not something this build implements at all.
     *
     * Distinct from [Unavailable] on purpose: "I cannot see right now" and "I have no eyes" are
     * different statements, and the user deserves to be told which one is true.
     */
    data class NotImplemented(val skill: String) : VisualCapability
}

/** What happened when a visual command was dispatched. */
data class VisualDispatch(
    /** The observation, when one was attempted. Null when the capability gate refused. */
    val result: ObservationResult?,
    val capability: VisualCapability,
    /** User-facing text. Always populated, including on refusal. */
    val speech: String,
    /** True when a real observation was performed and produced facts. */
    val observed: Boolean,
    /** True when the model should be told the request was not actioned. */
    val refused: Boolean,
)

/**
 * Owns the observation service and turns commands into observations.
 *
 * @param service the observation service; null when perception is not wired into this build, which
 *   is reported as [VisualCapability.NotImplemented] rather than as a camera failure.
 * @param nowMs monotonic clock.
 * @param observeTimeoutMs upper bound on a single observation; kept below the runtime task deadline.
 */
class VisualCommandDispatcher(
    private val service: ObservationService?,
    private val nowMs: () -> Long,
    private val observeTimeoutMs: Long = 2_500,
) {
    init {
        require(observeTimeoutMs > 0) { "observeTimeoutMs must be > 0" }
    }

    /**
     * Capability answer for a skill name, independent of any particular model output.
     *
     * This is the function every provider must call so that local and cloud modes cannot disagree.
     */
    fun capabilityFor(skill: String): VisualCapability = when {
        skill !in VISION_SKILL_NAMES -> VisualCapability.NotImplemented(skill)
        service == null -> VisualCapability.Unavailable("视觉观察未接入，无法执行 $skill")
        else -> VisualCapability.Supported
    }

    /** Capability answer for a decoded command. */
    fun capabilityFor(command: VisionCommand): VisualCapability = capabilityFor(command.skillName())

    /**
     * Run a decoded visual command.
     *
     * Never throws for an ordinary failure: a camera problem becomes a refusal with a reason, because
     * the caller is a model turn that must produce a user-visible answer either way.
     */
    suspend fun dispatch(command: VisionCommand, world: WorldState): VisualDispatch {
        val skill = command.skillName()
        val capability = capabilityFor(command)
        if (capability !is VisualCapability.Supported) {
            return VisualDispatch(null, capability, explain(capability), observed = false, refused = true)
        }
        // A body that is physically moving must not be observed as if it were stationary: the frame
        // would be a smear and any motion trend derived from it would be meaningless.
        if (world.body.bodyType != BodyType.MOCK && world.body.motionState != dev.mibot.core.state.BodyState.STOPPED) {
            return VisualDispatch(null, VisualCapability.Unavailable("机器人在运动"),
                "机器人正在运动，此时观察画面会失真；请先停止再观察。", observed = false, refused = true)
        }
        val deadline = nowMs() + observeTimeoutMs
        val result = withTimeoutOrNull(observeTimeoutMs) {
            service!!.observe(command.target(), deadline, VisualFactSource.LIVE_CAMERA)
        } ?: return VisualDispatch(null, VisualCapability.Unavailable("观察超时"),
            "观察超时：没有在限定时间内取得新的画面。", observed = false, refused = true)

        val speech = when (result.outcome) {
            ObservationOutcome.OBSERVED -> result.facts.sceneSummary
            ObservationOutcome.TIMED_OUT -> "观察失败：${result.detail}"
            ObservationOutcome.UNAVAILABLE -> "无法观察：${result.detail}"
            ObservationOutcome.REJECTED -> "观察被拒绝：${result.detail}"
        }
        return VisualDispatch(result, capability, speech, observed = result.observed, refused = !result.observed)
    }

    private fun explain(capability: VisualCapability): String = when (capability) {
        is VisualCapability.NotImplemented -> "我目前没有实现「${capability.skill}」这项视觉能力。"
        is VisualCapability.Unavailable -> capability.reason
        VisualCapability.Supported -> ""
    }
}

/** The canonical skill name for a decoded command. */
fun VisionCommand.skillName(): String = when (this) {
    VisionCommand.Look -> "look"
    is VisionCommand.LookDirection -> "look_direction"
    VisionCommand.DetectPerson -> "detect_person"
    is VisionCommand.DetectObject -> "detect_object"
}

/**
 * The result of a pre-execution capability check, in the shape the Brain feedback channel expects.
 *
 * Providers convert this into their own feedback type; keeping the decision here means every
 * provider reaches the same verdict for the same input.
 */
data class VisionGateOutcome(
    val allowed: Boolean,
    /** Populated only when [allowed] is false. */
    val speech: String? = null,
    val reasonCode: String? = null,
)

object VisionGate {
    /**
     * Decide whether a raw user utterance is asking for a visual observation, and whether we can do it.
     *
     * This is the replacement for the blanket "these four skills are unsupported" rejection. It is
     * deliberately *permissive about intent and strict about capability*: recognising that the user
     * asked to look is cheap and safe; the question that matters is whether an observation can
     * actually be performed, which [capabilityFor] answers.
     *
     * @return null when the utterance is not a visual request at all, so the caller falls through to
     *   its normal model path.
     */
    fun gate(userInput: String, dispatcher: VisualCommandDispatcher): VisionGateOutcome? {
        val requested = requestedSkill(userInput) ?: return null
        return when (val capability = dispatcher.capabilityFor(requested)) {
            is VisualCapability.Supported -> VisionGateOutcome(allowed = true)
            is VisualCapability.Unavailable -> VisionGateOutcome(false, capability.reason, "VISION_UNAVAILABLE")
            is VisualCapability.NotImplemented -> VisionGateOutcome(false,
                "我目前没有实现「$requested」这项视觉能力。", "VISION_NOT_IMPLEMENTED")
        }
    }

    /**
     * Map an utterance to the observation skill it is asking for.
     *
     * Intentionally narrow: only an *explicit* request to observe maps here. A question that merely
     * mentions a camera word ("摄像头多少钱") must not be turned into an observation.
     *
     * Two recognised forms:
     *  - an explicit canonical invocation, `调用 look` / `请调用 detect_person`, which names the skill
     *    directly. Recognising this here keeps the capability answer the same no matter how the user
     *    phrases it — the previous code recognised this form in one provider and not another.
     *  - a natural request to look, e.g. `看一下前面有什么`.
     */
    fun requestedSkill(userInput: String): String? {
        val t = userInput.trim().lowercase()
        if (t.isEmpty()) return null
        // Explicit skill naming wins, because it is unambiguous.
        val named = Regex("(?:调用|执行)\\s*(${VISION_SKILL_NAMES.joinToString("|")})(?![A-Za-z0-9_])").find(t)
        if (named != null) return named.groupValues[1]
        val asksToLook = listOf("看一下", "看看", "看下", "观察一下", "观察下", "瞧一眼", "看一眼")
            .any { t.contains(it) } || Regex("^看(一下)?(前面|前方|左边|右边|周围|四周)?[。！？!?]*$").containsMatchIn(t)
        if (!asksToLook) return null
        return when {
            t.contains("人") && (t.contains("有") || t.contains("没有") || t.contains("找") || t.contains("谁")) -> "detect_person"
            t.contains("找") -> "detect_object"
            t.contains("左边") || t.contains("左侧") -> "look_direction"
            t.contains("右边") || t.contains("右侧") -> "look_direction"
            t.contains("前面") || t.contains("前方") -> "look_direction"
            else -> "look"
        }
    }
}

/** Maps a `look_direction` utterance to the screen-space direction it names. */
fun directionFromUtterance(userInput: String): dev.mibot.core.state.Direction {
    val t = userInput.lowercase()
    return when {
        t.contains("左") -> dev.mibot.core.state.Direction.LEFT
        t.contains("右") -> dev.mibot.core.state.Direction.RIGHT
        else -> dev.mibot.core.state.Direction.CENTER
    }
}

/**
 * True when the skill is one of the four observation skills.
 *
 * Exposed so a provider can assert its behaviour matches [VISION_SKILL_NAMES] instead of hard-coding
 * its own list, which is how the local/cloud divergence arose in the first place.
 */
fun isVisionSkill(skill: String): Boolean = skill in VISION_SKILL_NAMES

/**
 * Every observation command maps to the same runtime skill: `Skill.Inspect`.
 *
 * There is deliberately no mapping to `Skill.LookDirection`, because that skill *rotates the
 * chassis*. A visual observation must never imply motion — "look left" observes the left of the
 * current picture, and turning the robot is a separate decision that has to pass the safety gate.
 * Mapping a vision command onto a motion skill here would quietly reintroduce the bypass this
 * codebase forbids.
 */
fun VisionCommand.toSkill(): Skill = Skill.Inspect
