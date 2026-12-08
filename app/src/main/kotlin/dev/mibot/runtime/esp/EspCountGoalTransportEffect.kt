package dev.mibot.runtime.esp

import dev.mibot.core.motion.CountGoalIdentity

/** Why a count-goal attach did not happen. Never inferred by the caller; always the wiring's own answer. */
enum class AttachRefusal {
    /** A transport is already installed. Replacing it would route its outcomes into the new router. */
    ALREADY_ATTACHED,

    /** The link is not connected/authenticated, so no goal could be authorised under it. */
    NO_IDENTITY,
}

/**
 * The outcome of one attach attempt.
 *
 * It is a value rather than a nullable transport so "attached" and "refused, and why" cannot be
 * confused: `null` alone would make a busy link and a dead link look identical in the UI, and the
 * operator has to be told which one it is (a flapping link retries by itself; a refused one needs a
 * decision).
 */
sealed interface EspCountGoalTransportEffect {
    val isAttached: Boolean

    data class Attached(
        val transport: EspWifiCountGoalTransport,
        val identity: CountGoalIdentity,
    ) : EspCountGoalTransportEffect {
        override val isAttached: Boolean get() = true
    }

    data class Refused(val reason: AttachRefusal) : EspCountGoalTransportEffect {
        override val isAttached: Boolean get() = false
    }
}

/**
 * Adapt the narrow [CountGoalLink] to the frame transport's control surface.
 *
 * The transport only needs identity, a way to put a frame on the wire, the last reported stop
 * counter and a cut. Over the real client those are its own W1 send path and STOP; over this
 * adapter they are the same calls, so a transport built from a test link behaves exactly like one
 * built from the client.
 */
internal class EspCountGoalControlAdapter(
    private val link: CountGoalLink,
    private val identity: CountGoalIdentity,
) : EspCountGoalControl {
    override fun identity(): CountGoalIdentity? = link.identity()

    /**
     * Frames go out through the link's own W1 path. A link that cannot send returns 0, which the
     * transport reads as the ordinary "no answer this poll" case rather than an error.
     */
    override fun sendFrame(frame: String): Long = link.sendFrame(frame)

    override fun reportedStopCounter(): Long? = link.reportedStopCounter()

    /** Never waits: a cut is local and immediate, whatever the link is doing. */
    override fun cutNow() {
        link.cutNow()
    }

    override fun toString(): String = "EspCountGoalControlAdapter(session=${identity.session},epoch=${identity.epoch})"
}
