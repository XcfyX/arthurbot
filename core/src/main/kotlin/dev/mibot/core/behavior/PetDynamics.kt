package dev.mibot.core.behavior

import dev.mibot.core.state.*

/** Pure bounded dynamics. Caller acknowledges task.resultSequence in LivingInfo after this update. */
object PetDynamics {
    fun update(world: WorldState, elapsedSeconds: Double, profile: PersonalityProfile = PersonalityProfile()): PetState {
        val defaults = PetState()
        fun bounded(value: Double, fallback: Double) = if (value.isFinite()) value.coerceIn(0.0, 1.0) else fallback
        val before = world.living.pet
        val dt = if (elapsedSeconds.isFinite()) elapsedSeconds.coerceIn(0.0, 5.0) else 0.0
        val energy = bounded(before.energy, defaults.energy)
        val curiosity = bounded(before.curiosity, defaults.curiosity)
        val social = bounded(before.socialNeed, defaults.socialNeed)
        val arousal = bounded(before.arousal, defaults.arousal)
        val confidence = bounded(before.confidence, defaults.confidence)
        val boredom = bounded(before.boredom, defaults.boredom)
        val person = world.perception.cameraRunning && world.perception.cameraHealthy == true && world.perception.personVisible == true
        val interacting = world.interaction.userSpeaking || world.interaction.interactionState != InteractionState.IDLE
        val active = world.body.motionState != BodyState.STOPPED || world.living.behavior.kind in setOf(
            BehaviorKind.LOOK_AROUND, BehaviorKind.SEARCH, BehaviorKind.INSPECT_OBJECT,
            BehaviorKind.EXPLORE_MOCK, BehaviorKind.APPROACH_MOCK, BehaviorKind.BACK_AWAY_MOCK)
        val resting = world.system.runtimeState == SystemState.SLEEP || world.living.behavior.kind == BehaviorKind.REST
        val battery = world.phone.batteryPercent?.takeIf { it in 0..100 }
        val lowBattery = battery != null && battery <= 10
        val acquired = person && world.perception.frameId != world.living.processedFrameId &&
            world.living.seenPersonFrames == 1 && world.living.attention.type != AttentionType.PERSON
        val resultDelta = if (world.task.resultSequence > world.living.lastResultSequence) {
            if (world.task.clarificationNeeded) -.05 else when (world.task.lastActionResult) {
                ActionResult.SUCCESS -> .035
                ActionResult.FAILED, ActionResult.TIMEOUT -> -.08
                ActionResult.BLOCKED -> -.05
                ActionResult.UNAVAILABLE -> -.025
                ActionResult.CANCELLED, null -> 0.0
            }
        } else 0.0
        val nextEnergy = energy + dt * when { lowBattery -> -.005; resting -> .006; active -> -.004; else -> -.0005 }
        return PetState(
            energy = bounded(if (lowBattery) minOf(nextEnergy, battery!! / 100.0) else nextEnergy, defaults.energy),
            curiosity = bounded(curiosity + dt * when { interacting || active || person -> -.012; resting -> -.008; else -> profile.curiosityRate }, defaults.curiosity),
            socialNeed = bounded(social + dt * when { interacting -> -.025; person -> -.008; else -> profile.socialRate }, defaults.socialNeed),
            arousal = bounded((arousal + dt * when { resting || lowBattery -> -.035; interacting -> .02; person -> .005; else -> -.012 }) + if (acquired && !lowBattery) .08 else 0.0, defaults.arousal),
            confidence = bounded(confidence + resultDelta, defaults.confidence),
            boredom = bounded(boredom + dt * when { interacting || person || active -> -.025; resting -> -.004; else -> profile.boredomRate }, defaults.boredom))
    }
}
