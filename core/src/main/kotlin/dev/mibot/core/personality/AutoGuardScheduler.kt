package dev.mibot.core.personality

sealed interface AutoGuardAction {
    data object AutoArmSentry : AutoGuardAction
    data class RunScheduledLightPatrol(val slotKey: String) : AutoGuardAction
}

/**
 * 离宿自动布防 + 白天定时轻巡检调度器：
 * - 连续 45 分钟未见到人且电脑空闲/离线时，自动判断主人出门并静默开启看门哨兵；
 * - 每天固定白天时段（默认 10 点、16 点）各自动触发一次轻巡检（有异常或新发现才发微信，绝不刷屏）。
 */
class AutoGuardScheduler(
    private val awayAutoArmMs: Long = 45L * 60_000L,
    private val patrolHours: Set<Int> = setOf(10, 16),
) {
    private var lastPersonSeenAtMs: Long = 0L
    private var autoArmedByAbsence: Boolean = false
    private val completedPatrolSlots = LinkedHashSet<String>()

    @Synchronized
    fun onTick(
        nowMs: Long,
        dateStr: String,
        hourOfDay: Int,
        personVisible: Boolean,
        pcOfflineOrIdle: Boolean,
        sentryAlreadyEnabled: Boolean,
        quietModeActive: Boolean,
    ): List<AutoGuardAction> {
        val actions = mutableListOf<AutoGuardAction>()
        if (personVisible) {
            lastPersonSeenAtMs = nowMs
            autoArmedByAbsence = false
        } else if (lastPersonSeenAtMs == 0L) {
            lastPersonSeenAtMs = nowMs
        }

        // 1. 离宿自动布防
        if (!personVisible && !sentryAlreadyEnabled && !autoArmedByAbsence && !quietModeActive &&
            pcOfflineOrIdle && lastPersonSeenAtMs > 0L && nowMs - lastPersonSeenAtMs >= awayAutoArmMs
        ) {
            autoArmedByAbsence = true
            actions += AutoGuardAction.AutoArmSentry
        }

        // 2. 白天固定时段轻巡检（每日期每小时最多 1 次）
        if (!quietModeActive && hourOfDay in patrolHours && dateStr.isNotBlank()) {
            val slotKey = "$dateStr#$hourOfDay"
            if (slotKey !in completedPatrolSlots) {
                completedPatrolSlots += slotKey
                while (completedPatrolSlots.size > 14) {
                    val first = completedPatrolSlots.first()
                    completedPatrolSlots.remove(first)
                }
                actions += AutoGuardAction.RunScheduledLightPatrol(slotKey)
            }
        }

        return actions
    }

    @Synchronized
    fun noteOwnerReturned(nowMs: Long) {
        lastPersonSeenAtMs = nowMs
        autoArmedByAbsence = false
    }
}
