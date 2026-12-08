package dev.mibot.core.memory

import dev.mibot.core.events.EventJournal
import dev.mibot.core.skills.*
import dev.mibot.core.state.*

interface MemoryStore { fun recent(limit: Int = 12): List<String> }
class ShortTermMemory(private val journal: EventJournal) : MemoryStore {
    private var replay: List<Skill> = emptyList()
    private var target: DetectedObject? = null
    private val relevant = setOf("UserInputReceived", "RobotResponse", "SkillCompleted", "SkillFailed", "SkillCancelled", "PlanBlocked", "ObstacleDetected", "BodyDisconnected", "BatteryLow")
    override fun recent(limit: Int): List<String> = journal.events.value.filter {
        it.event in relevant || (it.event != "PerceptionFrame" && it.module in setOf("attention", "living", "perception", "navigation"))
    }.takeLast(limit.coerceIn(0, 30)).map {
        "${it.timestampMs} ${it.module}: ${it.event} ${it.result.orEmpty()} ${it.state.orEmpty()} ${it.error.orEmpty()}".take(250)
    }
    @Synchronized fun remember(world: WorldState) {
        if (world.perception.cameraHealthy == true && world.perception.personVisible == true)
            target = world.perception.primaryPerson
        else if (world.living.attention.type == AttentionType.OBJECT)
            // Tracking ids live on the living axis; perception.objects is the detector's raw
            // output and is no longer rewritten with the reducer's tracked copies.
            target = world.living.trackedObjects.firstOrNull { it.id == world.living.attention.targetId }
                ?: world.perception.objects?.singleOrNull { it.id == world.living.attention.targetId }
    }
    @Synchronized fun completeTask(actions: List<Skill>, success: Boolean) {
        replay = if (success) actions.filter { it !is Skill.Speak && it != Skill.ReportRecent && it != Skill.Stop }.take(8) else emptyList()
    }
    @Synchronized fun cancelTask() { replay = emptyList() }
    /** References resolve deterministically; remembered screen direction is never a physical location. */
    @Synchronized fun resolve(input: String, world: WorldState, now: Long): List<Skill>? {
        val text = input.filterNot { it.isWhitespace() }.trim { it in "。，！？!?.,;:、；：…" }
        return when (text) {
            "再来一次", "继续" -> replay.takeIf { it.isNotEmpty() }
                ?: listOf(Skill.Speak("没有可安全继续的已完成任务。已取消或失败的动作不会自动重放，请重新明确指令。"))
            "再看看" -> listOf(Skill.Inspect)
            "刚才那个", "它去哪了" -> {
                val remembered = target
                val age = remembered?.lastSeenAtMs?.let { now - it }
                val objects = world.perception.objects.orEmpty()
                val matches = objects.filter { it.className == remembered?.className }
                when {
                    remembered == null || age == null || age !in 0..20_000 -> listOf(Skill.Speak("先前目标已过期或未知，请指出你说的是哪个目标。"))
                    // Freshness gates any claim about the current scene: with an unhealthy camera or a stale frame the
                    // detection list cannot be trusted, so ambiguity must not be asserted from it.
                    world.perception.cameraHealthy != true || world.perception.lastFrameAtMs?.let { now - it in 0..2200 } != true -> listOf(Skill.Speak("相机观察目前不可用，无法确定目标现在在哪里。"))
                    matches.size > 1 -> listOf(Skill.Speak("画面里有多个相同类别的目标，请明确你指的是哪个。"))
                    matches.size == 1 -> listOf(Skill.Inspect)
                    else -> listOf(Skill.Speak("先前目标最后出现在画面${when (remembered.position) { Direction.LEFT -> "左侧"; Direction.CENTER -> "中间"; Direction.RIGHT -> "右侧" }}，现在已不在当前检测结果中；它的真实位置未知。"))
                }
            }
            else -> null
        }
    }
}
