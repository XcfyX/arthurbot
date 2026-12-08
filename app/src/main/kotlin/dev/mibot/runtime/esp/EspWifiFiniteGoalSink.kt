package dev.mibot.runtime.esp

import dev.mibot.core.motion.NativeFiniteGoalSink
import dev.mibot.core.motion.NativeGoalResult
import dev.mibot.core.motion.NativeGoalTicket

/**
 * The live finite-goal STOP/ESTOP sender for the production ESP body.
 *
 * Motion submission/result correlation is not implemented here yet: `EspBodyService.move/rotate`
 * remain BLOCKED, and returning a ticket without a real result would fake completion. The sink exists
 * for the STOP/ESTOP cut that the Runtime's stop path needs, and it forwards to the same
 * `EspWifiClient.stop()` the transport uses.
 */
class EspWifiFiniteGoalSink(private val client: EspWifiClient) : NativeFiniteGoalSink {
    override val boot: Long? get() = client.state.value.boot.takeIf { it > 0 }

    override suspend fun submit(command: String): NativeGoalTicket? = null

    override suspend fun result(ticket: NativeGoalTicket): NativeGoalResult =
        NativeGoalResult.Unknown("ESP_BODY_FINITE_GOAL_RESULT_NOT_INTEGRATED")

    override fun stop() = client.stop(StopCallerTag.TRANSPORT_TIMEOUT, "BODY_NATIVE_FINITE_GOAL_STOP")

    /** Never a plain STOP: an emergency cut must reach the firmware's latching ESTOP verb. */
    override fun emergencyStop() = client.emergencyStop(StopCallerTag.USER_STOP_BTN, "OPERATOR")
}
