package dev.mibot.runtime.esp

/** Pure ESP millis() age validation shared by BLE and Wi-Fi. */
object EspNavigationClock {
    fun conservativeAgeMs(
        espAtMs: Long,
        sampledAtMs: Long,
        espReportedAgeMs: Long,
        hostRoundTripMs: Long,
    ): Long? {
        if (espAtMs !in 1..0xffffffffL || sampledAtMs !in 1..0xffffffffL ||
            espReportedAgeMs !in 0..0xffffffffL || hostRoundTripMs !in 0..60_000L) return null
        if (((espAtMs - sampledAtMs) and 0xffffffffL) != espReportedAgeMs) return null
        return espReportedAgeMs + hostRoundTripMs
    }
}
