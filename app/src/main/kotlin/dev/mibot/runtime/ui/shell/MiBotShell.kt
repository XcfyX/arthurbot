package dev.mibot.runtime.ui.shell

import android.os.SystemClock
import android.util.Log
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import dev.mibot.runtime.RobotViewModel
import dev.mibot.runtime.ui.connection.ConnectionWorkspace
import dev.mibot.runtime.ui.design.MiBotRecoveryBanner
import dev.mibot.runtime.ui.design.MiBotSpacing
import dev.mibot.runtime.ui.design.MiBotTheme
import dev.mibot.runtime.ui.design.MiBotThemeMode
import dev.mibot.runtime.ui.design.MiBotTopStatusBar
import dev.mibot.runtime.ui.drive.DriveWorkspace
import dev.mibot.runtime.ui.intelligence.IntelligenceWorkspace
import dev.mibot.runtime.ui.maintenance.MaintenanceWorkspace
import kotlinx.coroutines.delay

/**
 * L1 控制台主外壳（终版全量接线）：
 * - 顶部 44dp 常驻状态栏 + 条件异常恢复条 + 横屏左侧 68dp 导航轨 / 竖屏底部 56dp 导航栏；
 * - 四个一级模块全部直连（仍保留参数覆盖点供测试注入）。
 */
@Composable
fun MiBotShell(
    model: RobotViewModel,
    themeMode: MiBotThemeMode,
    onThemeModeChange: (MiBotThemeMode) -> Unit,
    onReturnToFace: () -> Unit,
    modifier: Modifier = Modifier,
    navigator: ShellNavigator = rememberShellNavigator(),
    driveContent: @Composable (RobotViewModel, Long, ShellNavigator) -> Unit = { m, now, nav ->
        DriveWorkspace(model = m, nowMs = now, navigator = nav)
    },
    intelligenceContent: @Composable (RobotViewModel, Long, ShellNavigator) -> Unit = { m, now, nav ->
        IntelligenceWorkspace(model = m, nowMs = now, navigator = nav)
    },
    connectionContent: @Composable (RobotViewModel, ShellNavigator) -> Unit = { m, nav ->
        ConnectionWorkspace(model = m, navigator = nav)
    },
    maintenanceContent: @Composable (RobotViewModel, Long, ShellNavigator, MiBotThemeMode, (MiBotThemeMode) -> Unit) -> Unit = { m, now, nav, theme, onTheme ->
        MaintenanceWorkspace(
            model = m,
            nowMs = now,
            navigator = nav,
            themeMode = theme,
            onThemeModeChange = onTheme,
        )
    },
) {
    val lifecycleOwner = LocalLifecycleOwner.current
    var nowMs by remember { mutableLongStateOf(SystemClock.elapsedRealtime()) }
    var detailExpanded by remember { mutableStateOf(false) }
    var estopClearPending by remember { mutableStateOf(false) }

    LaunchedEffect(lifecycleOwner) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                nowMs = SystemClock.elapsedRealtime()
                delay(250L)
            }
        }
    }

    val world by model.world.state.collectAsStateWithLifecycle()
    val explore by model.exploreStatus.collectAsStateWithLifecycle()
    val notice by model.notice.collectAsStateWithLifecycle()
    val ble by model.espBle.state.collectAsStateWithLifecycle()
    val espWifi by model.esp.state.collectAsStateWithLifecycle()
    val espRobot by model.esp.robotState.collectAsStateWithLifecycle()
    val bleRich by model.espBle.richData.collectAsStateWithLifecycle()
    val usbEsp by model.usbEsp.state.collectAsStateWithLifecycle()
    val linkView by model.links.view.collectAsStateWithLifecycle()
    val fallback by model.mobileFallback.state.collectAsStateWithLifecycle()
    @Suppress("UNUSED_EXPRESSION")
    listOf(espWifi, espRobot, bleRich, usbEsp, linkView, fallback)

    // 每 10s 汇总 BLE 5Hz 里程通知到达率日志
    LaunchedEffect(model, lifecycleOwner, ble.connection) {
        if (ble.connection != "CONNECTED") return@LaunchedEffect
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            var lastAt = SystemClock.elapsedRealtime()
            var last = model.espBle.odomNotifyStats.value
            while (true) {
                delay(10_000L)
                val currentAt = SystemClock.elapsedRealtime()
                val current = model.espBle.odomNotifyStats.value
                val sample = model.espBle.latestNotifiedOdometry(5_000L)
                Log.i(
                    "MiBotOdom",
                    "windowMs=${currentAt - lastAt} received=${current.received - last.received}" +
                        " unique=${current.uniqueSampleTimes - last.uniqueSampleTimes}" +
                        " missed=${current.missedSequenceCount - last.missedSequenceCount}" +
                        " total=${current.received} boot=${model.espBle.state.value.telemetry?.boot}" +
                        " origin=${sample?.originId} seq=${current.lastSequence}" +
                        " sampledAtMs=${sample?.sampledAtMs}" +
                        " conservativeAgeMs=${sample?.conservativeAgeMs}" +
                        " sinceLastMs=${current.lastReceivedAtMs.takeIf { it > 0 }?.let { currentAt - it }}",
                )
                lastAt = currentAt
                last = current
            }
        }
    }

    var visibleNotice by remember { mutableStateOf("") }
    LaunchedEffect(notice) {
        if (notice.isNotBlank()) {
            visibleNotice = notice
            if (estopClearPending) estopClearPending = false
            delay(3_500L)
            if (visibleNotice == notice) visibleNotice = ""
        }
    }

    val snapshot = buildShellStatusSnapshot(
        model = model,
        world = world,
        explore = explore,
        nowMs = nowMs,
        estopClearPending = estopClearPending,
        onClearEstop = {
            if (!estopClearPending) {
                estopClearPending = true
                model.acknowledgeEmergency()
            }
        },
        onReconnect = { triggerModeReconnect(model, linkView.mode) },
        onOpenConnection = {
            detailExpanded = false
            navigator.selectModule(ShellModule.CONNECTION)
        },
        onOpenWheelMaintenance = {
            detailExpanded = false
            navigator.openMaintenance(MaintenanceSection.HARDWARE)
        },
        onClearWheelFault = { model.clearWheelFault() },
    )

    LaunchedEffect(snapshot.estop.latched, estopClearPending) {
        if (!snapshot.estop.latched && estopClearPending) {
            estopClearPending = false
        } else if (estopClearPending) {
            delay(3_500L)
            estopClearPending = false
        }
    }

    val colors = MiBotTheme.colors
    BoxWithConstraints(
        modifier = modifier
            .fillMaxSize()
            .background(colors.surfaceCanvas)
            .testTag("shell-root"),
    ) {
        val isLandscapeShell = maxWidth > maxHeight * 1.25f
        val compactTopBar = maxWidth < 520.dp

        Column(modifier = Modifier.fillMaxSize()) {
            MiBotTopStatusBar(
                links = snapshot.links,
                internetOnline = snapshot.internetOnline,
                robotBattery = snapshot.robotBattery,
                phoneBattery = snapshot.phoneBattery,
                systemBadge = snapshot.systemBadge,
                isSimulatedBody = model.bodyIsSimulated,
                detailExpanded = detailExpanded,
                onReturnToFace = {
                    detailExpanded = false
                    onReturnToFace()
                },
                onToggleDetail = { detailExpanded = !detailExpanded },
                compact = compactTopBar,
            )

            MiBotRecoveryBanner(items = snapshot.recoveryItems)

            Box(modifier = Modifier.fillMaxWidth().weight(1f)) {
                if (isLandscapeShell) {
                    Row(modifier = Modifier.fillMaxSize()) {
                        ShellNavigationRail(
                            selected = navigator.currentModule,
                            onSelect = {
                                detailExpanded = false
                                navigator.selectModule(it)
                            },
                        )
                        Box(modifier = Modifier.weight(1f).fillMaxSize()) {
                            ActiveModuleHost(
                                module = navigator.currentModule,
                                model = model,
                                nowMs = nowMs,
                                navigator = navigator,
                                themeMode = themeMode,
                                onThemeModeChange = onThemeModeChange,
                                driveContent = driveContent,
                                intelligenceContent = intelligenceContent,
                                connectionContent = connectionContent,
                                maintenanceContent = maintenanceContent,
                            )
                        }
                    }
                } else {
                    Column(modifier = Modifier.fillMaxSize()) {
                        Box(modifier = Modifier.fillMaxWidth().weight(1f)) {
                            ActiveModuleHost(
                                module = navigator.currentModule,
                                model = model,
                                nowMs = nowMs,
                                navigator = navigator,
                                themeMode = themeMode,
                                onThemeModeChange = onThemeModeChange,
                                driveContent = driveContent,
                                intelligenceContent = intelligenceContent,
                                connectionContent = connectionContent,
                                maintenanceContent = maintenanceContent,
                            )
                        }
                        ShellBottomBar(
                            selected = navigator.currentModule,
                            onSelect = {
                                detailExpanded = false
                                navigator.selectModule(it)
                            },
                        )
                    }
                }

                if (visibleNotice.isNotBlank()) {
                    NoticeToastHost(
                        message = visibleNotice,
                        onDismiss = { visibleNotice = "" },
                        modifier = Modifier
                            .align(Alignment.TopCenter)
                            .padding(top = MiBotSpacing.xs, start = MiBotSpacing.sm, end = MiBotSpacing.sm)
                            .zIndex(4f),
                    )
                }

                if (detailExpanded) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .zIndex(8f)
                            .clickable(
                                indication = null,
                                interactionSource = remember { MutableInteractionSource() },
                                onClick = { detailExpanded = false },
                            ),
                    ) {
                        StatusDetailPopover(
                            model = snapshot.popover,
                            themeMode = themeMode,
                            onThemeModeChange = onThemeModeChange,
                            onDismiss = { detailExpanded = false },
                            modifier = Modifier
                                .align(Alignment.TopEnd)
                                .padding(top = MiBotSpacing.xxs, end = MiBotSpacing.xs),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ActiveModuleHost(
    module: ShellModule,
    model: RobotViewModel,
    nowMs: Long,
    navigator: ShellNavigator,
    themeMode: MiBotThemeMode,
    onThemeModeChange: (MiBotThemeMode) -> Unit,
    driveContent: @Composable (RobotViewModel, Long, ShellNavigator) -> Unit,
    intelligenceContent: @Composable (RobotViewModel, Long, ShellNavigator) -> Unit,
    connectionContent: @Composable (RobotViewModel, ShellNavigator) -> Unit,
    maintenanceContent: @Composable (RobotViewModel, Long, ShellNavigator, MiBotThemeMode, (MiBotThemeMode) -> Unit) -> Unit,
) {
    when (module) {
        ShellModule.DRIVE -> driveContent(model, nowMs, navigator)
        ShellModule.INTELLIGENCE -> intelligenceContent(model, nowMs, navigator)
        ShellModule.CONNECTION -> connectionContent(model, navigator)
        ShellModule.MAINTENANCE -> maintenanceContent(model, nowMs, navigator, themeMode, onThemeModeChange)
    }
}