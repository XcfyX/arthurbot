package dev.mibot.core.personality

/**
 * 硬件健康探针快照（由 Runtime 层定期采集喂给 [HardwareHealthWatchdog]）。
 */
data class HealthProbeSnapshot(
    val espConnected: Boolean,
    val lastEspTelemetryAgeMs: Long,
    val lastLidarFrameAgeMs: Long,
    val phoneBatteryTempC: Double? = null,
    val phoneBatteryPercent: Int? = null,
    val nowMs: Long,
)

enum class HardwareIssueKind(val title: String) {
    BLE_ESP_DISCONNECTED("底盘 ESP32 断连"),
    LIDAR_FRAME_STALL("激光雷达掉帧"),
    BATTERY_OVERHEAT("米 9 电池温度过高"),
}

sealed interface WatchdogAction {
    data class AttemptSilentRecovery(val issue: HardwareIssueKind, val attempt: Int) : WatchdogAction
    data class SendWechatAlert(val issue: HardwareIssueKind, val message: String) : WatchdogAction
}

/**
 * 硬件健康守护（Watchdog）+ 自愈告警策略机：
 * - BLE/ESP32 断连或激光雷达掉帧时，先触发静默自动重连/复位（最多 2 次）；
 * - 连续自愈失败或米 9 电池过温（>= 43℃）时，触发精简微信诊断告警（每类问题 30 分钟冷却防刷屏）。
 */
class HardwareHealthWatchdog(
    private val recoveryAttemptsBeforeAlert: Int = 2,
    private val alertCooldownMs: Long = 30L * 60_000L,
    private val overheatThresholdC: Double = 43.0,
    private val telemetryStaleMs: Long = 25_000L,
    private val lidarStaleMs: Long = 20_000L,
) {
    private val consecutiveFaults = mutableMapOf<HardwareIssueKind, Int>()
    private val lastAlertAtMs = mutableMapOf<HardwareIssueKind, Long>()

    @Synchronized
    fun evaluate(probe: HealthProbeSnapshot): List<WatchdogAction> {
        val actions = mutableListOf<WatchdogAction>()

        // 1. BLE / ESP32 链路检查
        val espFault = !probe.espConnected || probe.lastEspTelemetryAgeMs > telemetryStaleMs
        handleIssue(
            issue = HardwareIssueKind.BLE_ESP_DISCONNECTED,
            faulty = espFault,
            nowMs = probe.nowMs,
            alertMessage = "⚠️ 阿瑟自检告警：ESP32 底盘已失联（上次心跳 ${probe.lastEspTelemetryAgeMs / 1000}s 前），静默重连未恢复，有空帮我看一眼电源或蓝牙。",
            allowSilentRecovery = true,
            out = actions,
        )

        // 2. 激光雷达帧率检查（仅在 ESP 在线时判断，避免重复报同一个根因）
        val lidarFault = !espFault && probe.lastLidarFrameAgeMs > lidarStaleMs
        handleIssue(
            issue = HardwareIssueKind.LIDAR_FRAME_STALL,
            faulty = lidarFault,
            nowMs = probe.nowMs,
            alertMessage = "⚠️ 阿瑟自检告警：FM1828 激光雷达连续 ${probe.lastLidarFrameAgeMs / 1000}s 未收到新扫描帧，静默重启未恢复，已自动暂停自主移动。",
            allowSilentRecovery = true,
            out = actions,
        )

        // 3. 米 9 电池温度检查（过温直接告警）
        val temp = probe.phoneBatteryTempC
        val overheat = temp != null && temp.isFinite() && temp >= overheatThresholdC
        handleIssue(
            issue = HardwareIssueKind.BATTERY_OVERHEAT,
            faulty = overheat,
            nowMs = probe.nowMs,
            alertMessage = "🌡️ 阿瑟过温告警：米 9 电池温度已达 ${"%.1f".format(temp ?: 0.0)}℃（电量 ${probe.phoneBatteryPercent ?: -1}%），我已自动降低活跃度先歇会儿。",
            allowSilentRecovery = false,
            out = actions,
        )

        return actions
    }

    private fun handleIssue(
        issue: HardwareIssueKind,
        faulty: Boolean,
        nowMs: Long,
        alertMessage: String,
        allowSilentRecovery: Boolean,
        out: MutableList<WatchdogAction>,
    ) {
        if (!faulty) {
            consecutiveFaults[issue] = 0
            return
        }
        val count = (consecutiveFaults[issue] ?: 0) + 1
        consecutiveFaults[issue] = count
        if (allowSilentRecovery && count <= recoveryAttemptsBeforeAlert) {
            out += WatchdogAction.AttemptSilentRecovery(issue, count)
            return
        }
        val lastAlert = lastAlertAtMs[issue] ?: 0L
        if (lastAlert == 0L || nowMs - lastAlert >= alertCooldownMs) {
            lastAlertAtMs[issue] = nowMs
            out += WatchdogAction.SendWechatAlert(issue, alertMessage)
        }
    }
}
