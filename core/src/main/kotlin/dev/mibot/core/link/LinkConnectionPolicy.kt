package dev.mibot.core.link

/** What one transport needs before it may open, or re-open, its own connection. */
data class LinkAuthorization(
    val link: LinkId,
    /** The operator has authorised this link: a saved endpoint and token, or a paired BLE peer. */
    val authorized: Boolean,
    /** The operator explicitly suppressed automatic restore on this link (a deliberate disconnect). */
    val restoreSuppressed: Boolean = false,
)

/**
 * Connection policy for the two transports.
 *
 * D041: BLE and Wi-Fi stay online **in parallel**. What is exclusive on the ESP is the *motion
 * session*, not the connection, so a healthy link is never closed, blocked or downgraded because the
 * other one connects, disconnects or is reconnecting. Both links may authenticate, read status and
 * keep their own heartbeat at the same time, which is exactly what makes the dual link useful.
 *
 * The only things that may stop a transport are its own facts: no authorisation, or the operator
 * explicitly suppressing automatic restore on that link. Neither link's state may ever suppress the
 * other, and a user-initiated disconnect or forget keeps its meaning for its own link only.
 */
object LinkConnectionPolicy {
    /** A pending BLE connect still needs watchdog checks; only CONNECTED can skip them.
     * The BLE client decides whether CONNECTING has exceeded its own timeout.
     */
    fun bleRestoreProbeNeeded(connection: String): Boolean = connection != "CONNECTED"

    /**
     * May [link] open a connection?
     *
     * [otherLinkConnected] is accepted and deliberately ignored: it exists so a caller that is tempted
     * to gate one transport on the other has to pass the fact through this decision, where it is
     * documented as having no effect.
     */
    fun mayConnect(link: LinkId, authorization: LinkAuthorization, otherLinkConnected: Boolean): Boolean =
        authorization.authorized

    /**
     * Which links return to the foreground together.
     *
     * Every authorised link is restored independently, so one transport failing to restore can no
     * longer leave the other one down — the defect where the app only ever restored one of the two
     * authorised connections.
     */
    fun restorableOnForeground(links: List<LinkAuthorization>): List<LinkId> =
        links.filter { it.authorized && !it.restoreSuppressed }.map { it.link }

    /**
     * The set of links that can be online at once, for a given authorisation state. Used by tests to
     * assert that the answer does not depend on which transport connected first.
     */
    fun concurrentlyConnectable(links: List<LinkAuthorization>): Set<LinkId> =
        links.filter { it.authorized && !it.restoreSuppressed }.map { it.link }.toSet()

    /**
     * A transport action that would require the *other* transport to be down. Under D041 no such
     * action exists: the only exclusive resource is the motion session, which the ESP arbitrates
     * through HELLO/TAKEOVER and which is not part of connection management.
     */
    fun requiresOtherLinkDown(link: LinkId): Boolean = false
}
