package dev.mibot.core.control

import dev.mibot.core.behavior.RobotRuntime
import dev.mibot.core.skills.CanonicalActionJson
import dev.mibot.core.skills.UnsupportedActionException
import dev.mibot.core.state.*

/** Runtime owns the single execution/cancellation authority. No independent queue or body access. */
class ActionDispatcher internal constructor(private val runtime: RobotRuntime) {
    suspend fun dispatch(action: RobotAction): ControlResult = runtime.executeAction(action)
    suspend fun dispatchJson(json: String): ControlResult {
        val action = try { RobotActionJson.decode(json) } catch (_: IllegalArgumentException) {
            return ControlResult(ControlStatus.INVALID, "Invalid RobotAction JSON")
        }
        return dispatch(action)
    }

    /**
     * Accept one **C4 canonical** action (`{"action":"move_distance","cm":20}`) and run it through the
     * same single execution authority as [dispatch].
     *
     * This is the external/remote/LLM semantic contract, not the v1 grammar the model emits and not
     * [RobotActionJson]'s `{"version":1,"type":…}` form. The three are kept as separate entry points on
     * purpose: sniffing which grammar a payload is would mean two parsers silently accepting each
     * other's input, and a field that only one of them defines would then be ignored rather than
     * rejected.
     *
     * Decoding grants no authority. The decoded action goes through [RobotRuntime.executeAction], so
     * SafetyValidator, the stop latch, the epoch and the body's own gates all still apply — a C4 caller
     * gets exactly the status a typed caller would.
     *
     * A recognised verb this round cannot execute is [ControlStatus.UNSUPPORTED] with its reason, not
     * INVALID and not a downgrade to a neighbouring action: `go_to` needs a navigation target and
     * `report_battery` is a query, and both have no [RobotAction] equivalent. Callers can therefore tell
     * a capability gap from a typo.
     */
    suspend fun dispatchCanonical(json: String): ControlResult = when (val decoded = decode(json)) {
        is Decoded.Action -> dispatch(decoded.action)
        is Decoded.Refused -> decoded.result
    }

    /**
     * The same authority, checks and status as [dispatchCanonical], for one specific turn of [runtime]. Its one
     * action must not be refused as "busy" merely because the turn that proposed it is live; that is also what lets
     * STOP cancel the turn. The active field is set aside for the duration of the hand-over only, so another caller
     * still meets the busy check, and a hand-over by anything but that turn is refused before it touches a field.
     *
     * This is the owning turn's sole entry and deliberately internal: a plain caller uses [dispatchCanonical].
     * [owner] is the ticket [RobotRuntime.submit] issued to the turn; a coroutine that never received one has no
     * ticket to present, so "not yours" cannot be expressed by simply calling this method.
     *
     * [seen] receives the token the dispatched action reserved, so the turn reports its terminal phase under
     * the action's own token instead of the epoch it happens to observe at settlement time.
     */
    internal suspend fun dispatchCanonicalDetached(json: String, owner: RobotRuntime.TurnTicket, seen: RobotRuntime.DetachedDispatched?): ControlResult {
        // Checked before decoding, so "not yours" always reads as a refusal and never as a malformed payload.
        if (!runtime.ownsTurn(owner)) return ControlResult(ControlStatus.REJECTED, "Detached dispatch is only for the owning turn; no live task")
        return when (val decoded = decode(json)) {
            is Decoded.Refused -> decoded.result
            is Decoded.Action -> runtime.executeDetached(owner, decoded.action, seen)
        }
    }

    private sealed interface Decoded {
        class Action(val action: RobotAction) : Decoded
        class Refused(val result: ControlResult) : Decoded
    }

    private fun decode(json: String): Decoded {
        val action = try {
            CanonicalActionJson.decode(json)
        } catch (e: UnsupportedActionException) {
            return Decoded.Refused(ControlResult(ControlStatus.UNSUPPORTED, e.message ?: "Unsupported canonical action"))
        } catch (_: IllegalArgumentException) {
            return Decoded.Refused(ControlResult(ControlStatus.INVALID, "Invalid canonical action JSON"))
        }
        return Decoded.Action(action)
    }

    fun snapshot(): ControlWorldState = runtime.controlSnapshot()
}

/** Projection of existing observations. USB placeholder defaults cannot establish measured rest. */
data class ControlWorldState(
    val systemState: SystemState,
    val interactionState: InteractionState,
    val bodyType: BodyType,
    val bodyConnected: Boolean,
    val isMoving: Boolean?,
    val currentExpression: FaceExpression,
    val espConnected: Boolean?,
    val phoneBatteryPercent: Int?,
    val robotBatteryPercent: Int?,
    val userVisible: Boolean?
)
