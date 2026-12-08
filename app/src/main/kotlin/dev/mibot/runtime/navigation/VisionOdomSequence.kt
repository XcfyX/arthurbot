package dev.mibot.runtime.navigation

/**
 * Monotonic unsigned ESP millis() sampling order, per boot and local-origin.
 * Works across BLE/Wi-Fi switches without marking old observations as new.
 */
internal class VisionOdomSequence {
    private var lastBoot = -1L
    private var lastOrigin = -1L
    private var lastTick = -1L

    @Synchronized fun accept(boot: Long, origin: Long, sampledAtMs: Long): Boolean {
        if (boot <= 0 || origin <= 0 || sampledAtMs !in 1L..0xffffffffL) return false
        if (origin > 0xffffffffL || boot > 0xffffffffL) return false
        if (boot == lastBoot) {
            if (origin != lastOrigin) {
                // ESP increments originId on reset. An old Wi-Fi sample must not
                // resurrect the previous coordinate frame after a BLE reset.
                val originDelta = (origin - lastOrigin) and 0xffffffffL
                if (originDelta == 0L || originDelta >= 0x80000000L) return false
            } else {
                val elapsed = (sampledAtMs - lastTick) and 0xffffffffL
                if (elapsed == 0L || elapsed >= 0x80000000L) return false
            }
        }
        lastBoot = boot
        lastOrigin = origin
        lastTick = sampledAtMs
        return true
    }
}

/** Both Wi-Fi and BLE expose an Android receive clock and a conservative age. */
internal object VisionOdomTiming {
    fun sampleLowerBound(receivedAtMs: Long, conservativeAgeMs: Long, nowMs: Long): Long? {
        if (receivedAtMs <= 0L || conservativeAgeMs !in 0L..450L ||
            nowMs - receivedAtMs !in 0L..250L) return null
        return (receivedAtMs - conservativeAgeMs).takeIf { it > 0L }
    }
}
