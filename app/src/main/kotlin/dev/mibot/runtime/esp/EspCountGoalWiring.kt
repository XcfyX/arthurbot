package dev.mibot.runtime.esp

import dev.mibot.core.link.EspLinkProtocol
import dev.mibot.core.motion.CountGoalIdentity

/**
 * Binds the existing W1 count-goal frame transport to the live ESP Wi-Fi link.
 *
 * This is the production-side step the count-goal stack was missing: [EspWifiCountGoalTransport] and
 * [CountGoalReplyRouter] already carry W1 frames and correlate replies by sequence, and
 * [EspWifiClient] speaks the same socket — but nothing forwarded one to the other. [attach] does only
 * that: no new transport, no second command language, no state.
 *
 * It grants **no motion**. The firmware still refuses `MOVECOUNTS` unless it was built with its own
 * count-target qualification, and the Runtime still admits motion only for a MOCK body. Attaching is a
 * link-level action for a qualification window; installing a body remains a separate, audited step.
 *
 * Usage for a hardware window:
 * ```
 * val transport = EspCountGoalWiring.attach(client) ?: error("link not connected")
 * // The driver must allocate its W1 sequences from the link (client::allocateCountGoalSequence),
 * // because STATUS/HEARTBEAT share the firmware's per-session sequence counter.
 * ...
 * EspCountGoalWiring.detach(client, transport)
 * ```
 */
object EspCountGoalWiring {

    /**
     * Attach the reply sink and return a transport for the link's current identity.
     *
     * Returns `null` when the link is not connected/authenticated or a transport is already attached:
     * silently replacing one would route that transport's outcomes into this one's router, so the
     * caller must detach first.
     */
    fun attach(client: EspWifiClient): EspWifiCountGoalTransport? =
        (attachEffect(client) as? EspCountGoalTransportEffect.Attached)?.transport

    /**
     * Same decision, applied to [link], reporting outcome.
     *
     * Split from [attach] so the "already attached / no identity" refusal can be told apart from a
     * success without the caller re-deriving it, and so the whole decision runs over the narrow
     * [CountGoalLink] surface on a JVM. [EspCountGoalTransportEffect.isAttached] is false when the
     * link refused; nothing is left partially installed in that case.
     */
    fun attachEffect(link: CountGoalLink): EspCountGoalTransportEffect {
        if (link.countGoalReplySink != null) return EspCountGoalTransportEffect.Refused(AttachRefusal.ALREADY_ATTACHED)
        val identity = link.identity() ?: return EspCountGoalTransportEffect.Refused(AttachRefusal.NO_IDENTITY)
        val transport = EspWifiCountGoalTransport(identity, EspCountGoalControlAdapter(link, identity),
            firmwareNowMs = link::firmwareNowMs)
        link.countGoalReplySink = { bytes, sequence, boot -> transport.deliverAck(bytes, sequence, boot) }
        return EspCountGoalTransportEffect.Attached(transport, identity)
    }

    /** Stop routing replies and drop any in-flight correlation. Safe to call when not attached. */
    fun detach(client: EspWifiClient, transport: EspWifiCountGoalTransport? = null) {
        client.countGoalReplySink = null
        transport?.reset()
    }

    /**
     * Build the read-only `GOALSTATUS` frame for [identity] under the link's own sequence space.
     *
     * A goal-status read is answered even when the firmware has no count-target qualification
     * (`available:false`), so this is the probe that lets a hardware window distinguish "link and
     * firmware answer" from "count targets are actually authorised" without commanding motion. The
     * reply's top-level `ok/result` is parsed by the existing protocol code; `available` and the goal
     * state live in the same reply and must be read from it, never inferred.
     */
    fun goalStatusFrame(client: EspWifiClient, identity: CountGoalIdentity): String? {
        val sequence = client.allocateCountGoalSequence()
        if (sequence <= 0L) return null
        return when (val built = EspLinkProtocol.goalStatus(identity.session, identity.epoch, sequence)) {
            is EspLinkProtocol.Build.Ok -> built.text
            is EspLinkProtocol.Build.Refused -> null
        }
    }
}
