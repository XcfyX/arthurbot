package dev.mibot.core.body

import dev.mibot.core.state.*
import kotlinx.coroutines.flow.StateFlow

/**
 * Why output was cut.
 *
 * [EMERGENCY] is the only reason that must be delivered as an emergency stop; every other reason is
 * an ordinary STOP. The distinction is kept in the request so a body that can express it on the wire
 * (firmware `STOP` vs an emergency latch) does not have to guess from caller context.
 */
enum class StopReason { OPERATOR, EMERGENCY, SAFETY, BACKGROUND, SHUTDOWN, LINK_LOST }

/**
 * What the body actually did with a stop request.
 *
 * [sent] is transport evidence only: it is true when the frame or local cut was issued without an
 * immediate transport failure. It is **not** a mechanical stop confirmation and it is not an ESP
 * acknowledgement; [BodyService.isSimulated] is irrelevant to that distinction.
 */
data class StopAck(val reason: StopReason, val sent: Boolean, val detail: String? = null)

/** Command initiation must be nonblocking; check cancellation before any deferred physical dispatch.
 * stop/emergencyStop synchronously invalidate queued/current commands without waiting for completion. */
interface BodyService {
    val state: StateFlow<BodyInfo>

    /**
     * True only for a body that exists in software.
     *
     * This is an explicit, construction-time label. It must never default to `true`: a real chassis
     * adapter that silently inherits the simulated label would make the UI and the safety context
     * claim a software model while real output is possible. Simulated implementations pass `true`;
     * every real adapter passes `false`.
     */
    val isSimulated: Boolean

    suspend fun connect()
    fun disconnect()
    fun stop()
    fun emergencyStop()
    fun cancelMotion() = stop()

    /**
     * Stop with the reason carried explicitly.
     *
     * The default keeps the existing synchronous [stop]/[emergencyStop] authority for callers that
     * already implement it. A body that can emit a distinct STOP/ESTOP frame overrides this and
     * reports whether the emission itself succeeded. A returned [StopAck] is never a completion
     * claim.
     */
    suspend fun sendEmergencyStop(reason: StopReason): StopAck {
        if (reason == StopReason.EMERGENCY) emergencyStop() else stop()
        return StopAck(reason, sent = true)
    }

    /**
     * Clear the body's own emergency latch, if it has one, through the interface rather than a cast
     * to one implementation.
     *
     * A simulated body clears its local latch and succeeds. A real chassis must ask its firmware or
     * its own state machine and may fail: a failure means the latch is still set and the caller must
     * not report the emergency as acknowledged. It never resumes motion by itself.
     */
    suspend fun acknowledgeEmergency(): Result<Unit> =
        Result.failure(UnsupportedOperationException("BODY_EMERGENCY_ACK_NOT_IMPLEMENTED"))

    /**
     * Give up *observing* an already-accepted native finite goal, without asking the body to stop.
     *
     * Returns true only when this body knows a real body accepted a goal and is still executing it:
     * the caller may then leave the goal to run out its own deadline. False for every body that owns
     * its motion locally (the simulated and HIL count bodies), so their unconditional
     * [stop] on background/close stays exactly as it is.
     */
    fun detachNativeGoal(): Boolean = false

    suspend fun move(distanceM: Double, speedMps: Double): ActionResult
    suspend fun rotate(angleRad: Double): ActionResult
}

/** Deliberate fail-closed placeholder: USB writes will not be confused with verified completion. */
class UsbEsp32BodyService : BodyService {
    private val mutable = kotlinx.coroutines.flow.MutableStateFlow(BodyInfo(bodyType = BodyType.USB, pose = Pose(simulated = false)))
    override val state: StateFlow<BodyInfo> = mutable
    override val isSimulated: Boolean = false
    override suspend fun connect() { error("USB firmware/transport not implemented; hardware verification required") }
    override fun disconnect() { stop() }
    override fun stop() {}
    override fun emergencyStop() { stop() }
    override suspend fun acknowledgeEmergency(): Result<Unit> =
        Result.failure(UnsupportedOperationException("USB_BODY_NOT_IMPLEMENTED"))
    override suspend fun sendEmergencyStop(reason: StopReason): StopAck =
        StopAck(reason, sent = false, detail = "USB_BODY_NOT_IMPLEMENTED")
    override suspend fun move(distanceM: Double, speedMps: Double) = ActionResult.BLOCKED
    override suspend fun rotate(angleRad: Double) = ActionResult.BLOCKED
}
