package dev.mibot.runtime.ui.drive

import android.graphics.BitmapFactory
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import dev.mibot.core.link.EspFiniteGoal
import dev.mibot.runtime.RobotViewModel
import dev.mibot.runtime.navigation.CellIndex
import dev.mibot.runtime.navigation.RenderPoint
import dev.mibot.runtime.ui.V1TrailPoint
import dev.mibot.runtime.ui.V1TrailPose
import dev.mibot.runtime.ui.V1TrajectoryPlot
import dev.mibot.runtime.ui.design.AckActionButton
import dev.mibot.runtime.ui.design.AckActionState
import dev.mibot.runtime.ui.design.AckButtonStyle
import dev.mibot.runtime.ui.design.GatePlaceholderCard
import dev.mibot.runtime.ui.design.MiBotRadius
import dev.mibot.runtime.ui.design.MiBotSegmentedBar
import dev.mibot.runtime.ui.design.MiBotSpacing
import dev.mibot.runtime.ui.design.MiBotTheme
import dev.mibot.runtime.ui.design.SemanticTone
import dev.mibot.runtime.ui.design.StatusBadge
import dev.mibot.runtime.ui.design.TelemetryFreshness
import dev.mibot.runtime.ui.design.TelemetryValueTile
import dev.mibot.runtime.ui.shell.ShellModule
import dev.mibot.runtime.ui.shell.ShellNavigator
import dev.mibot.runtime.ui.shell.ShellObservationSource
import dev.mibot.runtime.ui.shell.isShellTelemetryFresh
import dev.mibot.runtime.ui.shell.selectShellObservationSource
import dev.mibot.runtime.ui.shell.shellNullableDouble
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.util.Locale
import kotlin.math.cos
import kotlin.math.sin

@Composable
fun DriveObservePane(
    model: RobotViewModel,
    nowMs: Long,
    selectedTab: DriveObserveTab,
    onSelectTab: (DriveObserveTab) -> Unit,
    fullScreen: Boolean,
    onToggleFullScreen: () -> Unit,
    pickedCell: CellIndex?,
    pickedPoint: RenderPoint?,
    onPickCell: (CellIndex) -> Unit,
    onPickPoint: (RenderPoint) -> Unit,
    plannedSteps: List<EspFiniteGoal.Step>,
    navigator: ShellNavigator,
    modifier: Modifier = Modifier,
) {
    val colors = MiBotTheme.colors
    if (fullScreen) {
        Box(
            modifier = modifier
                .background(Color(0xFF0C1620), RoundedCornerShape(MiBotRadius.md))
                .testTag("drive-observe-fullscreen"),
        ) {
            ObserveTabContent(
                tab = selectedTab,
                model = model,
                nowMs = nowMs,
                pickedCell = pickedCell,
                pickedPoint = pickedPoint,
                onPickCell = onPickCell,
                onPickPoint = onPickPoint,
                plannedSteps = plannedSteps,
                navigator = navigator,
                modifier = Modifier.fillMaxSize(),
            )
        }
        return
    }

    Surface(
        modifier = modifier.testTag("drive-observe-pane"),
        color = colors.surfaceCard,
        shape = RoundedCornerShape(MiBotRadius.md),
        border = BorderStroke(1.dp, colors.borderSubtle),
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(MiBotSpacing.xs),
            verticalArrangement = Arrangement.spacedBy(MiBotSpacing.xs),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(MiBotSpacing.xs),
            ) {
                MiBotSegmentedBar(
                    items = DriveObserveTab.entries,
                    selected = selectedTab,
                    labelOf = { it.label },
                    onSelect = onSelectTab,
                    tagOf = { "drive-observe-${it.tagKey}" },
                    modifier = Modifier.weight(1f),
                )
                OutlinedButton(
                    onClick = onToggleFullScreen,
                    shape = RoundedCornerShape(MiBotRadius.sm),
                    contentPadding = PaddingValues(horizontal = MiBotSpacing.xs, vertical = 0.dp),
                    modifier = Modifier.height(34.dp).testTag("drive-observe-expand"),
                ) {
                    Text("全屏", style = MiBotTheme.typography.label)
                }
            }

            Box(modifier = Modifier.fillMaxWidth().weight(1f)) {
                ObserveTabContent(
                    tab = selectedTab,
                    model = model,
                    nowMs = nowMs,
                    pickedCell = pickedCell,
                    pickedPoint = pickedPoint,
                    onPickCell = onPickCell,
                    onPickPoint = onPickPoint,
                    plannedSteps = plannedSteps,
                    navigator = navigator,
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }
    }
}

@Composable
private fun ObserveTabContent(
    tab: DriveObserveTab,
    model: RobotViewModel,
    nowMs: Long,
    pickedCell: CellIndex?,
    pickedPoint: RenderPoint?,
    onPickCell: (CellIndex) -> Unit,
    onPickPoint: (RenderPoint) -> Unit,
    plannedSteps: List<EspFiniteGoal.Step>,
    navigator: ShellNavigator,
    modifier: Modifier = Modifier,
) {
    when (tab) {
        DriveObserveTab.RADAR -> DriveRadarObserve(
            model = model,
            nowMs = nowMs,
            pickedCell = pickedCell,
            pickedPoint = pickedPoint,
            onPickCell = onPickCell,
            onPickPoint = onPickPoint,
            navigator = navigator,
            modifier = modifier,
        )
        DriveObserveTab.VIDEO -> DriveVideoObserve(
            model = model,
            modifier = modifier,
        )
        DriveObserveTab.BODY -> DriveBodyObserve(
            model = model,
            nowMs = nowMs,
            modifier = modifier,
        )
    }
}

@Composable
private fun DriveRadarObserve(
    model: RobotViewModel,
    nowMs: Long,
    pickedCell: CellIndex?,
    pickedPoint: RenderPoint?,
    onPickCell: (CellIndex) -> Unit,
    onPickPoint: (RenderPoint) -> Unit,
    navigator: ShellNavigator,
    modifier: Modifier = Modifier,
) {
    val esp by model.esp.state.collectAsStateWithLifecycle()
    val lidarFrame by model.lidarFrame.collectAsStateWithLifecycle()
    val loadedMapFrame by model.loadedMapFrame.collectAsStateWithLifecycle()
    val relocalizedPose by model.relocalizedPose.collectAsStateWithLifecycle()
    val lidarStatus by model.lidarStatus.collectAsStateWithLifecycle()
    val lidarScan by model.lidarScan.collectAsStateWithLifecycle()
    val odomPose by model.odomPose.collectAsStateWithLifecycle()
    val mapModel by model.navMapModel.collectAsStateWithLifecycle()
    val snapshot by model.navSnapshot.collectAsStateWithLifecycle()
    val exploreLive by model.exploreLiveMap.collectAsStateWithLifecycle()
    val activeMap by model.activeMapMeta.collectAsStateWithLifecycle()
    val connected = esp.connection == "CONNECTED" && esp.endpoint.isNotBlank()
    val colors = MiBotTheme.colors
    val scope = rememberCoroutineScope()
    val activeFrame = loadedMapFrame ?: lidarFrame
    val activeVisualObstacles = remember(nowMs, activeFrame?.rev) {
        model.personalityController.visualObstacleMap.activeObstacles(nowMs)
    }
    val displayPose = if (loadedMapFrame != null && relocalizedPose != null) {
        val p = relocalizedPose!!
        dev.mibot.runtime.navigation.OdomPose(
            xMm = p.xM * 1000.0,
            yMm = p.yM * 1000.0,
            headingDeg = p.yawDeg(),
            boot = loadedMapFrame!!.boot,
            originId = loadedMapFrame!!.originId,
            ageMs = 0L,
        )
    } else {
        odomPose
    }

    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(MiBotSpacing.xxs),
    ) {
        Box(modifier = Modifier.fillMaxWidth().weight(1f)) {
            when {
                activeFrame != null -> DriveLidarMapCanvas(
                    frame = activeFrame,
                    pose = displayPose,
                    scan = lidarScan,
                    pickedCell = pickedCell,
                    onPickCell = onPickCell,
                    trail = exploreLive?.fusedTrail.orEmpty(),
                    landmarks = activeMap?.landmarks.orEmpty(),
                    visualObstacles = activeVisualObstacles,
                    fusedDistanceM = exploreLive?.fusedDistanceM ?: 0.0,
                    fusedLinearMps = exploreLive?.fusedLinearMps ?: 0.0,
                    modifier = Modifier.fillMaxSize(),
                )
                mapModel != null -> DriveNavMapCanvas(
                    mapModel = mapModel!!,
                    snapshot = snapshot,
                    picked = pickedPoint,
                    onPick = onPickPoint,
                    modifier = Modifier.fillMaxSize(),
                )
                else -> Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(colors.surfaceSunken, RoundedCornerShape(MiBotRadius.sm))
                        .padding(MiBotSpacing.sm),
                    contentAlignment = Alignment.Center,
                ) {
                    GatePlaceholderCard(
                        title = if (connected) "等待激光雷达地图" else "ESP 未连接",
                        reason = formatLiveMapStatus(connected, lidarStatus),
                        tone = if (connected && isLidarFailureStatus(lidarStatus)) SemanticTone.DANGER else SemanticTone.OFFLINE,
                        actionLabel = if (!connected) "去连接" else null,
                        onAction = if (!connected) ({ navigator.selectModule(ShellModule.CONNECTION) }) else null,
                    )
                }
            }
        }
        val statusText = when {
            loadedMapFrame != null ->
                "已加载地图「${activeMap?.name ?: "已保存"}」· ${loadedMapFrame!!.width}×${loadedMapFrame!!.height} · 空闲 ${loadedMapFrame!!.freeCells} · 障碍 ${loadedMapFrame!!.blockedCells}"
            lidarFrame != null -> formatLidarInfo(lidarFrame!!, odomPose)
            else -> formatLiveMapStatus(connected, lidarStatus)
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(MiBotSpacing.xs),
        ) {
            Text(
                text = statusText,
                style = MiBotTheme.typography.caption,
                color = if (connected && isLidarFailureStatus(lidarStatus)) colors.statusDanger else colors.textSecondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier
                    .weight(1f)
                    .testTag("drive-radar-status"),
            )
            if (loadedMapFrame != null) {
                TextButton(
                    onClick = { scope.launch { model.relocalizeNow() } },
                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                    modifier = Modifier.height(26.dp).testTag("drive-radar-relocalize"),
                ) {
                    Text("重定位", style = MiBotTheme.typography.caption)
                }
                TextButton(
                    onClick = { model.clearLoadedMapDisplay() },
                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                    modifier = Modifier.height(26.dp).testTag("drive-radar-live-switch"),
                ) {
                    Text("切回实时图", style = MiBotTheme.typography.caption)
                }
            }
        }
    }
}

@Composable
private fun DriveTrajectoryObserve(
    model: RobotViewModel,
    nowMs: Long,
    plannedSteps: List<EspFiniteGoal.Step>,
    modifier: Modifier = Modifier,
) {
    val robot by model.esp.robotState.collectAsStateWithLifecycle()
    val wifi by model.esp.state.collectAsStateWithLifecycle()
    val ble by model.espBle.state.collectAsStateWithLifecycle()
    val rich by model.espBle.richData.collectAsStateWithLifecycle()
    val notifyStats by model.espBle.odomNotifyStats.collectAsStateWithLifecycle()
    val usb by model.usbEsp.state.collectAsStateWithLifecycle()
    val route by model.links.view.collectAsStateWithLifecycle()
    val goal by model.currentEspGoal.collectAsStateWithLifecycle()

    val usbFresh = usb.connection == "CONNECTED" && usb.boot > 0L &&
        isShellTelemetryFresh(usb.sensorReceivedAtMs, nowMs, 8_000L)
    val wifiFresh = wifi.connection == "CONNECTED" &&
        isShellTelemetryFresh(wifi.receivedAt, nowMs, 2_000L) &&
        !robot.stale && robot.snapshot != null
    val bleLinkFresh = ble.connection == "CONNECTED" && ble.fresh &&
        isShellTelemetryFresh(maxOf(ble.receivedAt, model.espBle.controlObservedAtMs), nowMs, 2_000L)
    val bleRichFresh = bleLinkFresh && rich.boot > 0 && rich.boot == ble.telemetry?.boot &&
        isShellTelemetryFresh(rich.receivedAtMs, nowMs, 8_000L)
    val notified = if (route.mode != "WIFI_ONLY" && route.mode != "USB_ONLY" && bleLinkFresh &&
        notifyStats.lastSequence != null && isShellTelemetryFresh(notifyStats.lastReceivedAtMs, nowMs, 1_500L)
    ) model.espBle.latestNotifiedOdometry() else null

    val sourceKind = selectShellObservationSource(
        mode = route.mode,
        usbFresh = usbFresh,
        wifiFresh = wifiFresh,
        bleFresh = bleRichFresh || notified != null,
    )

    fun parseJsonTrail(points: List<JSONObject>): List<V1TrailPoint> =
        points.takeLast(1024).mapNotNull { point ->
            val seq = point.optLong("seq", -1L)
            val x = point.optDouble("xMm", Double.NaN)
            val y = point.optDouble("yMm", Double.NaN)
            if (seq <= 0 || !x.isFinite() || !y.isFinite()) null
            else V1TrailPoint(
                seq, x, y,
                point.optDouble("headingDeg", Double.NaN).takeIf { it.isFinite() },
                point.optLong("atMs", -1L).takeIf { it >= 0L },
                point.optBoolean("auto", false),
                point.optBoolean("breakBefore", false),
            )
        }

    fun parseJsonPose(raw: JSONObject?): V1TrailPose? =
        raw?.takeIf { it.optBoolean("valid", false) }?.let {
            val x = it.optDouble("xMm", Double.NaN)
            val y = it.optDouble("yMm", Double.NaN)
            if (x.isFinite() && y.isFinite()) V1TrailPose(
                x, y, it.optDouble("headingDeg", Double.NaN).takeIf { angle -> angle.isFinite() },
            ) else null
        }

    val trail = when (sourceKind) {
        ShellObservationSource.USB -> parseJsonTrail(usb.trajectory)
        ShellObservationSource.WIFI -> robot.trajectory
            .filter { it.plottable && it.xMm!!.isFinite() && it.yMm!!.isFinite() }
            .takeLast(1024).map {
                V1TrailPoint(it.seq, it.xMm!!, it.yMm!!, it.headingDeg, it.at, it.auto == true, it.breakBefore)
            }
        ShellObservationSource.BLE -> if (bleRichFresh) parseJsonTrail(rich.trajectory) else emptyList()
        ShellObservationSource.NONE -> emptyList()
    }
    val pose = when (sourceKind) {
        ShellObservationSource.USB -> parseJsonPose(usb.odometry)
        ShellObservationSource.WIFI -> robot.snapshot?.pose?.takeIf { it.valid }?.let { p ->
            val x = p.xMm
            val y = p.yMm
            if (x != null && y != null && x.isFinite() && y.isFinite()) V1TrailPose(x, y, p.headingDeg) else null
        }
        ShellObservationSource.BLE -> parseJsonPose(notified?.raw ?: rich.odometry?.takeIf { bleRichFresh })
        ShellObservationSource.NONE -> null
    }
    val goalActive = goal?.optBoolean("active") == true ||
        (sourceKind == ShellObservationSource.WIFI && robot.snapshot?.task?.active == true)
    val yawRate = when (sourceKind) {
        ShellObservationSource.USB -> usb.imu?.takeIf { it.optBoolean("imuValid", false) }?.shellNullableDouble("yawRateDps")
        ShellObservationSource.WIFI -> robot.snapshot?.attitude?.takeIf { it.valid }?.gyroDps?.getOrNull(2)
        ShellObservationSource.BLE -> rich.imu?.takeIf { bleRichFresh && it.optBoolean("imuValid", false) }?.shellNullableDouble("yawRateDps")
        ShellObservationSource.NONE -> null
    }
    val originId = when (sourceKind) {
        ShellObservationSource.USB -> usb.trajectoryOriginId.takeIf { it > 0L }
        ShellObservationSource.WIFI -> robot.trajectoryOriginId
        ShellObservationSource.BLE -> notified?.originId ?: rich.originId.takeIf { bleRichFresh }
        ShellObservationSource.NONE -> null
    }
    val sourceLabel = when {
        sourceKind == ShellObservationSource.USB || route.mode == "USB_ONLY" -> "ESP USB 轨迹"
        sourceKind == ShellObservationSource.WIFI -> "ESP Wi-Fi 轨迹"
        sourceKind == ShellObservationSource.BLE || route.mode == "BLE_ONLY" -> "ESP BLE 轨迹"
        else -> "ESP 轨迹"
    }
    val canReset = when (route.mode) {
        "USB_ONLY" -> usb.connection == "CONNECTED" && usb.boot > 0L
        "BLE_ONLY" -> false
        else -> wifi.connection == "CONNECTED"
    }
    val scope = rememberCoroutineScope()
    var resetState by remember { mutableStateOf<AckActionState>(AckActionState.Idle) }
    val colors = MiBotTheme.colors

    Column(
        modifier = modifier.testTag("drive-trajectory-view"),
        verticalArrangement = Arrangement.spacedBy(MiBotSpacing.xxs),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(MiBotSpacing.xs),
        ) {
            StatusBadge(
                label = sourceLabel,
                tone = if (sourceKind == ShellObservationSource.NONE) SemanticTone.STALE else SemanticTone.ONLINE,
            )
            if (route.mode == "BLE_ONLY") {
                Text(
                    text = "BLE-only 暂不支持归零",
                    style = MiBotTheme.typography.caption,
                    color = colors.textMuted,
                    modifier = Modifier.weight(1f),
                    maxLines = 1,
                )
            } else {
                Spacer(Modifier.weight(1f))
            }
            AckActionButton(
                label = "轨迹原点归零",
                state = resetState,
                enabled = canReset && !goalActive,
                style = AckButtonStyle.OUTLINED,
                showInlineFeedback = false,
                testTag = "drive-trajectory-reset",
                onClick = {
                    resetState = AckActionState.Submitting
                    scope.launch {
                        val reply = runCatching {
                            if (route.mode == "USB_ONLY") model.usbEsp.resetOdometryOrigin()
                            else model.esp.resetOdometryOrigin()
                        }.getOrElse { "归零失败：${it.javaClass.simpleName}" }
                        resetState = AckActionState.Confirmed(reply)
                    }
                },
                modifier = Modifier.width(126.dp),
            )
        }
        if (resetState is AckActionState.Confirmed) {
            Text(
                text = (resetState as AckActionState.Confirmed).message,
                style = MiBotTheme.typography.caption,
                color = colors.textSecondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        V1TrajectoryPlot(
            trail = trail,
            currentPose = pose,
            plannedSteps = plannedSteps,
            goalActive = goalActive,
            manualOutputActive = route.holding,
            yawRateDps = yawRate,
            sourceLabel = sourceLabel,
            originId = originId,
            stale = sourceKind == ShellObservationSource.NONE,
            modifier = Modifier.fillMaxWidth().weight(1f),
        )
    }
}

@Composable
private fun DriveVideoObserve(
    model: RobotViewModel,
    modifier: Modifier = Modifier,
) {
    val lifecycleOwner = LocalLifecycleOwner.current
    val facing by model.perception.cameraFacing.collectAsStateWithLifecycle()
    var switchError by remember { mutableStateOf<String?>(null) }
    var shot by remember(model) { mutableStateOf(model.cameraPreview()) }

    LaunchedEffect(model, lifecycleOwner) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                shot = model.cameraPreview()
                delay(160L)
            }
        }
    }

    val frame = shot.frame.takeIf { shot.status.live }
    val bitmap by produceState<ImageBitmap?>(null, shot.status.bootId, frame?.id) {
        value = frame?.let { item ->
            withContext(Dispatchers.Default) {
                BitmapFactory.decodeByteArray(item.jpeg, 0, item.jpeg.size)?.asImageBitmap()
            }
        }
    }

    Box(
        modifier = modifier
            .background(Color(0xFF101820), RoundedCornerShape(MiBotRadius.sm))
            .testTag("drive-video-view"),
        contentAlignment = Alignment.Center,
    ) {
        if (bitmap != null && shot.status.live) {
            Image(
                bitmap = bitmap!!,
                contentDescription = "小米 9 实时摄像头",
                contentScale = ContentScale.Fit,
                modifier = Modifier.fillMaxSize(),
            )
        } else {
            val status = shot.status
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(MiBotSpacing.xs),
                modifier = Modifier.padding(MiBotSpacing.md),
            ) {
                Text("摄像头无实时画面", style = MiBotTheme.typography.sectionTitle, color = Color(0xFFE5EEF4))
                Text(
                    text = "CameraX：${status.reason ?: "等待帧"} · 权限 ${status.permission} · 运行 ${status.running}",
                    style = MiBotTheme.typography.caption,
                    color = Color(0xFF9EB5C4),
                )
                if (status.permission != "GRANTED") {
                    Text(
                        text = "请在系统应用权限中允许 MiBot 使用摄像头",
                        style = MiBotTheme.typography.caption,
                        color = Color(0xFFF59E0B),
                    )
                }
            }
        }

        Row(
            modifier = Modifier.align(Alignment.TopEnd).padding(6.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (!shot.status.requested && shot.status.permission == "GRANTED") {
                Button(
                    onClick = { model.setCameraEnabled(true, lifecycleOwner) },
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
                    modifier = Modifier.height(34.dp).testTag("drive-video-enable"),
                ) {
                    Text("启用相机", style = MiBotTheme.typography.label)
                }
            } else if (!shot.status.live && shot.status.permission == "GRANTED" && shot.status.foreground) {
                TextButton(
                    onClick = {
                        model.perception.stop()
                        model.startPerception(lifecycleOwner)
                    },
                    modifier = Modifier
                        .height(34.dp)
                        .background(Color(0xCC20343B), RoundedCornerShape(MiBotRadius.sm))
                        .testTag("drive-video-restart"),
                ) {
                    Text("重启相机", style = MiBotTheme.typography.label, color = Color.White)
                }
            }
            Button(
                onClick = {
                    model.switchRemoteCamera { ok, _ ->
                        switchError = if (ok) null else "摄像头切换失败"
                    }
                },
                enabled = shot.status.permission == "GRANTED" && shot.status.requested && shot.status.running,
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
                modifier = Modifier.height(34.dp).testTag("drive-video-switch"),
            ) {
                Text(
                    text = if (facing == "front") "切到后置" else "切到前置",
                    style = MiBotTheme.typography.label,
                )
            }
        }

        switchError?.let { msg ->
            Text(
                text = msg,
                style = MiBotTheme.typography.caption,
                color = Color.White,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(6.dp)
                    .background(Color(0xCCDC2626), RoundedCornerShape(MiBotRadius.xs))
                    .padding(horizontal = 8.dp, vertical = 4.dp),
            )
        }
    }
}

/**
 * 车体总览：整合四轮（PWM/CPS/Counts）、ESP IMU 3D 姿态与 INA226 电源遥测，
 * 全部走 TelemetryValueTile 严格诚实展示新鲜度与无效值。
 */
@Composable
private fun DriveBodyObserve(
    model: RobotViewModel,
    nowMs: Long,
    modifier: Modifier = Modifier,
) {
    val wifi by model.esp.state.collectAsStateWithLifecycle()
    val robot by model.esp.robotState.collectAsStateWithLifecycle()
    val ble by model.espBle.state.collectAsStateWithLifecycle()
    val bleRich by model.espBle.richData.collectAsStateWithLifecycle()
    val usb by model.usbEsp.state.collectAsStateWithLifecycle()
    val control by model.links.view.collectAsStateWithLifecycle()
    val colors = MiBotTheme.colors

    // --- 1. 四轮源 ---
    val usbWheelFresh = usb.connection == "CONNECTED" && usb.status != null &&
        isShellTelemetryFresh(maxOf(usb.receivedAtMs, usb.lastControlAckAtMs), nowMs, 2_000L)
    val wifiWheelFresh = wifi.connection == "CONNECTED" && isShellTelemetryFresh(wifi.receivedAt, nowMs, 2_000L)
    val bleWheelFresh = ble.connection == "CONNECTED" && ble.fresh && ble.telemetry != null &&
        isShellTelemetryFresh(maxOf(ble.receivedAt, model.espBle.controlObservedAtMs), nowMs, 2_000L)
    val wheelSource = selectShellObservationSource(control.mode, usbWheelFresh, wifiWheelFresh, bleWheelFresh)
    val wheelStaleSeen = when (control.mode) {
        "USB_ONLY" -> usb.receivedAtMs > 0L
        "BLE_ONLY" -> ble.receivedAt > 0L
        "WIFI_ONLY" -> wifi.receivedAt > 0L
        else -> usb.receivedAtMs > 0L || wifi.receivedAt > 0L || ble.receivedAt > 0L
    }
    val wheelFreshness = when {
        wheelSource != ShellObservationSource.NONE -> TelemetryFreshness.FRESH
        wheelStaleSeen -> TelemetryFreshness.STALE
        else -> TelemetryFreshness.UNAVAILABLE
    }
    val usbStatus = if (wheelSource == ShellObservationSource.USB) usb.status else null
    val pwm = when (wheelSource) {
        ShellObservationSource.USB -> usbStatus?.optJSONArray("pwm")?.takeIf { it.length() == 4 }
            ?.let { arr -> (0..3).map { arr.optInt(it) } }.orEmpty()
        ShellObservationSource.WIFI -> if (wifi.pwm.size == 4) wifi.pwm else emptyList()
        ShellObservationSource.BLE -> ble.telemetry?.pwm.orEmpty()
        ShellObservationSource.NONE -> emptyList()
    }
    val cps = when (wheelSource) {
        ShellObservationSource.USB -> usbStatus?.optJSONArray("measuredCps")?.takeIf { it.length() == 4 }
            ?.let { arr -> (0..3).map { arr.optDouble(it, Double.NaN) }.takeIf { it.all(Double::isFinite) } }.orEmpty()
        ShellObservationSource.WIFI -> wifi.measuredCps
        else -> emptyList()
    }
    val counts = when (wheelSource) {
        ShellObservationSource.USB -> usbStatus?.optJSONArray("counts")?.takeIf { it.length() == 4 }
            ?.let { arr -> (0..3).map { arr.optLong(it) } }.orEmpty()
        ShellObservationSource.WIFI -> if (wifi.counts.size == 4) wifi.counts else emptyList()
        ShellObservationSource.BLE -> ble.telemetry?.counts.orEmpty()
        ShellObservationSource.NONE -> emptyList()
    }

    // --- 2. IMU 姿态源 ---
    val usbImu = usb.imu?.takeIf {
        usb.connection == "CONNECTED" && isShellTelemetryFresh(usb.sensorReceivedAtMs, nowMs, 4_000L) &&
            it.optBoolean("imuValid", false)
    }
    val wifiAtt = robot.snapshot?.attitude?.takeIf {
        wifi.connection == "CONNECTED" && isShellTelemetryFresh(wifi.receivedAt, nowMs, 2_000L) &&
            !robot.stale && it.valid
    }
    val bleImu = bleRich.imu?.takeIf {
        bleWheelFresh && bleRich.boot > 0 && bleRich.boot == ble.telemetry?.boot &&
            isShellTelemetryFresh(bleRich.receivedAtMs, nowMs, 8_000L) &&
            it.optBoolean("imuValid", false)
    }
    val attSource = selectShellObservationSource(control.mode, usbImu != null, wifiAtt != null, bleImu != null)
    val yaw = when (attSource) {
        ShellObservationSource.USB -> usbImu?.shellNullableDouble("yawDeg") ?: usbImu?.shellNullableDouble("yawAngleDeg")
        ShellObservationSource.WIFI -> wifiAtt?.yawDeg
        ShellObservationSource.BLE -> bleImu?.shellNullableDouble("yawDeg") ?: bleImu?.shellNullableDouble("yawAngleDeg")
        ShellObservationSource.NONE -> null
    }
    val pitch = when (attSource) {
        ShellObservationSource.USB -> usbImu?.shellNullableDouble("pitchDeg")
        ShellObservationSource.WIFI -> wifiAtt?.pitchDeg
        ShellObservationSource.BLE -> bleImu?.shellNullableDouble("pitchDeg")
        ShellObservationSource.NONE -> null
    }
    val roll = when (attSource) {
        ShellObservationSource.USB -> usbImu?.shellNullableDouble("rollDeg")
        ShellObservationSource.WIFI -> wifiAtt?.rollDeg
        ShellObservationSource.BLE -> bleImu?.shellNullableDouble("rollDeg")
        ShellObservationSource.NONE -> null
    }
    val attExpired = attSource == ShellObservationSource.NONE && (usb.sensorReceivedAtMs > 0L ||
        bleRich.receivedAtMs > 0L || wifi.receivedAt > 0L || robot.stale)

    // --- 3. 电源源 ---
    val usbPower = usb.power?.takeIf {
        usb.connection == "CONNECTED" && isShellTelemetryFresh(usb.sensorReceivedAtMs, nowMs, 4_000L)
    }
    val wifiPower = robot.snapshot?.power?.takeIf {
        wifi.connection == "CONNECTED" && isShellTelemetryFresh(wifi.receivedAt, nowMs, 4_000L) && !robot.stale
    }
    val blePower = bleRich.power?.takeIf {
        bleWheelFresh && bleRich.boot > 0 && bleRich.boot == ble.telemetry?.boot &&
            isShellTelemetryFresh(bleRich.receivedAtMs, nowMs, 8_000L)
    }
    val powerSource = selectShellObservationSource(control.mode, usbPower != null, wifiPower != null, blePower != null)
    val pJson = when (powerSource) {
        ShellObservationSource.USB -> usbPower
        ShellObservationSource.BLE -> blePower
        else -> null
    }
    val pSnap = if (powerSource == ShellObservationSource.WIFI) wifiPower else null
    val voltage = (pJson?.shellNullableDouble("voltageV") ?: pJson?.shellNullableDouble("busV")) ?: pSnap?.voltageV
    val voltageValid = if (pJson != null) pJson.optBoolean("voltageValid") else pSnap?.voltageValid == true
    val current = pJson?.shellNullableDouble("currentA") ?: pSnap?.currentA
    val currentValid = if (pJson != null) pJson.optBoolean("currentValid") else pSnap?.currentValid == true
    val watts = pJson?.shellNullableDouble("powerW") ?: pSnap?.powerW
    val soc = pJson?.shellNullableDouble("socPercent") ?: pSnap?.socPercent
    val socValid = if (pJson != null) pJson.optBoolean("socValid") else pSnap?.socValid == true
    val energyWh = pJson?.shellNullableDouble("consumedWh") ?: pSnap?.consumedWh
    val runtimeMin = pJson?.shellNullableDouble("runtimeMin") ?: pSnap?.runtimeMin
    val powerHistory = if (powerSource == ShellObservationSource.WIFI) {
        robot.powerHistory.mapNotNull { it.powerW }
    } else emptyList()
    val powerExpired = powerSource == ShellObservationSource.NONE && (usb.sensorReceivedAtMs > 0L ||
        bleRich.receivedAtMs > 0L || wifi.receivedAt > 0L || robot.stale)

    fun metricFreshness(valid: Boolean, value: Double?, expired: Boolean): TelemetryFreshness = when {
        powerSource != ShellObservationSource.NONE && valid && value != null -> TelemetryFreshness.FRESH
        expired -> TelemetryFreshness.STALE
        else -> TelemetryFreshness.UNAVAILABLE
    }

    Column(
        modifier = modifier
            .verticalScroll(rememberScrollState())
            .testTag("drive-body-view"),
        verticalArrangement = Arrangement.spacedBy(MiBotSpacing.xs),
    ) {
        // 上排：左四轮 + 右 IMU 3D 姿态
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(MiBotSpacing.xs),
        ) {
            Surface(
                modifier = Modifier.weight(1.15f),
                color = colors.surfaceSunken,
                shape = RoundedCornerShape(MiBotRadius.sm),
                border = BorderStroke(1.dp, colors.borderSubtle),
            ) {
                Column(
                    modifier = Modifier.padding(MiBotSpacing.xs),
                    verticalArrangement = Arrangement.spacedBy(MiBotSpacing.xxs),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text("四轮（车头 ↑）", style = MiBotTheme.typography.label, color = colors.textPrimary)
                        StatusBadge(
                            label = if (wheelSource == ShellObservationSource.NONE) {
                                if (wheelStaleSeen) "遥测过期" else "等待遥测"
                            } else wheelSource.label,
                            tone = when (wheelFreshness) {
                                TelemetryFreshness.FRESH -> SemanticTone.ONLINE
                                TelemetryFreshness.STALE -> SemanticTone.STALE
                                TelemetryFreshness.UNAVAILABLE -> SemanticTone.OFFLINE
                            },
                        )
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(MiBotSpacing.xxs)) {
                        WheelMetricCell("LF 左前", pwm.getOrNull(0), cps.getOrNull(0), counts.getOrNull(0), wheelFreshness, Modifier.weight(1f))
                        WheelMetricCell("RF 右前", pwm.getOrNull(2), cps.getOrNull(2), counts.getOrNull(2), wheelFreshness, Modifier.weight(1f))
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(MiBotSpacing.xxs)) {
                        WheelMetricCell("LR 左后", pwm.getOrNull(1), cps.getOrNull(1), counts.getOrNull(1), wheelFreshness, Modifier.weight(1f))
                        WheelMetricCell("RR 右后", pwm.getOrNull(3), cps.getOrNull(3), counts.getOrNull(3), wheelFreshness, Modifier.weight(1f))
                    }
                }
            }

            Surface(
                modifier = Modifier.weight(0.85f),
                color = colors.surfaceSunken,
                shape = RoundedCornerShape(MiBotRadius.sm),
                border = BorderStroke(1.dp, colors.borderSubtle),
            ) {
                Column(
                    modifier = Modifier.padding(MiBotSpacing.xs),
                    verticalArrangement = Arrangement.spacedBy(MiBotSpacing.xxs),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text("ESP IMU 姿态", style = MiBotTheme.typography.label, color = colors.textPrimary)
                    if (attSource != ShellObservationSource.NONE && pitch != null && roll != null) {
                        DriveCar3d(
                            yaw = yaw ?: 0.0,
                            pitch = pitch,
                            roll = roll,
                            wireColor = colors.accentPrimary,
                            noseColor = colors.statusWarning,
                            modifier = Modifier.fillMaxWidth().height(92.dp),
                        )
                        Text(
                            text = "Y ${yaw?.toInt() ?: "—"}° · P ${pitch.toInt()}° · R ${roll.toInt()}°",
                            style = MiBotTheme.typography.telemetrySm,
                            color = colors.textPrimary,
                            maxLines = 1,
                        )
                        Text(
                            text = if (yaw == null) "Yaw 未测得，仅俯仰/横滚" else "IMU 融合估算",
                            style = MiBotTheme.typography.caption,
                            color = colors.textMuted,
                            maxLines = 1,
                        )
                    } else {
                        Box(modifier = Modifier.fillMaxWidth().height(114.dp), contentAlignment = Alignment.Center) {
                            Text(
                                text = if (attExpired) "姿态遥测已过期" else "等待有效姿态",
                                style = MiBotTheme.typography.caption,
                                color = if (attExpired) colors.statusStale else colors.textMuted,
                            )
                        }
                    }
                }
            }
        }

        // 下排：INA226 电源统计
        Surface(
            modifier = Modifier.fillMaxWidth(),
            color = colors.surfaceSunken,
            shape = RoundedCornerShape(MiBotRadius.sm),
            border = BorderStroke(1.dp, colors.borderSubtle),
        ) {
            Column(
                modifier = Modifier.padding(MiBotSpacing.xs),
                verticalArrangement = Arrangement.spacedBy(MiBotSpacing.xs),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("INA226 电源遥测", style = MiBotTheme.typography.label, color = colors.textPrimary)
                    Text(
                        text = "累计 ${if (currentValid && energyWh != null) String.format(Locale.US, "%.2f Wh", energyWh) else "—"} · " +
                            "续航 ${if (socValid && runtimeMin != null) String.format(Locale.US, "%.0f min", runtimeMin) else "—"}",
                        style = MiBotTheme.typography.caption,
                        color = colors.textSecondary,
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(MiBotSpacing.xxs)) {
                    TelemetryValueTile(
                        label = "电压",
                        value = voltage?.let { String.format(Locale.US, "%.2f", it) } ?: "—",
                        unit = "V",
                        freshness = metricFreshness(voltageValid, voltage, powerExpired),
                        modifier = Modifier.weight(1f),
                    )
                    TelemetryValueTile(
                        label = "电流",
                        value = current?.let { String.format(Locale.US, "%.2f", it) } ?: "—",
                        unit = "A",
                        freshness = metricFreshness(currentValid, current, powerExpired),
                        modifier = Modifier.weight(1f),
                    )
                    TelemetryValueTile(
                        label = "功率",
                        value = watts?.let { String.format(Locale.US, "%.2f", it) } ?: "—",
                        unit = "W",
                        freshness = metricFreshness(currentValid, watts, powerExpired),
                        modifier = Modifier.weight(1f),
                    )
                    TelemetryValueTile(
                        label = "电量",
                        value = soc?.let { String.format(Locale.US, "%.0f", it) } ?: "—",
                        unit = "%",
                        freshness = metricFreshness(socValid, soc, powerExpired),
                        modifier = Modifier.weight(1f),
                    )
                }
                if (powerHistory.size > 1) {
                    Canvas(modifier = Modifier.fillMaxWidth().height(42.dp)) {
                        val lo = powerHistory.minOrNull() ?: 0.0
                        val hi = powerHistory.maxOrNull() ?: 0.0
                        val range = (hi - lo).coerceAtLeast(0.001)
                        val path = Path()
                        powerHistory.forEachIndexed { idx, v ->
                            val x = idx.toFloat() / (powerHistory.size - 1) * size.width
                            val y = size.height * (0.1f + 0.8f * (1f - ((v - lo) / range).toFloat()))
                            if (idx == 0) path.moveTo(x, y) else path.lineTo(x, y)
                        }
                        drawPath(path, colors.accentPrimary, style = Stroke(width = 2.dp.toPx()))
                    }
                } else {
                    Text(
                        text = "当前固件无功率历史曲线" + if (!currentValid) " · 电流无效时不显示功率/能耗猜测值" else "",
                        style = MiBotTheme.typography.caption,
                        color = colors.textMuted,
                    )
                }
            }
        }
    }
}

@Composable
private fun WheelMetricCell(
    name: String,
    pwm: Int?,
    cps: Double?,
    counts: Long?,
    freshness: TelemetryFreshness,
    modifier: Modifier = Modifier,
) {
    val primary = pwm?.let { "PWM $it" } ?: "—"
    val secondary = when {
        cps != null -> "CPS ${cps.toInt()}"
        counts != null -> "计数 $counts"
        else -> null
    }
    TelemetryValueTile(
        label = name,
        value = primary,
        freshness = if (pwm != null) freshness else TelemetryFreshness.UNAVAILABLE,
        secondaryText = secondary,
        modifier = modifier,
    )
}

@Composable
private fun DriveCar3d(
    yaw: Double,
    pitch: Double,
    roll: Double,
    wireColor: Color,
    noseColor: Color,
    modifier: Modifier = Modifier,
) {
    Canvas(modifier) {
        val ya = Math.toRadians(yaw)
        val pi = Math.toRadians(pitch)
        val ro = Math.toRadians(roll)
        fun project(x: Double, y: Double, z: Double): Offset {
            val a = x * cos(ya) - y * sin(ya)
            val b = x * sin(ya) + y * cos(ya)
            val c = b * cos(pi) - z * sin(pi)
            val d = b * sin(pi) + z * cos(pi)
            val e = a * cos(ro) + d * sin(ro)
            val f = -a * sin(ro) + d * cos(ro)
            val scale = size.minDimension * 0.28f
            return Offset(
                center.x + (e - c * 0.36).toFloat() * scale,
                center.y - (f * 0.78 + c * 0.45).toFloat() * scale,
            )
        }
        val v = listOf(
            project(-1.4, -0.8, -0.30), project(1.4, -0.8, -0.30),
            project(1.4, 0.8, -0.30), project(-1.4, 0.8, -0.30),
            project(-1.4, -0.8, 0.30), project(1.4, -0.8, 0.30),
            project(1.4, 0.8, 0.30), project(-1.4, 0.8, 0.30),
        )
        val edges = listOf(
            0 to 1, 1 to 2, 2 to 3, 3 to 0,
            4 to 5, 5 to 6, 6 to 7, 7 to 4,
            0 to 4, 1 to 5, 2 to 6, 3 to 7, 4 to 6,
        )
        edges.forEach { (a, b) -> drawLine(wireColor, v[a], v[b], strokeWidth = 1.8.dp.toPx()) }
        drawLine(noseColor, project(1.4, 0.0, 0.35), project(2.1, 0.0, 0.35), strokeWidth = 3.5.dp.toPx())
    }
}