package dev.mibot.runtime.ui

import android.graphics.Bitmap
import android.graphics.Color
import android.os.SystemClock
import androidx.compose.foundation.Image
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color as UiColor
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.platform.LocalContext
import dev.mibot.runtime.RobotViewModel
import dev.mibot.runtime.perception.DepthPreviewStore
import dev.mibot.runtime.perception.VisionNavigationFrames
import dev.mibot.runtime.perception.GroundCameraCalibration
import dev.mibot.core.behavior.LivingReducer
import dev.mibot.core.body.EspLinkPolicy
import dev.mibot.core.navigation.LocalCellState
import dev.mibot.core.state.SystemState
import kotlinx.coroutines.delay
import java.util.Locale

/** New V1 Intelligence / Vision page; no second camera or motion controller. */
@Composable
internal fun V1VisionPanel(model: RobotViewModel) {
    val context = LocalContext.current
    val world by model.world.state.collectAsStateWithLifecycle()
    val depth by DepthPreviewStore.latest.collectAsStateWithLifecycle()
    val floorFrame by VisionNavigationFrames.latest.collectAsStateWithLifecycle()
    val facing by model.perception.cameraFacing.collectAsStateWithLifecycle()
    val front = facing != "back"
    var now by remember { mutableLongStateOf(SystemClock.elapsedRealtime()) }
    var mountHeight by remember(front) { mutableStateOf(
        GroundCameraCalibration.readMount(context, front)?.let {
            String.format(Locale.US, "%.1f", it.heightM * 100) } ?: ""
    ) }
    var mountPitch by remember(front) { mutableStateOf(
        GroundCameraCalibration.readMount(context, front)?.let {
            String.format(Locale.US, "%.1f", it.pitchDownDeg) } ?: ""
    ) }
    var message by remember(front) { mutableStateOf("") }
    var offsetForwardCm by remember(front) { mutableStateOf(
        GroundCameraCalibration.readMount(context, front)?.let {
            String.format(Locale.US, "%.1f", it.forwardM * 100) } ?: "0"
    ) }
    var offsetLeftCm by remember(front) { mutableStateOf(
        GroundCameraCalibration.readMount(context, front)?.let {
            String.format(Locale.US, "%.1f", it.leftM * 100) } ?: "0"
    ) }
    var tapeCm by remember(front) { mutableStateOf("") }
    var forwardCm by remember { mutableStateOf("80") }
    var leftCm by remember { mutableStateOf("0") }
    val navigator by model.visionNavigation.status.collectAsStateWithLifecycle()
    val experimentEnabled by model.visionExperimentEnabled.collectAsStateWithLifecycle()
    val linkView by model.links.view.collectAsStateWithLifecycle()
    val espState by model.esp.state.collectAsStateWithLifecycle()
    val bleState by model.espBle.state.collectAsStateWithLifecycle()
    val usbState by model.usbEsp.state.collectAsStateWithLifecycle()
    DisposableEffect(model) {
        // Keep MiDaS depth estimation OFF by default now that 2D Lidar provides range/mapping.
        onDispose {
            V1VisionPanelPolicy.onPanelDispose(
                navigationActive = model.visionNavigation.status.value.active,
                stopNavigation = { model.stop() },
                disableDepth = { model.perception.setDepthRequested(false) },
            )
        }
    }
    LaunchedEffect(Unit) {
        while (true) { now = SystemClock.elapsedRealtime(); delay(500) }
    }
    val effectiveNow = V1VisionPanelPolicy.effectiveNow(now, SystemClock.elapsedRealtime())
    val p = world.perception
    Text("CameraX " + (if (p.cameraRunning) "运行中" else "未运行") + " / " +
        (if (front) "前置" else "后置") + " / 检测数 " + (p.objects?.size?.toString() ?: "UNKNOWN"))
    Text("检测状态：" + (p.error ?: "正常") + " ；深度为相对深度，不代表米")
    val item = depth
    if (item == null) {
        Text("等待深度图；模型缺失或相机未出帧时显示 UNKNOWN")
    } else {
        val fresh = V1VisionPanelPolicy.isFrameFresh(
            item.capturedAtMs, effectiveNow, LivingReducer.FRAME_STALE_MS,
        )
        Text("MiDaS：" + (if (fresh) item.error ?: item.model else "STALE / UNKNOWN") +
            " · " + item.inferenceMs + "ms")
        if (fresh && item.pixels.size == 1024) {
            val preview = remember(item) {
                val image = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888)
                val colors = IntArray(1024) { i ->
                    val v = item.pixels[i].coerceIn(0, 255)
                    Color.rgb(v, v / 2, 255 - v)
                }
                image.setPixels(colors, 0, 32, 0, 0, 32, 32)
                image.asImageBitmap()
            }
            Image(bitmap = preview, contentDescription = "相对逆深度图，不是米制距离",
                modifier = Modifier.size(180.dp))
        }
    }
    HorizontalDivider()
    Text("安装参数：仅供距离校准，不自动驾驶")
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedTextField(value = mountHeight, onValueChange = { mountHeight = it },
            label = { Text("镜头离地 cm") }, singleLine = true, modifier = Modifier.weight(1f))
        OutlinedTextField(value = mountPitch, onValueChange = { mountPitch = it },
            label = { Text("向下俯角 °") }, singleLine = true, modifier = Modifier.weight(1f))
    }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedTextField(value = offsetForwardCm, onValueChange = { offsetForwardCm = it },
            label = { Text("镜头前偏 cm") }, singleLine = true, modifier = Modifier.weight(1f))
        OutlinedTextField(value = offsetLeftCm, onValueChange = { offsetLeftCm = it },
            label = { Text("镜头左偏 cm") }, singleLine = true, modifier = Modifier.weight(1f))
    }
    Button(onClick = {
        val h = mountHeight.trim().toDoubleOrNull()
        val a = mountPitch.trim().toDoubleOrNull()
        val forward = offsetForwardCm.trim().toDoubleOrNull()
        val left = offsetLeftCm.trim().toDoubleOrNull()
        message = if (h != null && a != null && forward != null && left != null &&
            GroundCameraCalibration.save(context, front, h, a, forward, left))
            "已保存，请用已知距离的落地物体验证"
        else "输入无效：高度 4–200 cm，俯角 -30° 至 75°"
    }) { Text("保存标定参数") }
    if (message.isNotBlank()) Text(message)
    Text("接地点测距：" + p.groundContactStatus + "（未经实机验证）")
    if (p.groundContactCandidates.isEmpty()) Text("没有可靠的接地点候选；UNKNOWN")
    p.groundContactCandidates.take(8).forEach { c ->
        Text(String.format(Locale.US, "%s %.2f ± %.2f m（调试）",
            c.className, c.distance.meters, c.distance.uncertaintyMeters))
    }

    Text("安装后使用卷尺，在两个不同距离检查同一落地物体（请将其置于视野中央）")
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedTextField(value = tapeCm, onValueChange = { tapeCm = it },
            label = { Text("卷尺实测 cm") }, singleLine = true, modifier = Modifier.weight(1f))
        Button(onClick = {
            val actual = tapeCm.trim().toDoubleOrNull()
            val candidate = p.groundContactCandidates.firstOrNull()
            val predicted = candidate?.distance?.meters
            val timestamp = candidate?.distance?.timestampMs
            val frame = model.cameraPreview().frame
            message = if (actual != null && predicted != null && timestamp != null && frame != null &&
                SystemClock.elapsedRealtime() - timestamp in 0..2200)
                GroundCameraCalibration.checkAgainstTape(context, front, predicted,
                    actual / 100.0, timestamp, candidate.boundingBox.bottom,
                    frame.width, frame.height, candidate.className)
            else "请先获取新鲜的可见接地点距离"
        }, enabled = !navigator.active) { Text("核对距离") }
    }
    Text(if (GroundCameraCalibration.verified(context, front))
        "两处距离已核对；仍需实机确认地面模型、里程计和底盘扫掠范围"
        else "未完成两处已知距离核对，自主试行锁定")

    HorizontalDivider()
    Text("视觉自主绕障 · 小范围实验", style = MaterialTheme.typography.titleMedium)
    Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("允许本次自主运动", modifier = Modifier.weight(1f))
        Switch(checked = experimentEnabled,
            onCheckedChange = model::setVisionExperimentEnabled)
    }
    Text(if (experimentEnabled)
        "实验运动已开启；重启 App 后自动恢复关闭，可随时关闭并立即 STOP。"
        else "实验运动默认关闭；仍可观察深度和静态建图。")
    Text("目标以当前机器人为原点：前方 20–180cm，左/右偏移 ±80cm。" +
        "需开放地面、稳定 ESP 里程计与持续视频；任何疑问可立即 STOP。")
    val currentFloor = floorFrame
    val floorFresh = V1VisionPanelPolicy.isFrameFresh(
        currentFloor?.capturedAtMs, effectiveNow, V1VisionPanelPolicy.FLOOR_FRESH_MS,
    )
    val depthReady = item != null && item.error == null &&
        V1VisionPanelPolicy.isFrameFresh(item.capturedAtMs, effectiveNow, LivingReducer.FRAME_STALE_MS)
    val targetResult = V1VisionPanelPolicy.parseTargetDistance(forwardCm, leftCm)
    val resolvedLink = V1VisionPanelPolicy.resolveLinkStatus(
        mode = linkView.mode,
        activeLink = linkView.active,
        wifi = V1VisionPanelPolicy.WifiLinkSnapshot(
            connected = espState.connection == "CONNECTED",
            armed = espState.armed,
            fault = espState.fault,
            estopLatched = espState.estopLatched == true,
            receivedAtMs = espState.receivedAt,
        ),
        ble = V1VisionPanelPolicy.BleLinkSnapshot(
            connected = bleState.connection == "CONNECTED",
            armed = bleState.telemetry?.armed,
            fault = bleState.telemetry?.fault == true,
            estopLatched = bleState.estopLatched == true,
            freshFlag = bleState.fresh,
            receivedAtMs = bleState.receivedAt,
        ),
        usb = V1VisionPanelPolicy.UsbLinkSnapshot(
            connected = usbState.connection == "CONNECTED",
            enabled = usbState.enabled,
            fault = usbState.fault,
            receivedAtMs = usbState.receivedAtMs,
        ),
        nowMs = effectiveNow,
        telemetryMaxAgeMs = EspLinkPolicy.TELEMETRY_MS,
    )
    val gateVerdict = V1VisionPanelPolicy.evaluateAutonomyGate(
        V1VisionPanelPolicy.AutonomyGateInput(
            experimentEnabled = experimentEnabled,
            navigatorActive = navigator.active,
            calibrationVerified = GroundCameraCalibration.verified(context, true),
            emergencyState = world.system.runtimeState == SystemState.EMERGENCY,
            motionStopLatch = world.safety.motionStopLatch,
            link = resolvedLink,
            depthFresh = depthReady,
            floorFresh = floorFresh,
            targetValid = targetResult is V1VisionPanelPolicy.TargetDistanceResult.Valid,
        ),
    )
    Text("整车外轮廓（固定常量 20cm × 15cm，不可修改）")
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedTextField(
            value = V1VisionPanelPolicy.BODY_LENGTH_CM_TEXT,
            onValueChange = {},
            readOnly = true,
            label = { Text("车身全长 cm（固定）") },
            singleLine = true,
            modifier = Modifier.weight(1f),
        )
        OutlinedTextField(
            value = V1VisionPanelPolicy.BODY_WIDTH_CM_TEXT,
            onValueChange = {},
            readOnly = true,
            label = { Text("车身全宽 cm（固定）") },
            singleLine = true,
            modifier = Modifier.weight(1f),
        )
    }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedTextField(
            value = forwardCm,
            onValueChange = { forwardCm = it },
            isError = targetResult is V1VisionPanelPolicy.TargetDistanceResult.Invalid,
            label = { Text("前进 cm") },
            singleLine = true,
            modifier = Modifier.weight(1f),
        )
        OutlinedTextField(
            value = leftCm,
            onValueChange = { leftCm = it },
            isError = targetResult is V1VisionPanelPolicy.TargetDistanceResult.Invalid,
            label = { Text("左侧偏移 cm") },
            singleLine = true,
            modifier = Modifier.weight(1f),
        )
    }
    if (targetResult is V1VisionPanelPolicy.TargetDistanceResult.Invalid) {
        Text(targetResult.reason, color = MaterialTheme.colorScheme.error)
    }
    Text(gateVerdict.statusSummary, style = MaterialTheme.typography.bodySmall)
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedButton(onClick = {
            model.startVisionNavigation(
                20.0,
                0.0,
                V1VisionPanelPolicy.BODY_LENGTH_CM,
                V1VisionPanelPolicy.BODY_WIDTH_CM,
                observeOnly = true,
            )
        }, enabled = !navigator.active && GroundCameraCalibration.verified(context, true)) {
            Text("静态建图（不运动）")
        }
        Button(onClick = {
            when (val parsed = V1VisionPanelPolicy.parseTargetDistance(forwardCm, leftCm)) {
                is V1VisionPanelPolicy.TargetDistanceResult.Valid -> model.startVisionNavigation(
                    parsed.forwardCm,
                    parsed.leftCm,
                    V1VisionPanelPolicy.BODY_LENGTH_CM,
                    V1VisionPanelPolicy.BODY_WIDTH_CM,
                )
                is V1VisionPanelPolicy.TargetDistanceResult.Invalid -> message = parsed.reason
            }
        }, enabled = gateVerdict.canStartAutonomy) {
            Text("开始自主绕障试行")
        }
        OutlinedButton(onClick = { model.stop() }) { Text("STOP") }
    }
    Text(if (!floorFresh) "地面证据：UNKNOWN（未获得新鲜深度）"
        else "地面证据：${currentFloor!!.rays.size} 条有效射线；${currentFloor.obstacles.size} 个测距障碍")
    if (floorFresh && currentFloor!!.rays.isNotEmpty()) {
        val nearest = currentFloor.rays.minOf { it.nearestM }
        val mount = GroundCameraCalibration.readMount(context, true)
        val radius = V1VisionPanelPolicy.fixedChassisRadiusM()
        Text(String.format(Locale.US, "最近地面 %.2fm（距镜头）", nearest))
        if (mount != null && nearest + mount.forwardM > radius + .12)
            Text("近端存在较大视觉盲区；调整镜头俯角/安装位置，必要时补低位传感器")
    }
    Text("导航：${navigator.phase} · ${navigator.detail}")
    Text("已完成 ${navigator.segmentsFinished} 段 · 可通行格 ${navigator.freeCells} · 障碍格 ${navigator.blockedCells}")
    Text("真实 ESP 回执：MOVE ${navigator.movesFinished} / TURN ${navigator.turnsFinished}")
    if (navigator.odometryDiagnostic.isNotBlank())
        Text("里程计：${navigator.odometryDiagnostic}",
            style = MaterialTheme.typography.labelSmall)
    Text("ESP 局部坐标栅格：绿 FREE · 红 BLOCKED · 灰 UNKNOWN；每格10cm，蓝色为机器人")
    Canvas(Modifier.fillMaxWidth().height(220.dp)) {
        drawRect(UiColor.DarkGray)
        val pose = navigator.pose ?: return@Canvas
        val scale = minOf(size.width, size.height) / 40f
        fun point(x: Double, y: Double) = Offset(
            size.width / 2 - ((y - pose.yM) / .1).toFloat() * scale,
            size.height / 2 - ((x - pose.xM) / .1).toFloat() * scale)
        for (cell in navigator.cells) {
            if (cell.evidence?.fresh(effectiveNow) != true) continue
            val color = when (cell.state) {
                LocalCellState.FREE -> UiColor(0xff388e3c)
                LocalCellState.BLOCKED -> UiColor(0xffe53935)
                LocalCellState.UNKNOWN -> continue
            }
            drawRect(color, point((cell.xCell + 1) * .1, (cell.yCell + 1) * .1),
                Size(scale - 1f, scale - 1f))
        }
        val center = point(pose.xM, pose.yM)
        drawCircle(UiColor.Cyan, 4f, center)
        drawLine(UiColor.Cyan, center, point(pose.xM + .2 * kotlin.math.cos(pose.headingRad),
            pose.yM + .2 * kotlin.math.sin(pose.headingRad)), 3f)
    }
}
