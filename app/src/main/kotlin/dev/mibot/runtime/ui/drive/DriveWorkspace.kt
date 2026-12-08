package dev.mibot.runtime.ui.drive

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import dev.mibot.core.link.EspFiniteGoal
import dev.mibot.runtime.RobotViewModel
import dev.mibot.runtime.navigation.CellIndex
import dev.mibot.runtime.navigation.LidarLivePolling
import dev.mibot.runtime.navigation.RenderPoint
import dev.mibot.runtime.ui.design.MiBotRadius
import dev.mibot.runtime.ui.design.MiBotSegmentedBar
import dev.mibot.runtime.ui.design.MiBotSpacing
import dev.mibot.runtime.ui.design.MiBotTheme
import dev.mibot.runtime.ui.design.SafetyStopButton
import dev.mibot.runtime.ui.shell.ShellNavigator
import kotlinx.coroutines.delay

enum class DriveObserveTab(val label: String, val tagKey: String) {
    RADAR("雷达与轨迹", "radar"),
    VIDEO("画面", "video"),
    BODY("车体", "body"),
}

enum class DriveOperationMode(val label: String, val tagKey: String) {
    MANUAL("手动", "manual"),
    EXPLORE("探索", "explore"),
    TASK("任务", "task"),
}

private const val PREF_FILE = "mibot-ui-v1"
private const val KEY_OBSERVE_TAB = "drive-observe-tab"
private const val KEY_OPERATION_MODE = "drive-operation-mode"
private const val KEY_LANDSCAPE_SHARE = "drive-landscape-share"
private const val KEY_PORTRAIT_SHARE = "upper-share"

/**
 * 操控模块主入口（默认首页）：
 * - 横屏默认左右分屏（58/42，可拖动 45%–68% 并持久化），竖屏上下分屏；
 * - 左侧观察视口（雷达/轨迹/画面/车体）支持全屏放大；
 * - 右侧操作区（手动/探索/任务）底部永远固定全宽 56dp 红底 STOP（急停），不被滚动或切换遮挡。
 */
@Composable
fun DriveWorkspace(
    model: RobotViewModel,
    nowMs: Long,
    navigator: ShellNavigator,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val prefs = remember(context) { context.getSharedPreferences(PREF_FILE, 0) }

    var observeTab by remember {
        mutableStateOf(
            runCatching {
                DriveObserveTab.valueOf(prefs.getString(KEY_OBSERVE_TAB, DriveObserveTab.RADAR.name)!!)
            }.getOrDefault(DriveObserveTab.RADAR),
        )
    }
    var operationMode by remember {
        mutableStateOf(
            runCatching {
                DriveOperationMode.valueOf(prefs.getString(KEY_OPERATION_MODE, DriveOperationMode.MANUAL.name)!!)
            }.getOrDefault(DriveOperationMode.MANUAL),
        )
    }
    var landscapeShare by remember {
        mutableFloatStateOf(prefs.getFloat(KEY_LANDSCAPE_SHARE, 0.58f).coerceIn(0.45f, 0.68f))
    }
    var portraitShare by remember {
        mutableFloatStateOf(prefs.getFloat(KEY_PORTRAIT_SHARE, 0.44f).coerceIn(0.28f, 0.62f))
    }
    var fullScreen by rememberSaveable { mutableStateOf(false) }

    // 雷达/地图与右侧「探索与导航」共享的选点坐标
    var pickedCell by remember { mutableStateOf<CellIndex?>(null) }
    var pickedPoint by remember { mutableStateOf<RenderPoint?>(null) }
    // 「有限任务」编辑中的步骤同步至左侧「轨迹」叠加预览
    var plannedSteps by remember { mutableStateOf<List<EspFiniteGoal.Step>>(emptyList()) }

    val espState by model.esp.state.collectAsStateWithLifecycle()
    val connected = espState.connection == "CONNECTED" && espState.endpoint.isNotBlank()
    val needsMapPolling = observeTab == DriveObserveTab.RADAR || operationMode == DriveOperationMode.EXPLORE

    LaunchedEffect(observeTab) {
        prefs.edit().putString(KEY_OBSERVE_TAB, observeTab.name).apply()
    }
    LaunchedEffect(operationMode) {
        prefs.edit().putString(KEY_OPERATION_MODE, operationMode.name).apply()
    }

    // 仅在 ESP 在线、前台且当前需要地图/导航态时轮询；断开或离开清空实时图避免旧帧冒充实时
    LaunchedEffect(connected, needsMapPolling, lifecycleOwner) {
        if (!connected) {
            model.clearLiveMap()
            return@LaunchedEffect
        }
        if (!needsMapPolling) return@LaunchedEffect
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                model.pollLiveMap()
                delay(LidarLivePolling.INTERVAL_MS)
            }
        }
    }

    LaunchedEffect(connected, needsMapPolling, lifecycleOwner) {
        if (!connected || !needsMapPolling) return@LaunchedEffect
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            model.refreshNavTokenPresence()
            model.fetchNavMap()
            while (true) {
                model.refreshNavState()
                delay(2_000L)
            }
        }
    }

    DisposableEffect(model) {
        onDispose { model.clearLiveMap() }
    }

    val colors = MiBotTheme.colors
    BoxWithConstraints(
        modifier = modifier
            .fillMaxSize()
            .padding(MiBotSpacing.xs)
            .testTag("drive-workspace"),
    ) {
        val isLandscape = maxWidth > maxHeight * 1.25f
        val density = LocalDensity.current
        val widthPx = with(density) { maxWidth.toPx() }.coerceAtLeast(1f)
        val heightPx = with(density) { maxHeight.toPx() }.coerceAtLeast(1f)

        if (fullScreen) {
            Box(modifier = Modifier.fillMaxSize()) {
                DriveObservePane(
                    model = model,
                    nowMs = nowMs,
                    selectedTab = observeTab,
                    onSelectTab = { observeTab = it },
                    fullScreen = true,
                    onToggleFullScreen = { fullScreen = false },
                    pickedCell = pickedCell,
                    pickedPoint = pickedPoint,
                    onPickCell = { cell ->
                        pickedCell = cell
                        pickedPoint = null
                    },
                    onPickPoint = { pt ->
                        pickedPoint = pt
                        pickedCell = null
                    },
                    plannedSteps = plannedSteps,
                    navigator = navigator,
                    modifier = Modifier.fillMaxSize(),
                )
                TextButton(
                    onClick = { fullScreen = false },
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        .padding(MiBotSpacing.xs)
                        .background(Color(0xCC101820), RoundedCornerShape(MiBotRadius.sm))
                        .testTag("drive-observe-collapse"),
                ) {
                    Text("退出全屏", style = MiBotTheme.typography.label, color = Color.White)
                }
                SafetyStopButton(
                    onClick = model::emergencyStop,
                    label = "STOP",
                    testTag = "drive-fullscreen-stop",
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .padding(MiBotSpacing.sm)
                        .width(148.dp),
                )
            }
            return@BoxWithConstraints
        }

        val operationPane: @Composable (Modifier) -> Unit = { paneModifier ->
            Surface(
                modifier = paneModifier.testTag("drive-operation-pane"),
                color = colors.surfaceCard,
                shape = RoundedCornerShape(MiBotRadius.md),
                border = BorderStroke(1.dp, colors.borderSubtle),
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(MiBotSpacing.xs),
                ) {
                    MiBotSegmentedBar(
                        items = DriveOperationMode.entries,
                        selected = operationMode,
                        labelOf = { it.label },
                        onSelect = { operationMode = it },
                        tagOf = { "drive-mode-${it.tagKey}" },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Spacer(Modifier.height(MiBotSpacing.xs))
                    Box(modifier = Modifier.fillMaxWidth().weight(1f)) {
                        when (operationMode) {
                            DriveOperationMode.MANUAL -> DriveManualPane(
                                model = model,
                                nowMs = nowMs,
                                navigator = navigator,
                                landscape = isLandscape,
                                modifier = Modifier.fillMaxSize(),
                            )
                            DriveOperationMode.EXPLORE -> DriveExplorePane(
                                model = model,
                                nowMs = nowMs,
                                pickedCell = pickedCell,
                                pickedPoint = pickedPoint,
                                onClearPick = {
                                    pickedCell = null
                                    pickedPoint = null
                                },
                                navigator = navigator,
                                modifier = Modifier.fillMaxSize(),
                            )
                            DriveOperationMode.TASK -> DriveTaskPane(
                                model = model,
                                onPlanChanged = { plannedSteps = it },
                                modifier = Modifier.fillMaxSize(),
                            )
                        }
                    }
                    // STOP 安全隔离间距（>=8dp）+ 常驻全宽 56dp 红底急停按钮
                    Spacer(Modifier.height(MiBotSpacing.xs))
                    SafetyStopButton(
                        onClick = model::emergencyStop,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        }

        if (isLandscape) {
            Row(modifier = Modifier.fillMaxSize()) {
                DriveObservePane(
                    model = model,
                    nowMs = nowMs,
                    selectedTab = observeTab,
                    onSelectTab = { observeTab = it },
                    fullScreen = false,
                    onToggleFullScreen = { fullScreen = true },
                    pickedCell = pickedCell,
                    pickedPoint = pickedPoint,
                    onPickCell = { cell ->
                        pickedCell = cell
                        pickedPoint = null
                    },
                    onPickPoint = { pt ->
                        pickedPoint = pt
                        pickedCell = null
                    },
                    plannedSteps = plannedSteps,
                    navigator = navigator,
                    modifier = Modifier.weight(landscapeShare).fillMaxHeight(),
                )
                // 横屏可拖动分屏手柄（12dp）
                Box(
                    modifier = Modifier
                        .width(12.dp)
                        .fillMaxHeight()
                        .pointerInput(widthPx) {
                            detectDragGestures(
                                onDragEnd = {
                                    prefs.edit().putFloat(KEY_LANDSCAPE_SHARE, landscapeShare).apply()
                                },
                            ) { change, drag ->
                                change.consume()
                                landscapeShare = (landscapeShare + drag.x / widthPx).coerceIn(0.45f, 0.68f)
                            }
                        }
                        .testTag("drive-splitter-horizontal"),
                    contentAlignment = Alignment.Center,
                ) {
                    Box(
                        modifier = Modifier
                            .width(4.dp)
                            .height(36.dp)
                            .background(colors.borderStrong, RoundedCornerShape(MiBotRadius.full)),
                    )
                }
                operationPane(Modifier.weight(1f - landscapeShare).fillMaxHeight())
            }
        } else {
            val minControlHeight = 220.dp
            val upperHeight = (maxHeight * portraitShare)
                .coerceAtLeast(150.dp)
                .coerceAtMost((maxHeight - minControlHeight).coerceAtLeast(150.dp))

            Column(modifier = Modifier.fillMaxSize()) {
                DriveObservePane(
                    model = model,
                    nowMs = nowMs,
                    selectedTab = observeTab,
                    onSelectTab = { observeTab = it },
                    fullScreen = false,
                    onToggleFullScreen = { fullScreen = true },
                    pickedCell = pickedCell,
                    pickedPoint = pickedPoint,
                    onPickCell = { cell ->
                        pickedCell = cell
                        pickedPoint = null
                    },
                    onPickPoint = { pt ->
                        pickedPoint = pt
                        pickedCell = null
                    },
                    plannedSteps = plannedSteps,
                    navigator = navigator,
                    modifier = Modifier.fillMaxWidth().height(upperHeight),
                )
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(16.dp)
                        .pointerInput(heightPx) {
                            detectDragGestures(
                                onDragEnd = {
                                    prefs.edit().putFloat(KEY_PORTRAIT_SHARE, portraitShare).apply()
                                },
                            ) { change, drag ->
                                change.consume()
                                portraitShare = (portraitShare + drag.y / heightPx).coerceIn(0.28f, 0.62f)
                            }
                        }
                        .testTag("drive-splitter-vertical"),
                    contentAlignment = Alignment.Center,
                ) {
                    Box(
                        modifier = Modifier
                            .width(40.dp)
                            .height(4.dp)
                            .background(colors.borderStrong, RoundedCornerShape(MiBotRadius.full)),
                    )
                }
                operationPane(Modifier.fillMaxWidth().weight(1f))
            }
        }
    }
}