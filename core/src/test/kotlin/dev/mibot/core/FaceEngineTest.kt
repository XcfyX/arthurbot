package dev.mibot.core

import dev.mibot.core.behavior.*
import dev.mibot.core.state.*
import kotlin.test.*

class FaceEngineTest {
    @Test fun sleepyUsesExistingSlowBlinkTimelineAndKeepsAnObservedGaze() {
        val living = LivingInfo(face = FaceParameters(blink = BlinkInfo(nextAtMs = 1000)))
        val world = WorldState(system = SystemInfo(SystemState.SLEEP), living = living)
        val face = FaceEngine.update(world, living, 1000)
        assertEquals(FaceExpression.SLEEPY, face.expression)
        assertEquals(.14, face.gazeY)
        assertEquals(760L, face.blink.durationMs)
        assertTrue(BlinkController.opennessAt(face.blink, 1350) < .02)
        val observed = living.copy(attention = AttentionInfo(AttentionType.PERSON, gazeX = -.5, gazeY = -.2))
        val tracking = FaceEngine.update(world.copy(living = observed), observed, 1000)
        assertEquals(-.5, tracking.gazeX)
        assertEquals(-.2, tracking.gazeY)
    }
    @Test fun actualWaitUsesTransientBreathingEllipsisWithoutRefreshingIt() {
        val world = WorldState(task = TaskInfo(currentTask = "wait", currentSkill = "wait"))
        val face = FaceEngine.update(world, world.living, 1000)
        assertEquals(FaceExpression.WAITING, face.expression)
        assertEquals(SymbolType.ELLIPSIS, face.symbol.type)
        assertEquals(SymbolAnimation.BREATHE, face.symbol.animation)
        val held = world.copy(living = world.living.copy(face = face))
        assertEquals(SymbolType.NONE, FaceEngine.update(held, held.living, 3000).symbol.type)
    }
    @Test fun executingSkillDoesNotPretendBrainIsStillThinking() {
        val living = LivingInfo(behavior = BehaviorInfo(BehaviorKind.USER_TASK))
        val world = WorldState(interaction = InteractionInfo(InteractionState.THINKING),
            task = TaskInfo(currentTask = "move", currentSkill = "move"), living = living)
        val face = FaceEngine.update(world, living, 1000)
        assertEquals(FaceExpression.FOCUSED, face.expression)
        assertNotEquals(SymbolType.THINKING_SPINNER, face.symbol.type)
        assertEquals(FaceExpression.THINKING, FaceEngine.update(world.copy(brain = BrainInfo(status = BrainStatus.RUNNING)), living, 1000).expression)
    }
    @Test fun thinkingSymbolExpiresWithoutRetriggerAndSafetyImmediatelyWins() {
        val world = WorldState(interaction = InteractionInfo(InteractionState.THINKING))
        val face = FaceEngine.update(world, world.living, 1000)
        assertEquals(FaceExpression.THINKING, face.expression)
        assertEquals(SymbolType.THINKING_SPINNER, face.symbol.type)
        val after = world.copy(living = world.living.copy(face = face))
        val expired = FaceEngine.update(after, after.living, 4000)
        assertEquals(FaceExpression.THINKING, expired.expression)
        assertEquals(SymbolType.NONE, expired.symbol.type)
        val fault = after.copy(system = SystemInfo(SystemState.FAULT))
        val alert = FaceEngine.update(fault, fault.living, 1100)
        assertEquals(FaceExpression.ALERT, alert.expression)
        assertEquals(SymbolType.EXCLAMATION, alert.symbol.type)
        assertEquals(0.0, alert.microMotion)
    }
    @Test fun groundedPersonGazeOverridesThinkingDriftAndObjectIsCurious() {
        val living = LivingInfo(attention = AttentionInfo(AttentionType.PERSON, "person-1", Direction.LEFT, .9, sinceMs = 1000, gazeX = -.7, gazeY = .1), behavior = BehaviorInfo(BehaviorKind.TRACK_PERSON))
        val world = WorldState(living = living)
        val face = FaceEngine.update(world, living, 1400)
        assertEquals(FaceExpression.ATTENTIVE, face.expression)
        assertEquals(-.7, face.gazeX)
        assertTrue(face.focus > .5)
        assertEquals(0.0, face.headRollDegrees)
        val sustained = FaceEngine.update(world, living, 2500)
        assertEquals(FaceExpression.TRACKING, sustained.expression)
        assertTrue(sustained.headRollDegrees < 0)
        val curious = living.copy(attention = living.attention.copy(type = AttentionType.OBJECT), behavior = BehaviorInfo(BehaviorKind.INSPECT_OBJECT, reason = "NEW_OBJECT"))
        val result = FaceEngine.update(world, curious, 2600)
        assertEquals(FaceExpression.CURIOUS, result.expression)
        assertEquals(SymbolType.QUESTION, result.symbol.type)
        assertTrue(result.headRollDegrees in 0.0..5.0)
    }
    @Test fun resultDiscoveryIsBriefThenReturnsToGroundedAttention() {
        val living = LivingInfo(lastResultFeedbackAtMs = 1000, attention = AttentionInfo(AttentionType.PERSON, sinceMs = 100), behavior = BehaviorInfo(BehaviorKind.TRACK_PERSON))
        val world = WorldState(task = TaskInfo(lastAction = "inspect", lastActionResult = ActionResult.SUCCESS), living = living)
        val discovery = FaceEngine.update(world, living, 1100)
        assertEquals(FaceExpression.DISCOVERY, discovery.expression)
        assertEquals(SymbolType.LIGHTBULB, discovery.symbol.type)
        assertEquals(FaceExpression.SUCCESS, FaceEngine.update(world, living, 2400).expression)
        assertEquals(FaceExpression.TRACKING, FaceEngine.update(world, living, 4000).expression)
        assertEquals(SymbolType.NONE, FaceEngine.update(world, living.copy(paused = true), 1100).symbol.type)
    }
    @Test fun seededBlinksAreReproducibleAndHaveQuietIntervals() {
        fun trace(): List<BlinkInfo> {
            var blink = BlinkInfo()
            return (0L..20_000L step 50).map { t -> BlinkController.update(blink, t, 5000, 140).also { blink = it } }
        }
        val first = trace()
        assertEquals(first, trace())
        assertTrue(first.count { it.state != BlinkState.OPEN } < 30)
        assertTrue(first.any { it.state == BlinkState.CLOSED })
        val intervals = (0L..30L).map { sequence ->
            BlinkController.update(BlinkInfo(startedAtMs = 1000, sequence = sequence), 1340, 5000, 340)
        }.filterNot { it.doublePending }.map { it.nextAtMs - 1340 }
        assertTrue(intervals.all { it in 4250L..5750L })
        assertTrue(intervals.distinct().size > 1)
        val disabled = BlinkController.update(BlinkInfo(startedAtMs = 100), 150, null, 140)
        assertEquals(1.0, disabled.openness)
    }
    @Test fun blinkTimelineKeepsShortClosedPhaseAndCancellationAndDoubleBlink() {
        val start = BlinkController.update(BlinkInfo(nextAtMs = 1000), 1000, 5000, 140)
        assertEquals(340L, start.durationMs)
        assertEquals(1.0, BlinkController.opennessAt(start, 1000))
        assertTrue(BlinkController.opennessAt(start, 1065) in .49.. .51)
        assertEquals(0.0, BlinkController.opennessAt(start, 1130))
        assertEquals(0.0, BlinkController.opennessAt(start, 1179))
        assertTrue(BlinkController.opennessAt(start, 1260) in .49.. .51)
        assertEquals(1.0, BlinkController.opennessAt(start, 1340))
        val cancelled = BlinkController.update(start, 1150, null, 140)
        assertNull(cancelled.startedAtMs)
        assertEquals(1.0, BlinkController.opennessAt(cancelled, 1160))
        val double = (0L..100L).map { sequence ->
            BlinkController.update(start.copy(sequence = sequence), 1340, 5000, 140)
        }.first { it.doublePending }
        assertEquals(1500L, double.nextAtMs)
        val second = BlinkController.update(double, 1500, 5000, 140)
        assertNotNull(second.startedAtMs)
        assertFalse(BlinkController.update(second, 1840, 5000, 140).doublePending)
    }
    @Test fun symbolHasFiniteFadeAndNeverPersistsAsStateLabel() {
        val s = SymbolExpression(SymbolType.QUESTION, .7, 1600, startedAtMs = 1000)
        assertEquals(0.0, SymbolExpressionController.alpha(s, 900))
        assertEquals(0.0, SymbolExpressionController.alpha(s, 1000))
        assertEquals(.7, SymbolExpressionController.alpha(s, 1500))
        assertEquals(0.0, SymbolExpressionController.alpha(s, 2600))
    }
    @Test fun spokenClarificationNeverClaimsDiscovery() {
        val living = LivingInfo(lastResultFeedbackAtMs = 1000)
        val speech = WorldState(task = TaskInfo(lastAction = "speak", lastActionResult = ActionResult.SUCCESS), living = living)
        assertNotEquals(FaceExpression.DISCOVERY, FaceEngine.update(speech, living, 1200).expression)
        val clarification = speech.copy(task = speech.task.copy(clarificationNeeded = true))
        assertEquals(FaceExpression.CONFUSED, FaceEngine.update(clarification, living, 1200).expression)
        assertEquals(FaceExpression.CONFUSED, FaceEngine.update(speech.copy(brain = BrainInfo(status = BrainStatus.UNAVAILABLE)), living, 1200).expression)
    }
}
