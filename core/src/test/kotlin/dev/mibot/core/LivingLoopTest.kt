package dev.mibot.core

import dev.mibot.core.behavior.*
import dev.mibot.core.body.MockBodyService
import dev.mibot.core.events.EventJournal
import dev.mibot.core.state.*
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.*

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class LivingLoopTest {
    private fun ready() = WorldStateStore(WorldState(system = SystemInfo(SystemState.READY),
        perception = PerceptionInfo(cameraRunning = true)))
    private fun frame(world: WorldStateStore, id: Long, at: Long, x: Double? = null) {
        world.observe(PerceptionObservation(id, at, if (x == null) emptyList() else listOf(
            DetectedObject("person", .9, BoundingBox(x - .08, .2, x + .08, .8))), 40, "SYNTHETIC_TEST"))
        world.update { LivingReducer.tick(it, at) }
    }
    @Test fun realObservationContractDebouncesTracksAndSearchesWithoutCommands() {
        val world = ready()
        frame(world, 1, 1000, .2)
        assertEquals(BehaviorKind.OBSERVE, world.value.living.behavior.kind)
        frame(world, 2, 1500, .22)
        val id = world.value.living.attention.targetId
        assertEquals(BehaviorKind.TRACK_PERSON, world.value.living.behavior.kind)
        assertTrue(world.value.living.face.gazeX < 0)
        frame(world, 3, 2000, .55); frame(world, 4, 2500, .8)
        assertEquals(id, world.value.living.attention.targetId)
        assertTrue(world.value.living.face.gazeX > 0)
        frame(world, 5, 3000)
        assertEquals(BehaviorKind.ATTEND, world.value.living.behavior.kind)
        frame(world, 6, 4000)
        assertEquals(BehaviorKind.SEARCH, world.value.living.behavior.kind)
        assertTrue(world.value.perception.personRecentlyLost)
        frame(world, 7, 6900)
        assertEquals(BehaviorKind.IDLE, world.value.living.behavior.kind)
        assertEquals(AttentionType.NONE, world.value.living.attention.type)
        assertFalse(world.value.perception.personRecentlyLost)
        assertEquals(0.0, world.value.body.pose.xM)
    }
    @Test fun staleAndFailedCameraCannotKeepVisualTarget() {
        val world = ready(); frame(world, 1, 100, .2); frame(world, 2, 600, .2)
        world.update { it.copy(perception = it.perception.copy(sceneBrightness = .7, motionDetected = true, sceneChanged = true)) }
        world.update { LivingReducer.tick(it, 3000) }
        assertNull(world.value.perception.personVisible)
        assertNull(world.value.perception.sceneBrightness)
        assertNull(world.value.perception.motionDetected)
        assertNull(world.value.perception.sceneChanged)
        assertEquals("VISION_UNKNOWN", world.value.living.behavior.reason)
        frame(world, 3, 3500, .2); frame(world, 4, 4000, .2)
        world.update { LivingReducer.tick(it.copy(perception = it.perception.copy(cameraHealthy = false)), 4100) }
        assertNull(world.value.perception.personVisible)
        assertNull(world.value.living.trackedPerson)
        assertEquals(AttentionType.NONE, world.value.living.attention.type)
    }
    @Test fun duplicateOldAndFutureFramesDoNotCreateTrackingEvidence() {
        val world = ready(); frame(world, 2, 500, .2)
        world.observe(PerceptionObservation(1, 400, emptyList(), 1, "OLD_TEST"))
        world.observe(PerceptionObservation(2, 600, emptyList(), 1, "DUPLICATE_TEST"))
        world.update { LivingReducer.tick(it, 600) }
        assertEquals(1, world.value.living.seenPersonFrames)
        assertEquals(.2, world.value.perception.primaryPerson!!.boundingBox.centerX, .001)
        world.update { LivingReducer.tick(it, 100) }
        assertNull(world.value.perception.personVisible)
    }
    @Test fun safetyUserAndBatteryPreemptAutonomousAttention() {
        val world = ready(); frame(world, 1, 100, .2); frame(world, 2, 600, .2)
        world.update { LivingReducer.tick(it.copy(task = it.task.copy(currentTask = "test")), 700) }
        assertEquals(BehaviorKind.USER_TASK, world.value.living.behavior.kind)
        world.update { LivingReducer.tick(it.copy(phone = PhoneInfo(batteryPercent = 5)), 800) }
        assertEquals(BehaviorKind.REST, world.value.living.behavior.kind)
        world.update { LivingReducer.tick(it.copy(system = SystemInfo(SystemState.EMERGENCY)), 900) }
        assertEquals(BehaviorKind.SAFETY, world.value.living.behavior.kind)
        assertEquals(0, world.value.living.behavior.priority)
    }
    @Test fun stopPausesLivingUntilExplicitResumeAndBackgroundCannotResume() = runTest {
        val world = ready(); val runtime = RobotRuntime(this, world, MockBodyService(monotonicMs = { testScheduler.currentTime }, isSimulated = true))
        runtime.stop(); frame(world, 1, 100, .2); frame(world, 2, 600, .2)
        assertEquals(BehaviorKind.PAUSED, world.value.living.behavior.kind)
        runtime.resumeLiving(); world.update { LivingReducer.tick(it, 700) }
        assertEquals(BehaviorKind.TRACK_PERSON, world.value.living.behavior.kind)
        runtime.setForeground(false); runtime.resumeLiving()
        assertFalse(world.value.living.enabled)
        runtime.close()
    }
    @Test fun closeCancelsInFlightDispatchedActivity() = runTest {
        val world = WorldStateStore(WorldState(
            system = SystemInfo(SystemState.READY),
            perception = PerceptionInfo(cameraRunning = true, cameraHealthy = true,
                lastFrameAtMs = 0, frameId = 0),
            body = BodyInfo(bodyConnected = true, bodyType = BodyType.MOCK,
                pose = Pose(simulated = true), motionState = BodyState.STOPPED),
            living = LivingInfo(enabled = true, mockMotionEnabled = true,
                pet = PetState(energy = .5, curiosity = .8, boredom = .8))))
        val scope = this
        var activity: Job? = null
        val loop = LivingLoop(scope, world, EventJournal(),
            now = { testScheduler.currentTime },
            dispatch = { _, _ -> scope.launch { awaitCancellation() }.also { activity = it } })
        loop.start()
        advanceTimeBy(250)
        runCurrent()
        val dispatched = assertNotNull(activity,
            "the mock exploration proposal should have been dispatched")
        assertTrue(dispatched.isActive)
        loop.close()
        assertFalse(dispatched.isActive, "closing the living loop must cancel its in-flight activity")
    }

    @Test fun centerDirectionHysteresisAvoidsThresholdChatter() {
        val world = ready(); frame(world, 1, 100, .2); frame(world, 2, 600, .2)
        frame(world, 3, 1100, .4)
        assertEquals(Direction.LEFT, world.value.living.attention.direction)
        frame(world, 4, 1600, .5)
        assertEquals(Direction.CENTER, world.value.living.attention.direction)
        frame(world, 5, 2100, .59)
        assertEquals(Direction.CENTER, world.value.living.attention.direction)
    }
}
