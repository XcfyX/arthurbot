package dev.mibot.runtime.ui.drive

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.mibot.runtime.RobotViewModel
import dev.mibot.runtime.esp.DegradedWheels
import dev.mibot.runtime.esp.UsbWheelModeSnapshot
import dev.mibot.runtime.esp.WheelModeLink
import dev.mibot.runtime.navigation.CellIndex
import dev.mibot.runtime.navigation.ExplorePhase
import dev.mibot.runtime.navigation.GotoPhase
import dev.mibot.runtime.navigation.RenderPoint
import dev.mibot.runtime.ui.design.AckActionButton
import dev.mibot.runtime.ui.design.AckActionState
import dev.mibot.runtime.ui.design.AckButtonStyle
import dev.mibot.runtime.ui.design.GatePlaceholderCard
import dev.mibot.runtime.ui.design.MiBotRadius
import dev.mibot.runtime.ui.design.MiBotSpacing
import dev.mibot.runtime.ui.design.MiBotTheme
import dev.mibot.runtime.ui.design.SemanticTone
import dev.mibot.runtime.ui.design.StatusBadge
import dev.mibot.runtime.ui.design.WorkspaceSectionCard
import dev.mibot.runtime.ui.shell.MaintenanceSection
import dev.mibot.runtime.ui.shell.ShellModule
import dev.mibot.runtime.ui.shell.ShellNavigator
import dev.mibot.runtime.ui.shell.isShellTelemetryFresh
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.InputStream

private const val MAX_MAP_UPLOAD_BYTES = 20 * 1024 * 1024

private sealed interface MapUploadRead {
    data class Ok(val bytes: ByteArray) : MapUploadRead
    data class TooLarge(val limitBytes: Int) : MapUploadRead
    data class Failed(val reason: String) : MapUploadRead
}

private fun readBoundedMapBytes(input: InputStream, maxBytes: Int = MAX_MAP_UPLOAD_BYTES): MapUploadRead {
    return try {
        val out = ByteArrayOutputStream(minOf(maxBytes, 64 * 1024))
        val buffer = ByteArray(16 * 1024)
        var total = 0L
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            total += read
            if (total > maxBytes.toLong()) return MapUploadRead.TooLarge(maxBytes)
            out.write(buffer, 0, read)
        }
        MapUploadRead.Ok(out.toByteArray())
    } catch (e: Exception) {
        MapUploadRead.Failed(e.javaClass.simpleName)
    }
}

/**
 * 探索与导航子模式（全部以 FM1828 激光雷达为唯一规划据）：
 * - 自主探索：开始探索（前台门+四轮校验）与停止探索（目标取消语义，不门控）；
 * - 地图选点规划与回家：联动左侧雷达画布点选，明示仅规划不驱动电机；
 * - 管理员令牌编辑已统一收口至「维护 → 系统、外观与日志」，本屏仅只读展示并给跳转出口。
 */
@Composable
fun DriveExplorePane(
    model: RobotViewModel,
    nowMs: Long,
    pickedCell: CellIndex?,
    pickedPoint: RenderPoint?,
    onClearPick: () -> Unit,
    navigator: ShellNavigator,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val colors = MiBotTheme.colors

    val esp by model.esp.state.collectAsStateWithLifecycle()
    val ble by model.espBle.state.collectAsStateWithLifecycle()
    val usb by model.usbEsp.state.collectAsStateWithLifecycle()
    val control by model.links.view.collectAsStateWithLifecycle()
    val snapshot by model.navSnapshot.collectAsStateWithLifecycle()
    val mapModel by model.navMapModel.collectAsStateWithLifecycle()
    val lidarFrame by model.lidarFrame.collectAsStateWithLifecycle()
    val loadedMapFrame by model.loadedMapFrame.collectAsStateWithLifecycle()
    val lidarStatus by model.lidarStatus.collectAsStateWithLifecycle()
    val explore by model.exploreStatus.collectAsStateWithLifecycle()
    val gotoStatus by model.gotoStatus.collectAsStateWithLifecycle()
    val savedMaps by model.savedMaps.collectAsStateWithLifecycle()
    val activeMap by model.activeMapMeta.collectAsStateWithLifecycle()
    val relocalizeStatus by model.relocalizeStatus.collectAsStateWithLifecycle()
    val motionRefusal by model.motionRefusal.collectAsStateWithLifecycle()
    val scanMatching by model.exploreScanMatching.collectAsStateWithLifecycle()
    val notice by model.navNotice.collectAsStateWithLifecycle()
    val tokenPresent by model.navTokenPresent.collectAsStateWithLifecycle()
    var mapNameInput by remember { mutableStateOf("") }
    var landmarkNameInput by remember { mutableStateOf("") }

    val connected = esp.connection == "CONNECTED" && esp.endpoint.isNotBlank()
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
            manualPwmCeiling = status.optInt("manualPwmCeiling", 255).coerceIn(0, 255),
        )
    }
    val wheelMode = WheelModeLink.resolve(
        control.active, esp, control.wifiFresh, ble,
        mode = control.mode, usb = usbWheelSnapshot,
    )
    val degradedWheels = DegradedWheels.isDegraded(wheelMode.degraded, wheelMode.mask, wheelMode.maskKnown)
    val degradedReason = DegradedWheels.navRefusal(wheelMode.degraded, wheelMode.mask, wheelMode.maskKnown)

    var busy by remember { mutableStateOf(false) }
    var uploadExpanded by remember { mutableStateOf(false) }
    var uploadState by remember { mutableStateOf<AckActionState>(AckActionState.Idle) }

    fun runNav(block: suspend () -> Unit) {
        if (busy) return
        busy = true
        scope.launch {
            try {
                block()
            } finally {
                busy = false
            }
        }
    }

    val pickMapFile = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        uploadState = AckActionState.Submitting
        runNav {
            val readResult = withContext(Dispatchers.IO) {
                runCatching {
                    val stream = context.contentResolver.openInputStream(uri)
                        ?: return@runCatching MapUploadRead.Failed("NULL_STREAM")
                    stream.use { readBoundedMapBytes(it) }
                }.getOrElse { MapUploadRead.Failed(it.javaClass.simpleName) }
            }
            uploadState = when (readResult) {
                is MapUploadRead.TooLarge -> AckActionState.Failed(
                    "地图文件超过上限（最大 ${readResult.limitBytes / (1024 * 1024)} MiB）",
                )
                is MapUploadRead.Failed -> AckActionState.Failed("无法读取所选文件（${readResult.reason}）")
                is MapUploadRead.Ok -> {
                    if (model.uploadNavMap(readResult.bytes)) AckActionState.Confirmed("地图已上传并重新下载")
                    else AckActionState.Failed("上传失败：${model.navNotice.value}")
                }
            }
        }
    }

    val lidarGoal = pickedCell?.let { cell -> (loadedMapFrame ?: lidarFrame)?.worldOfCell(cell.col, cell.row) }
    val pickedWorld = lidarGoal ?: pickedPoint?.let { p -> mapModel?.worldOf(p.x, p.y) }

    Column(
        modifier = modifier
            .verticalScroll(rememberScrollState())
            .testTag("drive-explore-pane"),
        verticalArrangement = Arrangement.spacedBy(MiBotSpacing.xs),
    ) {
        if (!connected) {
            GatePlaceholderCard(
                title = "ESP 未连接",
                reason = "激光建图、自主探索与路线规划均需连接 ESP Wi-Fi（${model.navBaseUrlLabel()}）。",
                tone = SemanticTone.OFFLINE,
                actionLabel = "去连接",
                onAction = { navigator.selectModule(ShellModule.CONNECTION) },
            )
        }

        if (degradedReason != null) {
            GatePlaceholderCard(
                title = "四轮降级限制",
                reason = degradedReason,
                tone = SemanticTone.WARNING,
                actionLabel = "车轮设置",
                onAction = { navigator.openMaintenance(MaintenanceSection.HARDWARE) },
            )
        }

        motionRefusal?.let { refusal ->
            Text(
                text = "${refusal.headline}：${refusal.nextStep}",
                style = MiBotTheme.typography.caption,
                color = colors.statusDanger,
                modifier = Modifier.fillMaxWidth().testTag("drive-explore-refusal"),
            )
        }

        // 卡 1：激光前沿自主探索
        WorkspaceSectionCard(
            title = "激光前沿探索",
            subtitle = "由 /api/lidar 与 /api/odom 驱动前沿选取，每步走有限目标与独立 STOP 限幅。",
            trailing = {
                StatusBadge(
                    label = when (explore.phase) {
                        ExplorePhase.RUNNING -> "探索中"
                        ExplorePhase.COMPLETE -> "已完成"
                        ExplorePhase.PARTIAL -> "部分完成"
                        ExplorePhase.FAILED -> "失败"
                        ExplorePhase.PAUSED -> "暂停"
                        ExplorePhase.STOPPED -> "已停止"
                        ExplorePhase.IDLE -> "待机"
                    },
                    tone = when (explore.phase) {
                        ExplorePhase.RUNNING -> SemanticTone.ACCENT
                        ExplorePhase.COMPLETE -> SemanticTone.ONLINE
                        ExplorePhase.PARTIAL -> SemanticTone.STALE
                        ExplorePhase.FAILED -> SemanticTone.DANGER
                        ExplorePhase.PAUSED -> SemanticTone.STALE
                        else -> SemanticTone.NEUTRAL
                    },
                )
            },
        ) {
            Text(
                text = formatExploreStatus(explore),
                style = MiBotTheme.typography.caption,
                color = if (explore.phase == ExplorePhase.FAILED) colors.statusDanger else colors.textSecondary,
                modifier = Modifier.testTag("drive-explore-status"),
            )
            // A/B switch for the matcher. Kept in the explore card because flipping it
            // only affects the NEXT round; the running round keeps its own snapshot.
            // Needed because the lidar starts once per power cycle: both runs of a
            // comparison must happen without a reboot or a reinstall.
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(MiBotSpacing.sm),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "扫描匹配（下一轮生效）",
                        style = MiBotTheme.typography.body,
                        color = colors.textPrimary,
                    )
                    Text(
                        text = if (scanMatching) {
                            "开启：Gauss-Newton 对齐 + 位姿修正累积，地图更稳，单帧开销略增"
                        } else {
                            "关闭：完全按固件里程计落图，作为对照基线"
                        },
                        style = MiBotTheme.typography.caption,
                        color = colors.textSecondary,
                    )
                }
                Switch(
                    checked = scanMatching,
                    onCheckedChange = model::setExploreScanMatching,
                    modifier = Modifier.testTag("drive-explore-scanmatching"),
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(MiBotSpacing.xs),
            ) {
                Button(
                    onClick = { runNav { model.startExplore() } },
                    enabled = !busy && connected && !degradedWheels,
                    shape = RoundedCornerShape(MiBotRadius.sm),
                    modifier = Modifier.weight(1f).testTag("drive-explore-start"),
                ) {
                    Text("开始探索", style = MiBotTheme.typography.label)
                }
                // 目标取消语义：非红底急停，且不受驾驶降级模式门控
                OutlinedButton(
                    onClick = { runNav { model.stopExplore() } },
                    enabled = !busy,
                    shape = RoundedCornerShape(MiBotRadius.sm),
                    modifier = Modifier.weight(1f).testTag("drive-explore-stop"),
                ) {
                    Text("停止探索", style = MiBotTheme.typography.label)
                }
            }
        }

        // 卡 2：选点导航到达与自动回家
        WorkspaceSectionCard(
            title = "选点导航与自动回家",
            subtitle = "基于激光地图 A* 路径规划与有限目标逐步执行到达。",
            trailing = {
                if (gotoStatus.phase != GotoPhase.IDLE) {
                    StatusBadge(
                        label = when (gotoStatus.phase) {
                            GotoPhase.RUNNING -> "前往中"
                            GotoPhase.ARRIVED -> "已到达"
                            GotoPhase.FAILED -> "失败"
                            GotoPhase.STOPPED -> "已停止"
                            GotoPhase.IDLE -> "待机"
                        },
                        tone = when (gotoStatus.phase) {
                            GotoPhase.RUNNING -> SemanticTone.ACCENT
                            GotoPhase.ARRIVED -> SemanticTone.ONLINE
                            GotoPhase.FAILED -> SemanticTone.DANGER
                            else -> SemanticTone.NEUTRAL
                        },
                    )
                }
            },
        ) {
            if (gotoStatus.detail.isNotBlank()) {
                Text(
                    text = gotoStatus.detail,
                    style = MiBotTheme.typography.caption,
                    color = if (gotoStatus.phase == GotoPhase.FAILED) colors.statusDanger else colors.textSecondary,
                )
            }
            if (notice.isNotBlank()) {
                Text(
                    text = notice,
                    style = MiBotTheme.typography.caption,
                    color = colors.textSecondary,
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(MiBotSpacing.xs),
            ) {
                Text(
                    text = pickedWorld?.let { "已选目标 (%.2f, %.2f) m".format(it.x, it.y) }
                        ?: "在左侧雷达地图轻点选择目标点",
                    style = MiBotTheme.typography.telemetrySm,
                    color = if (pickedWorld != null) colors.textPrimary else colors.textMuted,
                    modifier = Modifier.weight(1f).testTag("drive-explore-picked"),
                )
                if (pickedWorld != null) {
                    TextButton(
                        onClick = onClearPick,
                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                        modifier = Modifier.height(30.dp).testTag("drive-explore-clear-pick"),
                    ) {
                        Text("清除", style = MiBotTheme.typography.caption)
                    }
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(MiBotSpacing.xs),
            ) {
                Button(
                    onClick = {
                        val goal = pickedWorld ?: return@Button
                        runNav { model.executeNavGoal(goal.x, goal.y) }
                    },
                    enabled = !busy && pickedWorld != null && connected && !degradedWheels,
                    shape = RoundedCornerShape(MiBotRadius.sm),
                    modifier = Modifier.weight(1f).testTag("drive-explore-goto"),
                ) {
                    Text("导航到达选中点", style = MiBotTheme.typography.label)
                }
                OutlinedButton(
                    onClick = { runNav { model.stopGoto() } },
                    enabled = !busy && gotoStatus.phase == GotoPhase.RUNNING,
                    shape = RoundedCornerShape(MiBotRadius.sm),
                    modifier = Modifier.testTag("drive-explore-goto-stop"),
                ) {
                    Text("停", style = MiBotTheme.typography.label)
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(MiBotSpacing.xs),
            ) {
                OutlinedButton(
                    onClick = { runNav { model.rememberHome() } },
                    enabled = !busy && connected,
                    shape = RoundedCornerShape(MiBotRadius.sm),
                    modifier = Modifier.weight(1f).testTag("drive-explore-home-remember"),
                ) {
                    Text("记住当前为家", style = MiBotTheme.typography.label)
                }
                OutlinedButton(
                    onClick = { runNav { model.executeHome() } },
                    enabled = !busy && connected && !degradedWheels,
                    shape = RoundedCornerShape(MiBotRadius.sm),
                    modifier = Modifier.weight(1f).testTag("drive-explore-home-go"),
                ) {
                    Text("自动回家", style = MiBotTheme.typography.label)
                }
            }
        }

        // 卡 2.5：已存地图与自动重定位
        WorkspaceSectionCard(
            title = "地图保存与自动重定位",
            subtitle = "探索完成自动存图；被移动或重启后可一键用激光匹配已存地图恢复位姿。",
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(MiBotSpacing.xs),
            ) {
                OutlinedTextField(
                    value = mapNameInput,
                    onValueChange = { mapNameInput = it },
                    placeholder = { Text("地图名称（如 宿舍/客厅）", style = MiBotTheme.typography.caption) },
                    singleLine = true,
                    modifier = Modifier.weight(1f),
                )
                Button(
                    onClick = {
                        if (model.saveCurrentMap(mapNameInput)) mapNameInput = ""
                    },
                    enabled = !busy,
                    shape = RoundedCornerShape(MiBotRadius.sm),
                    modifier = Modifier.testTag("drive-map-save"),
                ) {
                    Text("保存地图", style = MiBotTheme.typography.label)
                }
            }
            if (relocalizeStatus.isNotBlank()) {
                Text(
                    text = relocalizeStatus,
                    style = MiBotTheme.typography.caption,
                    color = colors.textSecondary,
                    modifier = Modifier.testTag("drive-relocalize-status"),
                )
            }
            OutlinedButton(
                onClick = { runNav { model.relocalizeNow() } },
                enabled = !busy && connected && activeMap != null,
                shape = RoundedCornerShape(MiBotRadius.sm),
                modifier = Modifier.fillMaxWidth().testTag("drive-relocalize-now"),
            ) {
                Text(
                    text = activeMap?.let { "自动重定位到「${it.name}」" } ?: "请先保存或选择一张地图",
                    style = MiBotTheme.typography.label,
                )
            }
            if (savedMaps.isNotEmpty()) {
                savedMaps.take(5).forEach { m ->
                    val selected = activeMap?.id == m.id
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(MiBotSpacing.xs),
                    ) {
                        Text(
                            text = "${if (selected) "● " else ""}${m.name}${if (m.protected) " [保护]" else ""} · ${m.landmarks.size}点",
                            style = MiBotTheme.typography.caption,
                            color = if (selected) colors.accentPrimary else colors.textSecondary,
                            modifier = Modifier.weight(1f),
                        )
                        TextButton(
                            onClick = { runNav { model.loadSavedMapAndRelocalize(m.id) } },
                            enabled = !busy && connected,
                            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                            modifier = Modifier.height(28.dp),
                        ) {
                            Text("加载并重定位", style = MiBotTheme.typography.caption)
                        }
                    }
                }
            }
        }

        // 卡 2.8：物品位置点（点击直达）
        WorkspaceSectionCard(
            title = "物品位置点（点击直达）",
            subtitle = "记录充电座、书桌、水杯等物品在地图中的坐标，点击即可自动规划到达。",
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(MiBotSpacing.xs),
            ) {
                OutlinedTextField(
                    value = landmarkNameInput,
                    onValueChange = { landmarkNameInput = it },
                    placeholder = { Text("物品名（如 充电座/水杯）", style = MiBotTheme.typography.caption) },
                    singleLine = true,
                    modifier = Modifier.weight(1f),
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(MiBotSpacing.xs),
            ) {
                OutlinedButton(
                    onClick = {
                        if (model.addLandmarkAtCurrentPose(landmarkNameInput)) landmarkNameInput = ""
                    },
                    enabled = !busy && landmarkNameInput.isNotBlank(),
                    shape = RoundedCornerShape(MiBotRadius.sm),
                    modifier = Modifier.weight(1f).testTag("drive-landmark-mark-here"),
                ) {
                    Text("记当前位置", style = MiBotTheme.typography.label)
                }
                OutlinedButton(
                    onClick = {
                        val goal = pickedWorld ?: return@OutlinedButton
                        if (model.addLandmark(landmarkNameInput, goal.x, goal.y)) landmarkNameInput = ""
                    },
                    enabled = !busy && landmarkNameInput.isNotBlank() && pickedWorld != null,
                    shape = RoundedCornerShape(MiBotRadius.sm),
                    modifier = Modifier.weight(1f).testTag("drive-landmark-mark-picked"),
                ) {
                    Text("记地图选点", style = MiBotTheme.typography.label)
                }
            }
            val landmarks = activeMap?.landmarks.orEmpty()
            if (landmarks.isEmpty()) {
                Text(
                    text = "尚未记录物品位置点",
                    style = MiBotTheme.typography.caption,
                    color = colors.textMuted,
                )
            } else {
                landmarks.forEach { lm ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(MiBotSpacing.xs),
                    ) {
                        Button(
                            onClick = { runNav { model.executeLandmarkGoal(lm) } },
                            enabled = !busy && connected && !degradedWheels,
                            shape = RoundedCornerShape(MiBotRadius.sm),
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                            modifier = Modifier.weight(1f),
                        ) {
                            Text(
                                text = "前往 ${lm.name} (${"%.2f".format(lm.xM)}, ${"%.2f".format(lm.yM)})",
                                style = MiBotTheme.typography.caption,
                            )
                        }
                        TextButton(
                            onClick = { model.removeLandmark(lm.id) },
                            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                            modifier = Modifier.height(30.dp),
                        ) {
                            Text("删", style = MiBotTheme.typography.caption, color = colors.textMuted)
                        }
                    }
                }
            }
        }

        // 卡 3：导航摘要与前沿诊断
        WorkspaceSectionCard(
            title = "状态与诊断",
            trailing = {
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    TextButton(
                        onClick = { runNav { model.refreshNavState() } },
                        enabled = !busy && connected,
                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                        modifier = Modifier.height(30.dp).testTag("drive-explore-refresh"),
                    ) {
                        Text("刷新状态", style = MiBotTheme.typography.caption)
                    }
                    TextButton(
                        onClick = { runNav { model.fetchNavMap() } },
                        enabled = !busy && connected,
                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                        modifier = Modifier.height(30.dp).testTag("drive-explore-fetch-map"),
                    ) {
                        Text("下载地图", style = MiBotTheme.typography.caption)
                    }
                }
            },
        ) {
            Text(
                text = formatLiveMapStatus(connected, lidarStatus),
                style = MiBotTheme.typography.caption,
                color = if (connected && isLidarFailureStatus(lidarStatus)) colors.statusDanger else colors.textSecondary,
            )
            Text(
                text = formatNavSummary(snapshot),
                style = MiBotTheme.typography.caption,
                color = colors.textSecondary,
                modifier = Modifier.testTag("drive-explore-nav-summary"),
            )
            snapshot?.lastPlanFailure?.let { f ->
                Text(
                    text = "上次规划失败：${f.code}${if (f.detail.isBlank()) "" else " · ${f.detail}"}",
                    style = MiBotTheme.typography.telemetrySm,
                    color = colors.statusDanger,
                    modifier = Modifier.testTag("drive-explore-last-failure"),
                )
            }
            if (notice.isNotBlank()) {
                Text(
                    text = notice,
                    style = MiBotTheme.typography.caption,
                    color = colors.statusDanger,
                    modifier = Modifier.testTag("drive-explore-notice"),
                )
            }
        }

        // 折叠卡：上传 .mbtmap 地图文件
        WorkspaceSectionCard(
            title = "上传地图文件（.mbtmap）",
            trailing = {
                TextButton(
                    onClick = { uploadExpanded = !uploadExpanded },
                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                    modifier = Modifier.height(30.dp).testTag("drive-explore-upload-toggle"),
                ) {
                    Text(if (uploadExpanded) "收起" else "展开", style = MiBotTheme.typography.caption)
                }
            },
        ) {
            if (uploadExpanded) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    StatusBadge(
                        label = if (tokenPresent) "管理员令牌：可用" else "管理员令牌：未配置",
                        tone = if (tokenPresent) SemanticTone.ONLINE else SemanticTone.OFFLINE,
                    )
                    TextButton(
                        onClick = { navigator.openMaintenance(MaintenanceSection.SYSTEM) },
                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                        modifier = Modifier.height(30.dp).testTag("drive-explore-token-manage"),
                    ) {
                        Text("管理令牌 →", style = MiBotTheme.typography.caption)
                    }
                }
                AckActionButton(
                    label = "选择并上传 .mbtmap",
                    state = uploadState,
                    enabled = !busy && connected,
                    style = AckButtonStyle.OUTLINED,
                    testTag = "drive-explore-upload",
                    onClick = { pickMapFile.launch(arrayOf("*/*")) },
                )
            } else {
                Text(
                    text = "写地图需 Bearer 管理员令牌（上限 20 MiB，本机校验后上传）。",
                    style = MiBotTheme.typography.caption,
                    color = colors.textMuted,
                )
            }
        }
    }
}