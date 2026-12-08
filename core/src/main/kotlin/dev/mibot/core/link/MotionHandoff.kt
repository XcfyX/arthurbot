package dev.mibot.core.link

/** Where the current motion intent came from. Only a live manual gesture may survive a handoff. */
enum class IntentSource { MANUAL, AUTONOMOUS }

/** The operator's **live** intent, re-sampled every tick while the finger stays down. */
sealed class MotionIntent {
    data class Drive(val left: Int, val right: Int) : MotionIntent()
    data class SingleWheel(val wheel: String, val pwm: Int) : MotionIntent()
}

enum class HandoffState { IDLE, HOLDING, SOURCE_LOST, REVOKING, REACQUIRING, RESUMED, REFUSED, STOPPED }

sealed class HandoffAction {
    object Idle : HandoffAction()
    /** Renew (or move) the live intent onto [link]; the caller applies its normal lease/expiry. */
    data class Renew(val link: LinkId, val intent: MotionIntent) : HandoffAction()
    /** Stop immediately. Never deferred until a link comes back. */
    data class StopNow(val link: LinkId?, val reason: String) : HandoffAction()
    /** Motion is not allowed; the console must show [reason] instead of pretending to hold. */
    data class Refused(val reason: String) : HandoffAction()
}

data class HandoffInput(
    val nowMs: Long,
    val holding: Boolean,
    val intent: MotionIntent?,
    val source: IntentSource = IntentSource.MANUAL,
    /** Last moment the gesture produced a fresh sample; staleness invalidates the intent. */
    val intentRenewedAtMs: Long,
    /** Link that currently owns the motion session, or null when none does. */
    val activeLink: LinkId?,
    /** Links that are connected, authenticated and healthy enough to carry motion. */
    val availableLinks: Set<LinkId>,
    /** True once the previous session is proven dead: RELEASE acknowledged, or the lease/watchdog expired. */
    val oldSessionRevoked: Boolean,
    val stopLatched: Boolean,
    val fault: Boolean,
    /** Firmware identity (boot|session|epoch). Any change invalidates the intent. */
    val identity: String,
    /**
     * When a control frame for this press was last actually **acknowledged by the ESP**, or 0 when
     * there is no such evidence. The outage is measured from here, never from a mere decision to
     * renew, because only an accepted lease proves that motion was really running.
     */
    val lastAcceptedRenewAtMs: Long = 0,
)

data class HandoffResult(val state: HandoffState, val action: HandoffAction, val reason: String)

/**
 * Motion handoff state machine.
 *
 * Requirement: while the operator is **still holding** a motion control and the active link dies,
 * the live intent may continue on the surviving link — after the old session is provably revoked.
 * It is explicitly *not* a replay of cached DRIVE commands:
 *
 *  - the intent must be MANUAL, still fresh ([intentFreshMs]) and `holding == true` at this tick;
 *  - lifting the finger, cancelling the gesture, STOP, a fault or any identity change invalidates
 *    the intent immediately and stops, without waiting for either link;
 *  - handoff is refused unless the old session is proven revoked, and refused entirely once the
 *    pause exceeds [maxHandoffPauseMs] so a late reconnection cannot resume a stale press;
 *  - autonomous/Body motion never enters this path.
 */
class MotionHandoff(
    private val intentFreshMs: Long = 400,
    private val maxHandoffPauseMs: Long = 1_500,
) {
    var state: HandoffState = HandoffState.IDLE; private set
    private var lossStartedAtMs: Long = 0
    /**
     * Last moment a renewal actually went out on a live link. The outage length is measured from
     * here, not from the first tick that noticed the loss — otherwise a long stall (a suspended app,
     * a blocked main thread) would look like a zero-length outage and wrongly resume a stale press.
     */
    private var lastRenewAtMs: Long = 0
    private var identity: String? = null
    var lastRefusalReason: String? = null; private set

    /**
     * True while this press may still have a live firmware lease.
     *
     * [HandoffState.STOPPED] is a **latched** display state: a STOP/fault has already been delivered
     * and the latch has not been released yet. It is not motion that still needs another STOP on
     * every tick. Level-triggering StopNow from STOPPED re-sent a safety frame every tick and kept
     * re-arming the same latch, which is exactly what STOP once must not do.
     */
    private fun isEngaged(): Boolean =
        state != HandoffState.IDLE && state != HandoffState.STOPPED

    fun onTick(input: HandoffInput): HandoffResult {
        // Identity change (new boot/session/epoch) always invalidates the intent first.
        if (identity != null && identity != input.identity) {
            // Any press that reached the handoff -- holding, resuming, revoking a lost session or
            // refused mid-handoff -- may still have a live firmware lease. Stop it; "was moving" is
            // not the same as "the old channel is still reachable".
            val wasEngaged = isEngaged()
            identity = input.identity
            lossStartedAtMs = 0
            lastRenewAtMs = 0
            state = if (wasEngaged) HandoffState.STOPPED else HandoffState.IDLE
            return finish(HandoffResult(state,
                if (wasEngaged) HandoffAction.StopNow(input.activeLink, "身份变化，旧意图作废") else HandoffAction.Idle,
                "身份变化"))
        }
        identity = input.identity

        if (input.stopLatched || input.fault) {
            val wasEngaged = isEngaged()
            // The latched state is reported honestly every tick; only the transition may cut again.
            state = HandoffState.STOPPED
            lossStartedAtMs = 0
            lastRenewAtMs = 0
            return finish(HandoffResult(state,
                if (wasEngaged) HandoffAction.StopNow(input.activeLink, if (input.fault) "故障锁定" else "STOP 锁存") else HandoffAction.Idle,
                if (input.fault) "故障锁定" else "STOP 锁存"))
        }

        // Lifting the finger stops now, whatever the links are doing. A handoff in REVOKING or
        // SOURCE_LOST has no usable active link, but the old session may still be live; release is
        // still a safety command, not an idle transition.
        if (!input.holding) {
            val wasEngaged = isEngaged()
            state = HandoffState.IDLE
            lossStartedAtMs = 0
            lastRenewAtMs = 0
            return finish(HandoffResult(state,
                if (wasEngaged) HandoffAction.StopNow(input.activeLink, "松手停止") else HandoffAction.Idle,
                "松手停止"))
        }

        // A press that was already voided (by STOP, fault, identity change, or stale intent) must stay
        // stopped until the operator lifts their finger and starts a fresh press.
        if (state == HandoffState.STOPPED) {
            lossStartedAtMs = 0
            lastRenewAtMs = 0
            val intentFreshNow = input.nowMs - input.intentRenewedAtMs <= intentFreshMs
            return finish(HandoffResult(HandoffState.STOPPED,
                if (!intentFreshNow) HandoffAction.Idle else HandoffAction.Refused("旧按压已作废，请松手后重新按下"),
                if (!intentFreshNow) "意图过期" else "旧按压已作废"))
        }

        val intent = input.intent
        if (intent == null || input.source != IntentSource.MANUAL) {
            state = HandoffState.IDLE
            lossStartedAtMs = 0
            lastRenewAtMs = 0
            return finish(HandoffResult(state, HandoffAction.Idle,
                if (input.source != IntentSource.MANUAL) "非手动意图不参与接管" else "无实时意图"))
        }

        val intentFresh = input.nowMs - input.intentRenewedAtMs <= intentFreshMs

        // Normal case: the owning link is still usable, keep renewing on it.
        val active = input.activeLink
        if (active != null && active in input.availableLinks) {
            if (!intentFresh) {
                // STOPPED is already a delivered, latched stop: an expired gesture must not produce
                // another safety frame on every tick. Any other state is a live press whose intent
                // just went stale, so it still owes the controller one explicit stop.
                val alreadyStopped = state == HandoffState.STOPPED
                state = HandoffState.STOPPED
                lastRenewAtMs = 0
                return finish(HandoffResult(state,
                    if (alreadyStopped) HandoffAction.Idle else HandoffAction.StopNow(active, "意图过期，停止"),
                    "意图过期"))
            }
            state = HandoffState.HOLDING
            lossStartedAtMs = 0
            lastRenewAtMs = input.nowMs
            return finish(HandoffResult(state, HandoffAction.Renew(active, intent), "保持 $active"))
        }

        // The owning link is gone (or there never was one): start or continue a handoff.
        if (lossStartedAtMs == 0L) lossStartedAtMs = input.nowMs
        // Evidence first: a stalled app must not look like an uninterrupted press. The local timer is
        // only a fallback for callers that cannot supply transport evidence at all.
        val origin = if (input.lastAcceptedRenewAtMs > 0) input.lastAcceptedRenewAtMs else lastRenewAtMs
        val pausedFor = if (origin > 0) input.nowMs - origin else 0

        if (!intentFresh) {
            state = HandoffState.REFUSED
            return finish(HandoffResult(state, HandoffAction.Refused("手势已失效，拒绝续行"),
                "手势已失效"))
        }
        if (pausedFor > maxHandoffPauseMs) {
            state = HandoffState.REFUSED
            return finish(HandoffResult(state,
                HandoffAction.Refused("中断 ${pausedFor}ms 超过 ${maxHandoffPauseMs}ms，拒绝自动续行"), "中断过久"))
        }
        // The old permission must be proven dead before any other link may move the motors.
        if (!input.oldSessionRevoked) {
            state = HandoffState.REVOKING
            return finish(HandoffResult(state,
                HandoffAction.Refused("旧会话尚未确认撤销（等待 RELEASE 回执或 ${'$'}watchdog 到期）"), "旧会话未撤销"))
        }
        val target = when {
            LinkId.BLE in input.availableLinks -> LinkId.BLE
            LinkId.WIFI in input.availableLinks -> LinkId.WIFI
            else -> null
        }
        if (target == null) {
            state = HandoffState.SOURCE_LOST
            return finish(HandoffResult(state, HandoffAction.Refused("无健康链路可接管"), "无健康链路"))
        }
        state = HandoffState.RESUMED
        lastRenewAtMs = input.nowMs
        return finish(HandoffResult(state, HandoffAction.Renew(target, intent),
            "已由 $target 接管（中断 ${pausedFor}ms）"))
    }

    fun reset() {
        state = HandoffState.IDLE; lossStartedAtMs = 0; lastRenewAtMs = 0; identity = null; lastRefusalReason = null
    }

    private fun finish(result: HandoffResult): HandoffResult {
        lastRefusalReason = (result.action as? HandoffAction.Refused)?.reason
        return result
    }
}
