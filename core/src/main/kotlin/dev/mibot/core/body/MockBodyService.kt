package dev.mibot.core.body

import dev.mibot.core.state.*
import kotlinx.coroutines.delay
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.math.*

/** Simulation only. Lock + generation protects a new motion from an old coroutine's finally block. */
class MockBodyService(private val timeScale: Double = 1.0,
    private val monotonicMs: () -> Long = { System.nanoTime() / 1_000_000 },
    override val isSimulated: Boolean) : SimulatedBody {
    private val lock = Any()
    private var generation = 0L
    private var emergency = false
    // A simulated body *does* own a live model position: these numbers come from its own integrator,
    // so they are a valid sample of that model. Leaving `valid = false` would make the fail-closed
    // motion gate refuse every simulated skill.
    private val mutable = MutableStateFlow(BodyInfo(pose = Pose(
        simulated = isSimulated, valid = isSimulated, source = if (isSimulated) "sim.body" else null,
    )))
    override val state = mutable.asStateFlow()
    override suspend fun connect() = synchronized(lock) {
        mutable.value = mutable.value.copy(bodyConnected = true)
    }
    override fun disconnect() = synchronized(lock) {
        stopLocked()
        mutable.value = mutable.value.copy(bodyConnected = false)
    }
    private fun stopLocked() { generation++; mutable.value = mutable.value.copy(motionState = BodyState.STOPPED) }
    override fun stop() = synchronized(lock) { stopLocked() }
    override fun emergencyStop() = synchronized(lock) { emergency = true; stopLocked() }
    override suspend fun acknowledgeEmergency(): Result<Unit> = synchronized(lock) {
        emergency = false
        Result.success(Unit)
    }
    override fun setObstacle(blocked: Boolean) = synchronized(lock) {
        if (blocked) stopLocked()
        mutable.value = mutable.value.copy(obstacleBlocked = blocked)
    }
    override suspend fun move(distanceM: Double, speedMps: Double): ActionResult {
        if (!distanceM.isFinite() || abs(distanceM) > 1.0 || abs(distanceM) < 0.01 || !speedMps.isFinite() || speedMps !in 0.02..0.25) return ActionResult.BLOCKED
        return motion(BodyState.MOVING, abs(distanceM) / speedMps) { p ->
            p.copy(xM = p.xM + cos(p.headingRad) * distanceM, yM = p.yM + sin(p.headingRad) * distanceM)
        }
    }
    override suspend fun rotate(angleRad: Double): ActionResult {
        if (!angleRad.isFinite() || abs(angleRad) > PI || abs(angleRad) < 0.001) return ActionResult.BLOCKED
        return motion(BodyState.ROTATING, abs(angleRad) / (PI / 3)) { p ->
            p.copy(headingRad = atan2(sin(p.headingRad + angleRad), cos(p.headingRad + angleRad)))
        }
    }
    private suspend fun motion(kind: BodyState, seconds: Double, updatePose: (Pose) -> Pose): ActionResult {
        val context = currentCoroutineContext()
        val token = synchronized(lock) {
            context.ensureActive()
            if (!mutable.value.bodyConnected || mutable.value.obstacleBlocked || emergency || mutable.value.motionState != BodyState.STOPPED) return ActionResult.BLOCKED
            (++generation).also { mutable.value = mutable.value.copy(motionState = kind) }
        }
        try {
            val deadline = monotonicMs() + (seconds * 1000 * timeScale).toLong().coerceAtLeast(1)
            var remaining = deadline - monotonicMs()
            while (remaining > 0) {
                val slice = minOf(remaining, 20)
                delay(slice)
                remaining = deadline - monotonicMs()
                if (synchronized(lock) { generation != token }) return ActionResult.CANCELLED
            }
            return synchronized(lock) {
                if (generation != token) ActionResult.CANCELLED
                else {
                    mutable.value = mutable.value.copy(pose = updatePose(mutable.value.pose), motionState = BodyState.STOPPED)
                    ActionResult.SUCCESS
                }
            }
        } finally {
            synchronized(lock) { if (generation == token) mutable.value = mutable.value.copy(motionState = BodyState.STOPPED) }
        }
    }
}
