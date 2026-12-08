package dev.mibot.core

import dev.mibot.core.behavior.PetDynamics
import dev.mibot.core.state.*
import kotlin.test.*

class PetDynamicsTest {
    @Test fun quietTimePersonAndInteractionHaveDeterministicDifferentEffects() {
        val world = WorldState(system = SystemInfo(SystemState.READY))
        val idle = PetDynamics.update(world, 2.0)
        assertTrue(idle.boredom > world.living.pet.boredom)
        assertTrue(idle.socialNeed > world.living.pet.socialNeed)
        assertTrue(idle.curiosity > world.living.pet.curiosity)
        assertEquals(idle, PetDynamics.update(world, 2.0))
        val calm = PetDynamics.update(world, 2.0, PersonalityProfile.CALM)
        assertTrue(calm.boredom < idle.boredom && calm.curiosity < idle.curiosity)
        val visible = world.copy(perception = PerceptionInfo(cameraRunning = true, cameraHealthy = true, personVisible = true, frameId = 2),
            living = world.living.copy(seenPersonFrames = 1, processedFrameId = 1))
        val attending = PetDynamics.update(visible, 2.0)
        assertTrue(attending.arousal > idle.arousal)
        assertTrue(attending.boredom < world.living.pet.boredom)
        assertTrue(attending.socialNeed < world.living.pet.socialNeed)
        val talking = PetDynamics.update(world.copy(interaction = InteractionInfo(InteractionState.LISTENING)), 2.0)
        assertTrue(talking.socialNeed < attending.socialNeed)
        val unknown = PetDynamics.update(visible.copy(perception = visible.perception.copy(cameraHealthy = false)), 2.0)
        assertEquals(idle, unknown)
    }

    @Test fun resultConfidenceChangesOnceAfterSequenceAcknowledgementAndStopIsNotFailure() {
        val world = WorldState(task = TaskInfo(lastActionResult = ActionResult.FAILED, resultSequence = 1))
        val failed = PetDynamics.update(world, 0.0)
        assertTrue(failed.confidence < world.living.pet.confidence)
        val acknowledged = world.copy(living = world.living.copy(pet = failed, lastResultSequence = 1))
        assertEquals(failed.confidence, PetDynamics.update(acknowledged, 0.0).confidence)
        val success = acknowledged.copy(task = TaskInfo(lastActionResult = ActionResult.SUCCESS, resultSequence = 2))
        assertTrue(PetDynamics.update(success, 0.0).confidence > failed.confidence)
        assertEquals(world.living.pet.confidence, PetDynamics.update(world.copy(task = world.task.copy(lastActionResult = ActionResult.CANCELLED)), 0.0).confidence)
    }

    @Test fun knownBatteryRestAndActualMotionMatterButUnknownBatteryDoesNotInventEnergy() {
        val world = WorldState()
        val low = PetDynamics.update(world.copy(phone = PhoneInfo(batteryPercent = 5)), 2.0)
        assertTrue(low.energy <= .05)
        assertTrue(low.arousal < world.living.pet.arousal)
        val rest = PetDynamics.update(world.copy(system = SystemInfo(SystemState.SLEEP)), 2.0)
        assertTrue(rest.energy > world.living.pet.energy)
        val movement = PetDynamics.update(world.copy(body = BodyInfo(motionState = BodyState.MOVING)), 2.0)
        assertTrue(movement.energy < PetDynamics.update(world, 2.0).energy)
        assertEquals(world.living.pet.energy, PetDynamics.update(world, 0.0).energy)
    }

    @Test fun invalidNumbersAndHugeElapsedTimeCannotEscapeBounds() {
        val invalid = WorldState(living = LivingInfo(pet = PetState(Double.NaN, Double.POSITIVE_INFINITY, -3.0, 8.0, Double.NEGATIVE_INFINITY, Double.NaN)))
        val state = PetDynamics.update(invalid, Double.NaN)
        assertTrue(listOf(state.energy, state.curiosity, state.socialNeed, state.arousal, state.confidence, state.boredom).all { it.isFinite() && it in 0.0..1.0 })
        assertEquals(PetDynamics.update(WorldState(), 5.0), PetDynamics.update(WorldState(), 100_000.0))
        assertEquals(PetDynamics.update(WorldState(), 0.0), PetDynamics.update(WorldState(), -1.0))
    }
}
