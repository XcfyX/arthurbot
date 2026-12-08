package dev.mibot.core.link

/**
 * WO-Q3 (2026-12-03): the same-boot, cross-link monotonic STOP counter.
 *
 * The firmware keeps one `stopCounter` for the whole controller, but each App transport only sees
 * it in its own telemetry: Wi-Fi's WebSocket sample and BLE's STATUS read (750–1000 ms cadence) lag
 * by different, independent amounts. Returning "the selected link's counter" therefore let a lagging
 * BLE cache report an older value than Wi-Fi had already observed, which read as a new STOP.
 *
 * This aggregator keeps the highest value any fresh link reported for the **current boot**; a boot
 * change (a real ESP restart) clears it and starts the count again. It never invents a value: an
 * unknown boot or no fresh candidate reports `null`.
 */
class StopCounterAggregator {
    private var boot: Long? = null
    private var peak: Long? = null

    /**
     * Feed one observation round and return the monotonic cross-link maximum for that boot.
     *
     * @param boot the boot the observation belongs to; `null` (link down, boot conflict, or no fresh
     *   sample) reports `null` and leaves the stored peak untouched, so a momentary gap cannot
     *   rewind or reset an established baseline.
     * @param candidates each fresh link's last reported counter, `null` when that link has none.
     */
    @Synchronized
    fun observe(boot: Long?, candidates: Iterable<Long?>): Long? {
        if (boot == null) return null
        if (boot != this.boot) {
            this.boot = boot
            peak = null
        }
        var highest = peak
        for (candidate in candidates) {
            if (candidate != null && (highest == null || candidate > highest)) highest = candidate
        }
        peak = highest
        return peak
    }
}

/**
 * WO-Q3: when the automatic STOP handshake may hand a `stopCounter` baseline to a start path.
 *
 * A transport can acknowledge a STOP before its next STATUS carries the new counter (Wi-Fi HTTP 200
 * only flips `stopAck`; BLE publishes `ACK_ACCEPTED` and re-reads STATUS a few tens of ms later). The
 * handshake must not return "stopped" while those counters are still the pre-STOP values.
 */
object StopHandshakeSettlement {
    /** Bounded wait after the handshake's STOPs for every targeted link to report an advanced counter. */
    const val SETTLE_TIMEOUT_MS = 500L

    /** Refusal code handed to the start path when the counters never settled: fail closed. */
    const val REASON_NOT_SETTLED = "STOP_COUNTER_NOT_SETTLED"

    /**
     * True only when **every** targeted link reports a counter that is strictly greater than the
     * value it reported before this handshake's STOP.
     *
     * A missing pre-STOP baseline is not proof of an advance (it cannot be compared), and a missing
     * post-STOP value is not proof either.
     */
    fun allAdvanced(baselines: Map<String, Long?>, current: Map<String, Long?>): Boolean =
        baselines.keys.all { link ->
            val before = baselines[link]
            val after = current[link]
            before != null && after != null && after > before
        }
}
