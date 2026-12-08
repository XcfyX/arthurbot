package dev.mibot.core

import dev.mibot.core.behavior.RobotRuntime
import dev.mibot.core.body.BodyService
import dev.mibot.core.state.ActionResult
import dev.mibot.core.state.BodyInfo
import dev.mibot.core.state.BodyState
import dev.mibot.core.state.WorldStateStore
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.test.*
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * The Runtime used `world.value.body` as the "previous" value for its disconnect/obstacle edges.
 * Any other writer of the shared body axis could advance that value before the collector observed
 * the next emission, so the edge disappeared and the safety STOP never ran. These tests write the
 * shared axis *between* the emission and its collection, which is the exact lost-edge ordering.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class RuntimeBodyEdgeRaceTest {
    private class ControllableBody : BodyService {
        private val mutable = MutableStateFlow(BodyInfo())
        override val state: StateFlow<BodyInfo> = mutable.asStateFlow()
        override val isSimulated: Boolean = true

        fun emit(next: BodyInfo) { mutable.value = next }

        override suspend fun connect() { mutable.value = mutable.value.copy(bodyConnected = true) }
        override fun disconnect() { mutable.value = mutable.value.copy(bodyConnected = false) }
        override fun stop() { mutable.value = mutable.value.copy(motionState = BodyState.STOPPED) }
        override fun emergencyStop() = stop()
        override suspend fun move(distanceM: Double, speedMps: Double) = ActionResult.BLOCKED
        override suspend fun rotate(angleRad: Double) = ActionResult.BLOCKED
    }

    @Test fun disconnectEdgeSurvivesAConcurrentBodyWrite() = runTest {
        val body = ControllableBody()
        val robot = RobotRuntime(backgroundScope, WorldStateStore(), body,
            monotonicMs = { testScheduler.currentTime })
        robot.start()
        runCurrent()
        assertTrue(robot.world.value.body.bodyConnected)

        val disconnected = BodyInfo(bodyConnected = false)
        // The body emits the disconnection, then another path writes the same new value into the
        // shared world before this collector is scheduled. Reading `world.value.body` here would
        // see "already disconnected" and lose the edge.
        body.emit(disconnected)
        robot.world.update { it.copy(body = disconnected) }
        runCurrent()

        assertTrue(robot.world.value.safety.motionStopLatch, "disconnect must still latch STOP")
        robot.close()
    }

    @Test fun obstacleEdgeSurvivesAConcurrentBodyWrite() = runTest {
        val body = ControllableBody()
        val robot = RobotRuntime(backgroundScope, WorldStateStore(), body,
            monotonicMs = { testScheduler.currentTime })
        robot.start()
        runCurrent()

        val blocked = BodyInfo(bodyConnected = true, obstacleBlocked = true)
        body.emit(blocked)
        robot.world.update { it.copy(body = blocked) }
        runCurrent()

        assertTrue(robot.world.value.safety.motionStopLatch, "obstacle edge must still latch STOP")
        robot.close()
    }
}
