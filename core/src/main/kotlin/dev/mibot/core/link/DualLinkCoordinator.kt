package dev.mibot.core.link

/** What one transport reports about itself at this instant, as seen by the transport layer. */
data class LinkSnapshot(
    val link: LinkId,
    val connected: Boolean,
    val authenticated: Boolean,
    /**
     * True only when the ESP's *fresh* telemetry reports this transport as the motion owner. A stale
     * telemetry stream carries no ownership fact, so a dead link never claims the session.
     */
    val ownsSession: Boolean,
    val rttMs: Long?,
    val ackTimeouts: Int,
    val recentFailures: Int,
    val telemetryAtMs: Long?,
    /**
     * True when this transport could carry a motion lease right now: connected, authenticated and
     * holding a telemetry clock fresh enough for the firmware to accept an absolute expiry. ARM and
     * the hardware gates stay the ESP's decision and are never predicted here.
     */
    val motionReady: Boolean,
    /** The ESP reports a controller fault while this link is up; it must stop any press. */
    val linkFault: Boolean = false,
)

/**
 * The ESP's own statement about who holds the motion session.
 *
 * Kept separate from any per-link claim, because "some link somewhere says it owns the session" is not
 * evidence that the session we are leaving has gone. Only the controller can say that.
 */
sealed class EspOwnership {
    /** No fresh telemetry from either link: nothing about ownership may be asserted. */
    object Unknown : EspOwnership()
    /** Fresh telemetry reports no session at all. */
    object None : EspOwnership()
    /** Fresh telemetry reports [link] as the owner. */
    data class Held(val link: LinkId, val session: Long? = null) : EspOwnership()
}

/** The one thing the transport layer must do next. */
sealed class ControlAction {
    object None : ControlAction()
    /** Keep renewing the live intent on [link]; the transport owns the lease cadence. */
    data class Renew(val link: LinkId, val intent: MotionIntent) : ControlAction()
    /** Stop now on [link]. Never deferred until a link returns. */
    data class Stop(val link: LinkId?, val reason: String) : ControlAction()
    /** Ask the transport to obtain the motion session on [link] through an explicit hand-over. */
    data class Transfer(val link: LinkId) : ControlAction()
    /** Motion is not allowed; the console shows [reason] instead of pretending to hold. */
    data class Refused(val reason: String) : ControlAction()
}

/**
 * Owns the dual-link decision for one manual press.
 *
 * It answers exactly two questions and nothing else: which transport should carry the next lease, and
 * whether the live intent may continue at all. It never touches a socket, never arms, and never
 * invents a session — the ESP arbitrates motion ownership and this class only asks for it.
 *
 * Rules, in priority order:
 *  1. A reboot, a foreign owner, STOP or a fault invalidates the press; it stays invalid until the
 *     operator lets go and presses again. A latched STOP must never be followed by a silent resume.
 *  2. Releasing the finger stops immediately, without waiting for any link.
 *  3. While the press is live the control channel only moves when the owning link can no longer carry
 *     motion. A link with a better RTT never interrupts a running press; preference applies to the
 *     *next* press, which is why [DualLinkManager] keeps ranking both links on every tick.
 *  4. A live press continues elsewhere only once the other link actually holds the session. Until then
 *     the coordinator asks for the hand-over ([ControlAction.Transfer]) and refuses to renew, so
 *     nothing can move a motor while the old owner may still be live. The ESP is the arbiter of *when*
 *     that is safe: it answers `OWNER_ACTIVE` while the incumbent still holds a lease, and `STALE` if
 *     the stated epoch would regress.
 *  5. The hand-over window is measured from the last **acknowledged** control frame, not from the last
 *     decision, so a stalled app cannot look like an uninterrupted press.
 */
class DualLinkCoordinator(
    private val manager: DualLinkManager = DualLinkManager(),
    private val handoff: MotionHandoff = MotionHandoff(),
    private val deduper: TelemetryDeduper = TelemetryDeduper(),
) {
    data class Input(
        val nowMs: Long,
        val snapshots: List<LinkSnapshot>,
        val holding: Boolean,
        val intent: MotionIntent?,
        val intentRenewedAtMs: Long,
        val stopLatched: Boolean,
        val fault: Boolean,
        /** Another controller holds the motion session and it is not our hand-over target. */
        val foreignOwner: Boolean,
        /** Firmware + boot. Epoch and session necessarily change during a hand-over, so neither is identity. */
        val identity: String,
        /** What the ESP itself says about the motion session right now. */
        val espOwnership: EspOwnership = EspOwnership.Unknown,
        /** Where the intent came from. Only a live manual gesture may survive a hand-over. */
        val source: IntentSource = IntentSource.MANUAL,
        /**
         * When a control frame for this press was last **acknowledged by the ESP**, or 0 when no frame
         * has been acknowledged yet. This is the only honest origin for "how long has motion been
         * interrupted": deciding to renew is not the same thing as a lease the controller accepted.
         */
        val lastAcceptedControlAtMs: Long = 0,
        /** A qualified motion mode may be restricted to one transport for the whole press. */
        val requiredLink: LinkId? = null,
        /**
         * Kept for call-site compatibility. It can no longer bypass the required-link loss or the
         * HANDOFF_PAUSE_MS hard stop (B5e-11); those bounds always invalidate the press.
         */
        val allowPersistentHandoff: Boolean = false,
    )

    data class Output(
        val decision: LinkDecision,
        val controlLink: LinkId?,
        val action: ControlAction,
        val handoffState: HandoffState,
        val reason: String,
        /** True once STOP/fault/a foreign owner has voided this press; only releasing clears it. */
        val pressInvalidated: Boolean = false,
        /**
         * True when a safety STOP could not reach any connected link and is still owed to the
         * controller. The STOP is re-sent as soon as a link comes back; the reason is visible to
         * the operator instead of the event disappearing as a no-op.
         */
        val stopPending: Boolean = false,
    )

    var preference: LinkPreference = LinkPreference.AUTO
    /**
     * The link the current press is actually on: the one the last renewal went out on. Before the
     * first renewal it is the link that already holds the session, because taking a second session
     * would cost a hand-over for nothing.
     */
    var activeLink: LinkId? = null
        private set
    private var invalidated = false
    /** When the current press began, used only while no acknowledged frame exists yet. */
    private var pressStartedAtMs = 0L
    /**
     * Firmware/boot identity observed on the previous held tick. Compared tick to tick so a reboot is
     * a one-shot stop event: the press stays void (via [invalidated]) until release, but staying on
     * the new identity while the same key is held must not re-fire a STOP on every tick.
     */
    private var lastHeldIdentity: String? = null
    private var pressRequiredLink: LinkId? = null
    /**
     * A safety STOP that no connected link could carry yet. It survives [reset] on purpose: a new
     * press must not erase an undelivered STOP, and the overdue command is re-sent the moment a link
     * returns.
     */
    private var pendingStopReason: String? = null

    val handoffState: HandoffState get() = handoff.state
    val lastRefusalReason: String? get() = handoff.lastRefusalReason

    fun noteTelemetry(link: LinkId, boot: Long, sampleAtMs: Long): TelemetryDeduper.Verdict =
        deduper.offer(boot, sampleAtMs, link)

    fun reset() { activeLink = null; invalidated = false; pressStartedAtMs = 0; lastHeldIdentity = null; pressRequiredLink = null; handoff.reset() }

    fun snapshot(): Map<String, Any?> = buildMap {
        putAll(manager.snapshot())
        put("activeLink", activeLink?.name)
        put("handoff", handoff.state.name)
        put("preference", preference.name)
        put("pressInvalidated", invalidated)
        putAll(deduper.snapshot())
    }

    fun tick(input: Input): Output {
        if (!input.holding) pressRequiredLink = null
        else if (pressRequiredLink == null) pressRequiredLink = input.requiredLink
        val observations = input.snapshots.map {
            LinkObservation(it.link, it.connected, it.authenticated, it.rttMs, it.ackTimeouts,
                it.recentFailures, it.telemetryAtMs)
        }
        val decision = manager.decide(observations, preference, input.nowMs)
        val eligible = decision.scores.filter { it.state == LinkState.ELIGIBLE }.map { it.link }.toSet()
        val ready = input.snapshots.filter {
            it.motionReady && it.link in eligible && (pressRequiredLink == null || it.link == pressRequiredLink)
        }.map { it.link }.toSet()
        val owned = input.snapshots.filter { it.ownsSession }.map { it.link }.toSet()

        // Ownership is reported only through the snapshot, so a single source of truth decides who
        // holds the session; the coordinator never assumes it from a request it just sent.
        val ownedReady = owned.filter { it in ready }.minByOrNull { it.ordinal }
        val target = decision.selected?.takeIf { it in ready } ?: ready.minByOrNull { it.ordinal }
        val usableActive = (activeLink ?: target)?.takeIf { it in ready && it in owned }
        val intentFresh = input.nowMs - input.intentRenewedAtMs <= HANDOFF_FRESH_MS

        // A hard stop voids this press until the operator lets go. Without this a STOP that arrives
        // while the key is still held could be followed by a silent resume once the latch clears.
        // Only the tick that actually sees a different identity is a stop; the voided press it leaves
        // behind is refused (never silently stopped again) for as long as the key stays down.
        val identityChanged = input.holding && lastHeldIdentity != null && lastHeldIdentity != input.identity
        // B5e-11: a persistent-handoff switch may keep a healthy link swap alive, but it may not
        // override a lost required link or the interrupt hard-stop timeout below. Those are physical
        // safety bounds, not a UI preference.
        val requiredLinkLost = pressRequiredLink?.let { required ->
            input.snapshots.none { it.link == required && it.connected } || activeLink?.let { it != required } == true
        } == true
        // A controller fault is global, not a property of the link that happened to report it last.
        // The per-link contract field is consumed here, so a healthy bystander link may not keep a
        // press alive while the ESP says it is faulty: fault means stop renewing and stop the press.
        val linkFault = input.snapshots.any { it.connected && it.telemetryAtMs != null && it.linkFault }
        val activeFault = input.fault || linkFault
        val hardStop = input.stopLatched || activeFault || input.foreignOwner || identityChanged || requiredLinkLost
        if (!input.holding) { invalidated = false; pressStartedAtMs = 0; lastHeldIdentity = null } else {
            if (pressStartedAtMs == 0L) pressStartedAtMs = input.nowMs
            if (hardStop) invalidated = true
            lastHeldIdentity = input.identity
        }
        // Evidence first. Until a frame has been acknowledged the press itself is the origin, so a
        // hand-over can never be attempted for longer than the window either way.
        val controlOrigin = if (input.lastAcceptedControlAtMs > 0) input.lastAcceptedControlAtMs else pressStartedAtMs
        val pausedFor = if (controlOrigin > 0) input.nowMs - controlOrigin else 0L
        if (input.holding && pausedFor > HANDOFF_PAUSE_MS) invalidated = true
        val wantsContinue = input.holding && input.intent != null && intentFresh && !hardStop &&
            !invalidated && input.source == IntentSource.MANUAL

        val handoffResult = handoff.onTick(
            HandoffInput(
                nowMs = input.nowMs,
                holding = input.holding,
                intent = input.intent,
                source = input.source,
                intentRenewedAtMs = input.intentRenewedAtMs,
                activeLink = usableActive,
                availableLinks = ready.intersect(owned),
                // Only the ESP's own statement counts. "Some link claims ownership" is not proof that
                // the session we are leaving has gone, and an unknown state is never treated as proof.
                oldSessionRevoked = revoked(input.espOwnership, activeLink),
                stopLatched = hardStop,
                fault = activeFault,
                identity = input.identity,
                lastAcceptedRenewAtMs = controlOrigin,
            )
        )

        // A press whose channel died needs the session moved. This is requested at once instead of
        // after the ESP's 1.5 s idle release, but the request can never move a motor: transfer only
        // grants ownership, and the winner still has to send its own ARM before anything turns.
        val transfer = if (wantsContinue && usableActive == null && target != null && target !in owned &&
            (pausedFor <= HANDOFF_PAUSE_MS || input.allowPersistentHandoff) &&
            (activeLink == null || ownedReady == null)) target else null

        val reachable = input.snapshots.filter { it.connected }.map { it.link }
        val stopNow = handoffResult.action as? HandoffAction.StopNow
        if (stopNow != null) {
            // The stop is owed whenever no link could carry it. Closing a transient must never
            // downgrade release/STOP/fault into "nothing happened": the text stays visible and the
            // command is re-sent on the first tick a link is back.
            pendingStopReason = if (reachable.isEmpty()) stopNow.reason else null
        }
        val pendingStop = pendingStopReason
        val action = when {
            // The stop itself always goes out, whatever else is true: a voided press must still be
            // neutralised explicitly rather than merely refused.
            stopNow != null -> {
                val lastControlLink = stopNow.link ?: activeLink
                activeLink = null
                ControlAction.Stop(lastControlLink, stopNow.reason)
            }
            // An earlier STOP found no link. Deliver it now that one is connected, before any new
            // motion is considered; until then the refusal names the overdue STOP.
            pendingStop != null -> {
                activeLink = null
                val target = reachable.minByOrNull { it.ordinal }
                if (target != null) {
                    pendingStopReason = null
                    ControlAction.Stop(target, pendingStop)
                } else {
                    ControlAction.Refused("$pendingStop；当前无在位链路，恢复后补发 STOP")
                }
            }
            // A voided press can neither continue nor be handed over until the operator lets go.
            input.holding && invalidated -> {
                activeLink = null
                ControlAction.Refused("本次按压已因 STOP/故障/外来控制源失效；松手后可重新按下")
            }
            transfer != null -> ControlAction.Transfer(transfer)
            handoffResult.action is HandoffAction.Idle -> ControlAction.None
            handoffResult.action is HandoffAction.Refused ->
                ControlAction.Refused((handoffResult.action as HandoffAction.Refused).reason)
            else -> {
                val renew = handoffResult.action as HandoffAction.Renew
                activeLink = renew.link
                ControlAction.Renew(renew.link, renew.intent)
            }
        }
        val reason = when (action) {
            is ControlAction.Transfer -> "等待 ${(action as ControlAction.Transfer).link} 取得运动会话"
            is ControlAction.Refused -> (action as ControlAction.Refused).reason
            else -> handoffResult.reason
        }
        return Output(decision, (action as? ControlAction.Renew)?.link, action, handoffResult.state, reason,
            invalidated, stopPending = pendingStopReason != null)
    }

    /**
     * Proof that the session we are leaving is gone.
     *
     * Only the ESP can say so. A link's own claim is not evidence: the very link we are leaving may
     * still be reporting that it owns the session.
     */
    private fun revoked(ownership: EspOwnership, leaving: LinkId?): Boolean = when (ownership) {
        EspOwnership.Unknown -> false
        EspOwnership.None -> true
        is EspOwnership.Held -> leaving == null || ownership.link != leaving
    }

    private companion object {
        /** Matches [MotionHandoff]'s freshness budget so both stages agree on what a live gesture is. */
        const val HANDOFF_FRESH_MS = 400L
        const val HANDOFF_PAUSE_MS = 1_500L
    }
}
