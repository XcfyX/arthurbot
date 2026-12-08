package dev.mibot.runtime.ui.shell

import androidx.compose.runtime.Immutable
import dev.mibot.core.state.BodyState
import dev.mibot.core.state.SystemState
import dev.mibot.core.state.WorldState
import dev.mibot.runtime.RobotViewModel
import dev.mibot.runtime.esp.DegradedWheels
import dev.mibot.runtime.esp.UsbWheelModeSnapshot
import dev.mibot.runtime.esp.WheelModeLink
import dev.mibot.runtime.navigation.ExplorePhase
import dev.mibot.runtime.navigation.ExploreStatus
import dev.mibot.runtime.ui.design.LinkHealth
import dev.mibot.runtime.ui.design.LinkKind
import dev.mibot.runtime.ui.design.LinkStatusModel
import dev.mibot.runtime.ui.design.RecoveryItem
import dev.mibot.runtime.ui.design.RecoverySeverity
import dev.mibot.runtime.ui.design.SemanticTone
import dev.mibot.runtime.ui.design.TelemetryFreshness
import dev.mibot.runtime.ui.design.TopBarBatteryModel
import dev.mibot.runtime.ui.design.TopBarSystemBadge
import org.json.JSONObject
import kotlin.math.roundToInt

enum class ShellObservationSource(val label: String) {
    USB("USB 串口"),
    WIFI("ESP Wi-Fi"),
    BLE("ESP BLE"),
    NONE("无有效源"),
}

/** 遥测新鲜度判定：容忍周期时钟微滞后，超时或未收包一律判过期。 */
fun isShellTelemetryFresh(receivedAtMs: Long, nowMs: Long, maxAgeMs: Long): Boolean =
    receivedAtMs > 0L && nowMs - receivedAtMs in -1_000L..maxAgeMs

/** 按当前控制模式严格择源，防止 USB_ONLY / BLE_ONLY / WIFI_ONLY 串读他链数据。 */
fun selectShellObservationSource(
    mode: String,
    usbFresh: Boolean,
    wifiFresh: Boolean,
    bleFresh: Boolean,
): ShellObservationSource = when (mode) {
    "USB_ONLY" -> if (usbFresh) ShellObservationSource.USB else ShellObservationSource.NONE
    "BLE_ONLY" -> if (bleFresh) ShellObservationSource.BLE else ShellObservationSource.NONE
    "WIFI_ONLY" -> if (wifiFresh) ShellObservationSource.WIFI else ShellObservationSource.NONE
    else -> when {
        wifiFresh -> ShellObservationSource.WIFI
        bleFresh -> ShellObservationSource.BLE
        usbFresh -> ShellObservationSource.USB
        else -> ShellObservationSource.NONE
    }
}

fun JSONObject.shellNullableDouble(key: String): Double? =
    if (!has(key) || isNull(key)) null
    else optDouble(key, Double.NaN).takeIf { it.isFinite() }

@Immutable
data class ShellEstopState(
    val latched: Boolean,
    val reason: String,
)

fun resolveShellEstop(
    mode: String,
    wifiLatched: Boolean?,
    wifiReason: String,
    bleLatched: Boolean?,
    usbLatched: Boolean?,
    usbReason: String,
): ShellEstopState = when (mode) {
    "USB_ONLY" -> ShellEstopState(
        latched = usbLatched == true,
        reason = usbReason.takeUnless { it.isBlank() || it == "UNKNOWN" } ?: "ESTOP",
    )
    "BLE_ONLY" -> ShellEstopState(
        latched = bleLatched == true,
        reason = "ESTOP",
    )
    "WIFI_ONLY" -> ShellEstopState(
        latched = wifiLatched == true,
        reason = wifiReason.takeUnless { it.isBlank() || it == "UNKNOWN" } ?: "ESTOP",
    )
    else -> ShellEstopState(
        latched = wifiLatched == true || bleLatched == true || usbLatched == true,
        reason = wifiReason.takeUnless { it.isBlank() || it == "UNKNOWN" }
            ?: usbReason.takeUnless { it.isBlank() || it == "UNKNOWN" }
            ?: "ESTOP",
    )
}

@Immutable
data class StatusPopoverModel(
    val linkLines: List<Pair<String, String>>,
    val routeMode: String,
    val routeSelected: String,
    val routeActive: String,
    val espOwner: String,
    val handoff: String,
    val routeReason: String,
    val powerSourceLabel: String,
    val phoneSummary: String,
)

@Immutable
data class ShellStatusSnapshot(
    val links: List<LinkStatusModel>,
    val internetOnline: Boolean,
    val robotBattery: TopBarBatteryModel,
    val phoneBattery: TopBarBatteryModel,
    val systemBadge: TopBarSystemBadge,
    val estop: ShellEstopState,
    val recoveryItems: List<RecoveryItem>,
    val popover: StatusPopoverModel,
    val controlMode: String,
)

/**
 * 汇总 L1 顶栏、速览浮层与异常恢复条所需的全部实时快照。
 * 严格只读取 RobotViewModel 已真实暴露的后端状态面。
 */
internal fun buildShellStatusSnapshot(
    model: RobotViewModel,
    world: WorldState,
    explore: ExploreStatus,
    nowMs: Long,
    estopClearPending: Boolean,
    onClearEstop: () -> Unit,
    onReconnect: () -> Unit,
    onOpenConnection: () -> Unit,
    onOpenWheelMaintenance: () -> Unit,
    onClearWheelFault: () -> Unit = {},
): ShellStatusSnapshot {
    val wifi = model.esp.state.value
    val robot = model.esp.robotState.value
    val ble = model.espBle.state.value
    val bleRich = model.espBle.richData.value
    val usb = model.usbEsp.state.value
    val control = model.links.view.value
    val fallback = model.mobileFallback.state.value

    val usbFresh = usb.connection == "CONNECTED" &&
        isShellTelemetryFresh(maxOf(usb.receivedAtMs, usb.lastControlAckAtMs), nowMs, 2_000L)
    val wifiFresh = wifi.connection == "CONNECTED" &&
        isShellTelemetryFresh(wifi.receivedAt, nowMs, 2_000L)
    val bleFresh = ble.connection == "CONNECTED" && ble.fresh &&
        isShellTelemetryFresh(maxOf(ble.receivedAt, model.espBle.controlObservedAtMs), nowMs, 2_000L)

    fun linkHealth(connection: String, fresh: Boolean): LinkHealth = when (connection) {
        "CONNECTED" -> if (fresh) LinkHealth.CONNECTED else LinkHealth.STALE
        "CONNECTING" -> LinkHealth.CONNECTING
        else -> LinkHealth.DISCONNECTED
    }

    val usbHealth = linkHealth(usb.connection, usbFresh)
    val bleHealth = linkHealth(ble.connection, bleFresh)
    val wifiHealth = linkHealth(wifi.connection, wifiFresh)

    val links = listOf(
        LinkStatusModel(
            kind = LinkKind.USB,
            label = "USB",
            health = usbHealth,
            isMotionOwner = control.active == "USB" || control.mode == "USB_ONLY",
            testTag = "shell-topbar-link-usb",
        ),
        LinkStatusModel(
            kind = LinkKind.BLE,
            label = "BLE",
            health = bleHealth,
            isMotionOwner = control.active == "BLE",
            testTag = "shell-topbar-link-ble",
        ),
        LinkStatusModel(
            kind = LinkKind.WIFI,
            label = "Wi-Fi",
            health = wifiHealth,
            isMotionOwner = control.active == "WIFI",
            testTag = "shell-topbar-link-wifi",
        ),
    )

    val usbPower = usb.power?.takeIf {
        usb.connection == "CONNECTED" && isShellTelemetryFresh(usb.sensorReceivedAtMs, nowMs, 4_000L)
    }
    val wifiPower = robot.snapshot?.takeIf {
        wifi.connection == "CONNECTED" && isShellTelemetryFresh(wifi.receivedAt, nowMs, 4_000L) && !robot.stale
    }?.power
    val blePower = bleRich.power?.takeIf {
        bleFresh && bleRich.boot > 0 && bleRich.boot == ble.telemetry?.boot &&
            isShellTelemetryFresh(bleRich.receivedAtMs, nowMs, 8_000L)
    }
    val powerSource = selectShellObservationSource(
        mode = control.mode,
        usbFresh = usbPower != null,
        wifiFresh = wifiPower != null,
        bleFresh = blePower != null,
    )
    val socRaw: Double? = when (powerSource) {
        ShellObservationSource.USB -> usbPower?.shellNullableDouble("socPercent")
            ?.takeIf { usbPower.optBoolean("socValid") }
        ShellObservationSource.WIFI -> wifiPower?.socPercent
            ?.takeIf { wifiPower.socValid == true && it.isFinite() }
        ShellObservationSource.BLE -> blePower?.shellNullableDouble("socPercent")
            ?.takeIf { blePower.optBoolean("socValid") }
        ShellObservationSource.NONE -> null
    }
    val anyLinkConnected = usb.connection == "CONNECTED" ||
        ble.connection == "CONNECTED" ||
        wifi.connection == "CONNECTED"
    val anyLinkStale = usbHealth == LinkHealth.STALE ||
        bleHealth == LinkHealth.STALE ||
        wifiHealth == LinkHealth.STALE
    val anyTelemetryPreviouslySeen = usb.receivedAtMs > 0L || ble.receivedAt > 0L || wifi.receivedAt > 0L

    val robotBatteryFreshness = when {
        socRaw != null -> TelemetryFreshness.FRESH
        anyLinkStale || (anyLinkConnected && robot.stale) || (!anyLinkConnected && anyTelemetryPreviouslySeen && powerSource == ShellObservationSource.NONE) ->
            if (anyLinkConnected) TelemetryFreshness.STALE else TelemetryFreshness.UNAVAILABLE
        else -> TelemetryFreshness.UNAVAILABLE
    }
    val robotBattery = TopBarBatteryModel(
        prefix = "车",
        percent = socRaw?.roundToInt(),
        freshness = robotBatteryFreshness,
    )

    val phonePct = world.phone.batteryPercent
    val phoneCharging = world.phone.charging == true
    val phoneBattery = TopBarBatteryModel(
        prefix = "机",
        percent = phonePct,
        freshness = if (phonePct != null) TelemetryFreshness.FRESH else TelemetryFreshness.UNAVAILABLE,
        charging = phoneCharging,
    )

    val usbEstop = usb.status?.takeIf { usbFresh }?.optJSONObject("estop")
    val estop = resolveShellEstop(
        mode = control.mode,
        wifiLatched = wifi.estopLatched,
        wifiReason = wifi.estopLatchReason,
        bleLatched = ble.estopLatched,
        usbLatched = usbEstop?.optBoolean("latched", false),
        usbReason = usbEstop?.optString("reason", "UNKNOWN") ?: "UNKNOWN",
    )

    val usbWheelSnapshot = usb.status?.takeIf { usbFresh }?.let { status ->
        UsbWheelModeSnapshot(
            connected = true,
            fresh = true,
            wheelMask = status.optInt("wheelMask", 0).coerceIn(0, 15),
            wheelMaskKnown = status.has("wheelMask"),
            degraded = status.optBoolean("degraded", false),
            autoSuspect = status.optInt("autoSuspect", 0).coerceIn(0, 15),
            wheelDisabled = status.optJSONArray("disabled")?.takeIf { it.length() == 4 }
                ?.let { arr -> (0..3).map { arr.optBoolean(it, false) } } ?: emptyList(),
            manualPwmCeiling = status.optInt("manualPwmCeiling", 255).coerceIn(0, 255),
        )
    }
    val wheelMode = WheelModeLink.resolve(
        control.active, wifi, control.wifiFresh, ble,
        mode = control.mode, usb = usbWheelSnapshot,
    )
    val degradedWheels = DegradedWheels.isDegraded(wheelMode.degraded, wheelMode.mask, wheelMode.maskKnown)
    val wheelCeiling = DegradedWheels.speedCeiling(wheelMode.manualPwmCeiling)
    val activeSpeedFault = wifiFresh && wifi.speedFault.any { it.isNotBlank() && it != "NONE" && it != "OK" }
    val hardwareFault = (wifiFresh && wifi.fault) ||
        (bleFresh && ble.telemetry?.fault == true) ||
        (usbFresh && usb.fault)

    val systemBadge = when {
        estop.latched || world.system.runtimeState == SystemState.EMERGENCY ->
            TopBarSystemBadge("急停锁存", SemanticTone.DANGER)
        hardwareFault || world.system.runtimeState.name == "FAULT" ->
            TopBarSystemBadge("故障", SemanticTone.DANGER)
        !anyLinkConnected ->
            TopBarSystemBadge("离线", SemanticTone.OFFLINE)
        explore.phase == ExplorePhase.RUNNING ->
            TopBarSystemBadge("探索中", SemanticTone.ACCENT)
        control.holding || world.body.motionState != BodyState.STOPPED ->
            TopBarSystemBadge("运动中", SemanticTone.ACCENT)
        anyLinkStale && !usbFresh && !wifiFresh && !bleFresh ->
            TopBarSystemBadge("遥测过期", SemanticTone.STALE)
        else ->
            TopBarSystemBadge("就绪", SemanticTone.ONLINE)
    }

    // 异常恢复条严格按严重度排序：1 急停锁存 -> 2 全链路断连 -> 3 车轮异常/降级 -> 4 遥测过期
    val recoveryItems = buildList {
        if (estop.latched) {
            add(
                RecoveryItem(
                    id = "estop",
                    severity = RecoverySeverity.DANGER,
                    message = "ESP 急停锁存（${estop.reason}）· 请确认车体已静止",
                    isEstopClearAction = true,
                    primaryActionPending = estopClearPending,
                    onPrimaryAction = onClearEstop,
                ),
            )
        }
        if (!anyLinkConnected) {
            add(
                RecoveryItem(
                    id = "offline",
                    severity = RecoverySeverity.DANGER,
                    message = "USB / BLE / Wi-Fi 均未连接 ESP 底盘",
                    primaryActionLabel = "重连",
                    onPrimaryAction = onReconnect,
                    secondaryActionLabel = "去连接",
                    onSecondaryAction = onOpenConnection,
                ),
            )
        }
        if (degradedWheels || wheelMode.autoSuspect != 0 || activeSpeedFault) {
            val detail = buildString {
                if (degradedWheels) append("车轮降级限速 PWM ≤ $wheelCeiling")
                else if (activeSpeedFault) append("检测到轮速闭环故障")
                else append("固件报告可疑轮位")
            }
            val canClearFault = wifiFresh && (wheelMode.autoSuspect != 0 || activeSpeedFault)
            add(
                RecoveryItem(
                    id = "wheel",
                    severity = RecoverySeverity.WARNING,
                    message = detail,
                    primaryActionLabel = if (canClearFault) "解除报警" else null,
                    onPrimaryAction = if (canClearFault) onClearWheelFault else null,
                    secondaryActionLabel = "车轮设置",
                    onSecondaryAction = onOpenWheelMaintenance,
                ),
            )
        }
        if (anyLinkConnected && anyLinkStale) {
            val staleNames = links.filter { it.health == LinkHealth.STALE }.joinToString(" / ") { it.label }
            add(
                RecoveryItem(
                    id = "stale",
                    severity = RecoverySeverity.STALE,
                    message = "遥测已过期（>2s：$staleNames），当前读数非实时",
                ),
            )
        }
    }

    fun detailText(connection: String, fresh: Boolean): String = when {
        connection == "CONNECTED" && fresh -> "在线 · 实时"
        connection == "CONNECTED" -> "已连接（遥测已过期 >2s）"
        connection == "CONNECTING" -> "连接中"
        else -> "未连接"
    }

    val online = fallback.internetValidated == true
    val popover = StatusPopoverModel(
        linkLines = listOf(
            "USB" to detailText(usb.connection, usbFresh),
            "BLE" to detailText(ble.connection, bleFresh),
            "ESP Wi-Fi" to detailText(wifi.connection, wifiFresh),
            "外网" to if (online) "已验证在线" else "不可用",
        ),
        routeMode = control.mode,
        routeSelected = control.selected,
        routeActive = control.active,
        espOwner = control.espOwner,
        handoff = control.handoff,
        routeReason = control.reason,
        powerSourceLabel = powerSource.label,
        phoneSummary = buildString {
            append(phonePct?.let { "$it%" } ?: "未知")
            if (phoneCharging) append(" · 充电中")
            world.phone.batteryTemperatureC?.let { append(" · %.1f°C".format(it)) }
            world.phone.thermalStatus?.let { append(" · 温控 $it") }
        },
    )

    return ShellStatusSnapshot(
        links = links,
        internetOnline = online,
        robotBattery = robotBattery,
        phoneBattery = phoneBattery,
        systemBadge = systemBadge,
        estop = estop,
        recoveryItems = recoveryItems,
        popover = popover,
        controlMode = control.mode,
    )
}

/** 按当前选路模式触发重连（与既有逻辑一致）。 */
fun triggerModeReconnect(model: RobotViewModel, mode: String) {
    when (mode) {
        "USB_ONLY" -> {
            model.usb.refresh()
            model.connectUsb()
        }
        "BLE_ONLY" -> model.espBle.restoreAuthorizedConnection()
        "WIFI_ONLY" -> model.esp.retrySavedConnection()
        else -> {
            model.esp.retrySavedConnection()
            model.espBle.restoreAuthorizedConnection()
        }
    }
}
