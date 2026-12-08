package dev.mibot.core

import dev.mibot.core.behavior.LivingReducer
import dev.mibot.core.state.*
import org.junit.Assert.*
import org.junit.Test

class SocialReunionTest {
    private fun frame(w: WorldState, id: Long, time: Long, person: Boolean): WorldState = LivingReducer.tick(w.copy(
        perception = w.perception.copy(cameraRunning = true, cameraHealthy = true, lastFrameAtMs = time, frameId = id,
            personVisible = person, objects = if (person) listOf(DetectedObject("person", .9, BoundingBox(.2, .1, .5, .8))) else emptyList())), time)
    private fun returned(): WorldState {
        var w = WorldState(system = SystemInfo(SystemState.READY))
        w = frame(w, 1, 1000, true); w = frame(w, 2, 1200, true)
        w = frame(w, 3, 1400, false); w = frame(w, 4, 6000, false)
        w = frame(w, 5, 7000, true); return frame(w, 6, 7200, true)
    }
    @Test fun reunionUsesExistingHappyRigAndExpiresBackToTracking() {
        val w = returned(); assertEquals(FaceExpression.HAPPY, w.living.face.expression)
        val end = frame(w, 7, 8500, true)
        assertEquals(FaceExpression.TRACKING, end.living.face.expression)
        assertEquals(w.living.bodyProposalSequence, end.living.bodyProposalSequence)
    }
    @Test fun stopAndUserInterruptClearPulse() {
        val w = returned()
        val stopped = frame(w.copy(living = w.living.copy(paused = true)), 7, 7300, true)
        assertEquals(0L, stopped.living.socialGreetingUntilMs)
        val talking = frame(w.copy(interaction = InteractionInfo(userSpeaking = true)), 7, 7300, true)
        assertEquals(0L, talking.living.socialGreetingUntilMs)
    }
    @Test fun repeatedReturnWithinCooldownDoesNotGreetAgain() {
        var w = returned(); w = frame(w, 7, 9000, false); w = frame(w, 8, 14000, false)
        w = frame(w, 9, 15000, true); w = frame(w, 10, 15200, true)
        assertEquals(7200L, w.living.lastSocialGreetingAtMs)
        assertEquals(0L, w.living.socialGreetingUntilMs)
    }
    @Test fun stalePerceptionCancelsRatherThanGreeting() {
        val w = returned(); val stale = LivingReducer.tick(w, 10000)
        assertEquals(0L, stale.living.socialGreetingUntilMs)
        assertEquals(AttentionType.NONE, stale.living.attention.type)
    }
}
