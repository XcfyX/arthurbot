package dev.mibot.core.motion

import dev.mibot.core.body.SimulatedBody
import dev.mibot.core.body.StopAck
import dev.mibot.core.body.StopReason
import dev.mibot.core.link.EspFiniteGoal
import dev.mibot.core.state.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * A [BodyService] that executes distance and angle commands as **encoder count goals**.
 *
 * This is the whole integration. It does not add a transport, a command language or an executor
 * stack: `move`/`rotate` plan counts with [DistanceCounts] / [TurnAngle] and run one [CountGoalTask]
 * over an existing [CountGoalEndpoint]. Because it is an ordinary [BodyService], every gate that
 * already guards motion — [dev.mibot.core.skills.SkillExecutor], `ExecutionValidator`,
 * `SafetyValidator`, `RobotRuntime`'s STOP/epoch, the typed `RobotAction` path — applies unchanged.
 *
 * It reports [BodyType.MOCK] and `pose.simulated = true`, which is accurate: the only sources it
 * accepts are software models. A [MotionSource.PHYSICAL] endpoint is refused at construction, so this
 * class cannot be used to claim physical count-target motion, and
 * `COUNT_TARGET_HARDWARE_QUALIFIED` remains false.
 *
 * A move succeeds only on a verified completion. An accepted `MOVECOUNTS` — an ACK — leaves the
 * caller waiting, never done.
 */
class CountGoalBodyService(
    private val endpoint: CountGoalEndpoint,
    private val identity: CountGoalIdentity,
    private val calibration: DistanceCounts.Calibration = DistanceCounts.Calibration(),
    private val turnCalibration: TurnAngle.TurnCalibration = TurnAngle.TurnCalibration(calibration),
    private val clock: () -> Long = { System.nanoTime() / 1_000_000 },
    /** The link's W1 sequence allocator when the transport shares one sequence space; see [CountGoalTask]. */
    private val sequenceAllocator: (() -> Long)? = null,
    /**
     * Optional **ESP-authoritative pose**: the one place this body's position may come from.
     *
     * When present, this body stops estimating: a completed count goal no longer advances the pose by
     * the commanded distance or angle, and no encoder/gyro value is fused anywhere here. The pose is
     * only ever what the producer of [authoritativePose] says, converted by that producer with plain
     * units — this class does no kinematics. A sample that is not [Pose.valid], is non-finite, has no
     * [Pose.source], or arrives after a boot/session change is published as unknown
     * (`valid = false`), never as the default zero or the last commanded target. [Pose.simulated]
     * stays true: an authority label does not make the body physical.
     */
    private val authoritativePose: StateFlow<Pose>? = null,
    /** Scope for the [authoritativePose] collection; required exactly when that flow is given. */
    private val authorityScope: CoroutineScope? = null,
    /**
     * Optional **native finite-goal** body: a real ESP that plans and executes `MOVE`/`ROT`/`ARC`/`TASK`
     * itself. When present, [move] and [rotate] send the firmware command and wait for the ESP's own
     * result instead of planning counts, and the count model is never consulted. Absent, the previous
     * simulated/HIL count path is unchanged.
     *
     * This is a capability seam, not a fallback: an action the firmware grammar cannot express is
     * [ActionResult.BLOCKED] even with a sink attached, and a native submit that is refused or times out
     * is never re-planned as counts.
     */
    private val nativeSink: NativeFiniteGoalSink? = null,
    /** Cap on waiting for the ESP's own terminal result, measured on [clock]. */
    private val nativeTimeoutMs: Long = 30_000,
    /** Poll interval between [NativeFiniteGoalSink.result] reads. */
    private val nativePollMs: Long = 100,
    /**
     * Explicit simulation label. This body is always software evidence: its endpoint is
     * [MotionSource.SOFTWARE_SIM] or [MotionSource.HIL], and a PHYSICAL endpoint is refused below.
     * Defaulted from that source instead of hardcoded `true` so a future source change cannot silently
     * keep claiming a software body.
     */
    override val isSimulated: Boolean = endpoint.source.simulated,
    /**
     * Test seam: runs after the goal is encoded and before the dispatch decision.
     *
     * It exists so a test can land a STOP, an obstacle or a disconnect in the window that used to exist
     * between "the goal is clear to start" and "the body goes MOVING", and prove the dispatch is
     * abandoned instead of submitted. Production leaves it at the default no-op.
     */
    private val beforeNativeDispatch: () -> Unit = {},
) : SimulatedBody {
    /** True when this test/HIL body is bound to a live finite-goal sink. Never true in production. */
    val nativeSinkBound: Boolean get() = nativeSink != null
    init {
        require(endpoint.source != MotionSource.PHYSICAL) {
            "PHYSICAL count-goal bodies are not authorised: COUNT_TARGET_HARDWARE_QUALIFIED=false"
        }
        require(authoritativePose == null || authorityScope != null) {
            "an authoritative pose provider needs a scope to be observed"
        }
    }

    /** True when position comes from an external authority instead of this body's own arithmetic. */
    val poseAuthoritative: Boolean get() = authoritativePose != null

    private var poseJob: Job? = null

    /** True while the ESP, not this body, owns the motion of an accepted native goal. */
    @Volatile
    private var nativeAccepted = false

    /** The generation token of the run that owns [nativeAccepted]; a stale run never clears it. */
    @Volatile
    private var nativeToken: Long? = null

    /** Set by [detachNativeGoal]: this client stopped observing, the ESP keeps executing. */
    @Volatile
    private var nativeDetached = false

    private var nativeId = 0

    private val mutable = MutableStateFlow(BodyInfo(bodyType = BodyType.MOCK, pose = Pose(
        simulated = true, valid = authoritativePose == null,
        source = if (authoritativePose == null) "sim.countgoal" else "esp.pose",
    )))
    override val state: StateFlow<BodyInfo> = mutable.asStateFlow()

    private val lock = Any()
    private var generation = 0L

    /**
     * Latched by [emergencyStop], cleared only by [acknowledgeEmergency].
     *
     * Without it `emergencyStop()` would collapse into an ordinary `stop()`: this body's next goal is
     * dispatched by the *caller*, not by a latched intent, so nothing would stop a host that resumed
     * submitting goals from moving again after an emergency. [MockBodyService] holds the same latch for
     * the same reason, and the Runtime clears both through [dev.mibot.core.body.BodyService.acknowledgeEmergency].
     */
    private var emergency = false

    @Volatile
    private var active: CountGoalTask? = null

    /** The most recent task outcome, for the console and for tests. Never a device-acceptance claim. */
    @Volatile
    var lastOutcome: MotionTaskOutcome? = null
        private set

    val source: MotionSource get() = endpoint.source

    override suspend fun connect() {
        synchronized(lock) {
            val current = mutable.value
            // The software branch owns a live model position; only the authoritative branch must
            // wait for the link to publish a valid sample.
            val pose = if (poseAuthoritative) current.pose else current.pose.copy(
                simulated = true, valid = true,
                source = current.pose.source ?: "sim.countgoal",
            )
            mutable.value = current.copy(bodyConnected = true, pose = pose)
        }
        val flow = authoritativePose ?: return
        val scope = authorityScope ?: return
        poseJob?.cancel()
        poseJob = scope.launch { flow.collect { publishAuthoritative(it) } }
    }

    override fun disconnect() {
        stop()
        poseJob?.cancel()
        poseJob = null
        synchronized(lock) {
            // A link that is gone has no position: keep the label, drop the numbers rather than leave
            // the last sample standing as if it were still being measured. Read-modify-write happens
            // under the same lock as every other publisher, so a sample arriving in the same window
            // cannot be silently overwritten by a stale copy.
            val current = mutable.value
            val drop = if (poseAuthoritative) {
                Pose(simulated = true, valid = false, source = current.pose.source)
            } else {
                current.pose
            }
            mutable.value = current.copy(bodyConnected = false, pose = drop)
        }
    }

    /**
     * Store one authoritative sample, or record that the authority currently has none.
     *
     * Fail-closed: anything short of a finite sample with a named source becomes `valid = false` with
     * the numbers dropped, so a dropped link, a rejected frame or a reboot reads as *unknown* rather
     * than as a stale number that looks measured. `simulated` is never cleared here.
     */
    private fun publishAuthoritative(incoming: Pose) = synchronized(lock) {
        val finite = listOf(incoming.xM, incoming.yM, incoming.headingRad).all(Double::isFinite)
        val accepted = incoming.valid && finite && !incoming.source.isNullOrBlank()
        mutable.value = mutable.value.copy(
            pose = if (accepted) incoming.copy(simulated = true)
            else Pose(simulated = true, valid = false,
                source = incoming.source?.takeUnless(String::isBlank) ?: mutable.value.pose.source),
        )
    }

    override fun stop() = stopInternal(nativeEmergency = false)

    override fun emergencyStop() = stopInternal(nativeEmergency = true)

    /**
     * One stop path for both reasons.
     *
     * A bound native sink is told to cut output with the matching frame: ordinary [NativeFiniteGoalSink.stop]
     * for a stop, [NativeFiniteGoalSink.emergencyStop] for an emergency. The sink call is best effort and
     * runs after the local generation bump, so a failure cannot leave this body believing a goal is live.
     */
    private fun stopInternal(nativeEmergency: Boolean) {
        if (nativeEmergency) synchronized(lock) { emergency = true }
        val task = synchronized(lock) {
            // Bumping the generation invalidates any in-flight run, so a stopped goal cannot write a
            // pose or a motion state over whatever starts next. Same guard [MockBodyService] uses.
            generation++
            // Published under the lock as well: a stop that landed after a new run went MOVING must
            // still leave the body stopped, not race the new run's own state write.
            mutable.value = mutable.value.copy(motionState = BodyState.STOPPED)
            active.also { active = null }
        }
        // Baseline before cutting: the counter only moves when output is actually cut, so reading it
        // before and after is how this stop knows whether it has an acknowledgement or only a request.
        val baseline = runCatching { endpoint.stopCounter() }.getOrNull()
        task?.cancel()
        runCatching { endpoint.stop() }
        nativeSink?.let { sink ->
            runCatching { if (nativeEmergency) sink.emergencyStop() else sink.stop() }
        }
        // A run cancelled here never publishes its own `finish` (the generation moved on), so the body
        // is the only place that can report what the STOP did. An idle stop publishes nothing.
        if (task != null) {
            val advanced = baseline != null && runCatching { endpoint.stopCounter() > baseline }.getOrDefault(false)
            lastOutcome = MotionTaskOutcome(
                MotionTaskState.CANCELLED, "STOPPED", source,
                stopPhase = if (advanced) StopPhase.ACKNOWLEDGED else StopPhase.REQUESTED,
            )
        }
    }

    /** Clears the local emergency latch only; the Runtime's own latch is untouched. Never resumes. */
    override suspend fun acknowledgeEmergency(): Result<Unit> = synchronized(lock) {
        emergency = false
        Result.success(Unit)
    }

    /**
     * Stop through the explicit reason overload. The synchronous [stop]/[emergencyStop] path above is
     * what actually cuts output; this reports that the cut was issued, never that it was acknowledged.
     */
    override suspend fun sendEmergencyStop(reason: StopReason): StopAck {
        if (reason == StopReason.EMERGENCY) emergencyStop() else stop()
        return StopAck(reason, sent = true, detail = source.name)
    }

    /** Same obstacle gate [MockBodyService] exposes, so the existing UI wiring keeps working. */
    override fun setObstacle(blocked: Boolean) {
        // Publish the gate before stopping: a move that acquires the lock between the two must
        // already see it, otherwise an obstacle could be recorded while a fresh goal dispatches.
        synchronized(lock) { mutable.value = mutable.value.copy(obstacleBlocked = blocked) }
        if (blocked) stop()
    }

    override suspend fun move(distanceM: Double, speedMps: Double): ActionResult {
        if (!distanceM.isFinite() || abs(distanceM) !in 0.01..1.0) return ActionResult.BLOCKED
        if (!speedMps.isFinite() || speedMps !in 0.02..0.25) return ActionResult.BLOCKED
        val sink = nativeSink
        if (sink != null) {
            val step = EspFiniteGoal.Step.Move((distanceM * 1000).roundToInt(), nativePwm(speedMps))
            return runNative(listOf(step)) {
                val p = mutable.value.pose
                p.copy(xM = p.xM + cos(p.headingRad) * distanceM, yM = p.yM + sin(p.headingRad) * distanceM)
            }
        }
        // The Runtime envelope allows 1.0 m, but at the placeholder calibration the per-wheel count
        // ceiling is reached at roughly 0.96 m. Longer moves are *refused* by the planner below rather
        // than shortened or split: a silently truncated distance would be a different command.
        val cm = (distanceM * 100).roundToInt()
        val rate = rateFor(speedMps)
        return when (val plan = DistanceCounts.straight(cm, rate, calibration)) {
            is DistanceCounts.Plan.Refused -> refuse(plan.reason.name)
            is DistanceCounts.Plan.Move -> run(plan) {
                val p = mutable.value.pose
                p.copy(xM = p.xM + cos(p.headingRad) * distanceM, yM = p.yM + sin(p.headingRad) * distanceM)
            }
        }
    }

    override suspend fun rotate(angleRad: Double): ActionResult {
        if (!angleRad.isFinite() || abs(angleRad) !in 0.001..PI) return ActionResult.BLOCKED
        if (nativeSink != null) {
            // The firmware takes whole degrees; rounding is stateable, so it is applied here rather
            // than failing every ordinary radians request. Zero after rounding is not a goal.
            val degrees = (angleRad * 180.0 / PI).roundToInt()
            if (degrees == 0) return refuse("NATIVE_ROT_ZERO_DEGREES")
            return runNative(listOf(EspFiniteGoal.Step.Turn(degrees))) {
                val p = mutable.value.pose
                p.copy(headingRad = atan2(sin(p.headingRad + angleRad), cos(p.headingRad + angleRad)))
            }
        }
        val deg = angleRad * 180.0 / PI
        return when (val plan = TurnAngle.plan(deg, DEFAULT_TURN_RATE, turnCalibration)) {
            is TurnAngle.Plan.Refused -> refuse(plan.reason.name)
            is TurnAngle.Plan.Planned -> run(plan.move) {
                val p = mutable.value.pose
                p.copy(headingRad = atan2(sin(p.headingRad + angleRad), cos(p.headingRad + angleRad)))
            }
        }
    }

    /**
     * Encode and run one native finite goal, waiting for the ESP's own result.
     *
     * An action the firmware grammar cannot express is refused *before* any dispatch and stays
     * [ActionResult.BLOCKED]; it is never re-planned as counts. An accepted ACK only means the ESP
     * took the goal: while it runs the caller keeps waiting, and only [NativeGoalResult.Completed]
     * becomes [ActionResult.SUCCESS]. A link that stops answering for [nativeTimeoutMs] is a timeout,
     * a boot change or an unknown id is unknown — neither is ever reported as a finished move.
     */
    private suspend fun runNative(steps: List<EspFiniteGoal.Step>, advance: () -> Pose): ActionResult {
        val sink = nativeSink ?: return refuse("NATIVE_SINK_MISSING")
        // The id is allocated only after every gate is clear, and the MOVING transition re-checks the
        // same gates. Encoding the command between the two must not open a window in which a STOP, an
        // obstacle or a disconnect lands: the second check is the decision that dispatches, and a
        // changed condition abandons the goal before the sink ever sees it.
        val id = synchronized(lock) {
            if (!nativeStartAllowed()) return ActionResult.BLOCKED
            ++nativeId
        }
        val command = EspFiniteGoal.encode(id, steps) ?: return refuse("NATIVE_UNSUPPORTED")
        beforeNativeDispatch()
        val token = synchronized(lock) {
            if (!nativeStartAllowed()) return ActionResult.BLOCKED
            mutable.value = mutable.value.copy(motionState = BodyState.MOVING)
            ++generation
        }
        val ticket = try {
            sink.submit(command)
        } catch (e: CancellationException) {
            abandonNative(sink, token)
            finish(token) { it.copy(motionState = BodyState.STOPPED) }
            throw e
        } catch (e: Exception) {
            nativeAccepted = false
            nativeToken = null
            finish(token) { it.copy(motionState = BodyState.STOPPED) }
            return refuse("NATIVE_SUBMIT_FAILED:${e.javaClass.simpleName}")
        }
        if (ticket == null) {
            finish(token) { it.copy(motionState = BodyState.STOPPED) }
            return refuse("NATIVE_NOT_ACCEPTED")
        }
        // The ESP owns the motion from here. Published under the lock only if this run is still current,
        // so a STOP that already landed cannot be undone by a late accept.
        val live = synchronized(lock) {
            if (token != generation) false else {
                nativeAccepted = true
                nativeToken = token
                nativeDetached = false
                true
            }
        }
        if (!live) {
            // Accepted by the ESP but this run was already superseded: the goal is real, so cut it
            // rather than leave an unobserved motion running.
            runCatching { sink.stop() }
            return ActionResult.CANCELLED
        }
        val outcome = try {
            awaitNative(sink, ticket, token)
        } catch (e: CancellationException) {
            abandonNative(sink, token)
            finish(token) { it.copy(motionState = BodyState.STOPPED) }
            throw e
        }
        val cleared = synchronized(lock) {
            if (nativeToken == token) { nativeAccepted = false; nativeToken = null; nativeDetached = false }
            token == generation
        }
        finish(token) { current ->
            lastOutcome = MotionTaskOutcome(outcome, command, source)
            // A native goal is executed by the ESP; a superseded run still writes nothing.
            if (outcome == MotionTaskState.COMPLETED) current.copy(
                motionState = BodyState.STOPPED,
                pose = if (poseAuthoritative) current.pose else advance(),
            ) else current.copy(motionState = BodyState.STOPPED)
        }
        if (!cleared) return ActionResult.CANCELLED
        return when (outcome) {
            MotionTaskState.COMPLETED -> ActionResult.SUCCESS
            MotionTaskState.CANCELLED -> ActionResult.CANCELLED
            MotionTaskState.TIMEOUT, MotionTaskState.LOST -> ActionResult.TIMEOUT
            else -> ActionResult.FAILED
        }
    }

    /**
     * Poll the ESP until it reports a terminal result, the deadline passes, or this run is detached.
     *
     * A soft detach (background, close, cancellation) stops the polling but does not mean the goal
     * failed: the ESP keeps executing to its own deadline, so the returned state is [CANCELLED] only
     * whether the *client's* observation ended.
     */
    private suspend fun awaitNative(
        sink: NativeFiniteGoalSink,
        ticket: NativeGoalTicket,
        token: Long,
    ): MotionTaskState {
        val deadline = clock() + nativeTimeoutMs
        while (true) {
            if (nativeDetached || synchronized(lock) { token != generation }) return MotionTaskState.CANCELLED
            when (val result = try { sink.result(ticket) } catch (e: CancellationException) { throw e } catch (e: Exception) {
                NativeGoalResult.Unknown(e.javaClass.simpleName)
            }) {
                NativeGoalResult.Completed -> return MotionTaskState.COMPLETED
                is NativeGoalResult.Failed -> return MotionTaskState.FAILED
                is NativeGoalResult.Cancelled -> return MotionTaskState.CANCELLED
                NativeGoalResult.Running -> Unit
                is NativeGoalResult.Unknown -> Unit
            }
            if (clock() >= deadline) return MotionTaskState.TIMEOUT
            delay(nativePollMs)
        }
    }

    /**
     * A run whose observation was aborted may still have a live goal on the ESP.
     *
     * Cancellation while `submit`/`result` is in flight means this client stopped watching, not
     * that the firmware refused the command. Clear this run's ownership flags (only when they still
     * belong to it) and cut the wire, so [nativeGoalInFlight] cannot keep reporting an unobserved
     * goal and a cancelled caller cannot leave the body driving. A goal the caller deliberately
     * detached, or one a STOP already superseded, is not cut again here.
     */
    private fun abandonNative(sink: NativeFiniteGoalSink, token: Long) {
        val cut = synchronized(lock) {
            val detached = nativeToken == token && nativeDetached
            if (nativeAccepted && (nativeToken == token || token == generation)) {
                nativeAccepted = false
                nativeToken = null
                nativeDetached = false
            }
            // A deliberately detached goal belongs to the ESP and must run to its own deadline;
            // a superseded one was already cut by STOP. Only an owned, non-detached run is ours to cut.
            token == generation && !detached
        }
        if (cut) runCatching { sink.stop() }
    }

    /** The firmware's PWM window, from a requested metres-per-second. Clamped, never invented. */
    private fun nativePwm(speedMps: Double): Int = (speedMps / 0.25 * 200).roundToInt().coerceIn(30, 200)

    /**
     * True while a real ESP accepted a native goal and is still executing it.
     *
     * The Runtime uses this to skip its soft STOP on background/close: an accepted finite goal has its
     * own firmware deadline, and stopping it just because the phone went away is a behaviour change,
     * not safety. An explicit STOP, an emergency or a fault still reaches [stop] unconditionally.
     */
    fun nativeGoalInFlight(): Boolean = nativeAccepted && !nativeDetached

    /**
     * Stop observing an accepted native goal without stopping it, so the ESP finishes it.
     *
     * Returns true only when a real goal was in flight. Every other body keeps returning false.
     */
    override fun detachNativeGoal(): Boolean {
        if (nativeSink == null) return false
        synchronized(lock) {
            if (!nativeAccepted) return false
            nativeDetached = true
            // The client's observation ends: the next run may start without this body believing a
            // local task is still MOVING. The ESP's goal is not cancelled by that.
            generation++
            active = null
            mutable.value = mutable.value.copy(motionState = BodyState.STOPPED)
        }
        return true
    }

    /** Plan, execute and translate one count goal into the body vocabulary the Runtime already knows. */
    private suspend fun run(plan: DistanceCounts.Plan.Move, advance: () -> Pose): ActionResult {
        val token = synchronized(lock) {
            if (!mutable.value.bodyConnected || mutable.value.obstacleBlocked || emergency) return ActionResult.BLOCKED
            if (mutable.value.motionState != BodyState.STOPPED) return ActionResult.BLOCKED
            mutable.value = mutable.value.copy(motionState = BodyState.MOVING)
            ++generation
        }
        val task = CountGoalTask(
            endpoint, identity, clock,
            current = { synchronized(lock) { token == generation } },
            sequenceAllocator = sequenceAllocator,
        )
        // Only publish as the active task if a stop did not already invalidate this run; otherwise
        // `stop()` would keep cancelling a task that has already been superseded.
        synchronized(lock) { if (token == generation) active = task }
        val outcome = try {
            task.run(plan)
        } catch (e: CancellationException) {
            finish(token) { it.copy(motionState = BodyState.STOPPED) }
            throw e
        }
        finish(token) { current ->
            // A superseded run reports nothing: neither its pose nor its outcome may stand in for the
            // run that replaced it.
            lastOutcome = outcome
            // An authoritative pose is not this body's to move: on completion it is left exactly as the
            // authority last published it, so the target the command aimed at is never recorded as
            // where the robot is.
            if (outcome.completed) current.copy(
                motionState = BodyState.STOPPED,
                pose = if (poseAuthoritative) current.pose else advance(),
            )
            else current.copy(motionState = BodyState.STOPPED)
        }
        return when (outcome.state) {
            MotionTaskState.COMPLETED -> ActionResult.SUCCESS
            MotionTaskState.CANCELLED -> ActionResult.CANCELLED
            MotionTaskState.TIMEOUT -> ActionResult.TIMEOUT
            MotionTaskState.LOST -> ActionResult.TIMEOUT
            else -> ActionResult.FAILED
        }
    }

    /**
     * Apply a body-state update only if this run is still the current one.
     *
     * A superseded run must not write a pose or clear a newer run's `MOVING` state; the generation
     * token is what makes "the goal I finished is the goal the body is running" true.
     */
    private fun finish(token: Long, update: (BodyInfo) -> BodyInfo) = synchronized(lock) {
        if (token == generation) {
            active = null
            mutable.value = update(mutable.value)
        }
    }

    /** Every gate a native dispatch must still see clear at the moment it goes MOVING. Caller holds [lock]. */
    private fun nativeStartAllowed(): Boolean =
        mutable.value.bodyConnected && !mutable.value.obstacleBlocked && !emergency &&
            mutable.value.motionState == BodyState.STOPPED

    private fun refuse(reason: String): ActionResult {
        lastOutcome = MotionTaskOutcome(MotionTaskState.FAILED, reason, source)
        return ActionResult.BLOCKED
    }

    /**
     * Convert a requested metres-per-second into the firmware's counts-per-second rate.
     *
     * Clamped to the accepted window rather than refused: a rate outside it is a *speed* request the
     * body cannot express, and lowering it only makes the same count goal take longer. Refusing would
     * turn every ordinary 0.15 m/s move into a blocked action for no safety benefit.
     */
    private fun rateFor(speedMps: Double): Int {
        val raw = (speedMps * calibration.countsPerMetre()).roundToInt()
        return raw.coerceIn(DistanceCounts.CYCLE_RANGE.first, DistanceCounts.CYCLE_RANGE.last)
    }

    companion object {
        /** Firmware rate used for turns; the angle is what the goal is bound to. */
        const val DEFAULT_TURN_RATE = 400
    }
}
