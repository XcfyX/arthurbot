package dev.mibot.core.body

/** Diagnostic freshness and ACK correlation only; this never grants a motion permit. */
object EspLinkPolicy {
    const val HANDSHAKE_MS = 10_000L
    /** Age at which the page must call an observation stale, and the motion gate refuses to drive. */
    const val TELEMETRY_MS = 2_000L
    /** Age past which a quiet radio is treated as a lost link instead of a hiccup. */
    const val LINK_HOLD_MS = 12_000L
    const val DIAGNOSTIC_ACK_MS = 2_000L
    /** A quiet control socket survives this long: Wi-Fi scans on a single-radio phone stop traffic for seconds. */
    const val CONTROL_HOLD_MS = 12_000L

    /**
     * A single-radio phone regularly takes its radio away for several seconds (background Wi-Fi
     * scans while it sits on an AP). Treating the first two quiet seconds as a dead link tore the
     * socket down and rebuilt it every minute, so the drive pad spent a third of each cycle
     * disabled while both ends were healthy. Only a genuinely long silence is a lost link now.
     */
    fun lost(connected: Boolean, openedAt: Long, receivedAt: Long, controlAckAt: Long, now: Long): String? = when {
        now < openedAt -> "CLOCK_INVALID"
        !connected && now - openedAt > HANDSHAKE_MS -> "HANDSHAKE_TIMEOUT"
        connected && (receivedAt <= 0 || now < receivedAt || now - receivedAt > LINK_HOLD_MS) -> "TELEMETRY_STALE"
        connected && controlAckAt > 0 && now >= controlAckAt && now - controlAckAt > CONTROL_HOLD_MS -> "CONTROL_ACK_STALE"
        else -> null
    }

    /**
     * The link is quiet but recently enough that it stays open: data is not current, so nothing may
     * drive on it, but the socket keeps probing instead of reconnecting.
     */
    fun holding(connected: Boolean, receivedAt: Long, controlAckAt: Long, now: Long): Boolean =
        connected && (receivedAt <= 0 || now < receivedAt || now - receivedAt > TELEMETRY_MS ||
            controlAckAt > 0 && now >= controlAckAt && now - controlAckAt > DIAGNOSTIC_ACK_MS)

    fun matchesAck(session: Long, epoch: Long, sequence: Long,
                   ackSession: Long, ackEpoch: Long, ackSequence: Long): Boolean =
        session > 0 && sequence > 0 && session == ackSession && epoch == ackEpoch && sequence == ackSequence
    /** A duplicate device timestamp may update ACK fields, but cannot refresh observation age. */
    fun receivedAt(previousAt: Long, previousReceivedAt: Long, packetAt: Long, now: Long): Long =
        if (previousReceivedAt > 0 && previousAt == packetAt) previousReceivedAt else now
}
