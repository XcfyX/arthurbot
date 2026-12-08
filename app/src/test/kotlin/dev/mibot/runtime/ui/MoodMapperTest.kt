package dev.mibot.runtime.ui

import dev.mibot.core.expression.Activity
import dev.mibot.core.expression.Mood
import dev.mibot.core.state.ActionResult
import dev.mibot.core.state.BodyInfo
import dev.mibot.core.state.BodyState
import dev.mibot.core.state.InteractionInfo
import dev.mibot.core.state.InteractionState
import dev.mibot.core.state.LivingInfo
import dev.mibot.core.state.PerceptionInfo
import dev.mibot.core.state.PhoneInfo
import dev.mibot.core.state.SystemInfo
import dev.mibot.core.state.SystemState
import dev.mibot.core.state.TaskInfo
import dev.mibot.core.state.WorldState
import dev.mibot.runtime.navigation.NavStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 表情主屏映射的纯 JVM 复核：心情/活动/目标的取用优先级、低电强制、急停优先，
 * 以及“未知不补 0”。
 */
class MoodMapperTest {

    private fun world(
        system: SystemState = SystemState.READY,
        battery: Int? = 80,
        interaction: InteractionState = InteractionState.IDLE,
        body: BodyState = BodyState.STOPPED,
        task: String? = null,
        actionResult: ActionResult? = null,
        trackedPerson: Boolean = false,
    ) = WorldState(
        system = SystemInfo(runtimeState = system),
        phone = PhoneInfo(batteryPercent = battery),
        interaction = InteractionInfo(interactionState = interaction),
        body = BodyInfo(motionState = body),
        task = TaskInfo(currentTask = task, lastActionResult = actionResult),
        living = LivingInfo(trackedPerson = if (trackedPerson) {
            dev.mibot.core.state.DetectedObject("person", 0.9,
                dev.mibot.core.state.BoundingBox(0.3, 0.3, 0.6, 0.8))
        } else null),
        perception = PerceptionInfo(),
    )

    @Test fun `calm idle is the resting default`() {
        val summary = MoodMapper.summarize(world())
        assertEquals(Mood.CALM, summary.mood)
        assertEquals(Activity.IDLE, summary.activity)
        assertEquals("平静", summary.moodLabel)
        assertEquals("无进行中的目标", summary.goalLabel)
    }

    @Test fun `listening and thinking pick the interaction activity over body state`() {
        assertEquals(Activity.LISTENING, MoodMapper.activityOf(world(interaction = InteractionState.LISTENING)))
        assertEquals(Activity.THINKING, MoodMapper.activityOf(world(interaction = InteractionState.THINKING)))
    }

    @Test fun `a low battery forces the low battery activity and a tired mood`() {
        val summary = MoodMapper.summarize(world(battery = 12))
        assertEquals(Activity.LOW_BATTERY, summary.activity)
        assertEquals(Mood.TIRED, summary.mood)
        assertTrue(summary.lowBattery)
    }

    @Test fun `a null battery is unknown and does not trigger the low battery rule`() {
        val summary = MoodMapper.summarize(world(battery = null))
        assertFalse(summary.lowBattery)
        assertEquals(Activity.IDLE, summary.activity)
    }

    @Test fun `an emergency outranks every other source including nav status`() {
        val summary = MoodMapper.summarize(world(system = SystemState.EMERGENCY), navStatus = NavStatus.MAPPING)
        assertEquals(Activity.AVOIDING, summary.activity)
        assertEquals(Mood.ALERT, summary.mood)
    }

    @Test fun `nav states map to explore navigate and avoid`() {
        assertEquals(Activity.EXPLORING, MoodMapper.activityOf(world(), NavStatus.MAPPING))
        assertEquals(Activity.NAVIGATING, MoodMapper.activityOf(world(), NavStatus.NAVIGATING))
        assertEquals(Activity.AVOIDING, MoodMapper.activityOf(world(), NavStatus.BLOCKED))
    }

    @Test fun `a tracked person makes the mood happy and the activity tracking`() {
        val summary = MoodMapper.summarize(world(trackedPerson = true))
        assertEquals(Mood.HAPPY, summary.mood)
        assertEquals(Activity.TRACKING, summary.activity)
    }

    @Test fun `an accepted finite task becomes the goal text`() {
        val summary = MoodMapper.summarize(world(task = "前进 40 cm"))
        assertEquals("前进 40 cm", summary.goalLabel)
        assertEquals("前进 40 cm", summary.goal.text)
    }

    @Test fun `a nav goal becomes a readable goal only when no task is running`() {
        val summary = MoodMapper.summarize(world(), navGoal = WorldPointText(1.5, 2.25))
        assertTrue(summary.goalLabel.startsWith("去往 (1.50, 2.25"))
        val withTask = MoodMapper.summarize(world(task = "巡视宿舍"), navGoal = WorldPointText(1.5, 2.25))
        assertEquals("巡视宿舍", withTask.goalLabel)
    }

    @Test fun `an overlong goal text is clamped before the expression system sees it`() {
        val long = "很长的目标".repeat(20)
        val summary = MoodMapper.summarize(world(task = long))
        assertTrue(summary.goalLabel.length <= dev.mibot.core.expression.ExpressionSystem.MAX_GOAL_TEXT_CHARS)
        assertEquals(long.take(40), summary.goal.text)
        // 映射层已截断，表达系统收到合法文本，不会触发回落为空。
        assertFalse(summary.expression.usedFallback)
    }

    @Test fun `a blocked result shows confusion`() {
        val summary = MoodMapper.summarize(world(actionResult = ActionResult.BLOCKED))
        assertEquals(Mood.CONFUSED, summary.mood)
    }

    @Test fun `the state line always names the chassis state`() {
        val moving = MoodMapper.summarize(world(body = BodyState.MOVING), navStatus = NavStatus.NAVIGATING,
            navStateLabel = "导航中")
        assertTrue(moving.stateLabel.contains("前进"))
        assertTrue(moving.stateLabel.contains("导航中"))
    }
}
