package dev.mibot.runtime.ui

import dev.mibot.core.expression.Activity
import dev.mibot.core.expression.CurrentGoal
import dev.mibot.core.expression.ExpressionOutput
import dev.mibot.core.expression.ExpressionSystem
import dev.mibot.core.expression.GoalIcon
import dev.mibot.core.expression.Mood
import dev.mibot.core.state.BodyState
import dev.mibot.core.state.InteractionState
import dev.mibot.core.state.SystemState
import dev.mibot.core.state.WorldState
import dev.mibot.runtime.navigation.NavStatus

/**
 * 表情主屏的数据映射：从 [WorldState]（本地 Runtime）与 NAV-HTTP/1 的 `nav.status`
 * 提炼出「心情 / 状态 / 当前目标」三行，再交给 core 的 [ExpressionSystem] 产出表情参数。
 *
 * **纯函数、无副作用、不驱动设备**：这里只决定「显示什么字样、表情查表落哪个格」，表情本体
 * 仍由 `MiBotFaceV2` 渲染；心情不会写回 Runtime，也不会改变任何运动/安全链路。
 */
data class MoodSummary(
    val mood: Mood,
    val activity: Activity,
    val goal: CurrentGoal,
    val expression: ExpressionOutput,
    val moodLabel: String,
    val stateLabel: String,
    val goalLabel: String,
    val lowBattery: Boolean,
)

/** 导航相位的中文标签；未知一律“未知”，不补默认值。 */
object NavStatusLabels {
    fun label(status: NavStatus): String = when (status) {
        NavStatus.IDLE -> "空闲"
        NavStatus.MAPPING -> "建图中"
        NavStatus.NAVIGATING -> "导航中"
        NavStatus.BLOCKED -> "受阻"
        NavStatus.REPLANNING -> "重规划"
        NavStatus.STUCK -> "卡住"
        NavStatus.UNKNOWN -> "未知"
    }
}

object MoodLabels {
    fun label(mood: Mood): String = when (mood) {
        Mood.CALM -> "平静"
        Mood.HAPPY -> "开心"
        Mood.CURIOUS -> "好奇"
        Mood.FOCUSED -> "专注"
        Mood.ALERT -> "警觉"
        Mood.CONFUSED -> "困惑"
        Mood.TIRED -> "疲惫"
    }
}

object ActivityLabels {
    fun label(activity: Activity): String = when (activity) {
        Activity.IDLE -> "待机"
        Activity.LISTENING -> "聆听"
        Activity.THINKING -> "思考"
        Activity.SPEAKING -> "说话"
        Activity.EXPLORING -> "探索"
        Activity.NAVIGATING -> "导航"
        Activity.TRACKING -> "跟随"
        Activity.AVOIDING -> "避让"
        Activity.LOW_BATTERY -> "低电量"
    }
}

/** 把坐标格式化成人话的最小载体：只含两个数，避免把导航模型拖进 UI 单测。 */
data class WorldPointText(val x: Double, val y: Double)

object MoodMapper {
    /** 低电阈值直接复用 `ExpressionSystem` 的常量，不另立一套。 */
    const val LOW_BATTERY_PCT = ExpressionSystem.LOW_BATTERY_PCT

    /**
     * 心情轴。优先级：故障/急停 → 低电 → 动作受阻 → 交互（聆听/思考/说话）→ 看到人 → 平静。
     * 电量未知（null）不触发低电规则，交给 [ExpressionSystem] 的 null 语义处理。
     */
    fun moodOf(world: WorldState): Mood = when {
        world.system.runtimeState in setOf(SystemState.FAULT, SystemState.EMERGENCY) -> Mood.ALERT
        (world.phone.batteryPercent ?: 100) < LOW_BATTERY_PCT -> Mood.TIRED
        world.task.lastActionResult == dev.mibot.core.state.ActionResult.BLOCKED -> Mood.CONFUSED
        world.interaction.interactionState == InteractionState.LISTENING -> Mood.CURIOUS
        world.interaction.interactionState == InteractionState.THINKING -> Mood.FOCUSED
        world.interaction.interactionState == InteractionState.SPEAKING -> Mood.HAPPY
        world.living.trackedPerson != null -> Mood.HAPPY
        else -> Mood.CALM
    }

    /**
     * 活动轴。`navStatus` 来自 NAV-HTTP/1 的只读快照（可为 null＝未连接或该固件不服务）。
     * 故障/急停优先于任何接口状态：接口再怎么报 MAPPING，急停就是避让。
     */
    fun activityOf(world: WorldState, navStatus: NavStatus? = null): Activity = when {
        world.system.runtimeState in setOf(SystemState.FAULT, SystemState.EMERGENCY) -> Activity.AVOIDING
        (world.phone.batteryPercent ?: 100) < LOW_BATTERY_PCT -> Activity.LOW_BATTERY
        world.interaction.interactionState == InteractionState.LISTENING -> Activity.LISTENING
        world.interaction.interactionState == InteractionState.THINKING -> Activity.THINKING
        world.interaction.interactionState == InteractionState.SPEAKING -> Activity.SPEAKING
        world.perception.forwardClearance?.refusal != null -> Activity.AVOIDING
        navStatus == NavStatus.MAPPING -> Activity.EXPLORING
        navStatus == NavStatus.NAVIGATING || navStatus == NavStatus.REPLANNING -> Activity.NAVIGATING
        navStatus == NavStatus.BLOCKED || navStatus == NavStatus.STUCK -> Activity.AVOIDING
        world.living.trackedPerson != null -> Activity.TRACKING
        world.body.motionState != BodyState.STOPPED -> Activity.NAVIGATING
        else -> Activity.IDLE
    }

    /**
     * 当前目标。按可信度取其一：
     * 1. Runtime 已受理的有限目标文本（`task.currentTask`）；
     * 2. NAV-HTTP/1 给的目标坐标（只显示文字，不回写 Runtime，也不当成驾驶许可）；
     * 3. 都没有 → 空目标 + IDLE 图标，不编造“正在探索”。
     */
    fun goalOf(world: WorldState, navGoal: WorldPointText? = null): CurrentGoal {
        val task = world.task.currentTask?.trim()?.takeIf { it.isNotBlank() }
        if (task != null) return CurrentGoal(task.take(ExpressionSystem.MAX_GOAL_TEXT_CHARS), GoalIcon.SEARCH)
        if (navGoal != null) {
            val text = "去往 (%.2f, %.2f)".format(navGoal.x, navGoal.y)
            return CurrentGoal(text.take(ExpressionSystem.MAX_GOAL_TEXT_CHARS), GoalIcon.SEARCH)
        }
        return CurrentGoal("", GoalIcon.IDLE)
    }

    /**
     * 汇总：心情 × 活动 × 目标 → [ExpressionOutput] + 三行中文文案。
     *
     * 电量只以 nullable 交给 [ExpressionSystem] 统一裁决低电规则，这里不再算第二套阈值。
     */
    fun summarize(
        world: WorldState,
        navStatus: NavStatus? = null,
        navGoal: WorldPointText? = null,
        navStateLabel: String? = null,
    ): MoodSummary {
        val mood = moodOf(world)
        val activity = activityOf(world, navStatus)
        val goal = goalOf(world, navGoal)
        val battery = world.phone.batteryPercent?.takeIf { it in 0..100 }
        val out = ExpressionSystem.resolve(mood, activity, goal, battery)
        val lowBattery = battery != null && battery < LOW_BATTERY_PCT
        val bodyLabel = when (world.body.motionState) {
            BodyState.STOPPED -> "停止"
            BodyState.ROTATING -> "旋转"
            BodyState.MOVING -> "前进"
            BodyState.TRACKING -> "跟随"
            BodyState.DOCKING -> "回充"
        }
        val stateText = buildString {
            append(ActivityLabels.label(activity))
            if (navStateLabel != null) { append(" · "); append(navStateLabel) }
            append(" · 底盘"); append(bodyLabel)
        }
        return MoodSummary(
            mood = mood,
            activity = activity,
            goal = goal,
            expression = out,
            moodLabel = MoodLabels.label(mood),
            stateLabel = stateText,
            goalLabel = if (out.goalText.isBlank()) "无进行中的目标" else out.goalText,
            lowBattery = lowBattery,
        )
    }
}
