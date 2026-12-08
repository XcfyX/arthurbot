package dev.mibot.core.body

import dev.mibot.core.state.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import java.util.concurrent.atomic.AtomicLong

data class EspBodyFrame(val session: Long, val boot: Long, val receivedAtMs: Long,
    val connected: Boolean, val fault: Boolean, val pwm: List<Int>, val counts: List<Long>,
    val stopAcknowledged: Boolean = false)

/** The injected transport is exclusively owned by Body, never shared with manual diagnosis. */
interface EspBodyTransport {
    val frames: StateFlow<EspBodyFrame?>
    suspend fun connect(): Long
    fun stop()
    fun disconnect()
    /** Emergency cut. Defaults to [stop]; a transport whose wire has a distinct ESTOP frame overrides it. */
    fun emergencyStop() = stop()
}

enum class EspExecution { DISCONNECTED, CONNECTED, STOP_REQUESTED, STOP_ACKNOWLEDGED, FAULT }

/**
 * Real link/telemetry adapter; distance/rotation are blocked until calibrated completion exists.
 *
 * [isSimulated] is construction-time and must be `false` for a real chassis. The pose published from
 * a fresh telemetry frame carries the same label, so a real link can never be mistaken for a software
 * model merely because this class does not yet compute a calibrated position from encoder counts.
 */
class EspBodyService(private val transport: EspBodyTransport, private val scope: CoroutineScope,
    private val now: () -> Long,
    override val isSimulated: Boolean,
    /**
     * Optional finite-goal sink for a wire that has its own STOP/ESTOP verbs. The transport's
     * [EspBodyTransport.stop]/[EspBodyTransport.emergencyStop] still run first: a sink is additional
     * evidence, never a replacement for the transport cut.
     */
    private val nativeSink: dev.mibot.core.motion.NativeFiniteGoalSink? = null,
    /**
     * Returns true ONLY while an explicitly authorized external motion controller
     * (Explore, Goto, Vision Navigation, or Manual Hold) owns chassis motion.
     * Any non-zero PWM when this returns false still immediately revokes and stops.
     */
    private val externalMotionAuthorized: () -> Boolean = { false },
) : BodyService {
    private val poseSource = if (isSimulated) null else "esp.telemetry"
    private val mutable = MutableStateFlow(
        BodyInfo(bodyType = BodyType.USB, pose = Pose(simulated = isSimulated, valid = false, source = poseSource)),
    )
    override val state: StateFlow<BodyInfo> = mutable.asStateFlow()
    private val phase = MutableStateFlow(EspExecution.DISCONNECTED)
    val execution = phase.asStateFlow()
    val telemetry = transport.frames
    private val generation = AtomicLong()
    private val lock = Any()
    @Volatile private var session = 0L
    @Volatile private var boot = 0L
    private val monitor = scope.launch {
        while (isActive) {
            val frame = transport.frames.value
            // Every read of session/boot/phase and the state publish happens under the same lock as
            // STOP/connect, so a monitor tick cannot combine a pre-stop session with a post-stop
            // state write (or vice versa). `revoke()` re-enters the same (reentrant) monitor.
            synchronized(lock) {
                val liveSession = session
                val liveBoot = boot
                if (liveSession != 0L) {
                    when {
                        frame == null || !frame.connected || frame.session != liveSession ||
                            now() - frame.receivedAtMs !in 0..1000 || frame.boot != liveBoot ||
                            frame.pwm.size != 4 || frame.counts.size != 4 || frame.pwm.any { it !in -255..255 } || frame.fault -> revoke()
                        frame.pwm.any { it != 0 } && !externalMotionAuthorized() -> revoke() // No qualified movement has been authorized.
                        frame.stopAcknowledged && phase.value == EspExecution.STOP_REQUESTED ->
                            phase.value = EspExecution.STOP_ACKNOWLEDGED // ACK is not mechanical completion.
                    }
                    // A live telemetry sample is what the pose is built from. It has no calibrated odometry
                    // yet, so the numbers stay unclaimed (`valid = false`) but the source label is real.
                    if (frame != null && phase.value != EspExecution.FAULT && frame.connected && frame.session == liveSession &&
                        frame.boot == liveBoot && frame.receivedAtMs in (now() - 1000)..now()) {
                        mutable.value = mutable.value.copy(pose = poseFromTelemetry(frame))
                    }
                }
            }
            delay(50)
        }
    }
    override suspend fun connect() {
        // A previous session is cut, not detached from the transport: this body may share the link
        // with its owner and must not tear the socket down just to take a fresh session.
        stop()
        val token = generation.get()
        try {
            val connectedSession = withTimeout(5000) { transport.connect() }
            val frame = transport.frames.value
            currentCoroutineContext().ensureActive()
            check(connectedSession > 0 && frame != null && frame.connected &&
                frame.session == connectedSession && frame.boot > 0 && !frame.fault &&
                now() - frame.receivedAtMs in 0..1000 && frame.pwm.size == 4 && frame.pwm.all { it == 0 } && frame.counts.size == 4)
            synchronized(lock) {
                check(token == generation.get()) { "Connection superseded by STOP" }
                session = connectedSession; boot = frame.boot
                mutable.value = mutable.value.copy(bodyConnected = true, pose = poseFromTelemetry(frame))
                phase.value = EspExecution.CONNECTED
                stop()
                check(session != 0L) { "Initial STOP transport failed" }
            }
        } catch (error: Exception) {
            runCatching { transport.stop() }; runCatching { transport.disconnect() }
            synchronized(lock) { mutable.value = mutable.value.copy(bodyConnected = false) }
            throw error
        }
    }

    /**
     * A pose built from a real telemetry sample.
     *
     * This adapter has no calibrated encoder-to-metres conversion, so the position stays unknown
     * (`valid = false`) rather than inventing numbers from counts. The label is nevertheless the
     * truth about the body: a real chassis must not be published as simulated.
     */
    private fun poseFromTelemetry(frame: EspBodyFrame) = Pose(
        simulated = isSimulated,
        valid = false,
        source = if (isSimulated) null else "esp.telemetry:boot=${frame.boot}:session=${frame.session}",
    )

    private fun revoke() = synchronized(lock) {
        generation.incrementAndGet(); session = 0
        mutable.value = mutable.value.copy(bodyConnected = false, motionState = BodyState.STOPPED)
        phase.value = EspExecution.FAULT
        runCatching { transport.stop() }; runCatching { transport.disconnect() }
    }
    override fun stop() {
        synchronized(lock) {
            generation.incrementAndGet()
            mutable.value = mutable.value.copy(motionState = BodyState.STOPPED)
            if (session != 0L) phase.value = EspExecution.STOP_REQUESTED
            // A bound native sink is the production STOP/ESTOP carrier; without one, the transport
            // remains the cut. The sink is not a second cut when it wraps the same wire.
            val cut = nativeSink?.let { runCatching { it.stop() } } ?: runCatching { transport.stop() }
            if (cut.isFailure) revoke()
        }
    }
    override fun emergencyStop() {
        synchronized(lock) {
            generation.incrementAndGet()
            mutable.value = mutable.value.copy(motionState = BodyState.STOPPED)
            if (session != 0L) phase.value = EspExecution.STOP_REQUESTED
            val cut = nativeSink?.let { runCatching { it.emergencyStop() } } ?: runCatching { transport.emergencyStop() }
            if (cut.isFailure) revoke()
        }
    }

    override suspend fun sendEmergencyStop(reason: StopReason): StopAck {
        if (reason == StopReason.EMERGENCY) emergencyStop() else stop()
        return StopAck(reason, sent = phase.value != EspExecution.FAULT,
            detail = if (isSimulated) "simulated" else "esp.transport")
    }

    /**
     * Clear the emergency latch through the body.
     *
     * A real chassis owns its latch (firmware/state machine); this adapter cannot clear it from the
     * phone and must report failure instead of pretending the acknowledgment reached the body.
     */
    override suspend fun acknowledgeEmergency(): Result<Unit> =
        if (isSimulated) Result.success(Unit)
        else Result.failure(UnsupportedOperationException("REAL_CHASSIS_ESTOP_RELEASE_REQUIRES_DEVICE"))

    override fun disconnect() = synchronized(lock) {
        stop(); session = 0; runCatching { transport.disconnect() }
        mutable.value = mutable.value.copy(bodyConnected = false, motionState = BodyState.STOPPED)
        phase.value = EspExecution.DISCONNECTED
    }
    override suspend fun move(distanceM: Double, speedMps: Double): ActionResult = ActionResult.BLOCKED
    override suspend fun rotate(angleRad: Double): ActionResult = ActionResult.BLOCKED
    fun close() { disconnect(); monitor.cancel() }
}
