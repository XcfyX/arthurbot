package dev.mibot.core

import dev.mibot.core.behavior.*
import dev.mibot.core.state.*
import kotlin.test.*

class LivingPolicyTest {
    private fun camera() = WorldStateStore(WorldState(system = SystemInfo(SystemState.READY), perception = PerceptionInfo(cameraRunning = true)))
    private fun objectFrame(store: WorldStateStore, id: Long, at: Long, x: Double = .2) {
        store.observe(PerceptionObservation(id, at, listOf(DetectedObject("cup", .9, BoundingBox(x - .05, .2, x + .05, .5))), 50, "SYNTHETIC_TEST"))
        store.update { LivingReducer.tick(it, at) }
    }
    @Test fun objectTracksShortTermButNeverInventsMetricLocationAndExpires() {
        val store = camera(); objectFrame(store, 1, 1000)
        assertEquals(BehaviorKind.INSPECT_OBJECT, store.value.living.behavior.kind)
        val id = store.value.living.attention.targetId
        objectFrame(store, 2, 1500, .24)
        assertEquals(id, store.value.living.attention.targetId)
        assertNull(store.value.navigation.lastKnownTargets.single().location)
        store.update { LivingReducer.tick(it, 24_000) }
        assertNull(store.value.perception.objects)
        assertTrue(store.value.navigation.lastKnownTargets.isEmpty())
        assertEquals(AttentionType.NONE, store.value.living.attention.type)
    }
    @Test fun activityBudgetAndCooldownPreventContinuousScanning() {
        var world = WorldState(system = SystemInfo(SystemState.READY), living = LivingInfo(pet = PetState(curiosity = .9, boredom = .8)))
        world = LivingReducer.tick(world, 1000)
        assertEquals(BehaviorKind.LOOK_AROUND, world.living.behavior.kind)
        world = LivingReducer.tick(world, 2000)
        assertEquals(BehaviorKind.LOOK_AROUND, world.living.behavior.kind)
        world = LivingReducer.tick(world, 4000)
        assertEquals(BehaviorKind.IDLE, world.living.behavior.kind)
        world = LivingReducer.tick(world.copy(living = world.living.copy(activityUsedMs = 5000)), 18_000)
        assertEquals(BehaviorKind.IDLE, world.living.behavior.kind)
    }
    @Test fun reducerDoesNotRewriteRawDetectionsWithItsFilteredTrackedSubset() {
        val store = camera()
        val low = DetectedObject("bottle", .40, BoundingBox(.0, .2, .1, .5))
        val high = DetectedObject("cup", .9, BoundingBox(.2, .2, .3, .5))
        store.observe(PerceptionObservation(1, 1000, listOf(low, high), 50, "RAW_TEST"))
        store.update { LivingReducer.tick(it, 1000) }
        // The detector's frame remains the global detection list, including the sub-0.45 box.
        assertEquals(listOf("bottle", "cup"), store.value.perception.objects!!.map { it.className })
        // Tracking lives only on the living axis and assigns its own continuity id.
        assertEquals(listOf("cup"), store.value.living.trackedObjects.map { it.className })
        assertEquals(null, store.value.perception.objects!!.first().id)
        assertEquals("cup-1-0", store.value.living.trackedObjects.single().id)
        // A tick without a new frame must not re-publish tracked boxes as fresh detections.
        store.update { LivingReducer.tick(it, 1500) }
        assertEquals(listOf("bottle", "cup"), store.value.perception.objects!!.map { it.className })
    }

    @Test fun eyesLeadMockHeadAndUserInterruptsObjects() {
        val store = camera(); objectFrame(store, 1, 1000)
        objectFrame(store, 2, 1500)
        assertTrue(store.value.living.face.gazeX < 0)
        assertEquals(Direction.CENTER, store.value.living.mockHeadDirection)
        objectFrame(store, 3, 1800)
        assertEquals(Direction.LEFT, store.value.living.mockHeadDirection)
        store.update { LivingReducer.tick(it.copy(interaction = InteractionInfo(userSpeaking = true)), 1900) }
        assertEquals(BehaviorKind.USER_TASK, store.value.living.behavior.kind)
        assertEquals(AttentionType.SOUND, store.value.living.attention.type)
    }
    @Test fun faceParametersAreContinuousAndStopRemovesMicroMotion() {
        val before = LivingInfo(pet = PetState(arousal = .2, curiosity = .2))
        val a = FaceMapping.parameters(WorldState(), before)
        val b = FaceMapping.parameters(WorldState(), before.copy(pet = before.pet.copy(arousal = .21, curiosity = .21)))
        assertTrue(b.openness > a.openness && b.openness - a.openness < .02)
        assertTrue(b.blinkIntervalMs < a.blinkIntervalMs)
        assertEquals(0.0, FaceMapping.parameters(WorldState(), before.copy(behavior = BehaviorInfo(BehaviorKind.PAUSED))).microMotion)
    }
    @Test fun completedNavigationCannotHijackLaterUserGaze() {
        val world = WorldState(system = SystemInfo(SystemState.READY), task = TaskInfo(currentTask = "battery", currentSkill = "report_battery"),
            navigation = NavigationInfo(target = NavTarget("old", "person", direction = Direction.LEFT, lastSeenAtMs = 100), status = NavigationStatus.CANCELLED))
        val result = LivingReducer.tick(world, 30_000)
        assertEquals(AttentionType.NONE, result.living.attention.type)
        assertEquals(0.0, result.living.face.gazeX)
    }
}
