package dev.mibot.core.brain

import dev.mibot.core.control.ControlResult
import dev.mibot.core.control.ControlStatus
import dev.mibot.core.skills.CanonicalActionJson
import dev.mibot.core.skills.UnsupportedActionException
import dev.mibot.core.state.BrainFeedbackMode
import dev.mibot.core.state.WorldState
import kotlin.math.roundToInt

/**
 * The Brain→Runtime hop of the real-LLM action path, kept deterministic and free of Runtime authority.
 *
 * The model answers canonical v1 (`{"mode":"act","action":{"skill":"move_forward","args":{"distance_cm":20}}}`,
 * grammar `app/src/main/assets/brain/mibot_canonical_v1.gbnf`). [CanonicalDecisionJson] is the only parser
 * for that form. This object translates an already-decoded proposal into the C4 canonical action string
 * (`{"action":"move_distance","cm":20}`) that [dev.mibot.core.control.ActionDispatcher.dispatchCanonical]
 * accepts, so the single execution authority sees exactly the same JSON a remote/LLM caller would send.
 * Direction is carried by the sign of `cm`, matching [dev.mibot.core.control.RobotAction.Move]: canonical
 * v1 `move_backward` has a positive magnitude, and the single negation happens here.
 *
 * Nothing here dispatches. A refusal returns the C4 error string instead of an action, and the caller turns
 * it into a user-visible Brain feedback. No parameter of this form can express PWM, duty cycle or a port.
 */
object BrainCanonicalBridge {
    private const val MAX_ACTION_CHARS = 180

    /** The C4 payload for an accepted canonical proposal, or a readable refusal reason. */
    sealed interface Translation {
        data class Accepted(val action: String) : Translation
        data class Refused(val reason: String, val unsupported: Boolean = false) : Translation
    }

    fun translate(raw: String, world: WorldState): Translation {
        val decision = try {
            CanonicalDecisionJson.decode(raw)
        } catch (e: IllegalArgumentException) {
            return Translation.Refused("invalid_model_json")
        } catch (e: java.io.IOException) {
            // Gson signals an unterminated payload (including "") with EOFException, an IOException.
            return Translation.Refused("invalid_model_json")
        } catch (e: IllegalStateException) {
            // Decoding an unknown mode/an unexpected shape fails the same way: no action exists.
            return Translation.Refused("invalid_model_json")
        }
        return try {
            when (decision.mode) {
                "act" -> translateAction(decision, world)
                "reply", "clarify", "escalate", "noop" -> Translation.Refused("model_did_not_propose_an_action:${decision.mode}")
                else -> Translation.Refused("invalid_model_json")
            }
        } catch (e: UnsupportedActionException) {
            Translation.Refused(e.message ?: "UNSUPPORTED_ACTION", unsupported = true)
        } catch (e: IllegalArgumentException) {
            // CanonicalDecision.action already applied the capability intersection (Mock-only motion, the
            // <=100 cm Runtime limit, nonzero rotation); this is its own readable reason.
            Translation.Refused(e.message ?: "rejected_by_capability_boundary",
                unsupported = e.message?.startsWith("UNSUPPORTED canonical capability:") == true)
        } catch (e: IllegalStateException) {
            Translation.Refused(e.message ?: "rejected_by_capability_boundary")
        }
    }

    private fun translateAction(decision: CanonicalDecision, world: WorldState): Translation {
        decision.action(world) // Capability intersection first; a local variable would bypass its checks.
        val skill = decision.skill ?: return Translation.Refused("invalid_model_json")
        val args = decision.argsJson
        val json = when (skill) {
            "move_forward", "move_backward" -> {
                val cm = args.get("distance_cm").asInt
                val magnitude = if (skill == "move_backward") -cm else cm
                """{"action":"move_distance","cm":$magnitude}"""
            }
            "rotate" -> {
                // canonical v1: positive angle_deg is clockwise (right). C4: positive deg is a left turn.
                val deg = args.get("angle_deg").asInt
                """{"action":"turn_angle","deg":${-deg}}"""
            }
            "stop" -> """{"action":"stop"}"""
            else -> return Translation.Refused("UNSUPPORTED_ACTION: $skill has no C4 canonical equivalent", unsupported = true)
        }
        require(json.length <= MAX_ACTION_CHARS)
        // Round-trip through the frozen decoder so the string handed to Runtime is known to be decodable.
        try {
            CanonicalActionJson.decode(json)
        } catch (e: UnsupportedActionException) {
            return Translation.Refused(e.message ?: "UNSUPPORTED_ACTION", unsupported = true)
        } catch (e: IllegalArgumentException) {
            return Translation.Refused(e.message ?: "invalid_canonical_action")
        }
        return Translation.Accepted(json)
    }

    /**
     * Brain-side lifecycle of one proposal. `ACKNOWLEDGED` is *not* a terminal success: only the Runtime's
     * own terminal [ControlResult] moves a proposal to COMPLETED or FAILED.
     */
    enum class Phase { ACCEPTED, EXECUTING, COMPLETED, FAILED, CANCELLED }

    /**
     * Map a Runtime outcome onto that lifecycle. A CANCELLED result means STOP, cancellation or a
     * superseding user turn reached Runtime while the action was live; it is never reported as done.
     */
    fun phaseOf(result: ControlResult): Phase = when (result.status) {
        ControlStatus.SUCCESS -> Phase.COMPLETED
        ControlStatus.CANCELLED -> Phase.CANCELLED
        else -> Phase.FAILED
    }

    /** Chinese status line for the user; text reflects the Runtime terminal state, never the model's words. */
    fun statusText(action: String, phase: Phase, result: ControlResult? = null): String = when (phase) {
        Phase.ACCEPTED -> "已受理：$action（尚未执行）。"
        Phase.EXECUTING -> "执行中：$action。"
        Phase.COMPLETED -> "已完成：$action。"
        Phase.CANCELLED -> "已取消：$action（收到停止或新的指令）。"
        Phase.FAILED -> "未完成：$action；${readable(result?.status, result?.detail)}。"
    }

    fun readable(status: ControlStatus?, detail: String?): String {
        val why = detail.orEmpty()
        return when (status) {
            null -> "无执行结果"
            ControlStatus.INVALID -> "参数不合法。$why"
            ControlStatus.UNSUPPORTED -> "当前不支持。$why"
            ControlStatus.REJECTED -> when {
                why.startsWith("MOTION_STOP_LATCHED") -> "运动已停止锁定，需显式恢复后才能移动"
                why.startsWith("Runtime busy") -> "机器人正在执行上一个动作"
                why.contains("foreground") -> "应用不在前台"
                else -> "被运行时拒绝。$why"
            }
            ControlStatus.DISCONNECTED -> "身体未连接"
            ControlStatus.TIMEOUT -> "执行超时"
            ControlStatus.FAILED -> "执行失败。$why"
            ControlStatus.CANCELLED -> "执行被取消"
            ControlStatus.SUCCESS -> "已完成"
        }
    }

    /** Human-readable action label used in status lines (never the raw JSON). */
    fun label(action: String): String = runCatching { CanonicalActionJson.decode(action) }.getOrNull()?.let { a ->
        when (a) {
            is dev.mibot.core.control.RobotAction.Move -> {
                val cm = (a.distanceM * 100).roundToInt()
                if (cm >= 0) "前进 ${cm}cm" else "后退 ${-cm}cm"
            }
            is dev.mibot.core.control.RobotAction.Turn -> {
                val deg = (a.angleRad * 180 / kotlin.math.PI).roundToInt()
                if (deg > 0) "左转 $deg°" else "右转 ${-deg}°"
            }
            dev.mibot.core.control.RobotAction.Stop -> "STOP（停止）"
            else -> a::class.simpleName.orEmpty()
        }
    } ?: "动作"

    /**
     * Readable reason for a refused C4 form. Known codes become operator-facing Chinese; anything else is
     * shown verbatim because it already is the decoder's own specific reason.
     */
    fun readableRefusal(code: String, unsupported: Boolean = false): String = when {
        unsupported -> "当前不支持该动作。$code"
        code == "invalid_model_json" -> "模型没有返回合法的动作 JSON，未执行任何动作。"
        code.startsWith("model_did_not_propose_an_action") -> "模型本轮没有提出可执行动作。"
        code == "not_canonical_v1" -> "该提案不是 canonical 动作，未通过 Brain→Runtime 通道执行。"
        code == "rejected_by_capability_boundary" -> "动作超出当前能力边界，未执行。"
        else -> "动作未通过校验：$code"
    }

    /**
     * Feedback mode for a lifecycle phase. Progress and success are their own modes so nothing downstream
     * can read an acknowledgement as a finished action; only COMPLETED is a completed report.
     */
    fun feedback(phase: Phase): BrainFeedbackMode = when (phase) {
        Phase.ACCEPTED -> BrainFeedbackMode.ACCEPTED
        Phase.EXECUTING -> BrainFeedbackMode.EXECUTING
        Phase.COMPLETED -> BrainFeedbackMode.COMPLETED
        Phase.CANCELLED -> BrainFeedbackMode.CANCELLED
        Phase.FAILED -> BrainFeedbackMode.FAILED
    }
}
