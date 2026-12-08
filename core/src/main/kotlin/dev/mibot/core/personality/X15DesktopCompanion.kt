package dev.mibot.core.personality

/**
 * X15 电脑状态快照（从局域网 18737 只读接口解析）。
 */
data class X15StatusSnapshot(
    val online: Boolean,
    val cpuTempC: Double? = null,
    val gpuTempC: Double? = null,
    val cpuLoadPercent: Double? = null,
    val idleMinutes: Int = 0,
    val nowMs: Long,
)

sealed interface DesktopCompanionEvent {
    /** 电脑高负载任务刚跑完（编译/训练/渲染完成） */
    data class HeavyTaskCompleted(val summary: String) : DesktopCompanionEvent
    /** 主人连续坐在电脑前过久，提醒起身喝水 */
    data class LongSittingReminder(val activeMinutes: Int) : DesktopCompanionEvent
    /** 电脑长时间空闲亮着但宿舍没人，微信提醒 */
    data class UnattendedPcAlert(val idleMinutes: Int) : DesktopCompanionEvent
}

/**
 * X15 电脑 ↔ 阿瑟双向桌面联动状态机：
 * 1. 检测电脑高负载（CPU>=70% 或温度>=78℃）回落到轻负载（<25%），提醒主人“任务跑完啦”；
 * 2. 检测主人在座位连续活跃 >= 90 分钟，触发伸懒腰+喝水小剧场提醒；
 * 3. 检测电脑在线但无人且空闲 >= 60 分钟，微信提醒主人电脑还开着。
 */
class X15DesktopCompanion(
    private val sittingThresholdMin: Int = 90,
    private val unattendedIdleThresholdMin: Int = 60,
    private val eventCooldownMs: Long = 60L * 60_000L,
) {
    private var highLoadStartedAtMs: Long = 0L
    private var continuousActiveStartedAtMs: Long = 0L
    private var lastSittingAlertAtMs: Long = 0L
    private var lastUnattendedAlertAtMs: Long = 0L
    private var lastHeavyTaskAlertAtMs: Long = 0L

    @Synchronized
    fun onSnapshot(snap: X15StatusSnapshot, personVisible: Boolean): List<DesktopCompanionEvent> {
        if (!snap.online) {
            highLoadStartedAtMs = 0L
            continuousActiveStartedAtMs = 0L
            return emptyList()
        }
        val events = mutableListOf<DesktopCompanionEvent>()
        val isHighLoad = (snap.cpuLoadPercent ?: 0.0) >= 70.0 || (snap.cpuTempC ?: 0.0) >= 78.0 || (snap.gpuTempC ?: 0.0) >= 76.0
        val isLightLoad = (snap.cpuLoadPercent ?: 0.0) <= 25.0 && (snap.cpuTempC ?: 50.0) < 68.0

        // 1. 高负载任务完成检测（持续 >= 2 分钟高负载后回落）
        if (isHighLoad) {
            if (highLoadStartedAtMs == 0L) highLoadStartedAtMs = snap.nowMs
        } else if (isLightLoad && highLoadStartedAtMs > 0L) {
            val highDurationMs = snap.nowMs - highLoadStartedAtMs
            highLoadStartedAtMs = 0L
            if (highDurationMs >= 120_000L && (lastHeavyTaskAlertAtMs == 0L || snap.nowMs - lastHeavyTaskAlertAtMs >= 10L * 60_000L)) {
                lastHeavyTaskAlertAtMs = snap.nowMs
                val mins = (highDurationMs / 60_000L).coerceAtLeast(1L)
                events += DesktopCompanionEvent.HeavyTaskCompleted("X15 刚跑完约 ${mins} 分钟的高负载任务，温度已回落！")
            }
        }

        // 2. 久坐提醒（电脑活跃且人在视野中）
        if (personVisible && snap.idleMinutes <= 3) {
            if (continuousActiveStartedAtMs == 0L) continuousActiveStartedAtMs = snap.nowMs
            val activeMin = ((snap.nowMs - continuousActiveStartedAtMs) / 60_000L).toInt()
            if (activeMin >= sittingThresholdMin && (lastSittingAlertAtMs == 0L || snap.nowMs - lastSittingAlertAtMs >= eventCooldownMs)) {
                lastSittingAlertAtMs = snap.nowMs
                events += DesktopCompanionEvent.LongSittingReminder(activeMin)
            }
        } else if (!personVisible && snap.idleMinutes >= 10) {
            continuousActiveStartedAtMs = 0L
        }

        // 3. 离座忘关电脑提醒
        if (!personVisible && snap.idleMinutes >= unattendedIdleThresholdMin &&
            (lastUnattendedAlertAtMs == 0L || snap.nowMs - lastUnattendedAlertAtMs >= eventCooldownMs * 2)
        ) {
            lastUnattendedAlertAtMs = snap.nowMs
            events += DesktopCompanionEvent.UnattendedPcAlert(snap.idleMinutes)
        }

        return events
    }
}
