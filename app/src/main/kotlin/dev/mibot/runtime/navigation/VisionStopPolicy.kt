package dev.mibot.runtime.navigation

/**
 * Select physical STOP channels.
 *
 * STOP is a safety broadcast, not motion control: every connected, in-place transport receives it
 * even when the operator pinned normal motion to one strict mode. A degraded/transitioning link must
 * never be the only one that hears a STOP, and the strict mode still governs motion commands.
 * [explicitGlobalStop] is kept for call-site compatibility; the broadcast is now unconditional.
 */
internal object VisionStopPolicy {
    enum class Link { BLE, WIFI }

    fun targets(
        mode: String, bleConnected: Boolean, wifiConnected: Boolean,
        explicitGlobalStop: Boolean = false,
    ): Set<Link> = buildSet {
        if (bleConnected) add(Link.BLE)
        if (wifiConnected) add(Link.WIFI)
    }
}
