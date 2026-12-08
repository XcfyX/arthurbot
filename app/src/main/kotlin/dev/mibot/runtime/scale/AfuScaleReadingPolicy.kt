package dev.mibot.runtime.scale

/**
 * When a stable weight arrives before the impedance packet, give the scale a bounded grace
 * period for the impedance frame.
 *
 * The old code measured that grace from `adcAtMs`, which is 0 until an impedance packet exists,
 * so `now - 0` was already larger than 10 s on every real device and the reading finished
 * immediately with `imp1 = imp2 = null`. It must be measured from the moment the stable weight
 * was first seen.
 */
internal object AfuScaleReadingPolicy {
    const val IMPEDANCE_GRACE_MS = 10_000L

    fun shouldFinishWithoutImpedance(
        stableAtMs: Long,
        nowMs: Long,
        graceMs: Long = IMPEDANCE_GRACE_MS,
    ): Boolean = stableAtMs > 0L && nowMs >= stableAtMs && nowMs - stableAtMs >= graceMs
}
