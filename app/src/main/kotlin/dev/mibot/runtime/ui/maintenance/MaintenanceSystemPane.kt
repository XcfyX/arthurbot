package dev.mibot.runtime.ui.maintenance

import android.app.Activity
import android.content.Intent
import android.view.WindowManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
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
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.mibot.core.events.RobotEvent
import dev.mibot.runtime.RobotViewModel
import dev.mibot.runtime.diagnostics.diagnosticText
import dev.mibot.runtime.ui.chassisStatusLabel
import dev.mibot.runtime.ui.design.ConfirmDestructiveDialog
import dev.mibot.runtime.ui.design.MiBotRadius
import dev.mibot.runtime.ui.design.MiBotSegmentedBar
import dev.mibot.runtime.ui.design.MiBotSpacing
import dev.mibot.runtime.ui.design.MiBotTheme
import dev.mibot.runtime.ui.design.MiBotThemeMode
import dev.mibot.runtime.ui.design.SemanticTone
import dev.mibot.runtime.ui.design.StatusBadge
import dev.mibot.runtime.ui.design.WorkspaceSectionCard
import java.io.File

private enum class EventFilter(val label: String) {
    ALL("全部"),
    ERRORS("仅错误"),
}

/**
 * 维护分类 C：系统、外观与日志。
 * - 承接已退役孤儿 MiBotDeviceExperience 的唯一独有能力（诊断/事件日志文档导出 + 独立更新器入口）；
 * - 统一收口导航管理员令牌编辑位；
 * - UpdateHealthProvider 未暴露 UI StateFlow，仅保留诚实说明与独立更新器入口，不虚构状态。
 */
@Composable
fun MaintenanceSystemPane(
    model: RobotViewModel,
    themeMode: MiBotThemeMode,
    onThemeModeChange: (MiBotThemeMode) -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val colors = MiBotTheme.colors
    val world by model.world.state.collectAsStateWithLifecycle()
    val tokenPresent by model.navTokenPresent.collectAsStateWithLifecycle()
    val events by model.journal.events.collectAsStateWithLifecycle()
    val bodySwitch by model.bodySwitchUiState.collectAsStateWithLifecycle()

    var adminTokenInput by remember { mutableStateOf("") }
    var layoutResetHint by remember { mutableStateOf("") }
    var showResetLayoutDialog by remember { mutableStateOf(false) }

    // 文档导出（承接原 MiBotDeviceExperience.saveExport）
    var pendingExport by remember { mutableStateOf<File?>(null) }
    var maintenanceStatus by remember { mutableStateOf("") }
    val exportDocument = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/json"),
    ) { uri ->
        val file = pendingExport
        pendingExport = null
        if (uri == null || file == null) {
            maintenanceStatus = "导出已取消"
        } else {
            maintenanceStatus = runCatching {
                val output = requireNotNull(context.contentResolver.openOutputStream(uri))
                file.inputStream().use { input -> output.use(input::copyTo) }
                "已保存 ${file.name}"
            }.getOrElse { "保存失败：${it.javaClass.simpleName}" }
        }
    }
    fun saveExport(file: File) {
        pendingExport = file
        exportDocument.launch(file.name)
    }

    var eventFilter by rememberSaveable { mutableStateOf(EventFilter.ALL) }

    // 输入管理员令牌期间启用防录屏
    DisposableEffect(adminTokenInput.isNotEmpty()) {
        val window = (context as? Activity)?.window
        val added = adminTokenInput.isNotEmpty() &&
            window?.attributes?.flags?.and(WindowManager.LayoutParams.FLAG_SECURE) == 0
        if (added) window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        onDispose { if (added) window?.clearFlags(WindowManager.LayoutParams.FLAG_SECURE) }
    }

    Column(
        modifier = modifier
            .verticalScroll(rememberScrollState())
            .testTag("maintenance-system-pane"),
        verticalArrangement = Arrangement.spacedBy(MiBotSpacing.xs),
    ) {
        // 卡 1：外观、布局与本体模式
        WorkspaceSectionCard(
            modifier = Modifier.testTag("maintenance-appearance-card"),
            title = "控制台外观与布局",
            subtitle = "L1 控制台支持浅/深切换；L0 脸面页保持纯黑 OLED 冻结规范不受影响。",
        ) {
            MiBotSegmentedBar(
                items = MiBotThemeMode.entries,
                selected = themeMode,
                labelOf = { if (it == MiBotThemeMode.LIGHT) "浅色主题" else "深色主题" },
                onSelect = onThemeModeChange,
                tagOf = {
                    if (it == MiBotThemeMode.LIGHT) "maintenance-theme-light"
                    else "maintenance-theme-dark"
                },
                modifier = Modifier.fillMaxWidth(),
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("当前本体底盘", style = MiBotTheme.typography.body, color = colors.textPrimary)
                StatusBadge(
                    label = chassisStatusLabel(model.bodyIsSimulated),
                    tone = if (model.bodyIsSimulated) SemanticTone.STALE else SemanticTone.ONLINE,
                )
            }

            if (model.bodyIsSimulated) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("允许软件模拟体生活态动作", style = MiBotTheme.typography.caption, color = colors.textSecondary)
                    Switch(
                        checked = world.living.mockMotionEnabled,
                        onCheckedChange = model::enableMockMotion,
                        modifier = Modifier.testTag("maintenance-mock-motion"),
                    )
                }
            }

            OutlinedButton(
                onClick = { showResetLayoutDialog = true },
                shape = RoundedCornerShape(MiBotRadius.sm),
                modifier = Modifier.fillMaxWidth().height(36.dp).testTag("maintenance-reset-layout"),
            ) { Text("恢复默认布局偏好", style = MiBotTheme.typography.label) }

            if (layoutResetHint.isNotBlank()) {
                Text(layoutResetHint, style = MiBotTheme.typography.caption, color = colors.statusOnline)
            }
        }

        // 卡 2：运行本体（实车 ESP / 模拟体二选一；切换需要落盘后整进程重启）
        WorkspaceSectionCard(
            modifier = Modifier.testTag("maintenance-body-switch-card"),
            title = "运行本体",
            subtitle = if (bodySwitch.simulationActive) {
                "当前生效：模拟体（仅本地仿真）"
            } else {
                "当前生效：实车本体（ESP）"
            },
        ) {
            OutlinedButton(
                onClick = { model.requestBodySwitch(!bodySwitch.simulationActive) },
                enabled = bodySwitch.switchEnabled,
                shape = RoundedCornerShape(MiBotRadius.sm),
                modifier = Modifier.fillMaxWidth().height(36.dp).testTag("maintenance-body-switch"),
            ) {
                Text(
                    text = if (bodySwitch.simulationActive) "切换为实车本体" else "切换为模拟体",
                    style = MiBotTheme.typography.label,
                )
            }

            if (bodySwitch.blockedReason == dev.mibot.runtime.BodySwitchController.BlockedReason.MOTION_OR_EXPLORATION_ACTIVE) {
                Text(
                    text = "运动或探索进行中，请先停止后再切换本体",
                    style = MiBotTheme.typography.caption,
                    color = colors.textSecondary,
                    modifier = Modifier.testTag("maintenance-body-switch-blocked"),
                )
            }

            when (bodySwitch.error) {
                dev.mibot.runtime.BodySwitchController.ErrorKind.PERSIST_FAILED -> Text(
                    text = "保存本体配置失败，未重启应用，请重试。",
                    style = MiBotTheme.typography.caption,
                    color = colors.statusDanger,
                    modifier = Modifier.testTag("maintenance-body-switch-error"),
                )
                dev.mibot.runtime.BodySwitchController.ErrorKind.RESTART_FAILED -> Text(
                    text = "配置已保存，但自动重启失败，请手动完全关闭应用后重新打开。",
                    style = MiBotTheme.typography.caption,
                    color = colors.statusDanger,
                    modifier = Modifier.testTag("maintenance-body-switch-error"),
                )
                null -> Unit
            }
        }

        // 卡 3：导航管理员令牌（唯一编辑位）
        WorkspaceSectionCard(
            modifier = Modifier.testTag("maintenance-nav-token-card"),
            title = "导航管理员令牌（MIBOT_ADMIN_TOKEN）",
            subtitle = "写地图（.mbtmap）需 Bearer 令牌；留空则复用已配对 ESP Token，不写日志。",
            trailing = {
                StatusBadge(
                    label = if (tokenPresent) "已保存/可复用" else "无可用令牌",
                    tone = if (tokenPresent) SemanticTone.ONLINE else SemanticTone.OFFLINE,
                )
            },
        ) {
            OutlinedTextField(
                value = adminTokenInput,
                onValueChange = { adminTokenInput = it.take(512) },
                label = { Text("管理员令牌（留空＝复用 ESP Token）") },
                singleLine = true,
                visualTransformation = PasswordVisualTransformation(),
                modifier = Modifier.fillMaxWidth().testTag("maintenance-nav-token-input"),
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(MiBotSpacing.xs),
            ) {
                OutlinedButton(
                    onClick = {
                        model.setNavAdminToken(adminTokenInput)
                        adminTokenInput = ""
                    },
                    shape = RoundedCornerShape(MiBotRadius.sm),
                    modifier = Modifier.weight(1f).height(36.dp).testTag("maintenance-nav-token-save"),
                ) { Text("保存令牌", style = MiBotTheme.typography.label) }
                OutlinedButton(
                    onClick = {
                        model.setNavAdminToken("")
                        adminTokenInput = ""
                    },
                    shape = RoundedCornerShape(MiBotRadius.sm),
                    modifier = Modifier.weight(1f).height(36.dp).testTag("maintenance-nav-token-clear"),
                ) { Text("清空（改用 ESP Token）", style = MiBotTheme.typography.label) }
            }
        }

        // 卡 4：诊断导出、独立更新器与事件日志预览
        WorkspaceSectionCard(
            modifier = Modifier.testTag("maintenance-diagnostics-card"),
            title = "诊断导出、应用更新与事件流",
            subtitle = "导出文件不含密钥、票据或对话原文；事件日志仅含时间、模块、状态与耗时。",
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(MiBotSpacing.xs),
            ) {
                OutlinedButton(
                    onClick = { saveExport(model.exportDiagnostics()) },
                    shape = RoundedCornerShape(MiBotRadius.sm),
                    modifier = Modifier.weight(1f).height(36.dp).testTag("maintenance-export-diagnostics"),
                ) { Text("导出脱敏诊断", style = MiBotTheme.typography.label) }
                OutlinedButton(
                    onClick = { saveExport(model.exportLogs()) },
                    shape = RoundedCornerShape(MiBotRadius.sm),
                    modifier = Modifier.weight(1f).height(36.dp).testTag("maintenance-export-logs"),
                ) { Text("导出事件日志", style = MiBotTheme.typography.label) }
            }

            OutlinedButton(
                onClick = {
                    runCatching {
                        context.startActivity(
                            Intent().setClassName("dev.mibot.updater", "dev.mibot.updater.UpdaterActivity"),
                        )
                    }.onSuccess {
                        maintenanceStatus = "已打开独立更新管理器"
                    }.onFailure {
                        maintenanceStatus = "更新管理器不可用：${it.javaClass.simpleName}"
                    }
                },
                shape = RoundedCornerShape(MiBotRadius.sm),
                modifier = Modifier.fillMaxWidth().height(36.dp).testTag("maintenance-open-updater"),
            ) { Text("打开应用更新管理（独立更新器）", style = MiBotTheme.typography.label) }

            Text(
                text = "注：UpdateHealthProvider 暂未向 UI 暴露状态流，本页仅提供独立更新器入口。",
                style = MiBotTheme.typography.caption,
                color = colors.textMuted,
            )

            if (maintenanceStatus.isNotBlank()) {
                Text(
                    text = maintenanceStatus,
                    style = MiBotTheme.typography.caption,
                    color = colors.accentPrimary,
                    modifier = Modifier.testTag("maintenance-export-status"),
                )
            }

            HorizontalDivider(color = colors.borderSubtle)

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(MiBotSpacing.xs),
            ) {
                Text(
                    text = "最近事件流（${events.size}）",
                    style = MiBotTheme.typography.label,
                    color = colors.textPrimary,
                    modifier = Modifier.weight(1f),
                )
                MiBotSegmentedBar(
                    items = EventFilter.entries,
                    selected = eventFilter,
                    labelOf = { it.label },
                    onSelect = { eventFilter = it },
                    tagOf = { "maintenance-events-filter-${it.name.lowercase()}" },
                    modifier = Modifier.weight(0.9f),
                )
            }

            val displayedEvents = remember(events, eventFilter) {
                val base = if (eventFilter == EventFilter.ERRORS) {
                    events.filter { !it.error.isNullOrBlank() }
                } else {
                    events
                }
                base.takeLast(25).asReversed()
            }

            if (displayedEvents.isEmpty()) {
                Text(
                    text = if (eventFilter == EventFilter.ERRORS) "当前日志缓冲内无错误事件。" else "尚无事件记录。",
                    style = MiBotTheme.typography.caption,
                    color = colors.textMuted,
                )
            } else {
                Surface(
                    color = colors.surfaceSunken,
                    shape = RoundedCornerShape(MiBotRadius.sm),
                    border = BorderStroke(1.dp, colors.borderSubtle),
                    modifier = Modifier.fillMaxWidth().testTag("maintenance-events-list"),
                ) {
                    Column(
                        modifier = Modifier.padding(MiBotSpacing.xs),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        displayedEvents.forEach { ev ->
                            EventLogLine(ev)
                        }
                    }
                }
            }
        }
    }

    bodySwitch.pendingTargetSimulated?.let { targetSimulated ->
        ConfirmDestructiveDialog(
            title = if (targetSimulated) {
                "切换为模拟体并重启？"
            } else {
                "切换为实车本体并重启？"
            },
            message = if (targetSimulated) {
                "确认后应用会先断开 ESP 链路并重启，重启后只运行模拟体，不驱动物理车体。"
            } else {
                "确认后应用会先断开 ESP 链路并重启，重启后连接实车本体，将驱动物理车体。"
            },
            confirmLabel = "确认并重启",
            onConfirm = model::confirmBodySwitchAndRestart,
            onDismiss = model::dismissBodySwitchDialog,
        )
    }

    if (showResetLayoutDialog) {
        ConfirmDestructiveDialog(
            title = "恢复默认布局偏好",
            message = "确认清除观察视口页位、分屏比例与子页记忆，恢复为默认布局？",
            confirmLabel = "确认恢复",
            onConfirm = {
                context.getSharedPreferences("mibot-ui-v1", 0).edit()
                    .remove("observation")
                    .remove("upper-share")
                    .remove("operation-manual")
                    .remove("drive-observe-tab")
                    .remove("drive-operation-mode")
                    .remove("drive-landscape-share")
                    .remove("intelligence-tab")
                    .apply()
                layoutResetHint = "已恢复默认布局偏好（重新进入操控/智能模块生效）"
                showResetLayoutDialog = false
            },
            onDismiss = { showResetLayoutDialog = false },
        )
    }
}

@Composable
private fun EventLogLine(ev: RobotEvent) {
    val colors = MiBotTheme.colors
    val hasError = !ev.error.isNullOrBlank()
    val line = buildString {
        append(ev.timestampMs)
        append(" [")
        append(ev.module)
        append("] ")
        append(ev.event)
        ev.state?.takeIf { it.isNotBlank() }?.let { append(" · ").append(diagnosticText(it)) }
        ev.latencyMs?.let { append(" · ").append(it).append("ms") }
        ev.result?.takeIf { it.isNotBlank() }?.let { append(" -> ").append(diagnosticText(it)) }
        ev.error?.takeIf { it.isNotBlank() }?.let { append(" · ERR=").append(diagnosticText(it)) }
    }
    Text(
        text = line,
        style = MiBotTheme.typography.telemetrySm,
        color = if (hasError) colors.statusDanger else colors.textSecondary,
        maxLines = 2,
        overflow = TextOverflow.Ellipsis,
    )
}