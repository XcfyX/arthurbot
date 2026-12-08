package dev.mibot.runtime.ui.maintenance

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.mibot.core.link.EspGateStatus
import dev.mibot.runtime.RobotViewModel
import dev.mibot.runtime.esp.DegradedWheels
import dev.mibot.runtime.esp.UsbWheelModeSnapshot
import dev.mibot.runtime.esp.WheelModeLink
import dev.mibot.runtime.esp.WheelModeState
import dev.mibot.runtime.ui.MotionCalibrationDraft
import dev.mibot.runtime.ui.chassisStatusLabel
import dev.mibot.runtime.ui.design.AckActionButton
import dev.mibot.runtime.ui.design.AckActionState
import dev.mibot.runtime.ui.design.AckButtonStyle
import dev.mibot.runtime.ui.design.ConfirmDestructiveDialog
import dev.mibot.runtime.ui.design.MiBotRadius
import dev.mibot.runtime.ui.design.MiBotSpacing
import dev.mibot.runtime.ui.design.MiBotTheme
import dev.mibot.runtime.ui.design.SemanticTone
import dev.mibot.runtime.ui.design.StatusBadge
import dev.mibot.runtime.ui.design.TelemetryFreshness
import dev.mibot.runtime.ui.design.TelemetryValueTile
import dev.mibot.runtime.ui.design.WorkspaceSectionCard
import dev.mibot.runtime.ui.shell.isShellTelemetryFresh
import kotlinx.coroutines.launch
import java.util.Locale

private val WheelDisplayNames = listOf("左前", "左后", "右前", "右后")

/**
 * 维护分类 A：车体硬件与标定。
 * - 卡 1：车轮降级模式（全 App 唯一完整编辑位，已补齐 USB 快照）；
 * - 卡 2：运动参数维护与计数闸（归宿原孤儿 MiBotCalibrationExperience，绝不乐观更新，失败自动回滚）；
 * - 卡 3：深度遥测与健康诊断（四轮速度闭环、BLE 5Hz 通知统计、USB 底层态、手机硬件资源）。
 */
@Composable
fun MaintenanceHardwarePane(
    model: RobotViewModel,
    nowMs: Long,
    modifier: Modifier = Modifier,
) {
    val esp by model.esp.state.collectAsStateWithLifecycle()
    val ble by model.espBle.state.collectAsStateWithLifecycle()
    val usb by model.usbEsp.state.collectAsStateWithLifecycle()
    val control by model.links.view.collectAsStateWithLifecycle()

    val usbFresh = usb.connection == "CONNECTED" &&
        isShellTelemetryFresh(maxOf(usb.receivedAtMs, usb.lastControlAckAtMs), nowMs, 2_000L)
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
        control.active,
        esp,
        control.wifiFresh,
        ble,
        mode = control.mode,
        usb = usbWheelSnapshot,
    )

    val activeSpeedFault = control.wifiFresh &&
        esp.speedFault.any { it.isNotBlank() && it != "NONE" && it != "OK" }

    Column(
        modifier = modifier
            .verticalScroll(rememberScrollState())
            .testTag("maintenance-hardware-pane"),
        verticalArrangement = Arrangement.spacedBy(MiBotSpacing.xs),
    ) {
        WheelModeEditorCard(
            state = wheelMode,
            controlMode = control.mode,
            hasActiveSpeedFault = activeSpeedFault,
            onSelectMask = { model.setWheelMode(it) },
            onClearWheelFault = { model.clearWheelFault() },
        )
        MotionCalibrationCard(model = model)
        DeepTelemetryCard(model = model, nowMs = nowMs)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun WheelModeEditorCard(
    state: WheelModeState,
    controlMode: String,
    hasActiveSpeedFault: Boolean,
    onSelectMask: (Int) -> Unit,
    onClearWheelFault: () -> Unit,
) {
    val colors = MiBotTheme.colors
    val canSwitch = state.commandReachable
    val mask = DegradedWheels.sanitize(state.mask)
    val modeLabel = if (state.maskKnown) DegradedWheels.modeText(mask) else "未知（当前链路不上报掩码）"

    WorkspaceSectionCard(
        modifier = Modifier.testTag("maintenance-wheel-mode-card"),
        title = "车轮降级模式（WHEELMASK）",
        subtitle = "全 App 唯一编辑位；提交后等待固件回执与下一帧 STATUS 确认，不做乐观更新。",
        trailing = {
            StatusBadge(
                label = modeLabel,
                tone = when {
                    !state.commandReachable -> SemanticTone.OFFLINE
                    state.degraded -> SemanticTone.WARNING
                    else -> SemanticTone.ONLINE
                },
                leadingDot = true,
            )
        },
    ) {
        val speedDisabled = DegradedWheels.disabledFieldText(state.wheelDisabled)
        val maskNames = DegradedWheels.maskedNames(mask)
        Text(
            text = when {
                speedDisabled == null -> "固件速度层禁用：无（或未上报）"
                speedDisabled != maskNames && state.maskKnown ->
                    "固件回报不一致：掩码 $maskNames / 速度层 $speedDisabled（以固件为准）"
                else -> "固件速度层禁用：$speedDisabled"
            },
            style = MiBotTheme.typography.caption,
            color = if (speedDisabled != null && speedDisabled != maskNames && state.maskKnown) {
                colors.statusWarning
            } else {
                colors.textSecondary
            },
        )

        val suspectLine = DegradedWheels.suspectText(state.autoSuspect)
        if (suspectLine != null || hasActiveSpeedFault) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(MiBotSpacing.xs),
            ) {
                Text(
                    text = suspectLine ?: "检测到轮速闭环故障（轮速恢复正常后会自动解除，也可手动清除）",
                    style = MiBotTheme.typography.caption,
                    color = colors.statusWarning,
                    modifier = Modifier
                        .weight(1f)
                        .testTag("maintenance-wheel-suspect"),
                )
                OutlinedButton(
                    onClick = onClearWheelFault,
                    enabled = canSwitch,
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                    modifier = Modifier.testTag("maintenance-wheel-clear-fault"),
                ) {
                    Text("解除报警")
                }
            }
        }

        Text("四轮", style = MiBotTheme.typography.caption, color = colors.textMuted)
        FilterChip(
            selected = mask == 0,
            enabled = canSwitch,
            onClick = { onSelectMask(0) },
            label = { Text("四轮全开") },
            modifier = Modifier.testTag("maintenance-wheel-four"),
        )

        Text("三轮降级（选择被屏蔽的一只轮）", style = MiBotTheme.typography.caption, color = colors.textMuted)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(MiBotSpacing.xs)) {
            DegradedWheels.wheelNames.forEachIndexed { index, name ->
                FilterChip(
                    selected = mask == (1 shl index),
                    enabled = canSwitch,
                    onClick = { onSelectMask(1 shl index) },
                    label = { Text(name) },
                    modifier = Modifier.testTag("maintenance-wheel-three-$name"),
                )
            }
        }

        Text("二轮降级（每侧各屏蔽一只轮）", style = MiBotTheme.typography.caption, color = colors.textMuted)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(MiBotSpacing.xs)) {
            DegradedWheels.twoWheelChoices.forEach { choice ->
                FilterChip(
                    selected = mask == choice.mask,
                    enabled = canSwitch,
                    onClick = { onSelectMask(choice.mask) },
                    label = { Text(choice.label.removePrefix("二轮（").removeSuffix("）")) },
                    modifier = Modifier.testTag("maintenance-wheel-two-${choice.mask}"),
                )
            }
        }

        if (state.degraded) {
            Text(
                text = "降级限速：PWM ≤ ${state.manualPwmCeiling}（固件上报）；自动规划、探索、回家已停用，手动驾驶可用。",
                style = MiBotTheme.typography.caption,
                color = colors.statusWarning,
            )
        }

        when {
            state.receipt.startsWith("WHEELMASK_REJECTED") -> Text(
                text = "切换未生效：${state.receipt.removePrefix("WHEELMASK_REJECTED:")}",
                style = MiBotTheme.typography.caption,
                color = colors.statusDanger,
                modifier = Modifier.testTag("maintenance-wheel-receipt"),
            )
            state.receipt == "SENT_NOT_ACKNOWLEDGED" -> Text(
                text = "已发送切换请求，等待 ESP 回执…",
                style = MiBotTheme.typography.caption,
                color = colors.textSecondary,
            )
            state.receipt == "WHEELMASK_ACKNOWLEDGED" -> Text(
                text = "固件已回执，等待下一帧状态确认…",
                style = MiBotTheme.typography.caption,
                color = colors.textSecondary,
            )
        }

        if (!state.commandReachable) {
            Text(
                text = if (controlMode == "USB_ONLY") {
                    "当前为 USB_ONLY 模式；WHEELMASK 仅经 Wi-Fi 或 BLE 下发，请切换链路后再改。"
                } else {
                    "连接 ESP（Wi-Fi 或 BLE）后可切换驱动模式。"
                },
                style = MiBotTheme.typography.caption,
                color = colors.textMuted,
            )
        } else if (!state.maskKnown) {
            Text(
                text = "当前链路不回读掩码；仍可下发，生效结果以固件回执与下一帧状态为准。",
                style = MiBotTheme.typography.caption,
                color = colors.textMuted,
            )
        }
    }
}

/**
 * 运动参数维护与 ESP 计数闸（严格按原孤儿 MiBotCalibrationExperience 真实字段重建，不启动运动）。
 */
@Composable
private fun MotionCalibrationCard(model: RobotViewModel) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val colors = MiBotTheme.colors

    val esp by model.esp.state.collectAsStateWithLifecycle()
    val gate by model.esp.gate.collectAsStateWithLifecycle()
    val feedback by model.esp.calibrationFeedback.collectAsStateWithLifecycle()
    val connected = esp.connection == "CONNECTED"

    val initialDraft = remember { MotionCalibrationDraft.load(context) }
    var confirmedDraft by remember { mutableStateOf(initialDraft) }
    var cpr by remember { mutableStateOf((0..3).map { initialDraft.cpr[it].toString() }) }
    var diameter by remember { mutableStateOf((0..3).map { initialDraft.diameterMm[it].toString() }) }
    var compensation by remember { mutableStateOf((0..3).map { initialDraft.compensationPermille[it].toString() }) }
    var measured by remember { mutableStateOf(initialDraft.asserted) }
    var saveState by remember { mutableStateOf<AckActionState>(AckActionState.Idle) }
    var resetState by remember { mutableStateOf<AckActionState>(AckActionState.Idle) }
    var showResetDialog by remember { mutableStateOf(false) }

    fun applyDraft(target: MotionCalibrationDraft) {
        cpr = (0..3).map { target.cpr[it].toString() }
        diameter = (0..3).map { target.diameterMm[it].toString() }
        compensation = (0..3).map { target.compensationPermille[it].toString() }
        measured = target.asserted
    }

    val busy = saveState is AckActionState.Submitting || resetState is AckActionState.Submitting

    WorkspaceSectionCard(
        modifier = Modifier.testTag("maintenance-calibration-card"),
        title = "运动参数维护与计数闸",
        subtitle = "${chassisStatusLabel(model.bodyIsSimulated)} · 本页不 ARM、不续租、不输出电机指令。",
        trailing = {
            StatusBadge(
                label = when {
                    !connected -> "未连接"
                    gate == null -> "未读取"
                    gate!!.gateEnabled -> "计数闸开启"
                    else -> "计数闸关闭"
                },
                tone = when {
                    !connected -> SemanticTone.OFFLINE
                    gate?.gateEnabled == true -> SemanticTone.ONLINE
                    gate != null -> SemanticTone.STALE
                    else -> SemanticTone.NEUTRAL
                },
            )
        },
    ) {
        Text(
            text = if (!connected) {
                "未连接 ESP：板端标定与计数闸状态未知。"
            } else {
                gate?.let { g ->
                    val qual = if (g.qualified) "固件判定合格" else "未合格：${g.refusalText()}"
                    "闸门${if (g.gateEnabled) "开启" else "关闭"} · $qual · 已测轮位：${maskToWheelNames(g.calibratedMask)}"
                } ?: "尚未读取板端状态，请点击「读取状态」。"
            },
            style = MiBotTheme.typography.caption,
            color = colors.textSecondary,
            modifier = Modifier.testTag("maintenance-calibration-gate-status"),
        )
        if (feedback.isNotBlank()) {
            Text("板端反馈：$feedback", style = MiBotTheme.typography.caption, color = colors.textPrimary)
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(MiBotSpacing.xs),
        ) {
            OutlinedButton(
                onClick = model.esp::readGateStatus,
                enabled = connected,
                shape = RoundedCornerShape(MiBotRadius.sm),
                contentPadding = PaddingValues(horizontal = MiBotSpacing.xs, vertical = 0.dp),
                modifier = Modifier.weight(1f).height(34.dp).testTag("maintenance-calibration-read-gate"),
            ) { Text("读取状态", style = MiBotTheme.typography.label) }
            Button(
                onClick = model.esp::openCountGate,
                enabled = connected && gate != null,
                shape = RoundedCornerShape(MiBotRadius.sm),
                contentPadding = PaddingValues(horizontal = MiBotSpacing.xs, vertical = 0.dp),
                modifier = Modifier.weight(1f).height(34.dp).testTag("maintenance-calibration-open-gate"),
            ) { Text("请求开闸", style = MiBotTheme.typography.label) }
            OutlinedButton(
                onClick = model.esp::closeCountGate,
                enabled = connected,
                shape = RoundedCornerShape(MiBotRadius.sm),
                contentPadding = PaddingValues(horizontal = MiBotSpacing.xs, vertical = 0.dp),
                modifier = Modifier.weight(1f).height(34.dp).testTag("maintenance-calibration-close-gate"),
            ) { Text("关闸", style = MiBotTheme.typography.label) }
        }
        Text(
            text = "是否允许开闸由固件根据硬件、故障、watchdog 与标定记录决定，App 不代替判定。",
            style = MiBotTheme.typography.caption,
            color = colors.textMuted,
        )

        HorizontalDivider(color = colors.borderSubtle)

        Text(
            text = "四轮参数（默认候选 2800 CPR / 43 mm / 1000‰；须实测并勾选确认）",
            style = MiBotTheme.typography.label,
            color = colors.textPrimary,
        )

        WheelDisplayNames.forEachIndexed { idx, name ->
            Column(verticalArrangement = Arrangement.spacedBy(MiBotSpacing.xxs)) {
                Text(name, style = MiBotTheme.typography.caption, color = colors.textSecondary)
                Row(horizontalArrangement = Arrangement.spacedBy(MiBotSpacing.xs)) {
                    CalibrationNumberInput("CPR", cpr[idx], Modifier.weight(1f)) {
                        cpr = cpr.toMutableList().also { list -> list[idx] = it }
                    }
                    CalibrationNumberInput("轮径 mm", diameter[idx], Modifier.weight(1f)) {
                        diameter = diameter.toMutableList().also { list -> list[idx] = it }
                    }
                    CalibrationNumberInput("补偿 ‰", compensation[idx], Modifier.weight(1f)) {
                        compensation = compensation.toMutableList().also { list -> list[idx] = it }
                    }
                }
            }
        }

        Row(verticalAlignment = Alignment.CenterVertically) {
            Checkbox(
                checked = measured,
                onCheckedChange = { measured = it },
                modifier = Modifier.testTag("maintenance-calibration-asserted"),
            )
            Text(
                text = "我已实测以上所有轮位参数",
                style = MiBotTheme.typography.body,
                color = colors.textPrimary,
            )
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(MiBotSpacing.xs),
        ) {
            AckActionButton(
                label = "保存到 ESP",
                state = saveState,
                enabled = connected && !busy,
                showInlineFeedback = false,
                testTag = "maintenance-calibration-save",
                onClick = {
                    val parsed = parseCalibrationTriple(cpr, diameter, compensation)
                    if (parsed == null) {
                        saveState = AckActionState.Failed(
                            "请填写有效整数：CPR ${EspGateStatus.CPR_RANGE}，轮径 ${EspGateStatus.DIAMETER_MM_RANGE} mm，补偿 ${EspGateStatus.COMPENSATION_PERMILLE_RANGE}‰。",
                        )
                        return@AckActionButton
                    }
                    val candidate = MotionCalibrationDraft(parsed.first, parsed.second, parsed.third, measured)
                    saveState = AckActionState.Submitting
                    resetState = AckActionState.Idle
                    scope.launch {
                        val outcome = model.esp.saveWheelCalibrationAwait(
                            candidate.cpr,
                            candidate.diameterMm,
                            candidate.compensationPermille,
                            candidate.asserted,
                            closedLoop = true,
                        )
                        if (outcome.ok) {
                            candidate.save(context)
                            confirmedDraft = candidate
                            saveState = AckActionState.Confirmed("参数已写入 ESP（固件会自动关闸）")
                        } else {
                            applyDraft(calibrationRollbackBaseline(model.esp.gate.value, confirmedDraft))
                            saveState = AckActionState.Failed("保存失败（${outcome.reason}），已回滚显示")
                        }
                    }
                },
                modifier = Modifier.weight(1f),
            )
            AckActionButton(
                label = "恢复未测量候选",
                state = resetState,
                enabled = connected && !busy,
                style = AckButtonStyle.OUTLINED,
                showInlineFeedback = false,
                testTag = "maintenance-calibration-reset",
                onClick = { showResetDialog = true },
                modifier = Modifier.weight(1f),
            )
        }

        val combinedFeedback = listOf(saveState, resetState).firstOrNull {
            it is AckActionState.Confirmed || it is AckActionState.Failed
        }
        when (combinedFeedback) {
            is AckActionState.Confirmed -> Text(
                text = combinedFeedback.message,
                style = MiBotTheme.typography.caption,
                color = colors.statusOnline,
            )
            is AckActionState.Failed -> Text(
                text = combinedFeedback.reason,
                style = MiBotTheme.typography.caption,
                color = colors.statusDanger,
            )
            else -> Unit
        }
    }

    if (showResetDialog) {
        ConfirmDestructiveDialog(
            title = "恢复未测量候选参数",
            message = "确认向 ESP 发送复位请求，把四轮标定参数恢复为默认未测量候选值？",
            confirmLabel = "确认恢复",
            onConfirm = {
                showResetDialog = false
                resetState = AckActionState.Submitting
                saveState = AckActionState.Idle
                scope.launch {
                    val outcome = model.esp.resetStoredCalibrationAwait()
                    if (outcome.ok) {
                        val defaultDraft = MotionCalibrationDraft()
                        defaultDraft.save(context)
                        confirmedDraft = defaultDraft
                        applyDraft(defaultDraft)
                        resetState = AckActionState.Confirmed("已恢复未测量候选参数")
                    } else {
                        applyDraft(calibrationRollbackBaseline(model.esp.gate.value, confirmedDraft))
                        resetState = AckActionState.Failed("恢复失败（${outcome.reason}），已回滚显示")
                    }
                }
            },
            onDismiss = { showResetDialog = false },
        )
    }
}

@Composable
private fun CalibrationNumberInput(
    label: String,
    value: String,
    modifier: Modifier,
    onChange: (String) -> Unit,
) {
    OutlinedTextField(
        value = value,
        onValueChange = onChange,
        label = { Text(label, style = MiBotTheme.typography.caption) },
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
        modifier = modifier,
    )
}

/**
 * 深度遥测与健康诊断（只读）：四轮速度闭环、BLE 5Hz 到达率、USB 底层状态、手机端资源与温控。
 */
@Composable
private fun DeepTelemetryCard(
    model: RobotViewModel,
    nowMs: Long,
) {
    val wifi by model.esp.state.collectAsStateWithLifecycle()
    val notifyStats by model.espBle.odomNotifyStats.collectAsStateWithLifecycle()
    val usbDiag by model.usb.state.collectAsStateWithLifecycle()
    val world by model.world.state.collectAsStateWithLifecycle()
    val colors = MiBotTheme.colors

    val wifiFresh = wifi.connection == "CONNECTED" && isShellTelemetryFresh(wifi.receivedAt, nowMs, 2_000L)
    val wheelFreshness = when {
        wifiFresh -> TelemetryFreshness.FRESH
        wifi.receivedAt > 0L -> TelemetryFreshness.STALE
        else -> TelemetryFreshness.UNAVAILABLE
    }

    WorkspaceSectionCard(
        modifier = Modifier.testTag("maintenance-deep-telemetry-card"),
        title = "深度遥测与健康诊断（只读）",
        subtitle = "面向排障的原始计数与资源指标。",
    ) {
        Text("四轮速度闭环（ESP Wi-Fi）", style = MiBotTheme.typography.label, color = colors.textPrimary)
        Row(horizontalArrangement = Arrangement.spacedBy(MiBotSpacing.xxs)) {
            listOf(0, 2).forEach { idx ->
                ClosedLoopWheelTile(idx, wifi.measuredCps.getOrNull(idx), wifi.targetCps.getOrNull(idx), wifi.speedFault.getOrNull(idx), wheelFreshness, Modifier.weight(1f))
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(MiBotSpacing.xxs)) {
            listOf(1, 3).forEach { idx ->
                ClosedLoopWheelTile(idx, wifi.measuredCps.getOrNull(idx), wifi.targetCps.getOrNull(idx), wifi.speedFault.getOrNull(idx), wheelFreshness, Modifier.weight(1f))
            }
        }

        HorizontalDivider(color = colors.borderSubtle)

        Text("BLE 5Hz 里程通知到达统计", style = MiBotTheme.typography.label, color = colors.textPrimary)
        Row(horizontalArrangement = Arrangement.spacedBy(MiBotSpacing.xxs)) {
            TelemetryValueTile(
                label = "累计收包 / 唯一",
                value = "${notifyStats.received} / ${notifyStats.uniqueSampleTimes}",
                freshness = if (notifyStats.received > 0) TelemetryFreshness.FRESH else TelemetryFreshness.UNAVAILABLE,
                modifier = Modifier.weight(1f),
            )
            TelemetryValueTile(
                label = "序号丢失 / 最新",
                value = "${notifyStats.missedSequenceCount} / ${notifyStats.lastSequence ?: "—"}",
                freshness = if (notifyStats.lastSequence != null) TelemetryFreshness.FRESH else TelemetryFreshness.UNAVAILABLE,
                modifier = Modifier.weight(1f),
            )
        }

        HorizontalDivider(color = colors.borderSubtle)

        Text("USB 串口诊断与手机运行健康", style = MiBotTheme.typography.label, color = colors.textPrimary)
        val phone = world.phone
        val uptimeSec = (world.system.uptimeMs / 1_000L).coerceAtLeast(0L)
        Row(horizontalArrangement = Arrangement.spacedBy(MiBotSpacing.xxs)) {
            TelemetryValueTile(
                label = "电池温度 / 温控",
                value = phone.batteryTemperatureC?.let { String.format(Locale.US, "%.1f°C", it) } ?: "—",
                secondaryText = phone.thermalStatus?.let { "等级 $it" } ?: "温控未知",
                freshness = if (phone.batteryTemperatureC != null) TelemetryFreshness.FRESH else TelemetryFreshness.UNAVAILABLE,
                modifier = Modifier.weight(1f),
            )
            TelemetryValueTile(
                label = "进程内存 / CPU",
                value = phone.processPssMb?.let { String.format(Locale.US, "%.0f MB", it) } ?: "—",
                secondaryText = phone.processCpuPercent?.let { String.format(Locale.US, "CPU %.1f%%", it) } ?: "CPU 未知",
                freshness = if (phone.processPssMb != null) TelemetryFreshness.FRESH else TelemetryFreshness.UNAVAILABLE,
                modifier = Modifier.weight(1f),
            )
            TelemetryValueTile(
                label = "USB / 运行态",
                value = usbDiag.status.name,
                secondaryText = "${world.system.runtimeState.name} · ${uptimeSec}s",
                freshness = TelemetryFreshness.FRESH,
                modifier = Modifier.weight(1f),
            )
        }
    }
}

@Composable
private fun ClosedLoopWheelTile(
    index: Int,
    measured: Double?,
    target: Double?,
    fault: String?,
    freshness: TelemetryFreshness,
    modifier: Modifier = Modifier,
) {
    val valStr = if (measured != null && target != null) {
        String.format(Locale.US, "%.0f / %.0f", measured, target)
    } else "—"
    val faultLabel = fault?.takeIf { it.isNotBlank() && it != "NONE" && it != "OK" }?.let { "故障：$it" } ?: "无故障"
    TelemetryValueTile(
        label = "${WheelDisplayNames[index]}（实测/目标 cps）",
        value = valStr,
        secondaryText = if (freshness == TelemetryFreshness.UNAVAILABLE) "等待遥测" else faultLabel,
        freshness = if (measured != null) freshness else TelemetryFreshness.UNAVAILABLE,
        modifier = modifier,
    )
}

private fun parseCalibrationTriple(
    cpr: List<String>,
    diameter: List<String>,
    compensation: List<String>,
): Triple<List<Int>, List<Int>, List<Int>>? {
    fun parseRange(values: List<String>, range: IntRange): List<Int>? =
        values.map { it.trim().toIntOrNull() }
            .takeIf { it.size == 4 && it.all { n -> n != null && n in range } }
            ?.map { it!! }
    val c = parseRange(cpr, EspGateStatus.CPR_RANGE) ?: return null
    val d = parseRange(diameter, EspGateStatus.DIAMETER_MM_RANGE) ?: return null
    val p = parseRange(compensation, EspGateStatus.COMPENSATION_PERMILLE_RANGE) ?: return null
    return Triple(c, d, p)
}

private fun maskToWheelNames(mask: Int): String = WheelDisplayNames
    .filterIndexed { index, _ -> mask and (1 shl index) != 0 }
    .ifEmpty { listOf("无") }
    .joinToString("、")

private fun calibrationRollbackBaseline(
    gate: EspGateStatus?,
    confirmed: MotionCalibrationDraft,
): MotionCalibrationDraft = if (gate != null) {
    MotionCalibrationDraft(
        cpr = gate.cpr.toList(),
        diameterMm = gate.diameterMm.toList(),
        compensationPermille = gate.compensationPermille.toList(),
        asserted = gate.allWheelsCalibrated,
    )
} else {
    confirmed
}