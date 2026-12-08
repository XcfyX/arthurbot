package dev.mibot.runtime.ui.drive

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.mibot.core.link.ControlPadGate
import dev.mibot.core.link.ManualGestureGate
import dev.mibot.core.link.MotionIntent
import dev.mibot.runtime.RobotViewModel
import dev.mibot.runtime.esp.DegradedWheels
import dev.mibot.runtime.esp.DualLinkController
import dev.mibot.runtime.esp.EspWifiClient
import dev.mibot.runtime.esp.LOCAL_OWNER
import dev.mibot.runtime.esp.UsbWheelModeSnapshot
import dev.mibot.runtime.esp.WheelModeLink
import dev.mibot.runtime.esp.gimbal.GimbalTurnController
import dev.mibot.runtime.esp.gimbal.PhilipsGimbalController
import dev.mibot.runtime.esp.gimbal.canDispatchTurn
import dev.mibot.runtime.esp.gimbal.gimbalYawLabel
import dev.mibot.runtime.ui.JoystickMath
import dev.mibot.runtime.ui.PadHoldSession
import dev.mibot.runtime.ui.design.GimbalYawBar
import dev.mibot.runtime.ui.design.MiBotRadius
import dev.mibot.runtime.ui.design.MiBotSegmentedBar
import dev.mibot.runtime.ui.design.MiBotSpacing
import dev.mibot.runtime.ui.design.MiBotTheme
import dev.mibot.runtime.ui.design.SemanticTone
import dev.mibot.runtime.ui.design.StatusBadge
import dev.mibot.runtime.ui.shell.MaintenanceSection
import dev.mibot.runtime.ui.shell.ShellNavigator
import dev.mibot.runtime.ui.shell.isShellTelemetryFresh
import kotlin.math.roundToLong

private enum class DriveInputMode(val id: String, val label: String) {
    JOYSTICK("joystick", "摇杆"),
    PAD("pad", "八方向"),
}

/**
 * 手动驾驶子模式：
 * - 按住接管并 ARM，松手即停（手势结束停）；
 * - 急停锁存解除已统一提升至 L1 恢复条，本屏专注于无裁剪操控垫、PWM 限速与水平云台条；
 * - 车轮降级在此仅展示只读提醒芯片并一键跳转「维护 → 车体硬件与标定」（单一编辑源）。
 */
@Composable
fun DriveManualPane(
    model: RobotViewModel,
    nowMs: Long,
    navigator: ShellNavigator,
    landscape: Boolean,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val prefs = remember(context) { context.getSharedPreferences("mibot-ui-v1", 0) }
    val esp by model.esp.state.collectAsStateWithLifecycle()
    val ble by model.espBle.state.collectAsStateWithLifecycle()
    val usb by model.usbEsp.state.collectAsStateWithLifecycle()
    val control by model.links.view.collectAsStateWithLifecycle()
    val reportedTask by model.currentEspGoal.collectAsStateWithLifecycle()
    val motionRefusal by model.motionRefusal.collectAsStateWithLifecycle()

    var speed by remember { mutableFloatStateOf(prefs.getInt("manual-pwm", 80).coerceIn(1, 255).toFloat()) }
    var editingPwm by remember { mutableStateOf(false) }
    var pwmInput by remember { mutableStateOf(speed.toInt().toString()) }
    var inputMode by remember {
        val saved = prefs.getString("input-mode", DriveInputMode.JOYSTICK.id)
        mutableStateOf(if (saved == DriveInputMode.PAD.id) DriveInputMode.PAD else DriveInputMode.JOYSTICK)
    }

    LaunchedEffect(speed) {
        prefs.edit().putInt("manual-pwm", speed.toInt().coerceIn(1, 255)).apply()
    }

    val usbStatusFresh = usb.connection == "CONNECTED" &&
        isShellTelemetryFresh(maxOf(usb.receivedAtMs, usb.lastControlAckAtMs), nowMs, 2_000L)
    val usbWheelSnapshot = usb.status?.takeIf { usbStatusFresh }?.let { status ->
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
        control.active, esp, control.wifiFresh, ble,
        mode = control.mode, usb = usbWheelSnapshot,
    )
    val ceiling = DegradedWheels.speedCeiling(wheelMode.manualPwmCeiling)
    val degradedWheels = DegradedWheels.isDegraded(wheelMode.degraded, wheelMode.mask, wheelMode.maskKnown)
    val level = DegradedWheels.clampSpeed(speed.toInt(), ceiling)

    val pi = esp.firmware == EspWifiClient.MANUAL_PI_FIRMWARE
    val bleStatus = ble.telemetry
    val wifiSelectable = control.mode != "BLE_ONLY" && control.mode != "USB_ONLY"
    val taskActive = reportedTask?.takeIf { it.has("active") }?.optBoolean("active")
    LaunchedEffect(esp.firmware, taskActive, control.mode) {
        if (wifiSelectable && pi && taskActive == false) model.esp.setManualPwmMode(true)
    }

    val padGate = ControlPadGate.decide(
        ControlPadGate.Input(
            mode = control.mode,
            now = nowMs,
            wifiConnected = esp.connection == "CONNECTED",
            wifiSession = esp.session,
            wifiReceivedAt = esp.receivedAt,
            bleConnected = ble.connection == "CONNECTED",
            bleFresh = ble.fresh,
            bleEnabled = bleStatus?.enabled,
            bleFault = bleStatus?.fault,
            usbConnected = usb.connection == "CONNECTED",
            usbEnabled = usb.enabled,
            usbFault = usb.fault,
            usbReceivedAt = usb.receivedAtMs,
        ),
    )
    val wifiOwned = padGate.wifi && esp.motionOwned && esp.owner == "WIFI" && esp.ownerSession == esp.session
    val bleOwned = padGate.ble && ble.motionOwned && bleStatus?.source == 1 && bleStatus.ownerSession == bleStatus.session
    val usbOwned = padGate.usb && (usb.owner == "USB" || control.active == "USB")
    val enabled = padGate.enabled

    val hint = when {
        !enabled -> "ESP 控制链路未就绪"
        control.holding -> if (wifiOwned || bleOwned || usbOwned) "控制中 · 松手即停"
        else "正在申请运动会话：${control.handoff}"
        taskActive == true -> "自动任务运行中 · 手控由 ESP 仲裁接管"
        wifiOwned || bleOwned || usbOwned -> "手动已授权 · 按住方向即可运动"
        taskActive == null -> "任务状态读取中 · 可按住方向尝试接管"
        control.foreignOwner -> "已有其他运动会话 · 按住可尝试接管"
        else -> "按住方向自动接管并 ARM · 松手即停"
    }
    val showBleReceipt = control.mode != "USB_ONLY" && control.mode != "WIFI_ONLY" &&
        (ble.motionResult.startsWith("TAKEOVER_REJECTED") || ble.motionResult.startsWith("TAKEOVER_INVALID"))

    val gesture = remember { ManualGestureGate() }
    val startGesture = { enabled && model.prepareManualMotion() }

    DisposableEffect(model.links) {
        onDispose {
            if (model.links.holdsPress(LOCAL_OWNER)) model.links.endHold("drive closed", LOCAL_OWNER)
            model.links.releaseAll("drive closed", dev.mibot.runtime.esp.StopCallerTag.APP_LIFECYCLE_PAUSE)
        }
    }

    // --- 水平云台（仅 Yaw，严禁俯仰） ---
    val gimbalState by model.gimbalState.collectAsStateWithLifecycle()
    val gimbalYawDeg by model.gimbalYawDeg.collectAsStateWithLifecycle()
    val gimbalChannel by model.gimbalChannel.collectAsStateWithLifecycle()
    var gimbalHint by remember { mutableStateOf("") }
    val gimbalConnected = gimbalState != PhilipsGimbalController.State.DISCONNECTED &&
        gimbalState != PhilipsGimbalController.State.ERROR
    val gimbalCanDrive = canDispatchTurn(gimbalState)
    val gimbalCanStop = gimbalCanDrive || gimbalState == PhilipsGimbalController.State.ROTATING
    val gimbalCanZero = gimbalState != PhilipsGimbalController.State.ROTATING

    val blePermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { grants ->
        if (grants.values.all { it }) {
            gimbalHint = ""
            model.connectGimbal()
        } else {
            gimbalHint = "需要蓝牙权限才能连接云台"
        }
    }
    val connectGimbal = {
        val missing = if (Build.VERSION.SDK_INT >= 31) {
            listOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
                .filter { ContextCompat.checkSelfPermission(context, it) != PackageManager.PERMISSION_GRANTED }
        } else emptyList()
        if (missing.isNotEmpty()) blePermissionLauncher.launch(missing.toTypedArray())
        else {
            gimbalHint = ""
            model.connectGimbal()
        }
    }

    val colors = MiBotTheme.colors
    Column(
        modifier = modifier.testTag("drive-manual-pane"),
        verticalArrangement = Arrangement.spacedBy(MiBotSpacing.xs),
    ) {
        // 状态提示行 + 车轮降级只读跳转芯片
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(MiBotSpacing.xs),
        ) {
            Text(
                text = hint,
                style = MiBotTheme.typography.caption,
                color = if (enabled) colors.textSecondary else colors.statusStale,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f).testTag("drive-manual-hint"),
            )
            if (degradedWheels) {
                StatusBadge(
                    label = "降级 ≤$ceiling · 去维护",
                    tone = SemanticTone.WARNING,
                    modifier = Modifier
                        .clickable { navigator.openMaintenance(MaintenanceSection.HARDWARE) }
                        .testTag("drive-manual-degraded-jump"),
                )
            }
        }
        motionRefusal?.let { refusal ->
            Text(
                text = "${refusal.headline}：${refusal.nextStep}",
                style = MiBotTheme.typography.caption,
                color = colors.statusOffline,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.fillMaxWidth().testTag("drive-manual-refusal"),
            )
        }

        // 主操控区（横屏左右分列保足操控垫高度；竖屏上下排列）
        if (landscape) {
            Row(
                modifier = Modifier.fillMaxWidth().weight(1f),
                horizontalArrangement = Arrangement.spacedBy(MiBotSpacing.xs),
            ) {
                Box(
                    modifier = Modifier.weight(1f).fillMaxHeight(),
                    contentAlignment = Alignment.Center,
                ) {
                    ManualDrivePad(
                        inputMode = inputMode,
                        links = model.links,
                        gate = gesture,
                        enabled = enabled,
                        speed = level,
                        start = startGesture,
                        compact = true,
                        modifier = Modifier.fillMaxSize(),
                    )
                }
                Column(
                    modifier = Modifier
                        .width(134.dp)
                        .fillMaxHeight()
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(MiBotSpacing.xs),
                ) {
                    MiBotSegmentedBar(
                        items = DriveInputMode.entries,
                        selected = inputMode,
                        labelOf = { it.label },
                        onSelect = {
                            inputMode = it
                            prefs.edit().putString("input-mode", it.id).apply()
                        },
                        tagOf = { "drive-input-${it.id}" },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    PwmSpeedControl(
                        level = level,
                        ceiling = ceiling,
                        editing = editingPwm,
                        pwmInput = pwmInput,
                        showSlider = false,
                        onToggleEdit = {
                            editingPwm = !editingPwm
                            pwmInput = level.toString()
                        },
                        onInputChange = { if (it.length <= 3 && it.all(Char::isDigit)) pwmInput = it },
                        onApplyInput = {
                            pwmInput.toIntOrNull()?.takeIf { it in 1..ceiling }?.let {
                                speed = it.toFloat()
                                editingPwm = false
                            }
                        },
                        onSliderChange = {
                            speed = it.coerceIn(1f, ceiling.toFloat())
                            pwmInput = speed.toInt().toString()
                        },
                    )
                    if (showBleReceipt) {
                        Text(
                            text = "BLE 回执：${ble.motionResult}",
                            style = MiBotTheme.typography.caption,
                            color = colors.statusStale,
                        )
                    }
                }
            }
        } else {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(MiBotSpacing.xs),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(MiBotSpacing.xs),
                ) {
                    MiBotSegmentedBar(
                        items = DriveInputMode.entries,
                        selected = inputMode,
                        labelOf = { it.label },
                        onSelect = {
                            inputMode = it
                            prefs.edit().putString("input-mode", it.id).apply()
                        },
                        tagOf = { "drive-input-${it.id}" },
                        modifier = Modifier.width(156.dp),
                    )
                    PwmSpeedControl(
                        level = level,
                        ceiling = ceiling,
                        editing = editingPwm,
                        pwmInput = pwmInput,
                        showSlider = true,
                        onToggleEdit = {
                            editingPwm = !editingPwm
                            pwmInput = level.toString()
                        },
                        onInputChange = { if (it.length <= 3 && it.all(Char::isDigit)) pwmInput = it },
                        onApplyInput = {
                            pwmInput.toIntOrNull()?.takeIf { it in 1..ceiling }?.let {
                                speed = it.toFloat()
                                editingPwm = false
                            }
                        },
                        onSliderChange = {
                            speed = it.coerceIn(1f, ceiling.toFloat())
                            pwmInput = speed.toInt().toString()
                        },
                        modifier = Modifier.weight(1f),
                    )
                }
                Box(
                    modifier = Modifier.fillMaxWidth().height(188.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    ManualDrivePad(
                        inputMode = inputMode,
                        links = model.links,
                        gate = gesture,
                        enabled = enabled,
                        speed = level,
                        start = startGesture,
                        compact = false,
                        modifier = Modifier.fillMaxSize(),
                    )
                }
                if (showBleReceipt) {
                    Text(
                        text = "BLE 接管回执：${ble.motionResult}",
                        style = MiBotTheme.typography.caption,
                        color = colors.statusStale,
                    )
                }
            }
        }

        // 水平云台控制条（仅水平 Yaw，位于 STOP 之上）
        GimbalYawBar(
            connected = gimbalConnected,
            stateLabel = formatGimbalState(gimbalState),
            yawLabel = gimbalYawLabel(gimbalYawDeg),
            softLimitsLabel = "${formatDeg(model.gimbalYaw.softMinDeg)}~${formatDeg(model.gimbalYaw.softMaxDeg)}",
            canDrive = gimbalCanDrive,
            canStop = gimbalCanStop,
            canZero = gimbalCanZero,
            feedbackHint = gimbalHint,
            onConnect = connectGimbal,
            onTurnLeft = {
                gimbalHint = formatGimbalOutcome(model.rotateGimbal(45f, clockwise = false, channel = gimbalChannel))
            },
            onTurnRight = {
                gimbalHint = formatGimbalOutcome(model.rotateGimbal(45f, clockwise = true, channel = gimbalChannel))
            },
            onRecenter = { gimbalHint = formatGimbalOutcome(model.recenterGimbal()) },
            onStop = { model.stopGimbal() },
            onSetZero = {
                gimbalHint = if (model.setGimbalZeroPoint()) "已将当前角度设为零点（纯软件）"
                else "云台转动中，无法设零点"
            },
        )
    }
}

@Composable
private fun PwmSpeedControl(
    level: Int,
    ceiling: Int,
    editing: Boolean,
    pwmInput: String,
    showSlider: Boolean,
    onToggleEdit: () -> Unit,
    onInputChange: (String) -> Unit,
    onApplyInput: () -> Unit,
    onSliderChange: (Float) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MiBotTheme.colors
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(MiBotSpacing.xxs)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text("速度 PWM", style = MiBotTheme.typography.caption, color = colors.textSecondary)
            TextButton(
                onClick = onToggleEdit,
                contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp),
                modifier = Modifier.height(28.dp).testTag("drive-pwm-edit-toggle"),
            ) {
                Text(
                    text = "$level / $ceiling ✎",
                    style = MiBotTheme.typography.telemetrySm,
                    color = colors.accentPrimary,
                )
            }
        }
        if (showSlider) {
            Slider(
                value = level.toFloat().coerceIn(1f, ceiling.toFloat()),
                onValueChange = onSliderChange,
                valueRange = 1f..ceiling.toFloat(),
                colors = SliderDefaults.colors(
                    thumbColor = colors.accentPrimary,
                    activeTrackColor = colors.accentPrimary,
                ),
                modifier = Modifier.semantics { contentDescription = "驾驶 PWM 速度上限 $level / $ceiling" },
            )
        } else {
            Text(
                text = "占空比 ${"%.0f".format(level * 100f / 255f)}%",
                style = MiBotTheme.typography.caption,
                color = colors.textMuted,
            )
        }
        if (editing) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(MiBotSpacing.xxs),
            ) {
                OutlinedTextField(
                    value = pwmInput,
                    onValueChange = onInputChange,
                    label = { Text("1–$ceiling", style = MiBotTheme.typography.caption) },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.weight(1f).testTag("drive-pwm-input"),
                )
                Button(
                    onClick = onApplyInput,
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                    modifier = Modifier.height(36.dp).testTag("drive-pwm-apply"),
                ) {
                    Text("应用", style = MiBotTheme.typography.label)
                }
            }
        }
    }
}

@Composable
private fun ManualDrivePad(
    inputMode: DriveInputMode,
    links: DualLinkController,
    gate: ManualGestureGate,
    enabled: Boolean,
    speed: Int,
    start: () -> Boolean,
    compact: Boolean,
    modifier: Modifier = Modifier,
) {
    if (inputMode == DriveInputMode.JOYSTICK) {
        DriveJoystick(
            links = links,
            gate = gate,
            enabled = enabled,
            speed = speed,
            start = start,
            modifier = modifier,
        )
    } else {
        DriveDirectionPad(
            links = links,
            gate = gate,
            enabled = enabled,
            speed = speed,
            start = start,
            compact = compact,
            modifier = modifier,
        )
    }
}

private data class PadCell(val glyph: String, val name: String, val left: Int, val right: Int)

@Composable
private fun DriveDirectionPad(
    links: DualLinkController,
    gate: ManualGestureGate,
    enabled: Boolean,
    speed: Int,
    start: () -> Boolean,
    compact: Boolean,
    modifier: Modifier = Modifier,
) {
    val colors = MiBotTheme.colors
    // 左右转采用原地旋转（左右轮异号），左前/右前/左后/右后采用同号差速走圆弧
    val cells = listOf(
        PadCell("↖", "左前", speed / 2, speed),
        PadCell("↑", "前进", speed, speed),
        PadCell("↗", "右前", speed, speed / 2),
        PadCell("←", "左转", -speed, speed),
        null,
        PadCell("→", "右转", speed, -speed),
        PadCell("↙", "左后", -speed / 2, -speed),
        PadCell("↓", "后退", -speed, -speed),
        PadCell("↘", "右后", -speed, -speed / 2),
    )

    BoxWithConstraints(modifier = modifier.testTag("drive-direction-pad"), contentAlignment = Alignment.Center) {
        val maxCell = if (compact) 56.dp else 64.dp
        val byHeight = (maxHeight - 8.dp) / 3
        val byWidth = (maxWidth - 8.dp) / 3
        val cellSize = minOf(maxCell, byHeight, byWidth).coerceAtLeast(28.dp)
        val showName = cellSize >= 44.dp

        Column(
            verticalArrangement = Arrangement.spacedBy(4.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            cells.chunked(3).forEach { row ->
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    row.forEach { cell ->
                        if (cell == null) {
                            Box(
                                modifier = Modifier.size(cellSize),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(
                                    text = "松手\n即停",
                                    style = MiBotTheme.typography.caption,
                                    color = colors.textMuted,
                                )
                            }
                        } else {
                            DriveHoldCell(
                                links = links,
                                gate = gate,
                                cell = cell,
                                enabled = enabled,
                                start = start,
                                showName = showName,
                                modifier = Modifier.size(cellSize),
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun DriveHoldCell(
    links: DualLinkController,
    gate: ManualGestureGate,
    cell: PadCell,
    enabled: Boolean,
    start: () -> Boolean,
    showName: Boolean,
    modifier: Modifier,
) {
    val colors = MiBotTheme.colors
    val currentStart by rememberUpdatedState(start)
    val latestCell by rememberUpdatedState(cell)
    var held by remember { mutableStateOf(false) }
    var started by remember { mutableStateOf(false) }

    LaunchedEffect(cell.left, cell.right, held) {
        if (held) links.beginHold(MotionIntent.Drive(cell.left, cell.right), LOCAL_OWNER)
    }
    fun release() {
        if (held) links.endHold("release", LOCAL_OWNER)
        held = false
        if (started) gate.end()
        started = false
    }
    DisposableEffect(links) { onDispose { release() } }

    Surface(
        modifier = modifier
            .semantics {
                contentDescription = cell.name
                if (!enabled) disabled()
            }
            .pointerInput(enabled, cell.name) {
                try {
                    detectTapGestures(
                        onPress = {
                            started = enabled && gate.begin { currentStart() }
                            if (!started) {
                                Log.i("MiBotPad", "PRESS_DROPPED enabled=$enabled")
                                return@detectTapGestures
                            }
                            held = links.beginHold(MotionIntent.Drive(latestCell.left, latestCell.right), LOCAL_OWNER)
                            if (!held) {
                                Log.i("MiBotPad", "HOLD_REFUSED")
                                release()
                                return@detectTapGestures
                            }
                            try {
                                tryAwaitRelease()
                            } finally {
                                release()
                            }
                        },
                    )
                } finally {
                    release()
                }
            },
        color = if (held) colors.accentContainer else colors.surfaceSunken,
        shape = RoundedCornerShape(MiBotRadius.sm),
        border = BorderStroke(1.dp, if (held) colors.accentPrimary else colors.borderSubtle),
    ) {
        Column(
            modifier = Modifier.fillMaxSize(),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            Text(
                text = cell.glyph,
                style = MiBotTheme.typography.sectionTitle,
                color = if (enabled) colors.accentPrimary else colors.textMuted,
            )
            if (showName) {
                Text(
                    text = cell.name,
                    style = MiBotTheme.typography.caption,
                    color = colors.textSecondary,
                    maxLines = 1,
                )
            }
        }
    }
}

@Composable
private fun DriveJoystick(
    links: DualLinkController,
    gate: ManualGestureGate,
    enabled: Boolean,
    speed: Int,
    start: () -> Boolean,
    modifier: Modifier = Modifier,
) {
    val colors = MiBotTheme.colors
    val currentStart by rememberUpdatedState(start)
    val latestSpeed by rememberUpdatedState(speed)
    val hold = remember(links, gate) {
        PadHoldSession(
            endHold = { reason -> links.endHold(reason, LOCAL_OWNER) },
            endGate = { gate.end() },
        )
    }
    var pos by remember { mutableStateOf(Offset.Zero) }
    var held by remember { mutableStateOf(false) }

    fun release(reason: String) {
        hold.release(reason)
        held = hold.held
        pos = Offset.Zero
    }

    LaunchedEffect(speed, held) {
        if (held) {
            val (l, r) = JoystickMath.drive(pos.x, -pos.y, latestSpeed)
            links.beginHold(MotionIntent.Drive(l, r), LOCAL_OWNER)
        }
    }
    DisposableEffect(links) { onDispose { release("joystick disposed") } }

    Canvas(
        modifier = modifier
            .testTag("drive-joystick")
            .semantics {
                contentDescription = "虚拟摇杆"
                if (!enabled) disabled()
            }
            .pointerInput(enabled) {
                try {
                    detectDragGestures(
                        onDragStart = {
                            if (!enabled || !hold.beginGate { currentStart() }) {
                                Log.i("MiBotPad", "JOYSTICK_PRESS_DROPPED enabled=$enabled")
                            }
                        },
                        onDragEnd = { release("joystick release") },
                        onDragCancel = { release("joystick cancel") },
                    ) { change, _ ->
                        if (!hold.gateHeld) return@detectDragGestures
                        if (held && !gate.continueWhileOwned(links.holdsPress(LOCAL_OWNER))) {
                            release("joystick ownership lost")
                            return@detectDragGestures
                        }
                        if (links.stopLatch?.invoke() == true) {
                            release("joystick stop latch")
                            return@detectDragGestures
                        }
                        change.consume()
                        val press = JoystickMath.press(
                            change.position.x,
                            change.position.y,
                            size.width.toFloat(),
                            size.height.toFloat(),
                        )
                        pos = Offset(press.x, -press.y)
                        if (press.inDeadZone) {
                            if (held) links.endHold("joystick center", LOCAL_OWNER)
                            hold.markHeld(false)
                            held = false
                        } else {
                            val (l, r) = JoystickMath.drive(press.x, press.y, latestSpeed)
                            val heldNow = links.beginHold(MotionIntent.Drive(l, r), LOCAL_OWNER)
                            hold.markHeld(heldNow)
                            held = heldNow
                            if (!heldNow) release("joystick refused")
                        }
                    }
                } finally {
                    release("joystick gesture cancelled")
                }
            },
    ) {
        val r = size.minDimension / 2f
        val ringColor = if (enabled) colors.accentPrimary else colors.statusOffline
        drawCircle(colors.surfaceSunken, r)
        drawCircle(colors.borderSubtle, r, style = Stroke(width = 1.5.dp.toPx()))
        drawCircle(ringColor.copy(alpha = 0.25f), r * 0.72f, style = Stroke(width = 2.dp.toPx()))
        drawCircle(colors.borderSubtle.copy(alpha = 0.55f), r * 0.42f)
        drawCircle(
            color = ringColor,
            radius = r * 0.24f,
            center = Offset(center.x + pos.x * r * 0.70f, center.y + pos.y * r * 0.70f),
        )
    }
}

private fun formatGimbalState(state: PhilipsGimbalController.State): String = when (state) {
    PhilipsGimbalController.State.DISCONNECTED -> "未连接"
    PhilipsGimbalController.State.CONNECTING -> "连接中"
    PhilipsGimbalController.State.READY -> "就绪"
    PhilipsGimbalController.State.ROTATING -> "转动中"
    PhilipsGimbalController.State.DONE -> "已完成"
    PhilipsGimbalController.State.ERROR -> "错误"
}

private fun formatGimbalOutcome(outcome: GimbalTurnController.Outcome): String = when (outcome) {
    is GimbalTurnController.Outcome.Sent ->
        if (outcome.clamped) "已下发 ${formatDeg(outcome.turnDeg)}（触发软限位已截断）"
        else "已下发 ${formatDeg(outcome.turnDeg)}"
    is GimbalTurnController.Outcome.Refused -> outcome.reason
}

private fun formatDeg(value: Double): String {
    val rounded = (value * 10.0).roundToLong() / 10.0
    return if (rounded == rounded.toLong().toDouble()) "${rounded.toLong()}°" else "$rounded°"
}