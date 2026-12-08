package dev.mibot.core.personality

import dev.mibot.core.state.FaceExpression
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EmbodiedMotionLibraryTest {

    @Test
    fun `wiggle happy uses chassis turns on ground and degrades to gimbal only on desk`() {
        val groundSteps = EmbodiedGesturePlanner.plan(
            gesture = EmbodiedGesture.WIGGLE_HAPPY,
            allowWheel = true,
            allowGimbal = true,
        )
        assertTrue(groundSteps.any { it is GestureStep.TurnDeg })
        assertTrue(groundSteps.any { it is GestureStep.GimbalYaw })

        val deskSteps = EmbodiedGesturePlanner.plan(
            gesture = EmbodiedGesture.WIGGLE_HAPPY,
            allowWheel = false,
            allowGimbal = true,
        )
        assertFalse(deskSteps.any { it is GestureStep.TurnDeg })
        assertTrue(deskSteps.any { it is GestureStep.GimbalYaw })
    }

    @Test
    fun `lifted or overheated blocks both wheel and gimbal while preserving expression`() {
        val steps = EmbodiedGesturePlanner.plan(
            gesture = EmbodiedGesture.STRETCH_WAKE,
            allowWheel = false,
            allowGimbal = false,
        )
        assertFalse(steps.any { it is GestureStep.TurnDeg })
        assertFalse(steps.any { it is GestureStep.GimbalYaw })
        assertTrue(steps.any { it is GestureStep.SetExpression })
    }

    @Test
    fun `protocol parses gesture action with optional target yaw`() {
        val raw = """
            {
              "thought": "开心转一转",
              "speech": "太棒啦！",
              "expression": "CHEER_PUMP",
              "actions": [
                {"type":"gesture","name":"wiggle_happy"},
                {"type":"gesture","name":"greet_wave","targetYawDeg":30},
                {"type":"gesture","name":"nonexistent_action"}
              ],
              "continueAfterActions": false,
              "nextWakeSeconds": 90
            }
        """.trimIndent()
        val decision = AgenticBrainProtocol.parseDecision(raw)
        assertEquals(2, decision.actions.size)
        assertEquals(AgentAction.PerformGesture(EmbodiedGesture.WIGGLE_HAPPY, null), decision.actions[0])
        assertEquals(AgentAction.PerformGesture(EmbodiedGesture.GREET_WAVE, 30.0), decision.actions[1])
    }

    @Test
    fun `idle liveliness director triggers landed relief, approach greet, and idle micro glance`() {
        val director = IdleLivelinessDirector(
            idleStartDelayMs = 45_000L,
            microMotionIntervalMs = 40_000L,
            approachCooldownMs = 45_000L,
        )
        val farBins = List(36) { 1800 }
        val nearFrontBins = List(36) { idx -> if (idx == 1) 650 else 1800 }

        // 1. Lifted -> landed triggers relief wiggle
        assertNull(director.onHeartbeat(BodySituation.LIFTED_OR_TILTED, false, farBins, busy = false, quiet = false, nowMs = 1_000L))
        val landed = director.onHeartbeat(BodySituation.NORMAL_GROUND, true, farBins, busy = false, quiet = false, nowMs = 5_000L)
        assertEquals(LivelinessReflex.LandedReliefWiggle, landed)

        // 2. Establish far baseline then sudden close approach -> greet reflex
        assertNull(director.onHeartbeat(BodySituation.NORMAL_GROUND, true, farBins, busy = false, quiet = false, nowMs = 6_000L))
        val greet = director.onHeartbeat(BodySituation.NORMAL_GROUND, true, nearFrontBins, busy = false, quiet = false, nowMs = 7_000L)
        assertTrue(greet is LivelinessReflex.CloseApproachGreet)
        assertEquals(650, (greet as LivelinessReflex.CloseApproachGreet).distanceMm)

        // 3. Idle for >= 45s -> periodic micro glance
        assertNull(director.onHeartbeat(BodySituation.NORMAL_GROUND, true, farBins, busy = false, quiet = false, nowMs = 30_000L))
        val glance = director.onHeartbeat(BodySituation.NORMAL_GROUND, true, farBins, busy = false, quiet = false, nowMs = 60_000L)
        assertNotNull(glance)
        assertTrue(glance is LivelinessReflex.IdleMicroGlance)
    }

    @Test
    fun `mood inference maps body situation and expressions to six states`() {
        assertEquals(
            EmbodiedMoodState.STARTLED,
            EmbodiedGesturePlanner.inferMood(BodySituation.LIFTED_OR_TILTED, FaceExpression.IDLE, quiet = false, busy = false),
        )
        assertEquals(
            EmbodiedMoodState.SLEEPY,
            EmbodiedGesturePlanner.inferMood(BodySituation.NORMAL_GROUND, FaceExpression.HAPPY, quiet = true, busy = false),
        )
        assertEquals(
            EmbodiedMoodState.EXCITED,
            EmbodiedGesturePlanner.inferMood(BodySituation.NORMAL_GROUND, FaceExpression.PLAYFUL_WINK, quiet = false, busy = false),
        )
    }
}
