package dev.mibot.runtime.esp

import dev.mibot.core.body.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

/**
 * Reuses the existing client, reserved exclusively for Body; no ARM or PWM path is exposed.
 *
 * Endpoint and token are read at connect time rather than captured at construction: the client may
 * learn them from saved settings or discovery after this adapter was built.
 */
class EspWifiBodyTransport(private val client: EspWifiClient, scope: CoroutineScope,
    private val endpoint: () -> String, private val token: () -> String) : EspBodyTransport {
    private val mutable = MutableStateFlow<EspBodyFrame?>(null)
    override val frames = mutable.asStateFlow()
    private val observer = scope.launch {
        client.state.collect { value ->
            mutable.value = EspBodyFrame(value.session, value.boot, value.receivedAt,
                value.connection == "CONNECTED", value.fault, value.pwm, value.counts,
                value.stopAck in setOf("ESP_ACK_STOP", "HTTP_ACK_STOP", "ESP_ACK_ESTOP"))
        }
    }
    override suspend fun connect(): Long {
        val current = client.state.value
        // Already connected: take that session instead of tearing down the owner's socket and
        // reconnecting just to produce a body session.
        if (current.connection == "CONNECTED" && current.session > 0 && current.receivedAt > 0) {
            mutable.value = EspBodyFrame(current.session, current.boot, current.receivedAt, true,
                current.fault, current.pwm, current.counts,
                current.stopAck in setOf("ESP_ACK_STOP", "HTTP_ACK_STOP", "ESP_ACK_ESTOP"))
            return current.session
        }
        client.connect(endpoint(), token())
        val value = withTimeout(4500) {
            client.state.first { it.connection == "CONNECTED" && it.session > 0 && it.receivedAt > 0 }
        }
        mutable.value = EspBodyFrame(value.session, value.boot, value.receivedAt, true,
            value.fault, value.pwm, value.counts, value.stopAck in setOf("ESP_ACK_STOP", "HTTP_ACK_STOP", "ESP_ACK_ESTOP"))
        return value.session
    }
    override fun stop() = client.stop(StopCallerTag.TRANSPORT_TIMEOUT, "BODY_RUNTIME_STOP")
    override fun emergencyStop() = client.emergencyStop(StopCallerTag.USER_STOP_BTN)
    override fun disconnect() = client.disconnect(preservePreference = true)
    // Frames use Android's boot-time clock, including sleep; core must use the same clock.
    fun createBody(
        scope: CoroutineScope,
        externalMotionAuthorized: () -> Boolean = { false },
    ) = EspBodyService(
        this,
        scope,
        android.os.SystemClock::elapsedRealtime,
        isSimulated = false,
        nativeSink = EspWifiFiniteGoalSink(client),
        externalMotionAuthorized = externalMotionAuthorized,
    )
    fun close() { disconnect(); observer.cancel(); client.close() }
}
