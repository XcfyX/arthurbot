package dev.mibot.core.perception

interface PerceptionService {
    fun probeAvailability(): Boolean
    fun stop()
}
