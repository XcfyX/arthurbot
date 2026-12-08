package dev.mibot.core.brain

import dev.mibot.core.skills.Skill
import dev.mibot.core.state.WorldState

/**
 * The core-side wiring point for canonical **v1.1**: one model answer plus the current [WorldState] in,
 * one ordered plan (or one terminal answer, or one refusal) out.
 *
 * This is the layer Agent 4 (NLU) and Agent 5 (execution) both call, so it owns exactly two decisions and
 * nothing else: which *protocol* the answer is read as, and what the answer *means*. It does not execute,
 * does not touch a body, a STOP latch or an epoch, and holds no state — every call passes the world in.
 *
 * ## v1.3 只改词表
 *
 * [vocabulary] 决定接受的技能集（[CanonicalVocabulary.V13] 新增云台四件与 `observe_scene`、退役四个旧观测名），
 * 其余规则（六步上限、`steps`/`action` 互斥、STOP 独大、能力裁剪）与 v1.1 完全一致。
 *
 * ## The switch is explicit and off by default
 *
 * v1.1 is a new protocol, so it is **never** enabled by accident: [DEFAULT] and the no-argument
 * [CanonicalSequenceContract] both leave it off, and a disabled contract refuses anything only v1.1 can
 * express (`steps`, `cancel`). Enabling it is one explicit constructor argument at the composition root that
 * already knows which prompt and grammar the model was served. There is deliberately no global mutable
 * flag: one process could otherwise serve v1 and v1.1 turns against the same model without noticing.
 */
class CanonicalSequenceContract(
    val v11Enabled: Boolean = false,
    /**
     * 词表版本。默认 [CanonicalVocabulary.V12]：既有调用方（Windows 控制台、App 的 v1.2 通道）
     * 解码结论逐字节不变。[CanonicalVocabulary.V13] 只由 [V13] 显式启用，且必须与 v1.3 契约三元组一致。
     */
    val vocabulary: CanonicalVocabulary = CanonicalVocabulary.V12,
) {

    /** What one model answer amounts to. Construction grants no execution authority. */
    sealed interface Resolution {
        /**
         * Ordered skills to hand to an executor, in the payload's own order. Never empty and never a
         * partial plan: a sequence is refused whole rather than truncated to what is currently legal.
         */
        data class Plan(val steps: List<Skill>) : Resolution
        /** A terminal non-act answer (`reply`/`clarify`/`escalate`/`noop`/`cancel`): no Skill, no motion. */
        data class Answer(val mode: String, val text: String) : Resolution
        /**
         * Nothing may run. [unsupported] distinguishes a capability the robot does not implement from a
         * malformed or out-of-envelope request, so the caller can word its notice honestly.
         */
        data class Refused(val reason: String, val unsupported: Boolean = false) : Resolution
    }

    /**
     * Read [raw] as the protocol this contract is configured for, then project it against [world].
     *
     * Never throws: every rejection, including the frozen v1 decoder's own shapes, comes back as
     * [Resolution.Refused]. A caller handles four outcomes instead of guessing which exception a malformed
     * payload would raise.
     */
    fun resolve(raw: String, world: WorldState): Resolution {
        val decision = try { CanonicalSequenceJson.decode(raw, vocabulary) } catch (e: IllegalArgumentException) {
            return Resolution.Refused(e.message ?: "invalid_canonical_payload")
        } catch (e: ArithmeticException) {
            // CanonicalSequenceJson normalises these; the guard stays here so resolve() keeps its
            // "never throws" promise even if a future decoder path lets one through unwrapped.
            return Resolution.Refused(e.message ?: "invalid_canonical_payload")
        }
        // Anything only v1.1 can express stays refused until the caller opts in, so a v1 prompt can never
        // be served a v1.1-shaped answer and have it silently accepted. The test is the *shape* (`steps`
        // appeared at all), not the length: a v1 grammar has no `steps` field, so `[one step]` is just as
        // out of protocol as `[two steps]` and must not slip through on a size check.
        if (!v11Enabled && (decision.cancelRequested || decision.usesSteps)) {
            return Resolution.Refused("V11_DISABLED: this contract reads canonical v1 only")
        }
        if (decision.mode != "act") return Resolution.Answer(decision.mode, decision.text.orEmpty())
        return try {
            Resolution.Plan(decision.plan(world))
        } catch (e: IllegalArgumentException) {
            val message = e.message.orEmpty()
            // An unimplemented capability keeps its own wording: "not built yet" is not "bad request".
            Resolution.Refused(message, unsupported = message.startsWith("UNSUPPORTED canonical capability:"))
        } catch (e: ArithmeticException) {
            // Projection arithmetic must not escape either: a refusal is still a refusal.
            Resolution.Refused(e.message ?: "invalid_canonical_payload")
        }
    }

    companion object {
        /** v1.1 off: the default every existing call site keeps. */
        const val V11_ENABLED_BY_DEFAULT = false
        val DEFAULT = CanonicalSequenceContract(V11_ENABLED_BY_DEFAULT)
        /** The opt-in instance an App wires once it serves the v1.1 prompt and grammar. */
        val V11 = CanonicalSequenceContract(v11Enabled = true)
        /**
         * canonical v1.3：云台四件 + observe_scene，旧四个观测名退役。配置根只有在真正下发
         * `MIBOT_PRODUCT_SYSTEM_PROMPT_V13.md` + `SKILL_SET_FROZEN_V13.json` + `mibot_canonical_v13.gbnf`
         * 时才能选它——词表与语法是同一份契约的三件套。
         */
        val V13 = CanonicalSequenceContract(v11Enabled = true, vocabulary = CanonicalVocabulary.V13)
    }
}
