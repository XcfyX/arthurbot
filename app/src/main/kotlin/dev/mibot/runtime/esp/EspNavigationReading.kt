package dev.mibot.runtime.esp

import org.json.JSONObject

/** Firmware-origin sample identity; an old sample never becomes fresh when its packet arrives. */
data class EspNavigationReading(
    val raw: JSONObject,
    val transport: String,
    val boot: Long,
    val sampledAtMs: Long,
    val espAtMs: Long,
    val originId: Long?,
    val receivedAtMs: Long,
    val conservativeAgeMs: Long,
)
