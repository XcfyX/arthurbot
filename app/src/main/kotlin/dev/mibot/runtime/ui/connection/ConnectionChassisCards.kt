package dev.mibot.runtime.ui.connection

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.mibot.runtime.RobotViewModel
import dev.mibot.runtime.config.SettingsCatalog
import dev.mibot.runtime.esp.EspControlMode
import dev.mibot.runtime.esp.gimbal.GimbalTurnController
import dev.mibot.runtime.esp.gimbal.PhilipsGimbalController
import dev.mibot.runtime.esp.gimbal.canDispatchTurn
import dev.mibot.runtime.esp.gimbal.gimbalYawLabel
import dev.mibot.runtime.ui.bleAccessLabel
import dev.mibot.runtime.ui.bleBondLabel
import dev.mibot.runtime.ui.bleErrorLabel
import dev.mibot.runtime.ui.cloudEgressLabel
import dev.mibot.runtime.ui.design.ConfirmDestructiveDialog
import dev.mibot.runtime.ui.design.LinkHealth
import dev.mibot.runtime.ui.design.LinkKind
import dev.mibot.runtime.ui.design.LinkParityCard
import dev.mibot.runtime.ui.design.LinkStatusModel
import dev.mibot.runtime.ui.design.MiBotRadius
import dev.mibot.runtime.ui.design.MiBotSegmentedBar
import dev.mibot.runtime.ui.design.MiBotSpacing
import dev.mibot.runtime.ui.design.MiBotTheme
import dev.mibot.runtime.ui.design.SemanticTone
import dev.mibot.runtime.ui.design.StatusBadge
import dev.mibot.runtime.ui.design.WorkspaceSectionCard
import dev.mibot.runtime.ui.deviceConnectionLabel
import dev.mibot.runtime.ui.mobileFallbackErrorLabel
import dev.mibot.runtime.ui.mobileFallbackStateLabel
import dev.mibot.runtime.ui.shell.isShellTelemetryFresh
import dev.mibot.runtime.ui.shell.triggerModeReconnect
import kotlin.math.roundToLong

private val ControlModes = listOf(
    EspControlMode.USB_ONLY,
    EspControlMode.AUTO_BLE,
    EspControlMode.BLE_ONLY,
    EspControlMode.WIFI_ONLY,
)

private fun EspControlMode.displayLabel(): String = when (this) {
    EspControlMode.USB_ONLY -> "USB 有线"
    EspControlMode.AUTO_BLE -> "自动择优"
    EspControlMode.BLE_ONLY -> "仅 BLE"
    EspControlMode.WIFI_ONLY -> "仅 Wi-Fi"
}

/**
 * 车体三链路对等总控卡（严格落实 D041）：
 * USB / BLE / Wi-Fi 使用同等规格 LinkParityCard 并行展示，不把 BLE 画成降级回退通道。
 */
@Composable
fun ChassisThreeLinkCard(
    model: RobotViewModel,
    nowMs: Long,
    onOpenBleSetup: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val wifi by model.esp.state.collectAsStateWithLifecycle()
    val ble by model.espBle.state.collectAsStateWithLifecycle()
    val usbEsp by model.usbEsp.state.collectAsStateWithLifecycle()
    val usbDiag by model.usb.state.collectAsStateWithLifecycle()
    val control by model.links.view.collectAsStateWithLifecycle()
    val colors = MiBotTheme.colors

    val usbFresh = usbEsp.connection == "CONNECTED" &&
        isShellTelemetryFresh(maxOf(usbEsp.receivedAtMs, usbEsp.lastControlAckAtMs), nowMs, 2_000L)
    val bleFresh = ble.connection == "CONNECTED" && ble.fresh &&
        isShellTelemetryFresh(maxOf(ble.receivedAt, model.espBle.controlObservedAtMs), nowMs, 2_000L)
    val wifiFresh = wifi.connection == "CONNECTED" &&
        isShellTelemetryFresh(wifi.receivedAt, nowMs, 2_000L)

    fun toHealth(conn: String, fresh: Boolean): LinkHealth = when (conn) {
        "CONNECTED" -> if (fresh) LinkHealth.CONNECTED else LinkHealth.STALE
        "CONNECTING" -> LinkHealth.CONNECTING
        else -> LinkHealth.DISCONNECTED
    }

    val currentMode = runCatching { EspControlMode.valueOf(control.mode) }
        .getOrDefault(EspControlMode.USB_ONLY)

    WorkspaceSectionCard(
        modifier = modifier.testTag("connection-three-link-card"),
        title = "车体三链路（USB / BLE / Wi-Fi）",
        subtitle = "BLE 与 Wi-Fi 能力对等、并行在线；运动会话由 ESP 仲裁独占。",
    ) {
        MiBotSegmentedBar(
            items = ControlModes,
            selected = currentMode,
            labelOf = { it.displayLabel() },
            onSelect = { model.setEspControlMode(it) },
            tagOf = { "connection-mode-${it.name.lowercase()}" },
            modifier = Modifier.fillMaxWidth(),
        )

        Text(
            text = "择优：${control.selected} · 运动通道：${control.active} · 控制权：${control.espOwner}" +
                (if (control.handoff.isNotBlank()) " · 切换：${control.handoff}" else ""),
            style = MiBotTheme.typography.caption,
            color = colors.textSecondary,
            modifier = Modifier.testTag("connection-route-summary"),
        )
        if (control.reason.isNotBlank()) {
            Text(
                text = "选路原因：${control.reason}",
                style = MiBotTheme.typography.caption,
                color = colors.textMuted,
            )
        }

        // 1. USB 串口
        LinkParityCard(
            model = LinkStatusModel(
                kind = LinkKind.USB,
                label = "USB 串口",
                health = toHealth(usbEsp.connection, usbFresh),
                isMotionOwner = control.active == "USB" || control.mode == "USB_ONLY",
                detail = "物理主链（CH343P）· 底层态 ${usbDiag.status.name}",
                testTag = "connection-parity-usb",
            ),
            metaLines = listOf(
                "设备 VID:PID" to (usbDiag.device?.let {
                    "${it.vendorId.toString(16)}:${it.productId.toString(16)}"
                } ?: "未发现"),
                "USB 权限" to if (usbDiag.permission) "已授权" else "未授权或未知",
            ),
            errorText = usbDiag.lastError,
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(MiBotSpacing.xs),
            ) {
                OutlinedButton(
                    onClick = model::connectUsb,
                    shape = RoundedCornerShape(MiBotRadius.sm),
                    contentPadding = PaddingValues(horizontal = MiBotSpacing.xs, vertical = 0.dp),
                    modifier = Modifier.weight(1f).height(34.dp).testTag("connection-usb-connect"),
                ) { Text("连接 USB", style = MiBotTheme.typography.label) }
                OutlinedButton(
                    onClick = model::disconnectUsb,
                    enabled = usbEsp.connection != "DISCONNECTED",
                    shape = RoundedCornerShape(MiBotRadius.sm),
                    contentPadding = PaddingValues(horizontal = MiBotSpacing.xs, vertical = 0.dp),
                    modifier = Modifier.weight(1f).height(34.dp).testTag("connection-usb-disconnect"),
                ) { Text("断开", style = MiBotTheme.typography.label) }
                TextButton(
                    onClick = model.usb::refresh,
                    contentPadding = PaddingValues(horizontal = MiBotSpacing.xs, vertical = 0.dp),
                    modifier = Modifier.height(34.dp).testTag("connection-usb-refresh"),
                ) { Text("刷新设备", style = MiBotTheme.typography.caption) }
            }
        }

        // 2. BLE 蓝牙
        LinkParityCard(
            model = LinkStatusModel(
                kind = LinkKind.BLE,
                label = "BLE 蓝牙",
                health = toHealth(ble.connection, bleFresh),
                isMotionOwner = control.active == "BLE",
                detail = "GATT 控制与遥测对等链路",
                testTag = "connection-parity-ble",
            ),
            metaLines = listOf(
                "连接 / 配对" to "${deviceConnectionLabel(ble.connection)} · ${bleBondLabel(ble.bond)}",
                "GATT 访问" to bleAccessLabel(ble.access),
                "Boot 会话" to (ble.telemetry?.boot?.toString() ?: "—"),
            ),
            errorText = ble.error.takeIf { it.isNotBlank() }?.let(::bleErrorLabel),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(MiBotSpacing.xs),
            ) {
                OutlinedButton(
                    onClick = onOpenBleSetup,
                    shape = RoundedCornerShape(MiBotRadius.sm),
                    contentPadding = PaddingValues(horizontal = MiBotSpacing.sm, vertical = 0.dp),
                    modifier = Modifier.weight(1f).height(34.dp).testTag("connection-ble-open-setup"),
                ) { Text("BLE 扫描与 Wi-Fi 配网 →", style = MiBotTheme.typography.label) }
                if (ble.connection != "DISCONNECTED") {
                    OutlinedButton(
                        onClick = model.espBle::disconnect,
                        shape = RoundedCornerShape(MiBotRadius.sm),
                        contentPadding = PaddingValues(horizontal = MiBotSpacing.xs, vertical = 0.dp),
                        modifier = Modifier.height(34.dp).testTag("connection-ble-disconnect"),
                    ) { Text("断开", style = MiBotTheme.typography.label) }
                }
            }
        }

        // 3. ESP Wi-Fi
        LinkParityCard(
            model = LinkStatusModel(
                kind = LinkKind.WIFI,
                label = "ESP Wi-Fi",
                health = toHealth(wifi.connection, wifiFresh),
                isMotionOwner = control.active == "WIFI",
                detail = "HTTP 控制、雷达栅格与遥测对等链路",
                testTag = "connection-parity-wifi",
            ),
            metaLines = listOf(
                "端点地址" to wifi.endpoint.ifBlank { model.esp.savedEndpoint().ifBlank { "未保存" } },
                "固件 / RTT" to "${wifi.firmware.takeUnless { it == "UNKNOWN" } ?: "—"} · ${wifi.roundTripMs?.let { "${it} ms" } ?: "—"}",
            ),
            errorText = listOfNotNull(
                wifi.error.takeIf { it.isNotBlank() }?.let { "Wi-Fi：$it" },
                wifi.socketFailure.takeIf { it.isNotBlank() }?.let { "Socket：$it" },
            ).joinToString(" · ").takeIf { it.isNotBlank() },
        ) {
            if (wifi.connection == "CONNECTED") {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(MiBotSpacing.xs),
                ) {
                    OutlinedButton(
                        onClick = model.esp::query,
                        enabled = wifi.statusResult != "PENDING",
                        shape = RoundedCornerShape(MiBotRadius.sm),
                        contentPadding = PaddingValues(horizontal = MiBotSpacing.xs, vertical = 0.dp),
                        modifier = Modifier.weight(1f).height(34.dp).testTag("connection-wifi-query"),
                    ) { Text("刷新状态", style = MiBotTheme.typography.label) }
                    OutlinedButton(
                        onClick = model.esp::disconnect,
                        shape = RoundedCornerShape(MiBotRadius.sm),
                        contentPadding = PaddingValues(horizontal = MiBotSpacing.xs, vertical = 0.dp),
                        modifier = Modifier.weight(1f).height(34.dp).testTag("connection-wifi-disconnect"),
                    ) { Text("断开", style = MiBotTheme.typography.label) }
                }
            }
        }

        Button(
            onClick = { triggerModeReconnect(model, control.mode) },
            shape = RoundedCornerShape(MiBotRadius.sm),
            modifier = Modifier.fillMaxWidth().testTag("connection-reconnect"),
        ) {
            Text("按当前模式重新连接", style = MiBotTheme.typography.label)
        }
    }
}

/**
 * ESP Wi-Fi 发现、地址修复与授权管理卡：
 * 未连接时默认展开；已连接时折叠为单行「更改地址/授权」。
 */
@Composable
fun EspWifiRepairCard(
    model: RobotViewModel,
    modifier: Modifier = Modifier,
) {
    val wifi by model.esp.state.collectAsStateWithLifecycle()
    val connected = wifi.connection == "CONNECTED"
    var manualExpanded by rememberSaveable { mutableStateOf(false) }
    val expanded = !connected || manualExpanded

    var endpoint by remember(model) { mutableStateOf(model.esp.savedEndpoint()) }
    var tokenInput by remember { mutableStateOf("") }
    var showTokenField by rememberSaveable { mutableStateOf(false) }
    var autoReconnect by remember(model) { mutableStateOf(model.esp.autoReconnectEnabled()) }
    var showForgetDialog by remember { mutableStateOf(false) }

    val hasSavedToken = model.esp.savedToken().isNotBlank()
    val effectiveToken = tokenInput.ifBlank { model.esp.savedToken() }
    val colors = MiBotTheme.colors

    WorkspaceSectionCard(
        modifier = modifier.testTag("connection-wifi-repair-card"),
        title = if (connected) "ESP Wi-Fi 地址与授权" else "修复 ESP Wi-Fi 连接",
        subtitle = if (connected) "当前已连上 ${wifi.endpoint}" else "BLE 在线不代表 ESP 已接入当前 Wi-Fi；IP 变化时请重选地址。",
        trailing = {
            if (connected) {
                TextButton(
                    onClick = { manualExpanded = !manualExpanded },
                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                    modifier = Modifier.height(30.dp).testTag("connection-wifi-repair-toggle"),
                ) { Text(if (manualExpanded) "收起" else "更改", style = MiBotTheme.typography.caption) }
            }
        },
    ) {
        if (!expanded) return@WorkspaceSectionCard

        OutlinedTextField(
            value = endpoint,
            onValueChange = { endpoint = it.take(256) },
            label = { Text("ESP IP 或 .local 域名") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth().testTag("connection-wifi-endpoint"),
        )

        if (showTokenField || !hasSavedToken) {
            OutlinedTextField(
                value = tokenInput,
                onValueChange = { tokenInput = it.take(512) },
                label = { Text(if (hasSavedToken) "新设备凭据（留空沿用已存授权）" else "设备凭据（必填）") },
                singleLine = true,
                visualTransformation = PasswordVisualTransformation(),
                modifier = Modifier.fillMaxWidth().testTag("connection-wifi-token"),
            )
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(MiBotSpacing.xs),
        ) {
            Button(
                onClick = { model.esp.connect(endpoint, effectiveToken) },
                enabled = endpoint.isNotBlank() && effectiveToken.isNotBlank(),
                shape = RoundedCornerShape(MiBotRadius.sm),
                modifier = Modifier.weight(1f).testTag("connection-wifi-connect"),
            ) {
                Text(
                    text = if (tokenInput.isBlank() && hasSavedToken) "用已存授权连接" else "连接此地址",
                    style = MiBotTheme.typography.label,
                )
            }
            OutlinedButton(
                onClick = {
                    if (wifi.discoveryRunning) model.esp.stopDiscovery() else model.esp.discover()
                },
                enabled = wifi.connection != "CONNECTING",
                shape = RoundedCornerShape(MiBotRadius.sm),
                modifier = Modifier.weight(1f).testTag("connection-wifi-discover"),
            ) {
                Text(
                    text = if (wifi.discoveryRunning) "停止搜索" else "搜索局域网 ESP",
                    style = MiBotTheme.typography.label,
                )
            }
        }

        if (wifi.discoveryError.isNotBlank()) {
            Text(
                text = "发现提示：${wifi.discoveryError}",
                style = MiBotTheme.typography.caption,
                color = colors.statusStale,
            )
        }

        if (wifi.discovered.isNotEmpty()) {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text("发现的局域网设备（点击即连接）：", style = MiBotTheme.typography.caption, color = colors.textSecondary)
                wifi.discovered.forEach { addr ->
                    TextButton(
                        onClick = {
                            endpoint = addr
                            if (effectiveToken.isNotBlank()) model.esp.connect(addr, effectiveToken)
                        },
                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp),
                        modifier = Modifier.fillMaxWidth().testTag("connection-wifi-discovered"),
                    ) {
                        Text(
                            text = "选择并连接：$addr",
                            style = MiBotTheme.typography.telemetrySm,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            }
        }

        HorizontalDivider(color = colors.borderSubtle)

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = "自动恢复已确认设备（不恢复旧动作）",
                style = MiBotTheme.typography.caption,
                color = colors.textSecondary,
                modifier = Modifier.weight(1f),
            )
            Switch(
                checked = autoReconnect,
                onCheckedChange = {
                    autoReconnect = it
                    model.esp.setAutoReconnect(it)
                },
                modifier = Modifier.testTag("connection-wifi-autoreconnect"),
            )
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(MiBotSpacing.xs),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (hasSavedToken) {
                TextButton(
                    onClick = { showTokenField = !showTokenField },
                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                    modifier = Modifier.height(30.dp),
                ) {
                    Text(if (showTokenField) "隐藏凭据输入" else "修改设备凭据", style = MiBotTheme.typography.caption)
                }
                TextButton(
                    onClick = { showForgetDialog = true },
                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                    modifier = Modifier.height(30.dp).testTag("connection-wifi-forget"),
                ) {
                    Text("忘记已存授权", style = MiBotTheme.typography.caption, color = colors.statusDanger)
                }
            } else {
                Text(
                    text = "尚无已保存的 ESP Wi-Fi 授权；请填写凭据或通过 BLE 配网。",
                    style = MiBotTheme.typography.caption,
                    color = colors.textMuted,
                )
            }
        }
    }

    if (showForgetDialog) {
        ConfirmDestructiveDialog(
            title = "忘记 ESP Wi-Fi 授权",
            message = "确认清除本机保存的 ESP Wi-Fi 凭据并关闭自动重连？清除后需重新输入凭据才能连回。",
            confirmLabel = "确认忘记",
            onConfirm = {
                model.esp.forgetConnection()
                tokenInput = ""
                autoReconnect = false
                showForgetDialog = false
            },
            onDismiss = { showForgetDialog = false },
        )
    }
}

/**
 * 飞利浦 DLK35102 蓝牙云台连接与转速通道卡（仅水平 Yaw，绝无俯仰）。
 * 日常 ±45° 转动已前置到「操控 → 手动」，此处承载建链、转速档位、回中与设零维护。
 */
@Composable
fun GimbalConnectionCard(
    model: RobotViewModel,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val state by model.gimbalState.collectAsStateWithLifecycle()
    val yawDeg by model.gimbalYawDeg.collectAsStateWithLifecycle()
    val channel by model.gimbalChannel.collectAsStateWithLifecycle()
    var hint by remember { mutableStateOf("") }
    val colors = MiBotTheme.colors

    val canDrive = canDispatchTurn(state)
    val canZero = state != PhilipsGimbalController.State.ROTATING
    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { grants ->
        if (grants.values.all { it }) {
            hint = ""
            model.connectGimbal()
        } else {
            hint = "需要蓝牙权限才能连接云台"
        }
    }
    val connect = {
        val missing = if (Build.VERSION.SDK_INT >= 31) {
            listOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
                .filter { ContextCompat.checkSelfPermission(context, it) != PackageManager.PERMISSION_GRANTED }
        } else emptyList()
        if (missing.isNotEmpty()) permissionLauncher.launch(missing.toTypedArray())
        else {
            hint = ""
            model.connectGimbal()
        }
    }

    val stateTone = when (state) {
        PhilipsGimbalController.State.READY,
        PhilipsGimbalController.State.DONE,
        -> SemanticTone.ONLINE
        PhilipsGimbalController.State.CONNECTING,
        PhilipsGimbalController.State.ROTATING,
        -> SemanticTone.ACCENT
        PhilipsGimbalController.State.ERROR -> SemanticTone.DANGER
        PhilipsGimbalController.State.DISCONNECTED -> SemanticTone.OFFLINE
    }

    WorkspaceSectionCard(
        modifier = modifier.testTag("connection-gimbal-card"),
        title = "云台（飞利浦 DLK35102）",
        subtitle = "独立蓝牙外设 · 仅水平 Yaw（无俯仰轴）· 日常转动位于「操控」页。",
        trailing = { StatusBadge(label = gimbalStateText(state), tone = stateTone, leadingDot = true) },
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "估算水平角：${gimbalYawLabel(yawDeg)}",
                style = MiBotTheme.typography.telemetrySm,
                color = colors.textPrimary,
                modifier = Modifier.testTag("connection-gimbal-yaw"),
            )
            Text(
                text = "软限位 ${formatYawDeg(model.gimbalYaw.softMinDeg)} ~ ${formatYawDeg(model.gimbalYaw.softMaxDeg)}",
                style = MiBotTheme.typography.caption,
                color = colors.textSecondary,
            )
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(MiBotSpacing.xs),
        ) {
            Button(
                onClick = connect,
                enabled = state == PhilipsGimbalController.State.DISCONNECTED ||
                    state == PhilipsGimbalController.State.ERROR,
                shape = RoundedCornerShape(MiBotRadius.sm),
                modifier = Modifier.weight(1f).height(36.dp).testTag("connection-gimbal-connect"),
            ) { Text("连接云台", style = MiBotTheme.typography.label) }
            OutlinedButton(
                onClick = {
                    hint = ""
                    model.disconnectGimbal()
                },
                enabled = state != PhilipsGimbalController.State.DISCONNECTED,
                shape = RoundedCornerShape(MiBotRadius.sm),
                modifier = Modifier.weight(1f).height(36.dp).testTag("connection-gimbal-disconnect"),
            ) { Text("断开", style = MiBotTheme.typography.label) }
        }

        Text("转速通道（实时同步至远程配置页）", style = MiBotTheme.typography.caption, color = colors.textSecondary)
        MiBotSegmentedBar(
            items = PhilipsGimbalController.Channel.entries,
            selected = channel,
            labelOf = ::gimbalChannelText,
            onSelect = { entry ->
                model.configState.apply(mapOf(SettingsCatalog.KEY_GIMBAL_CHANNEL to entry.name))
            },
            tagOf = { "connection-gimbal-channel-${it.name.lowercase()}" },
            modifier = Modifier.fillMaxWidth(),
        )

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(MiBotSpacing.xs),
        ) {
            OutlinedButton(
                onClick = { hint = gimbalOutcomeText(model.recenterGimbal()) },
                enabled = canDrive,
                shape = RoundedCornerShape(MiBotRadius.sm),
                modifier = Modifier.weight(1f).height(34.dp).testTag("connection-gimbal-recenter"),
            ) { Text("回中", style = MiBotTheme.typography.label) }
            OutlinedButton(
                onClick = {
                    hint = if (model.setGimbalZeroPoint()) "已把当前角度设为零点（纯软件）"
                    else "云台转动中，无法设零点"
                },
                enabled = canZero,
                shape = RoundedCornerShape(MiBotRadius.sm),
                modifier = Modifier.weight(1f).height(34.dp).testTag("connection-gimbal-zero"),
            ) { Text("设当前为零点", style = MiBotTheme.typography.label) }
        }

        if (hint.isNotBlank()) {
            Text(
                text = hint,
                style = MiBotTheme.typography.caption,
                color = colors.statusWarning,
            )
        }
    }
}

/**
 * 移动网络后备与手机热点卡（整合原连接页与设备中心的完整后端字段）。
 */
@Composable
fun MobileFallbackCard(
    model: RobotViewModel,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val state by model.mobileFallback.state.collectAsStateWithLifecycle()
    val hotspotSubnet by model.mobileFallback.hotspotSubnet.collectAsStateWithLifecycle()
    var settingsHint by remember { mutableStateOf("") }
    var diagExpanded by rememberSaveable { mutableStateOf(false) }
    val colors = MiBotTheme.colors

    val wifiPermLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted) model.mobileFallback.setEnabled(true)
    }

    val stateTone = when (state.state) {
        "ERROR", "HOTSPOT_MANUAL_REQUIRED" -> SemanticTone.DANGER
        else -> if (state.internetValidated == true) SemanticTone.ONLINE else SemanticTone.NEUTRAL
    }

    WorkspaceSectionCard(
        modifier = modifier.testTag("connection-fallback-card"),
        title = "移动网络与热点后备",
        subtitle = "在保持 ESP 本地链路的同时协调互联网出口。",
        trailing = {
            StatusBadge(
                label = mobileFallbackStateLabel(state.state),
                tone = stateTone,
                modifier = Modifier.testTag("connection-fallback-state"),
            )
        },
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text("启用自动网络后备", style = MiBotTheme.typography.body, color = colors.textPrimary)
            Switch(
                checked = state.enabled,
                onCheckedChange = { enable ->
                    if (enable && Build.VERSION.SDK_INT >= 33 &&
                        ContextCompat.checkSelfPermission(context, Manifest.permission.NEARBY_WIFI_DEVICES) !=
                        PackageManager.PERMISSION_GRANTED
                    ) {
                        wifiPermLauncher.launch(Manifest.permission.NEARBY_WIFI_DEVICES)
                    } else {
                        model.mobileFallback.setEnabled(enable)
                    }
                },
                modifier = Modifier.testTag("connection-fallback-toggle"),
            )
        }

        Text(
            text = "手机热点：${
                if (state.hotspotActive) "已检测到（${state.ssid ?: hotspotSubnet?.gateway ?: "本地网段"}）"
                else "未检测到"
            } · 云路由：${cloudEgressLabel(state.cloudEgress)}",
            style = MiBotTheme.typography.caption,
            color = colors.textSecondary,
        )

        val errLabel = mobileFallbackErrorLabel(state.error.orEmpty())
        if (errLabel.isNotBlank()) {
            Text(
                text = errLabel,
                style = MiBotTheme.typography.caption,
                color = colors.statusDanger,
                modifier = Modifier.testTag("connection-fallback-error"),
            )
        }

        if (state.error == "NEARBY_WIFI_DEVICES") {
            OutlinedButton(
                onClick = { wifiPermLauncher.launch(Manifest.permission.NEARBY_WIFI_DEVICES) },
                shape = RoundedCornerShape(MiBotRadius.sm),
                modifier = Modifier.fillMaxWidth(),
            ) { Text("授予附近 Wi-Fi 权限", style = MiBotTheme.typography.label) }
        }

        if (state.state == "HOTSPOT_MANUAL_REQUIRED" ||
            state.error?.startsWith("HOTSPOT_MANUAL_REQUIRED") == true
        ) {
            OutlinedButton(
                onClick = {
                    val ok = launchExternalIntent(
                        context = context,
                        primary = Intent("android.settings.TETHER_SETTINGS"),
                        fallback = Intent(Settings.ACTION_WIRELESS_SETTINGS),
                    )
                    settingsHint = if (ok) "" else "无法打开系统热点设置，请手动前往系统设置开启"
                },
                shape = RoundedCornerShape(MiBotRadius.sm),
                modifier = Modifier.fillMaxWidth().testTag("connection-fallback-open-hotspot"),
            ) { Text("打开系统热点设置", style = MiBotTheme.typography.label) }
            if (settingsHint.isNotBlank()) {
                Text(settingsHint, style = MiBotTheme.typography.caption, color = colors.statusDanger)
            }
        }

        TextButton(
            onClick = { diagExpanded = !diagExpanded },
            contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp),
            modifier = Modifier.height(28.dp),
        ) {
            Text(if (diagExpanded) "收起网络能力详情" else "查看网络能力详情", style = MiBotTheme.typography.caption)
        }

        if (diagExpanded) {
            FallbackKv("系统互联网", boolLabel(state.internetValidated, "已验证", "未验证"))
            FallbackKv(
                "家庭 Wi-Fi",
                when (state.wifiTransport) {
                    true -> if (state.wifiValidated == true) "在线 · 可上网" else "本地可用 · 互联网未验证"
                    false -> "不可用"
                    null -> "未知"
                },
            )
            FallbackKv("蜂窝出口", boolLabel(state.cellularValidated, "已验证", "未验证"))
            FallbackKv("ESP STA 本地并发", boolLabel(state.staConcurrencyForLocalOnlyConnectionsSupported, "系统报告支持", "系统报告不支持"))
            FallbackKv("STA + AP 并发", boolLabel(state.staApConcurrencySupported, "系统报告支持", "系统报告不支持"))
        }
    }
}

@Composable
private fun FallbackKv(label: String, value: String) {
    val colors = MiBotTheme.colors
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(label, style = MiBotTheme.typography.caption, color = colors.textMuted)
        Text(value, style = MiBotTheme.typography.caption, color = colors.textPrimary)
    }
}

private fun boolLabel(flag: Boolean?, yes: String, no: String): String = when (flag) {
    true -> yes
    false -> no
    null -> "未知"
}

private fun gimbalStateText(state: PhilipsGimbalController.State): String = when (state) {
    PhilipsGimbalController.State.DISCONNECTED -> "未连接"
    PhilipsGimbalController.State.CONNECTING -> "连接中"
    PhilipsGimbalController.State.READY -> "就绪"
    PhilipsGimbalController.State.ROTATING -> "转动中"
    PhilipsGimbalController.State.DONE -> "已完成 · 可继续"
    PhilipsGimbalController.State.ERROR -> "错误"
}

private fun gimbalChannelText(channel: PhilipsGimbalController.Channel): String = when (channel) {
    PhilipsGimbalController.Channel.FAST -> "快速"
    PhilipsGimbalController.Channel.MEDIUM -> "中速"
    PhilipsGimbalController.Channel.SLOW -> "慢速"
    PhilipsGimbalController.Channel.SLOWEST -> "最慢"
}

private fun gimbalOutcomeText(outcome: GimbalTurnController.Outcome): String = when (outcome) {
    is GimbalTurnController.Outcome.Sent ->
        if (outcome.clamped) "已下发 ${formatYawDeg(outcome.turnDeg)}（超出软限位已截断）"
        else "已下发 ${formatYawDeg(outcome.turnDeg)}"
    is GimbalTurnController.Outcome.Refused -> outcome.reason
}

private fun formatYawDeg(value: Double): String {
    val rounded = (value * 10.0).roundToLong() / 10.0
    return if (rounded == rounded.toLong().toDouble()) "${rounded.toLong()}°" else "$rounded°"
}

internal fun launchExternalIntent(
    context: Context,
    primary: Intent,
    fallback: Intent? = null,
): Boolean {
    if (runCatching { context.startActivity(primary) }.isSuccess) return true
    if (fallback != null && runCatching { context.startActivity(fallback) }.isSuccess) return true
    return false
}