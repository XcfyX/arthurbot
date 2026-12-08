package dev.mibot.runtime.ui

import kotlin.math.hypot

internal object V1VisionPanelPolicy {
    const val BODY_LENGTH_CM = 20.0
    const val BODY_WIDTH_CM = 15.0
    const val BODY_LENGTH_CM_TEXT = "20.0"
    const val BODY_WIDTH_CM_TEXT = "15.0"
    const val MIN_FORWARD_CM = 20.0
    const val MAX_FORWARD_CM = 180.0
    const val MAX_ABS_LEFT_CM = 80.0
    const val FLOOR_FRESH_MS = 2_200L
    const val USB_TELEMETRY_FRESH_MS = 2_000L

    sealed interface TargetDistanceResult {
        data class Valid(val forwardCm: Double, val leftCm: Double) : TargetDistanceResult
        data class Invalid(val reason: String) : TargetDistanceResult
    }

    data class WifiLinkSnapshot(
        val connected: Boolean,
        val armed: Boolean,
        val fault: Boolean,
        val estopLatched: Boolean,
        val receivedAtMs: Long,
    )

    data class BleLinkSnapshot(
        val connected: Boolean,
        val armed: Boolean?,
        val fault: Boolean,
        val estopLatched: Boolean,
        val freshFlag: Boolean,
        val receivedAtMs: Long,
    )

    data class UsbLinkSnapshot(
        val connected: Boolean,
        val enabled: Boolean,
        val fault: Boolean,
        val receivedAtMs: Long,
    )

    data class ResolvedLinkStatus(
        val connected: Boolean,
        val fault: Boolean,
        val estopLatched: Boolean,
        val telemetryFresh: Boolean,
        val linkLabel: String,
        val armLabel: String,
    )

    data class AutonomyGateInput(
        val experimentEnabled: Boolean,
        val navigatorActive: Boolean,
        val calibrationVerified: Boolean,
        val emergencyState: Boolean,
        val motionStopLatch: Boolean,
        val link: ResolvedLinkStatus,
        val depthFresh: Boolean,
        val floorFresh: Boolean,
        val targetValid: Boolean,
    )

    data class AutonomyGateVerdict(
        val canStartAutonomy: Boolean,
        val blockers: List<String>,
        val linkLabel: String,
        val armLabel: String,
    ) {
        val statusSummary: String
            get() = buildString {
                append("门控：")
                if (canStartAutonomy) {
                    append("就绪")
                } else {
                    append("已锁定（").append(blockers.joinToString(" / ")).append("）")
                }
                append(" · 链路：").append(linkLabel)
                append(" · ARM：").append(armLabel)
            }
    }

    fun effectiveNow(pollNowMs: Long, currentNowMs: Long): Long = maxOf(pollNowMs, currentNowMs)

    fun isFrameFresh(capturedAtMs: Long?, nowMs: Long, maxAgeMs: Long): Boolean {
        if (capturedAtMs == null || capturedAtMs <= 0L || maxAgeMs < 0L) return false
        val age = nowMs - capturedAtMs
        return age in 0L..maxAgeMs
    }

    fun parseTargetDistance(forwardRaw: String, leftRaw: String): TargetDistanceResult {
        val forward = forwardRaw.trim().toDoubleOrNull()
        if (forward == null || !forward.isFinite()) {
            return TargetDistanceResult.Invalid("前进距离无效：请输入 20–180 cm 内的有限数字")
        }
        if (forward !in MIN_FORWARD_CM..MAX_FORWARD_CM) {
            return TargetDistanceResult.Invalid("前进距离超界：允许范围 20–180 cm")
        }
        val left = leftRaw.trim().toDoubleOrNull()
        if (left == null || !left.isFinite()) {
            return TargetDistanceResult.Invalid("左侧偏移无效：请输入 -80 至 80 cm 内的有限数字")
        }
        if (left !in -MAX_ABS_LEFT_CM..MAX_ABS_LEFT_CM) {
            return TargetDistanceResult.Invalid("左侧偏移超界：允许范围 -80 至 80 cm")
        }
        return TargetDistanceResult.Valid(forwardCm = forward, leftCm = left)
    }

    fun fixedChassisRadiusM(): Double =
        hypot(BODY_LENGTH_CM / 200.0, BODY_WIDTH_CM / 200.0) + 0.02

    fun resolveLinkStatus(
        mode: String,
        activeLink: String,
        wifi: WifiLinkSnapshot,
        ble: BleLinkSnapshot,
        usb: UsbLinkSnapshot,
        nowMs: Long,
        telemetryMaxAgeMs: Long,
        usbMaxAgeMs: Long = USB_TELEMETRY_FRESH_MS,
    ): ResolvedLinkStatus {
        val anyLatched = (wifi.connected && wifi.estopLatched) || (ble.connected && ble.estopLatched)
        val selected = when {
            mode.equals("USB_ONLY", ignoreCase = true) -> "USB"
            activeLink.equals("WIFI", ignoreCase = true) -> "WIFI"
            activeLink.equals("BLE", ignoreCase = true) -> "BLE"
            activeLink.equals("USB", ignoreCase = true) -> "USB"
            wifi.connected -> "WIFI"
            ble.connected -> "BLE"
            usb.connected -> "USB"
            else -> "NONE"
        }
        return when (selected) {
            "WIFI" -> ResolvedLinkStatus(
                connected = wifi.connected,
                fault = wifi.fault,
                estopLatched = anyLatched || wifi.estopLatched,
                telemetryFresh = wifi.connected && isFrameFresh(wifi.receivedAtMs, nowMs, telemetryMaxAgeMs),
                linkLabel = if (wifi.connected) "Wi-Fi" else "Wi-Fi（未连接）",
                armLabel = when {
                    !wifi.connected -> "未知（未连接）"
                    wifi.armed -> "已 ARM"
                    else -> "未 ARM（启动时授权）"
                },
            )
            "BLE" -> ResolvedLinkStatus(
                connected = ble.connected,
                fault = ble.fault,
                estopLatched = anyLatched || ble.estopLatched,
                telemetryFresh = ble.connected && ble.freshFlag &&
                    isFrameFresh(ble.receivedAtMs, nowMs, telemetryMaxAgeMs),
                linkLabel = if (ble.connected) "BLE" else "BLE（未连接）",
                armLabel = when {
                    !ble.connected -> "未知（未连接）"
                    ble.armed == true -> "已 ARM"
                    ble.armed == false -> "未 ARM（启动时授权）"
                    else -> "未知"
                },
            )
            "USB" -> ResolvedLinkStatus(
                connected = usb.connected && usb.enabled,
                fault = usb.fault,
                estopLatched = anyLatched,
                telemetryFresh = usb.connected && usb.enabled &&
                    isFrameFresh(usb.receivedAtMs, nowMs, usbMaxAgeMs),
                linkLabel = when {
                    usb.connected && usb.enabled -> "USB"
                    usb.connected -> "USB（未使能）"
                    else -> "USB（未连接）"
                },
                armLabel = if (usb.connected && usb.enabled) "USB 已使能（启动时授权）" else "未知（未就绪）",
            )
            else -> ResolvedLinkStatus(
                connected = false,
                fault = false,
                estopLatched = anyLatched,
                telemetryFresh = false,
                linkLabel = "未连接",
                armLabel = "未知（未连接）",
            )
        }
    }

    fun evaluateAutonomyGate(input: AutonomyGateInput): AutonomyGateVerdict {
        val blockers = buildList {
            if (input.emergencyState || input.motionStopLatch || input.link.estopLatched) {
                add("急停锁存未复位")
            }
            if (!input.link.connected) {
                add("ESP 链路未连接")
            } else {
                if (input.link.fault) add("ESP 链路故障")
                if (!input.link.telemetryFresh) add("ESP 遥测过期")
            }
            if (!input.depthFresh) add("深度帧过期或不可用")
            if (!input.floorFresh) add("地面证据过期")
            if (!input.calibrationVerified) add("相机标定未核对")
            if (!input.experimentEnabled) add("实验运动开关未开启")
            if (!input.targetValid) add("目标距离输入无效")
            if (input.navigatorActive) add("导航进行中")
        }
        return AutonomyGateVerdict(
            canStartAutonomy = blockers.isEmpty(),
            blockers = blockers,
            linkLabel = input.link.linkLabel,
            armLabel = input.link.armLabel,
        )
    }

    fun onPanelDispose(
        navigationActive: Boolean,
        stopNavigation: () -> Unit,
        disableDepth: () -> Unit,
    ) {
        try {
            if (navigationActive) stopNavigation()
        } finally {
            disableDepth()
        }
    }

    fun onExperimentDisabled(
        stopVisionMotion: () -> Unit,
        stopAll: () -> Unit,
    ) {
        try {
            stopVisionMotion()
        } finally {
            stopAll()
        }
    }
}
