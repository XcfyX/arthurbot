package dev.mibot.core.ble

/**
 * One ATT operation at a time. A timed-out GATT must be closed before another operation.
 *
 * GATT callbacks run on a binder thread, so the fence is synchronized: `close()` may poll [isIdle]
 * while a write completion is delivered there instead of on the main thread.
 */
class BleOperationFence {
    data class Ticket(val generation: Long, val id: Long, val kind: String, val openedAt: Long)
    private var generation = 0L
    private var nextId = 0L
    private var active: Ticket? = null

    @Synchronized fun reset(): Long { generation++; active = null; return generation }

    @Synchronized fun generation() = generation

    @Synchronized fun begin(kind: String, now: Long): Ticket {
        check(active == null)
        return Ticket(generation, ++nextId, kind, now).also { active = it }
    }

    @Synchronized fun complete(connectionGeneration: Long, kind: String): Ticket? {
        val ticket = active ?: return null
        if (connectionGeneration != generation || ticket.kind != kind) return null
        active = null
        return ticket
    }

    @Synchronized fun expired(ticket: Ticket, now: Long): Boolean = active == ticket &&
        (now < ticket.openedAt || now - ticket.openedAt >= EspBleProtocol.OPERATION_MS)

    /** No ATT request is in flight; teardown may close the GATT without dropping a write. */
    @Synchronized fun isIdle(): Boolean = active == null
}
