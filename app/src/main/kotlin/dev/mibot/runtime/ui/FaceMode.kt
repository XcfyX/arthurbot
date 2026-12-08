package dev.mibot.runtime.ui

import dev.mibot.core.state.*

enum class FaceMode { IDLE, ATTENDING, LISTENING, THINKING, SPEAKING, MOVING, HAPPY, CONFUSED, LOW_BATTERY, FAULT, SLEEP }
fun faceMode(world: WorldState, happy: Boolean = false): FaceMode = when {
    world.system.runtimeState in setOf(SystemState.FAULT, SystemState.EMERGENCY) -> FaceMode.FAULT
    world.system.runtimeState == SystemState.SLEEP -> FaceMode.SLEEP
    (world.phone.batteryPercent ?: 100) <= 15 -> FaceMode.LOW_BATTERY
    world.interaction.interactionState == InteractionState.LISTENING -> FaceMode.LISTENING
    world.interaction.interactionState == InteractionState.THINKING -> FaceMode.THINKING
    world.interaction.interactionState == InteractionState.SPEAKING -> FaceMode.SPEAKING
    world.interaction.interactionState == InteractionState.ATTENDING -> FaceMode.ATTENDING
    world.body.motionState != BodyState.STOPPED -> FaceMode.MOVING
    world.task.lastActionResult in setOf(ActionResult.BLOCKED, ActionResult.FAILED) &&
        ((world.living.lastTickAtMs ?: 0) - world.living.lastResultFeedbackAtMs < 4000) -> FaceMode.CONFUSED
    happy -> FaceMode.HAPPY
    else -> FaceMode.IDLE
}
